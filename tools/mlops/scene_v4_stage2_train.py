#!/usr/bin/env python3
"""
Kokoho MLOps v2 - Scene Detector v4 Stage 2: 6-Class Apache-2.0 D-FINE Nano Training (A100).

Classes: `0=VEHICLE, 1=TACTICAL_APC, 2=AIRCRAFT, 3=HELICOPTER, 4=DRONE, 5=PERSON`.
Includes Gate 0 (`--fast-dev-run`) validating forward/backward + export parity in < 20s.
"""

from __future__ import annotations

import argparse
import json
import os
import random
import shutil
import tarfile
import time
from pathlib import Path

import numpy as np
import torch
from PIL import Image
from transformers import AutoImageProcessor, AutoModelForObjectDetection

import hf_artifacts
from scene_v4_stage3_export import IMG_SIZE, SCENE_CLASSES, export_scene_v4


def letterbox_with_boxes(img: Image.Image, boxes: list[dict], size: int = IMG_SIZE):
    w, h = img.size
    s = min(size / max(w, 1), size / max(h, 1))
    nw, nh = max(1, int(round(w * s))), max(1, int(round(h * s)))
    px, py = (size - nw) // 2, (size - nh) // 2
    canvas = Image.new("RGB", (size, size), (114, 114, 114))
    canvas.paste(img.resize((nw, nh), Image.Resampling.BILINEAR), (px, py))
    arr = np.transpose(np.asarray(canvas, dtype=np.float32), (2, 0, 1)) / 255.0

    cxcywh = []
    labels = []
    for b in boxes:
        bx, by, bw, bh = b["bbox"]
        x1 = max(0.0, min(float(size), bx * s + px))
        y1 = max(0.0, min(float(size), by * s + py))
        x2 = max(0.0, min(float(size), (bx + bw) * s + px))
        y2 = max(0.0, min(float(size), (by + bh) * s + py))
        if (x2 - x1) < 3.0 or (y2 - y1) < 3.0:
            continue
        cx = ((x1 + x2) * 0.5) / size
        cy = ((y1 + y2) * 0.5) / size
        nw_n = (x2 - x1) / size
        nh_n = (y2 - y1) / size
        cxcywh.append([cx, cy, nw_n, nh_n])
        labels.append(int(b["cat"]))
    return torch.from_numpy(arr), {
        "class_labels": torch.tensor(labels, dtype=torch.long),
        "boxes": torch.tensor(cxcywh, dtype=torch.float32).reshape(-1, 4),
    }


class SceneDetDataset(torch.utils.data.Dataset):
    def __init__(self, img_dir: Path, rows: list[dict], augment: bool):
        self.img_dir = img_dir
        self.rows = rows
        self.augment = augment
        self.rng = random.Random(20261211)

    def __len__(self) -> int:
        return len(self.rows)

    def __getitem__(self, idx: int):
        r = self.rows[idx]
        im = Image.open(self.img_dir / r["file"]).convert("RGB")
        boxes = list(r["boxes"])
        if self.augment and self.rng.random() < 0.5:
            im = im.transpose(Image.Transpose.FLIP_LEFT_RIGHT)
            w = im.size[0]
            boxes = [{"cat": b["cat"], "bbox": [w - b["bbox"][0] - b["bbox"][2], b["bbox"][1], b["bbox"][2], b["bbox"][3]]} for b in boxes]
        return letterbox_with_boxes(im, boxes, IMG_SIZE)


def collate_fn(batch):
    px = torch.stack([b[0] for b in batch], dim=0)
    labs = [b[1] for b in batch]
    return px, labs


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--work-dir", type=Path, default=Path("/content/work_scene_v4_s2"))
    ap.add_argument("--epochs", type=int, default=14)
    ap.add_argument("--batch-size", type=int, default=32)
    ap.add_argument("--lr", type=float, default=2.5e-4)
    ap.add_argument("--fast-dev-run", action="store_true")
    ap.add_argument("--skip-hf-sync", action="store_true")
    args = ap.parse_args()

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    id2label = {i: n for i, n in enumerate(SCENE_CLASSES)}
    label2id = {n: i for i, n in enumerate(SCENE_CLASSES)}

    model = AutoModelForObjectDetection.from_pretrained(
        "ustc-community/dfine-nano-coco",
        num_labels=len(SCENE_CLASSES),
        id2label=id2label,
        label2id=label2id,
        ignore_mismatched_sizes=True,
    ).to(device)

    if args.fast_dev_run:
        t0 = time.time()
        print("[GATE0] Running Scene v4 D-FINE Nano 6-class 2-step + ONNX export check...", flush=True)
        opt = torch.optim.AdamW(model.parameters(), lr=args.lr)
        for _ in range(2):
            px = torch.rand(2, 3, IMG_SIZE, IMG_SIZE, device=device)
            labs = [{"class_labels": torch.tensor([0, 3], device=device), "boxes": torch.tensor([[0.5, 0.5, 0.3, 0.3], [0.2, 0.2, 0.1, 0.1]], device=device)} for _ in range(2)]
            with torch.amp.autocast("cuda", dtype=torch.bfloat16, enabled=torch.cuda.is_available()):
                loss = model(pixel_values=px, labels=labs).loss
            opt.zero_grad()
            loss.backward()
            opt.step()
        g0_dir = args.work_dir / "gate0_model"
        shutil.rmtree(g0_dir, ignore_errors=True)
        model.save_pretrained(str(g0_dir))
        onnx_p, bench = export_scene_v4(g0_dir, args.work_dir / "gate0_export")
        print(f"[GATE0] SCENE v4 PASS in {time.time()-t0:.1f}s! ONNX={onnx_p.name} bench={bench}", flush=True)
        return

    ds_dir = args.work_dir / "scene_v4_ds"
    if not (ds_dir / "manifest.json").is_file():
        tar_p = hf_artifacts.download_file("datasets/cv4_scene/scene_v4_ds.tar.gz", args.work_dir / "hf_cache")
        with tarfile.open(tar_p, "r:gz") as tf:
            tf.extractall(args.work_dir, filter="data")
    meta = json.loads((ds_dir / "manifest.json").read_text(encoding="utf-8"))
    train_ds = SceneDetDataset(ds_dir / "images", meta["train"], augment=True)
    val_ds = SceneDetDataset(ds_dir / "images", meta["val"], augment=False)
    nw = min(8, os.cpu_count() or 4)
    train_loader = torch.utils.data.DataLoader(train_ds, batch_size=args.batch_size, shuffle=True, num_workers=nw, collate_fn=collate_fn, pin_memory=True)
    val_loader = torch.utils.data.DataLoader(val_ds, batch_size=args.batch_size, shuffle=False, num_workers=nw, collate_fn=collate_fn, pin_memory=True)
    print(f"[SCENE-S2] Loaded train={len(train_ds)} val={len(val_ds)} classes={SCENE_CLASSES}", flush=True)

    opt = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=1e-4)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=args.epochs, eta_min=args.lr * 0.05)
    best_val = 1e9
    best_dir = args.work_dir / "best_model"

    for ep in range(1, args.epochs + 1):
        model.train()
        tr_loss = 0.0
        for px, labs in train_loader:
            px = px.to(device, non_blocking=True)
            labs = [{k: v.to(device, non_blocking=True) for k, v in d.items()} for d in labs]
            opt.zero_grad(set_to_none=True)
            with torch.amp.autocast("cuda", dtype=torch.bfloat16, enabled=torch.cuda.is_available()):
                loss = model(pixel_values=px, labels=labs).loss
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            opt.step()
            tr_loss += float(loss.item())
        sched.step()
        tr_loss /= max(1, len(train_loader))

        model.eval()
        va_loss = 0.0
        with torch.inference_mode():
            for px, labs in val_loader:
                px = px.to(device, non_blocking=True)
                labs = [{k: v.to(device, non_blocking=True) for k, v in d.items()} for d in labs]
                with torch.amp.autocast("cuda", dtype=torch.bfloat16, enabled=torch.cuda.is_available()):
                    va_loss += float(model(pixel_values=px, labels=labs).loss.item())
        va_loss /= max(1, len(val_loader))
        print(f"[SCENE EP {ep:02d}] train/loss={tr_loss:.4f} val/loss={va_loss:.4f}", flush=True)
        if va_loss < best_val:
            best_val = va_loss
            shutil.rmtree(best_dir, ignore_errors=True)
            model.save_pretrained(str(best_dir))

    print(f"[SCENE-S2] Complete. Best val/loss={best_val:.4f} saved at {best_dir}", flush=True)


if __name__ == "__main__":
    main()
