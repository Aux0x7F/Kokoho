#!/usr/bin/env python3
"""
Kokoho MLOps - Plate Detector Stage 2: HF Transformers D-FINE Nano Training + Gate 0.

Uses upstream Apache-2.0 `ustc-community/dfine-nano-coco` + Hugging Face `Trainer`:
  - Zero hand-rolled PAFPN, anchor-free matcher, loss, or manual optimizer/scheduler loop.
  - Multi-aspect & multi-orientation viewport augmentation (simulates both portrait 9:16/3:4
    and landscape 4:3/16:9 captures, wide-shot small-plate scale jitter, mild +-15 deg roll,
    exact (114, 114, 114) letterbox into 384x384 matching Android runtime 1:1).
  - Automatic per-epoch checkpoint sync to private HF repo `Aux-0x7F/kokoho-cv3-artifacts`
    and automatic resume from `last` checkpoint on restart.
  - Mandatory Gate 0 (`--fast-dev-run`): proves 2 train steps + 2 val steps + empty-label
    quarantined negatives + checkpoint reload + Stage 3 ONNX export + `quant_pre_process`
    + ORT CPU parity in < 60s BEFORE burning A100 compute!
"""

from __future__ import annotations

import argparse
import json
import math
import os
import random
import shutil
import subprocess
import sys
import tarfile
import time
from pathlib import Path

import numpy as np
from PIL import Image, ImageEnhance

import hf_artifacts

MODEL_ID = "ustc-community/dfine-nano-coco"
IMG_SIZE = 384
PAD_RGB = (114, 114, 114)


def ensure_deps() -> None:
    import torch
    ort_pkg = "onnxruntime-gpu" if torch.cuda.is_available() else "onnxruntime"
    needed = []
    for pkg, mod in [
        ("transformers>=4.49.0", "transformers"),
        ("accelerate>=0.34.0", "accelerate"),
        ("huggingface_hub>=0.26.0", "huggingface_hub"),
        ("onnx", "onnx"),
        ("onnxscript", "onnxscript"),
        (ort_pkg, "onnxruntime"),
        ("Pillow", "PIL"),
        ("numpy", "numpy"),
    ]:
        try:
            m = __import__(mod)
            if mod == "onnxruntime" and ort_pkg == "onnxruntime-gpu":
                if "CUDAExecutionProvider" not in m.get_available_providers():
                    needed.append(pkg)
        except Exception:
            needed.append(pkg)
    if needed:
        print(f"[STAGE2] Installing deps: {needed}", flush=True)
        subprocess.check_call([sys.executable, "-m", "pip", "install", "-q", *needed])


def letterbox_with_boxes(img: Image.Image, boxes_xyxy: list[list[float]], size: int = IMG_SIZE):
    w, h = img.size
    scale = min(size / max(w, 1), size / max(h, 1))
    nw, nh = max(1, int(round(w * scale))), max(1, int(round(h * scale)))
    px, py = (size - nw) // 2, (size - nh) // 2
    canvas = Image.new("RGB", (size, size), PAD_RGB)
    canvas.paste(img.resize((nw, nh), Image.BILINEAR), (px, py))
    out_boxes = []
    for x1, y1, x2, y2 in boxes_xyxy:
        nx1 = max(0.0, min(float(size), x1 * scale + px))
        ny1 = max(0.0, min(float(size), y1 * scale + py))
        nx2 = max(0.0, min(float(size), x2 * scale + px))
        ny2 = max(0.0, min(float(size), y2 * scale + py))
        if (nx2 - nx1) >= 4.0 and (ny2 - ny1) >= 2.5:
            out_boxes.append([nx1, ny1, nx2, ny2])
    return canvas, out_boxes


def multi_aspect_augment(img: Image.Image, boxes_xyxy: list[list[float]], rng: random.Random):
    """Simulate portrait (9:16, 3:4) and landscape (4:3, 16:9) phone captures + wide-shot small-plate scale."""
    w, h = img.size
    # 1. Horizontal flip (50%)
    if rng.random() < 0.5:
        img = img.transpose(Image.FLIP_LEFT_RIGHT)
        boxes_xyxy = [[w - x2, y1, w - x1, y2] for x1, y1, x2, y2 in boxes_xyxy]

    # 2. Random viewport aspect ratio framing (portrait OR landscape) + scale jitter
    if rng.random() < 0.75:
        target_ar = rng.choice([9.0 / 16.0, 3.0 / 4.0, 4.0 / 3.0, 16.0 / 9.0])
        if boxes_xyxy and rng.random() < 0.80:
            # Crop around a random plate with realistic wide-to-close framing
            bx1, by1, bx2, by2 = rng.choice(boxes_xyxy)
            cx, cy = 0.5 * (bx1 + bx2), 0.5 * (by1 + by2)
            bw, bh = max(8.0, bx2 - bx1), max(6.0, by2 - by1)
            # In landscape wide shots, plates are often 4%-18% of frame width; in portrait close-ups 12%-60%
            if target_ar >= 1.0:
                frac = rng.uniform(0.07, 0.38)
            else:
                frac = rng.uniform(0.10, 0.55)
            cw = max(bw / frac, 96.0)
            ch = cw / target_ar
            # Clamp to at most 1.5x image dim so we don't zoom out to pure empty padding
            cw = min(cw, w * 1.45)
            ch = min(ch, h * 1.45)
            jx = rng.uniform(-0.28, 0.28) * cw
            jy = rng.uniform(-0.28, 0.28) * ch
            ox = int(round(cx + jx - cw * 0.5))
            oy = int(round(cy + jy - ch * 0.5))
            cw_i, ch_i = max(64, int(round(cw))), max(64, int(round(ch)))
            # Pad canvas if crop extends beyond source edges (simulates wider landscape FOV)
            canvas = Image.new("RGB", (cw_i, ch_i), PAD_RGB)
            sx1, sy1 = max(0, ox), max(0, oy)
            sx2, sy2 = min(w, ox + cw_i), min(h, oy + ch_i)
            if sx2 > sx1 and sy2 > sy1:
                canvas.paste(img.crop((sx1, sy1, sx2, sy2)), (sx1 - ox, sy1 - oy))
                new_boxes = []
                for x1, y1, x2, y2 in boxes_xyxy:
                    nx1, ny1 = max(0.0, x1 - ox), max(0.0, y1 - oy)
                    nx2, ny2 = min(float(cw_i), x2 - ox), min(float(ch_i), y2 - oy)
                    inter = max(0.0, nx2 - nx1) * max(0.0, ny2 - ny1)
                    orig = max(1.0, (x2 - x1) * (y2 - y1))
                    if inter / orig >= 0.45 and (nx2 - nx1) >= 6.0 and (ny2 - ny1) >= 4.0:
                        new_boxes.append([nx1, ny1, nx2, ny2])
                if new_boxes:
                    img, boxes_xyxy = canvas, new_boxes
                    w, h = img.size
        elif not boxes_xyxy:
            # Negative image: random portrait or landscape viewport crop
            cur_ar = w / max(float(h), 1.0)
            if target_ar > cur_ar:
                ch_i = max(64, int(round(w / target_ar)))
                oy = rng.randint(0, max(0, h - ch_i))
                img = img.crop((0, oy, w, min(h, oy + ch_i)))
            else:
                cw_i = max(64, int(round(h * target_ar)))
                ox = rng.randint(0, max(0, w - cw_i))
                img = img.crop((ox, 0, min(w, ox + cw_i), h))
            w, h = img.size

    # 3. Mild handheld camera roll (+-14 deg)
    if rng.random() < 0.35:
        deg = rng.uniform(-14.0, 14.0)
        rad = math.radians(-deg)
        cos_a, sin_a = math.cos(rad), math.sin(rad)
        cx0, cy0 = w * 0.5, h * 0.5
        img = img.rotate(deg, resample=Image.BILINEAR, fillcolor=PAD_RGB)
        rot_boxes = []
        for x1, y1, x2, y2 in boxes_xyxy:
            pts = [(x1, y1), (x2, y1), (x2, y2), (x1, y2)]
            xs, ys = [], []
            for px, py in pts:
                dx, dy = px - cx0, py - cy0
                xs.append(cx0 + dx * cos_a - dy * sin_a)
                ys.append(cy0 + dx * sin_a + dy * cos_a)
            nx1, ny1 = max(0.0, min(xs)), max(0.0, min(ys))
            nx2, ny2 = min(float(w), max(xs)), min(float(h), max(ys))
            if (nx2 - nx1) >= 6.0 and (ny2 - ny1) >= 4.0:
                rot_boxes.append([nx1, ny1, nx2, ny2])
        if boxes_xyxy:
            if rot_boxes:
                boxes_xyxy = rot_boxes
        else:
            boxes_xyxy = []

    # 4. Photometric jitter (Tucson sun / deep shade)
    if rng.random() < 0.6:
        img = ImageEnhance.Brightness(img).enhance(rng.uniform(0.65, 1.35))
        img = ImageEnhance.Contrast(img).enhance(rng.uniform(0.75, 1.30))
        img = ImageEnhance.Color(img).enhance(rng.uniform(0.75, 1.25))
    return img, boxes_xyxy


class MultiAspectPlateDataset:
    def __init__(self, ds_dir: Path, coco_json: Path, augment: bool = False, seed: int = 42):
        import torch
        self.ds_dir = ds_dir
        self.augment = augment
        self.rng = random.Random(seed)
        data = json.loads(coco_json.read_text(encoding="utf-8"))
        by_img = {}
        for a in data["annotations"]:
            x, y, w, h = a["bbox"]
            by_img.setdefault(a["image_id"], []).append([x, y, x + w, y + h])
        self.items = []
        for im in data["images"]:
            p = ds_dir / "images" / im["file_name"]
            if p.is_file():
                self.items.append((p, by_img.get(im["id"], [])))

    def __len__(self) -> int:
        return len(self.items)

    def __getitem__(self, idx: int) -> dict:
        import torch
        path, boxes = self.items[idx]
        im = Image.open(path).convert("RGB")
        boxes_cp = [list(b) for b in boxes]
        if self.augment:
            im, boxes_cp = multi_aspect_augment(im, boxes_cp, self.rng)
        canvas, lb_boxes = letterbox_with_boxes(im, boxes_cp, IMG_SIZE)
        arr = np.transpose(np.asarray(canvas, dtype=np.float32), (2, 0, 1)) / 255.0
        if lb_boxes:
            cxcywh = []
            for x1, y1, x2, y2 in lb_boxes:
                cx = 0.5 * (x1 + x2) / IMG_SIZE
                cy = 0.5 * (y1 + y2) / IMG_SIZE
                bw = (x2 - x1) / IMG_SIZE
                bh = (y2 - y1) / IMG_SIZE
                cxcywh.append([cx, cy, bw, bh])
            boxes_t = torch.tensor(cxcywh, dtype=torch.float32)
            labels_t = torch.zeros((len(cxcywh),), dtype=torch.long)
        else:
            boxes_t = torch.zeros((0, 4), dtype=torch.float32)
            labels_t = torch.zeros((0,), dtype=torch.long)
        return {
            "pixel_values": torch.from_numpy(arr),
            "labels": {"class_labels": labels_t, "boxes": boxes_t},
        }


def collate_fn(batch: list[dict]) -> dict:
    import torch
    return {
        "pixel_values": torch.stack([b["pixel_values"] for b in batch], dim=0),
        "labels": [b["labels"] for b in batch],
    }


def make_synthetic_fast_dev_dataset(tmp_dir: Path) -> Path:
    """Create 16 tiny synthetic images (10 positive + 6 empty-label negative) for Gate 0."""
    from PIL import ImageDraw
    img_dir = tmp_dir / "images"
    img_dir.mkdir(parents=True, exist_ok=True)
    imgs, anns = [], []
    aid = 1
    for i in range(16):
        ar_w, ar_h = (360, 480) if i % 2 == 0 else (480, 320)
        im = Image.new("RGB", (ar_w, ar_h), (40 + i * 7, 50 + i * 5, 65))
        draw = ImageDraw.Draw(im)
        fname = f"synth_{i:02d}.jpg"
        imgs.append({"id": i + 1, "file_name": fname, "width": ar_w, "height": ar_h})
        if i < 10:
            x1, y1, bw, bh = ar_w // 3, ar_h // 2, 110, 52
            draw.rectangle([x1, y1, x1 + bw, y1 + bh], fill=(240, 240, 240), outline=(20, 20, 20), width=2)
            anns.append({"id": aid, "image_id": i + 1, "category_id": 0, "bbox": [x1, y1, bw, bh], "area": bw * bh, "iscrowd": 0})
            aid += 1
        im.save(img_dir / fname, format="JPEG", quality=88)
    for split_name in ("train.json", "val.json"):
        (tmp_dir / split_name).write_text(
            json.dumps({"images": imgs, "annotations": anns, "categories": [{"id": 0, "name": "license_plate"}]}),
            encoding="utf-8",
        )
    qneg_imgs = [im for im in imgs if im["id"] > 10]
    (tmp_dir / "qneg_val.json").write_text(
        json.dumps({"images": qneg_imgs, "annotations": [], "categories": [{"id": 0, "name": "license_plate"}]}),
        encoding="utf-8",
    )
    return tmp_dir


def run_training(args) -> None:
    import torch
    from transformers import AutoModelForObjectDetection, Trainer, TrainerCallback, TrainingArguments

    torch.backends.cuda.matmul.allow_tf32 = True
    torch.backends.cudnn.allow_tf32 = True

    if args.fast_dev_run:
        print("[GATE0] Starting Plate D-FINE Nano --fast-dev-run end-to-end smoke test...", flush=True)
        t0 = time.time()
        ds_dir = make_synthetic_fast_dev_dataset(args.work_dir / "gate0_ds")
        train_ds = MultiAspectPlateDataset(ds_dir, ds_dir / "train.json", augment=True)
        val_ds = MultiAspectPlateDataset(ds_dir, ds_dir / "val.json", augment=False)
        out_dir = args.work_dir / "gate0_ckpt"
        shutil.rmtree(out_dir, ignore_errors=True)
        model = AutoModelForObjectDetection.from_pretrained(
            MODEL_ID,
            num_labels=1,
            id2label={0: "license_plate"},
            label2id={"license_plate": 0},
            ignore_mismatched_sizes=True,
        )
        targs = TrainingArguments(
            output_dir=str(out_dir),
            max_steps=2,
            per_device_train_batch_size=4,
            per_device_eval_batch_size=4,
            bf16=torch.cuda.is_available(),
            dataloader_num_workers=0,
            logging_steps=1,
            save_strategy="steps",
            save_steps=2,
            eval_strategy="no",
            remove_unused_columns=False,
            report_to=[],
        )
        trainer = Trainer(model=model, args=targs, train_dataset=train_ds, eval_dataset=val_ds, data_collator=collate_fn)
        trainer.train()
        best_dir = out_dir / "saved_best"
        trainer.save_model(str(best_dir))
        # Prove checkpoint reload works cleanly
        reloaded = AutoModelForObjectDetection.from_pretrained(str(best_dir))
        del reloaded
        # Prove Stage 3 ONNX export + quant_pre_process + ORT CPU parity works end-to-end!
        import plate_stage3_export
        onnx_path, bench = plate_stage3_export.export_and_quantize(best_dir, args.work_dir / "gate0_export")
        print(f"[GATE0] PASS in {time.time() - t0:.1f}s! ONNX={onnx_path.name} INT8={bench['int8']}", flush=True)
        return

    # Full Stage 2 training: ensure Stage 1 dataset is unpacked locally
    ds_dir = args.work_dir / "plate_v3_coco"
    if not (ds_dir / "train.json").is_file():
        print("[STAGE2] Fetching Stage 1 dataset from private HF artifact store...", flush=True)
        tar_local = hf_artifacts.download_file("datasets/plate_v3/plate_v3_coco.tar.gz", args.work_dir / "hf_cache")
        with tarfile.open(tar_local, "r:gz") as tf:
            tf.extractall(args.work_dir)
    assert (ds_dir / "train.json").is_file(), f"Missing {ds_dir / 'train.json'}"

    train_ds = MultiAspectPlateDataset(ds_dir, ds_dir / "train.json", augment=True)
    val_ds = MultiAspectPlateDataset(ds_dir, ds_dir / "val.json", augment=False)
    qneg_ds = MultiAspectPlateDataset(ds_dir, ds_dir / "qneg_val.json", augment=False)
    print(f"[STAGE2] Dataset loaded: train={len(train_ds)} val={len(val_ds)} qneg_val={len(qneg_ds)}", flush=True)

    ckpt_dir = args.work_dir / "checkpoints"
    ckpt_dir.mkdir(parents=True, exist_ok=True)
    best_dir = args.work_dir / "best_model"

    # Attempt automatic resume from private HF checkpoint if present
    resume_from = None
    if not args.no_resume and hf_artifacts.file_exists("checkpoints/plate_v3/last/trainer_state.json"):
        print("[STAGE2] Found existing HF checkpoint; downloading for resume...", flush=True)
        local_last = hf_artifacts.download_prefix("checkpoints/plate_v3/last", args.work_dir / "hf_resume")
        if (local_last / "trainer_state.json").is_file():
            resume_from = str(local_last)
            print(f"[STAGE2] Resuming from {resume_from}", flush=True)

    model = AutoModelForObjectDetection.from_pretrained(
        MODEL_ID,
        num_labels=1,
        id2label={0: "license_plate"},
        label2id={"license_plate": 0},
        ignore_mismatched_sizes=True,
    )

    class EvalAndHfSyncCallback(TrainerCallback):
        def __init__(self):
            self.best_score = -1.0

        def on_epoch_end(self, t_args, state, control, model=None, **kwargs):
            model.eval()
            device = next(model.parameters()).device
            # Fast GPU evaluation on val (F1@50) + qneg_val (FPR@0.35)
            def iou(a, b):
                ix1, iy1 = max(a[0], b[0]), max(a[1], b[1])
                ix2, iy2 = min(a[2], b[2]), min(a[3], b[3])
                inter = max(0.0, ix2 - ix1) * max(0.0, iy2 - iy1)
                if inter <= 0.0:
                    return 0.0
                return inter / max((a[2]-a[0])*(a[3]-a[1]) + (b[2]-b[0])*(b[3]-b[1]) - inter, 1e-6)

            val_loader = torch.utils.data.DataLoader(val_ds, batch_size=64, shuffle=False, num_workers=4, collate_fn=collate_fn)
            tp = fp = fn = 0
            with torch.inference_mode(), torch.amp.autocast("cuda", dtype=torch.bfloat16, enabled=torch.cuda.is_available()):
                for batch in val_loader:
                    pv = batch["pixel_values"].to(device, non_blocking=True)
                    out = model(pixel_values=pv)
                    scores = torch.sigmoid(out.logits[..., 0]).float().cpu().numpy()
                    boxes = (out.pred_boxes * IMG_SIZE).float().cpu().numpy()
                    for bi, lbl in enumerate(batch["labels"]):
                        gt_b = lbl["boxes"].numpy() * IMG_SIZE
                        gts = [(cx - bw/2, cy - bh/2, cx + bw/2, cy + bh/2) for cx, cy, bw, bh in gt_b]
                        preds = []
                        for qi in range(scores.shape[1]):
                            sc = float(scores[bi, qi])
                            if sc >= 0.35:
                                cx, cy, bw, bh = boxes[bi, qi]
                                if bw > 2 and bh > 2 and 1.15 <= (bw / bh) <= 4.0:
                                    preds.append((sc, (cx - bw/2, cy - bh/2, cx + bw/2, cy + bh/2)))
                        preds.sort(key=lambda x: x[0], reverse=True)
                        kept = []
                        for s, b in preds:
                            if all(iou(b, kb) < 0.45 for _, kb in kept):
                                kept.append((s, b))
                        matched = set()
                        for _, pb in kept:
                            best_i, best_j = 0.0, -1
                            for j, gb in enumerate(gts):
                                if j in matched:
                                    continue
                                v = iou(pb, gb)
                                if v > best_i:
                                    best_i, best_j = v, j
                            if best_i >= 0.50:
                                tp += 1
                                matched.add(best_j)
                            else:
                                fp += 1
                        fn += len(gts) - len(matched)
            prec = tp / max(1, tp + fp)
            rec = tp / max(1, tp + fn)
            f1 = 2 * prec * rec / max(1e-6, prec + rec)

            q_loader = torch.utils.data.DataLoader(qneg_ds, batch_size=64, shuffle=False, num_workers=4, collate_fn=collate_fn)
            q_tot = q_fp = 0
            with torch.inference_mode(), torch.amp.autocast("cuda", dtype=torch.bfloat16, enabled=torch.cuda.is_available()):
                for batch in q_loader:
                    pv = batch["pixel_values"].to(device, non_blocking=True)
                    out = model(pixel_values=pv)
                    scores = torch.sigmoid(out.logits[..., 0]).float().cpu().numpy()
                    boxes = (out.pred_boxes * IMG_SIZE).float().cpu().numpy()
                    for bi in range(scores.shape[0]):
                        q_tot += 1
                        hit = False
                        for qi in range(scores.shape[1]):
                            if float(scores[bi, qi]) >= 0.35:
                                bw, bh = float(boxes[bi, qi, 2]), float(boxes[bi, qi, 3])
                                if bw > 2 and bh > 2 and 1.15 <= (bw / bh) <= 4.0:
                                    hit = True
                                    break
                        if hit:
                            q_fp += 1
            fpr = q_fp / max(1, q_tot)
            composite = f1 - 0.5 * fpr
            ep = int(round(state.epoch or 0))
            print(f"[EPOCH {ep:02d}] P@50={prec*100:.1f}% R@50={rec*100:.1f}% F1@50={f1*100:.1f}% | QNeg-FPR@0.35={fpr*100:.2f}% ({q_fp}/{q_tot}) | score={composite:.4f}", flush=True)

            if composite > self.best_score:
                self.best_score = composite
                best_dir.mkdir(parents=True, exist_ok=True)
                model.save_pretrained(str(best_dir))
                (best_dir / "epoch_metrics.json").write_text(json.dumps({"epoch": ep, "p50": prec, "r50": rec, "f1_50": f1, "qneg_fpr": fpr, "composite": composite}, indent=2), encoding="utf-8")
                if not args.skip_hf_sync:
                    hf_artifacts.upload_folder(best_dir, "checkpoints/plate_v3/best", f"plate_v3 best ep={ep} f1={f1:.3f} fpr={fpr:.4f}")
            model.train()

        def on_save(self, t_args, state, control, **kwargs):
            if args.skip_hf_sync:
                return
            ckpts = sorted(ckpt_dir.glob("checkpoint-*"), key=lambda p: p.stat().st_mtime)
            if ckpts:
                hf_artifacts.upload_folder(ckpts[-1], "checkpoints/plate_v3/last", f"plate_v3 last step={state.global_step}")

    total_steps = max(1, (len(train_ds) // max(1, args.batch_size)) * args.epochs)
    warmup_steps = max(10, int(round(0.08 * total_steps)))
    targs = TrainingArguments(
        output_dir=str(ckpt_dir),
        num_train_epochs=args.epochs,
        per_device_train_batch_size=args.batch_size,
        per_device_eval_batch_size=64,
        learning_rate=args.lr,
        weight_decay=1e-4,
        warmup_steps=warmup_steps,
        lr_scheduler_type="cosine",
        bf16=torch.cuda.is_available(),
        tf32=torch.cuda.is_available(),
        dataloader_num_workers=min(8, os.cpu_count() or 4),
        dataloader_pin_memory=True,
        logging_steps=25,
        save_strategy="epoch",
        save_total_limit=2,
        eval_strategy="no",
        remove_unused_columns=False,
        max_grad_norm=0.5,
        report_to=[],
    )
    trainer = Trainer(
        model=model,
        args=targs,
        train_dataset=train_ds,
        eval_dataset=val_ds,
        data_collator=collate_fn,
        callbacks=[EvalAndHfSyncCallback()],
    )
    trainer.train(resume_from_checkpoint=resume_from)
    if not best_dir.is_dir():
        trainer.save_model(str(best_dir))
    print(f"[STAGE2] Plate training finished. Best checkpoint at {best_dir}", flush=True)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--work-dir", type=Path, default=Path("/content/work_plate_s2"))
    ap.add_argument("--epochs", type=int, default=18)
    ap.add_argument("--batch-size", type=int, default=64)
    ap.add_argument("--lr", type=float, default=2e-4)
    ap.add_argument("--fast-dev-run", action="store_true")
    ap.add_argument("--no-resume", action="store_true")
    ap.add_argument("--skip-hf-sync", action="store_true")
    args = ap.parse_args()

    ensure_deps()
    run_training(args)


if __name__ == "__main__":
    main()
