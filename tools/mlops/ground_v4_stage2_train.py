#!/usr/bin/env python3
"""
Kokoho MLOps v2 - Ground VMMR v4 Stage 2: SigLIP-2 Audit + Lightning 2.5+ Sub-center ArcFace Training.

Supports ~2,500-3,500+ civilian vehicle Make|Model|Era + US tactical APCs/MRAPs + global military armor
using an Apache-2.0 `tf_efficientnetv2_s.in21k_ft_in1k` backbone + 256-d Sub-center ArcFace (K=3).
"""

from __future__ import annotations

import argparse
import json
import os
import random
import shutil
import tarfile
import time
from concurrent.futures import Future
from pathlib import Path
from typing import Optional

import lightning as L
import numpy as np
import torch
import torch.nn.functional as F
from lightning.pytorch.callbacks import Callback, EarlyStopping, LearningRateMonitor, ModelCheckpoint
from lightning.pytorch.loggers import CSVLogger
from PIL import Image
from torchmetrics.classification import MulticlassAccuracy
from torchvision.transforms import v2

import hf_artifacts
from ground_v4_stage3_export import GroundV4Net, export_ground_v4
from ground_v4_taxonomy import BODY_TYPES_V4, NOT_A_VEHICLE, letterbox_240
from siglip2_auditor import GROUND_DISTRACTORS, Siglip2Auditor
from subcenter_arcface import SubCenterArcFaceHead, calibrate_open_set_thresholds


def multi_aspect_crop(img: Image.Image, rng: random.Random) -> Image.Image:
    if rng.random() > 0.35:
        return img
    w, h = img.size
    if min(w, h) < 48:
        return img
    scale = rng.uniform(0.74, 0.96)
    target_ar = rng.choice([0.65, 0.78, 1.0, 1.33, 1.65])
    cw = min(w, max(32, int(round(w * scale))))
    ch = min(h, max(32, int(round(cw / target_ar))))
    if ch > h:
        ch = h
        cw = min(w, max(32, int(round(ch * target_ar))))
    x0 = rng.randint(0, max(0, w - cw))
    y0 = rng.randint(0, max(0, h - ch))
    return img.crop((x0, y0, x0 + cw, y0 + ch))


def build_ground_transforms(augment: bool):
    if augment:
        return v2.Compose([
            v2.ToImage(),
            v2.RandomHorizontalFlip(p=0.5),
            v2.RandomPerspective(distortion_scale=0.14, p=0.35),
            v2.RandomAffine(degrees=10, translate=(0.06, 0.06), scale=(0.86, 1.12)),
            v2.ColorJitter(brightness=0.35, contrast=0.35, saturation=0.30, hue=0.05),
            v2.ToDtype(torch.float32, scale=True),
            v2.Normalize(mean=[0.485, 0.456, 0.406], std=[0.229, 0.224, 0.225]),
            v2.RandomErasing(p=0.18, scale=(0.02, 0.14)),
        ])
    return v2.Compose([
        v2.ToImage(),
        v2.ToDtype(torch.float32, scale=True),
        v2.Normalize(mean=[0.485, 0.456, 0.406], std=[0.229, 0.224, 0.225]),
    ])


class GroundDataset(torch.utils.data.Dataset):
    def __init__(self, img_dir: Path, rows: list[dict], augment: bool):
        self.img_dir = img_dir
        self.rows = rows
        self.augment = augment
        self.rng = random.Random(20261211)
        self.tf = build_ground_transforms(augment)

    def __len__(self) -> int:
        return len(self.rows)

    def __getitem__(self, idx: int):
        r = self.rows[idx]
        im = Image.open(self.img_dir / r["file"]).convert("RGB")
        if self.augment:
            im = multi_aspect_crop(im, self.rng)
        x = self.tf(letterbox_240(im))
        y_norm = max(0.0, min(1.0, (float(r["year"]) - 1990.0) / 40.0))
        return (
            x,
            torch.tensor(int(r["cid"]), dtype=torch.long),
            torch.tensor(int(r["mid"]), dtype=torch.long),
            torch.tensor(int(r["bid"]), dtype=torch.long),
            torch.tensor(y_norm, dtype=torch.float32),
        )


class GroundDataModule(L.LightningDataModule):
    def __init__(self, work_dir: Path, batch_size: int = 128, num_workers: int = 4, run_siglip_audit: bool = True, ds_dir_override: Optional[Path] = None):
        super().__init__()
        self.work_dir = work_dir
        self.batch_size = batch_size
        self.num_workers = num_workers
        self.run_siglip_audit = run_siglip_audit
        self.ds_dir = ds_dir_override or (work_dir / "ground_v4_ds")
        self.meta: dict = {}
        self.train_ds: Optional[GroundDataset] = None
        self.val_ds: Optional[GroundDataset] = None

    def prepare_data(self) -> None:
        if not (self.ds_dir / "manifest.json").is_file():
            print("[GND-S2] Fetching Stage 1 ground_v4_ds.tar.gz from private HF repo...", flush=True)
            tar_local = hf_artifacts.download_file("datasets/cv4_ground/ground_v4_ds.tar.gz", self.work_dir / "hf_cache")
            with tarfile.open(tar_local, "r:gz") as tf:
                tf.extractall(self.work_dir, filter="data")

    def setup(self, stage: Optional[str] = None) -> None:
        if not self.meta:
            self.meta = json.loads((self.ds_dir / "manifest.json").read_text(encoding="utf-8"))
            if self.run_siglip_audit and torch.cuda.is_available():
                audit_flag = self.ds_dir / ".siglip2_audited"
                if not audit_flag.is_file():
                    auditor = Siglip2Auditor()
                    for split_key in ("train", "val"):
                        rows = self.meta[split_key]
                        need = [r for r in rows if r.get("audit")]
                        keep_as_is = [r for r in rows if not r.get("audit")]
                        if need:
                            kept, _ = auditor.filter_records(
                                need,
                                self.ds_dir / "images",
                                prompt_fn=lambda r: r.get("prompt") or "an exterior photo of a vehicle outdoors",
                                distractors=GROUND_DISTRACTORS,
                                min_margin=0.015,
                            )
                            self.meta[split_key] = keep_as_is + kept
                    del auditor
                    torch.cuda.empty_cache()
                    (self.ds_dir / "manifest.json").write_text(json.dumps(self.meta), encoding="utf-8")
                    audit_flag.write_text("ok", encoding="utf-8")
        if stage in (None, "fit") and self.train_ds is None:
            self.train_ds = GroundDataset(self.ds_dir / "images", self.meta["train"], augment=True)
            self.val_ds = GroundDataset(self.ds_dir / "images", self.meta["val"], augment=False)

    def train_dataloader(self):
        return torch.utils.data.DataLoader(
            self.train_ds, batch_size=self.batch_size, shuffle=True,
            num_workers=self.num_workers, pin_memory=torch.cuda.is_available(),
            persistent_workers=self.num_workers > 0,
        )

    def val_dataloader(self):
        return torch.utils.data.DataLoader(
            self.val_ds, batch_size=self.batch_size, shuffle=False,
            num_workers=self.num_workers, pin_memory=torch.cuda.is_available(),
            persistent_workers=self.num_workers > 0,
        )


class GroundLightningModule(L.LightningModule):
    def __init__(self, num_classes: int, num_makes: int, num_bodies: int, bg_class_id: int, lr: float = 8e-4, epochs: int = 16, pretrained: bool = True, backbone: str = "tf_efficientnetv2_s.in21k_ft_in1k"):
        super().__init__()
        self.save_hyperparameters()
        self.net = GroundV4Net(num_makes, num_bodies, backbone_name=backbone, pretrained=pretrained)
        self.arcface = SubCenterArcFaceHead(256, num_classes, sub_centers=3, scale=30.0, margin=0.35)
        self.val_cls_acc = MulticlassAccuracy(num_classes=num_classes, average="micro")
        self.val_make_acc = MulticlassAccuracy(num_classes=num_makes, average="micro")

    def _margin_scale(self) -> float:
        return 0.0 if self.current_epoch == 0 else min(1.0, self.current_epoch / 2.0)

    def _step(self, batch, training: bool):
        x, cid, mid, bid, y_norm = batch
        emb, mk_l, yr_p, bd_l, bg_l = self.net(x)
        arc_l = self.arcface(emb, cid if training else None, margin_scale=self._margin_scale() if training else 0.0)
        loss_c = F.cross_entropy(arc_l, cid, label_smoothing=0.05)
        loss_m = F.cross_entropy(mk_l, mid, label_smoothing=0.04)
        loss_b = F.cross_entropy(bd_l, bid, label_smoothing=0.04)
        is_bg = (cid == self.hparams.bg_class_id).float()
        veh_mask = 1.0 - is_bg
        loss_y = (F.smooth_l1_loss(yr_p.squeeze(-1), y_norm, reduction="none") * veh_mask).sum() / veh_mask.sum().clamp(min=1.0)
        loss_bg = F.binary_cross_entropy_with_logits(bg_l.squeeze(-1), is_bg)
        loss = loss_c + 0.45 * loss_m + 0.30 * loss_b + 0.30 * loss_y + 0.35 * loss_bg
        return loss, arc_l, mk_l, cid, mid

    def training_step(self, batch, batch_idx):
        loss, _, _, _, _ = self._step(batch, training=True)
        self.log("train/loss", loss, on_step=False, on_epoch=True)
        return loss

    def validation_step(self, batch, batch_idx):
        loss, arc_l, mk_l, cid, mid = self._step(batch, training=False)
        self.val_cls_acc.update(arc_l, cid)
        self.val_make_acc.update(mk_l, mid)
        self.log("val/loss", loss, on_epoch=True)
        self.log("val/acc", self.val_cls_acc, on_epoch=True)
        self.log("val/make_acc", self.val_make_acc, on_epoch=True)

    def configure_optimizers(self):
        opt = torch.optim.AdamW(self.parameters(), lr=self.hparams.lr, weight_decay=2e-4)
        sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=max(1, self.hparams.epochs), eta_min=self.hparams.lr * 0.02)
        return {"optimizer": opt, "lr_scheduler": sched}


def make_synthetic_ground(tmp_dir: Path) -> Path:
    img_dir = tmp_dir / "images"
    img_dir.mkdir(parents=True, exist_ok=True)
    classes = [
        {"id": 0, "make": "Ford", "model": "E-Series", "year": "1995-2007", "body": "Van", "dims": [5.55, 2.06, 2.25]},
        {"id": 1, "make": "Mazda", "model": "CX-5", "year": "2012-2017", "body": "SUV", "dims": [4.95, 1.98, 1.80]},
        {"id": 2, "make": "Lenco", "model": "BearCat", "year": "2010-2026", "body": "APC", "dims": [6.20, 2.48, 2.55]},
        {"id": 3, "make": NOT_A_VEHICLE, "model": NOT_A_VEHICLE, "year": "", "body": NOT_A_VEHICLE, "dims": [0.0, 0.0, 0.0]},
    ]
    makes = ["Ford", "Lenco", "Mazda", NOT_A_VEHICLE]
    rows = []
    for i in range(20):
        cid = i % 4
        im = Image.new("RGB", (260, 200), (35 + cid * 55, 65 + i * 3, 110))
        fn = f"g_{i:02d}.jpg"
        im.save(img_dir / fn, format="JPEG", quality=85)
        rows.append({"file": fn, "cid": cid, "mid": [0, 2, 1, 3][cid], "bid": [3, 1, 7, len(BODY_TYPES_V4)-1][cid], "year": 2015.0, "source": "syn", "audit": False})
    (tmp_dir / "manifest.json").write_text(json.dumps({
        "classes": classes, "makes": makes, "body_types": BODY_TYPES_V4, "bg_class_id": 3,
        "train": rows[:12], "val": rows[12:],
    }), encoding="utf-8")
    return tmp_dir


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--work-dir", type=Path, default=Path("/content/work_ground_v4_s2"))
    ap.add_argument("--epochs", type=int, default=16)
    ap.add_argument("--batch-size", type=int, default=128)
    ap.add_argument("--lr", type=float, default=8.0e-4)
    ap.add_argument("--backbone", type=str, default="tf_efficientnetv2_s.in21k_ft_in1k")
    ap.add_argument("--fast-dev-run", action="store_true")
    ap.add_argument("--skip-hf-sync", action="store_true")
    args = ap.parse_args()

    torch.set_float32_matmul_precision("high")
    accel = "gpu" if torch.cuda.is_available() else "cpu"
    prec = "bf16-mixed" if torch.cuda.is_available() else "32-true"

    if args.fast_dev_run:
        print("[GATE0] Running Ground v4 fast_dev_run=2 + dynamo=True ONNX + ARM64 QInt8 + FP16 prototype bank check...", flush=True)
        t0 = time.time()
        ds_dir = make_synthetic_ground(args.work_dir / "gate0_ds")
        dm = GroundDataModule(args.work_dir, batch_size=4, num_workers=0, run_siglip_audit=False, ds_dir_override=ds_dir)
        dm.setup("fit")
        mod = GroundLightningModule(len(dm.meta["classes"]), len(dm.meta["makes"]), len(dm.meta["body_types"]), dm.meta["bg_class_id"], epochs=1, pretrained=False, backbone=args.backbone)
        L.Trainer(accelerator=accel, devices=1, precision=prec, fast_dev_run=2, logger=False, enable_progress_bar=False).fit(mod, datamodule=dm)
        protos = mod.arcface.export_prototypes_np()
        onnx_p, proto_meta, bench = export_ground_v4(mod.net, protos, args.work_dir / "gate0_export")
        print(f"[GATE0] GROUND v4 PASS in {time.time()-t0:.1f}s! ONNX={onnx_p.name} protos={proto_meta} bench={bench}", flush=True)
        return

    nw = min(8, os.cpu_count() or 4)
    dm = GroundDataModule(args.work_dir, batch_size=args.batch_size, num_workers=nw, run_siglip_audit=True)
    dm.prepare_data()
    dm.setup("fit")
    print(f"[GND-S2] Loaded train={len(dm.meta['train'])} val={len(dm.meta['val'])} classes={len(dm.meta['classes'])}", flush=True)

    ckpt_dir = args.work_dir / "checkpoints"
    ckpt_dir.mkdir(parents=True, exist_ok=True)
    ckpt_cb = ModelCheckpoint(dirpath=str(ckpt_dir), filename="best", monitor="val/acc", mode="max", save_top_k=1, save_last=True)
    es_cb = EarlyStopping(monitor="val/acc", mode="max", patience=4, min_delta=0.002)
    lr_cb = LearningRateMonitor(logging_interval="epoch")
    async_futs: list[Future] = []

    class SyncCb(Callback):
        def on_validation_epoch_end(self, trainer, pl_module):
            if trainer.sanity_checking:
                return
            ep = trainer.current_epoch + 1
            acc = float(trainer.callback_metrics.get("val/acc", 0.0))
            macc = float(trainer.callback_metrics.get("val/make_acc", 0.0))
            vl = float(trainer.callback_metrics.get("val/loss", 0.0))
            print(f"[GND EP {ep:02d}] val/loss={vl:.4f} val/acc={acc*100:.2f}% val/make_acc={macc*100:.2f}%", flush=True)
            if args.skip_hf_sync:
                return
            if ckpt_cb.best_model_path and Path(ckpt_cb.best_model_path).is_file():
                async_futs.append(hf_artifacts.upload_file_async(Path(ckpt_cb.best_model_path), "checkpoints/cv4_ground/best.ckpt", f"ground_v4 best ep={ep} acc={acc:.4f}"))

    mod = GroundLightningModule(
        len(dm.meta["classes"]), len(dm.meta["makes"]), len(dm.meta["body_types"]),
        dm.meta["bg_class_id"], lr=args.lr, epochs=args.epochs, pretrained=True, backbone=args.backbone,
    )
    trainer = L.Trainer(
        accelerator=accel, devices=1, precision=prec, max_epochs=args.epochs,
        callbacks=[ckpt_cb, es_cb, lr_cb, SyncCb()],
        logger=CSVLogger(save_dir=str(args.work_dir / "logs"), name="ground_v4"),
        enable_progress_bar=False, gradient_clip_val=1.0,
    )
    trainer.fit(mod, datamodule=dm)
    hf_artifacts.flush_futures(async_futs)

    best_src = Path(ckpt_cb.best_model_path) if ckpt_cb.best_model_path else (ckpt_dir / "last.ckpt")
    best_ckpt = torch.load(str(best_src), map_location="cpu", weights_only=False)
    mod.load_state_dict(best_ckpt["state_dict"], strict=True)
    mod.eval().to(torch.device("cuda" if torch.cuda.is_available() else "cpu"))

    embs_l, y_l = [], []
    with torch.inference_mode():
        for x, cid, _, _, _ in dm.val_dataloader():
            e, _, _, _, _ = mod.net(x.to(mod.device, non_blocking=True))
            embs_l.append(e.cpu().numpy())
            y_l.append(cid.numpy())
    protos = mod.arcface.export_prototypes_np()
    cal = calibrate_open_set_thresholds(np.concatenate(embs_l), np.concatenate(y_l), protos, dm.meta["bg_class_id"])
    print(f"[GND-S2] Open-Set Calibration: {json.dumps(cal)}", flush=True)

    bundle_path = args.work_dir / "best_calibrated.pt"
    torch.save({
        "net_state": mod.net.state_dict(),
        "prototypes": protos,
        "backbone": args.backbone,
        "num_makes": len(dm.meta["makes"]),
        "num_bodies": len(dm.meta["body_types"]),
        "bg_class_id": dm.meta["bg_class_id"],
        "calibration": cal,
    }, str(bundle_path))
    if not args.skip_hf_sync:
        hf_artifacts.upload_file(bundle_path, "checkpoints/cv4_ground/best_calibrated.pt", "ground_v4 calibrated")
        for fn in ("ground_classes_v4.txt", "ground_makes_v4.txt", "ground_body_types_v4.txt"):
            hf_artifacts.upload_file(dm.ds_dir / fn, f"exports/cv4/{fn}", f"ground_v4 {fn}")
    print(f"[GND-S2] Complete. Bundle at {bundle_path}", flush=True)


if __name__ == "__main__":
    main()
