#!/usr/bin/env python3
"""
Kokoho MLOps v2 - Aircraft v4 Stage 2: SigLIP-2 Hygiene Audit + Lightning 2.5+ Sub-center ArcFace Training.

Modern 2026 conventions:
  - Apache-2.0 SigLIP-2 teacher audits harvested Wikimedia samples before training.
  - PyTorch Lightning 2.5+ LightningDataModule + LightningModule + bf16-mixed + CSVLogger + async HF sync.
  - torchvision.transforms.v2 multi-aspect sky/haze/blur augmentations.
  - Sub-center ArcFace (K=3, 256-d L2-normalized embedding) + hierarchical airframe/manufacturer/bg heads.
  - Gate 0 (`--fast-dev-run`) validates Lightning fast_dev_run=2 + dynamo=True ONNX + ARM64 QInt8 + FP16 prototype bank.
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
import torch.nn as nn
import torch.nn.functional as F
from lightning.pytorch.callbacks import Callback, EarlyStopping, LearningRateMonitor, ModelCheckpoint
from lightning.pytorch.loggers import CSVLogger
from PIL import Image
from torchmetrics.classification import MulticlassAccuracy
from torchvision.transforms import v2

import hf_artifacts
from aircraft_v4_stage3_export import AircraftV4Net, export_aircraft_v4
from aircraft_v4_taxonomy import AIRCRAFT_INPUT_SIZE, AIRFRAME_TYPES, NOT_AN_AIRCRAFT
from siglip2_auditor import AIR_DISTRACTORS, Siglip2Auditor
from subcenter_arcface import SubCenterArcFaceHead, calibrate_open_set_thresholds
from vmmr_taxonomy import LETTERBOX_PAD_RGB


def letterbox_square(img: Image.Image, size: int = AIRCRAFT_INPUT_SIZE) -> Image.Image:
    w, h = img.size
    if w <= 0 or h <= 0:
        return Image.new("RGB", (size, size), LETTERBOX_PAD_RGB)
    scale = min(size / float(w), size / float(h))
    nw, nh = max(1, int(round(w * scale))), max(1, int(round(h * scale)))
    resized = img.resize((nw, nh), Image.Resampling.BILINEAR)
    canvas = Image.new("RGB", (size, size), LETTERBOX_PAD_RGB)
    canvas.paste(resized, ((size - nw) // 2, (size - nh) // 2))
    return canvas


def build_air_transforms(augment: bool):
    if augment:
        return v2.Compose([
            v2.ToImage(),
            v2.RandomHorizontalFlip(p=0.5),
            v2.RandomAffine(degrees=18, translate=(0.08, 0.08), scale=(0.82, 1.15)),
            v2.ColorJitter(brightness=0.35, contrast=0.35, saturation=0.25, hue=0.04),
            v2.RandomApply([v2.GaussianBlur(kernel_size=3, sigma=(0.2, 1.4))], p=0.25),
            v2.ToDtype(torch.float32, scale=True),
            v2.Normalize(mean=[0.485, 0.456, 0.406], std=[0.229, 0.224, 0.225]),
            v2.RandomErasing(p=0.15, scale=(0.02, 0.12)),
        ])
    return v2.Compose([
        v2.ToImage(),
        v2.ToDtype(torch.float32, scale=True),
        v2.Normalize(mean=[0.485, 0.456, 0.406], std=[0.229, 0.224, 0.225]),
    ])


class AircraftDataset(torch.utils.data.Dataset):
    def __init__(self, img_dir: Path, rows: list[dict], augment: bool):
        self.img_dir = img_dir
        self.rows = rows
        self.tf = build_air_transforms(augment)

    def __len__(self) -> int:
        return len(self.rows)

    def __getitem__(self, idx: int):
        r = self.rows[idx]
        im = Image.open(self.img_dir / r["file"]).convert("RGB")
        x = self.tf(letterbox_square(im))
        return (
            x,
            torch.tensor(int(r["cid"]), dtype=torch.long),
            torch.tensor(int(r["aid"]), dtype=torch.long),
            torch.tensor(int(r["mid"]), dtype=torch.long),
        )


class AircraftDataModule(L.LightningDataModule):
    def __init__(self, work_dir: Path, batch_size: int = 128, num_workers: int = 4, run_siglip_audit: bool = True, ds_dir_override: Optional[Path] = None):
        super().__init__()
        self.work_dir = work_dir
        self.batch_size = batch_size
        self.num_workers = num_workers
        self.run_siglip_audit = run_siglip_audit
        self.ds_dir = ds_dir_override or (work_dir / "aircraft_v4_ds")
        self.meta: dict = {}
        self.train_ds: Optional[AircraftDataset] = None
        self.val_ds: Optional[AircraftDataset] = None

    def prepare_data(self) -> None:
        if not (self.ds_dir / "manifest.json").is_file():
            print("[AIR-S2] Fetching Stage 1 aircraft_v4_ds.tar.gz from private HF repo...", flush=True)
            tar_local = hf_artifacts.download_file("datasets/cv4_aircraft/aircraft_v4_ds.tar.gz", self.work_dir / "hf_cache")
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
                                prompt_fn=lambda r: r.get("prompt") or "a photo of an aircraft",
                                distractors=AIR_DISTRACTORS,
                                min_margin=0.015,
                            )
                            self.meta[split_key] = keep_as_is + kept
                    del auditor
                    torch.cuda.empty_cache()
                    (self.ds_dir / "manifest.json").write_text(json.dumps(self.meta), encoding="utf-8")
                    audit_flag.write_text("ok", encoding="utf-8")
        if stage in (None, "fit") and self.train_ds is None:
            self.train_ds = AircraftDataset(self.ds_dir / "images", self.meta["train"], augment=True)
            self.val_ds = AircraftDataset(self.ds_dir / "images", self.meta["val"], augment=False)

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


class AircraftLightningModule(L.LightningModule):
    def __init__(self, num_classes: int, num_airframes: int, num_mfrs: int, bg_class_id: int, lr: float = 3e-4, epochs: int = 18, pretrained: bool = True, backbone: str = "tf_efficientnetv2_b3.in21k_ft_in1k"):
        super().__init__()
        self.save_hyperparameters()
        self.net = AircraftV4Net(num_airframes, num_mfrs, backbone_name=backbone, pretrained=pretrained)
        self.arcface = SubCenterArcFaceHead(256, num_classes, sub_centers=3, scale=24.0, margin=0.25)
        self.val_cls_acc = MulticlassAccuracy(num_classes=num_classes, average="micro")
        self.val_air_acc = MulticlassAccuracy(num_classes=num_airframes, average="micro")

    def _margin_scale(self) -> float:
        # 3 full epochs of clean cosine softmax alignment before gentle ArcFace margin ramp
        if self.current_epoch < 3:
            return 0.0
        return min(1.0, (self.current_epoch - 2) / 4.0)

    def _step(self, batch, training: bool):
        x, cid, aid, mid = batch
        emb, air_l, mfr_l, bg_l = self.net(x)
        arc_l = self.arcface(emb, cid if training else None, margin_scale=self._margin_scale() if training else 0.0)
        loss_cls = F.cross_entropy(arc_l, cid, label_smoothing=0.05)
        loss_air = F.cross_entropy(air_l, aid, label_smoothing=0.04)
        loss_mfr = F.cross_entropy(mfr_l, mid, label_smoothing=0.04)
        is_bg = (cid == self.hparams.bg_class_id).float()
        loss_bg = F.binary_cross_entropy_with_logits(bg_l.squeeze(-1), is_bg)
        loss = loss_cls + 0.45 * loss_air + 0.30 * loss_mfr + 0.35 * loss_bg
        return loss, arc_l, air_l, cid, aid

    def training_step(self, batch, batch_idx):
        loss, _, _, _, _ = self._step(batch, training=True)
        self.log("train/loss", loss, on_step=False, on_epoch=True)
        return loss

    def validation_step(self, batch, batch_idx):
        loss, arc_l, air_l, cid, aid = self._step(batch, training=False)
        self.val_cls_acc.update(arc_l, cid)
        self.val_air_acc.update(air_l, aid)
        self.log("val/loss", loss, on_epoch=True)
        self.log("val/acc", self.val_cls_acc, on_epoch=True)
        self.log("val/air_acc", self.val_air_acc, on_epoch=True)

    def configure_optimizers(self):
        backbone_params = list(self.net.backbone.parameters())
        head_params = [
            *self.net.embed_proj.parameters(),
            *self.net.airframe_head.parameters(),
            *self.net.mfr_head.parameters(),
            *self.net.bg_head.parameters(),
            *self.arcface.parameters(),
        ]
        opt = torch.optim.AdamW([
            {"params": backbone_params, "lr": self.hparams.lr},
            {"params": head_params, "lr": self.hparams.lr * 4.0},
        ], weight_decay=2e-4)
        sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=max(1, self.hparams.epochs), eta_min=self.hparams.lr * 0.03)
        return {"optimizer": opt, "lr_scheduler": sched}


def make_synthetic_air(tmp_dir: Path) -> Path:
    img_dir = tmp_dir / "images"
    img_dir.mkdir(parents=True, exist_ok=True)
    classes = [
        {"id": 0, "airframe": "Helicopter", "manufacturer": "Airbus", "model": "AS350 / H125", "wingspan_m": 10.7},
        {"id": 1, "airframe": "Military Jet", "manufacturer": "Fairchild Republic", "model": "A-10 Warthog", "wingspan_m": 17.5},
        {"id": 2, "airframe": NOT_AN_AIRCRAFT, "manufacturer": NOT_AN_AIRCRAFT, "model": NOT_AN_AIRCRAFT, "wingspan_m": 0.0},
    ]
    mfrs = ["Airbus", "Fairchild Republic", NOT_AN_AIRCRAFT]
    rows = []
    for i in range(18):
        cid = i % 3
        im = Image.new("RGB", (260, 200), (40 + cid * 70, 80 + i * 4, 130))
        fn = f"syn_{i:02d}.jpg"
        im.save(img_dir / fn, format="JPEG", quality=85)
        rows.append({"file": fn, "cid": cid, "aid": [0, 1, len(AIRFRAME_TYPES) - 1][cid], "mid": cid, "source": "syn", "audit": False})
    (tmp_dir / "aircraft_classes_v4.txt").write_text("\n".join(f"{c['airframe']}|{c['manufacturer']}|{c['model']}|{c['wingspan_m']:.2f}" for c in classes) + "\n", encoding="utf-8")
    (tmp_dir / "manifest.json").write_text(json.dumps({
        "classes": classes, "airframe_types": AIRFRAME_TYPES, "manufacturers": mfrs, "bg_class_id": 2,
        "train": rows[:12], "val": rows[12:],
    }), encoding="utf-8")
    return tmp_dir


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--work-dir", type=Path, default=Path("/content/work_air_v4_s2"))
    ap.add_argument("--epochs", type=int, default=18)
    ap.add_argument("--batch-size", type=int, default=128)
    ap.add_argument("--lr", type=float, default=3.0e-4)
    ap.add_argument("--backbone", type=str, default="tf_efficientnetv2_b3.in21k_ft_in1k")
    ap.add_argument("--fast-dev-run", action="store_true")
    ap.add_argument("--skip-hf-sync", action="store_true")
    args = ap.parse_args()

    torch.set_float32_matmul_precision("high")
    accel = "gpu" if torch.cuda.is_available() else "cpu"
    prec = "bf16-mixed" if torch.cuda.is_available() else "32-true"

    if args.fast_dev_run:
        print("[GATE0] Running Aircraft v4 fast_dev_run=2 + dynamo=True ONNX + FP16 prototype bank check...", flush=True)
        t0 = time.time()
        ds_dir = make_synthetic_air(args.work_dir / "gate0_ds")
        dm = AircraftDataModule(args.work_dir, batch_size=4, num_workers=0, run_siglip_audit=False, ds_dir_override=ds_dir)
        dm.setup("fit")
        mod = AircraftLightningModule(len(dm.meta["classes"]), len(dm.meta["airframe_types"]), len(dm.meta["manufacturers"]), dm.meta["bg_class_id"], epochs=1, pretrained=False, backbone=args.backbone)
        L.Trainer(accelerator=accel, devices=1, precision=prec, fast_dev_run=2, logger=False, enable_progress_bar=False).fit(mod, datamodule=dm)
        protos = mod.arcface.export_prototypes_np()
        onnx_p, proto_meta, bench = export_aircraft_v4(mod.net, protos, args.work_dir / "gate0_export")
        print(f"[GATE0] AIRCRAFT v4 PASS in {time.time()-t0:.1f}s! ONNX={onnx_p.name} protos={proto_meta} bench={bench}", flush=True)
        return

    nw = min(8, os.cpu_count() or 4)
    dm = AircraftDataModule(args.work_dir, batch_size=args.batch_size, num_workers=nw, run_siglip_audit=True)
    dm.prepare_data()
    dm.setup("fit")
    print(f"[AIR-S2] Loaded train={len(dm.meta['train'])} val={len(dm.meta['val'])} classes={len(dm.meta['classes'])}", flush=True)

    ckpt_dir = args.work_dir / "checkpoints"
    ckpt_dir.mkdir(parents=True, exist_ok=True)
    ckpt_cb = ModelCheckpoint(dirpath=str(ckpt_dir), filename="best", monitor="val/acc", mode="max", save_top_k=1, save_last=True)
    es_cb = EarlyStopping(monitor="val/acc", mode="max", patience=5, min_delta=0.002)
    lr_cb = LearningRateMonitor(logging_interval="epoch")
    async_futs: list[Future] = []

    class SyncCb(Callback):
        def on_validation_epoch_end(self, trainer, pl_module):
            if trainer.sanity_checking:
                return
            ep = trainer.current_epoch + 1
            acc = float(trainer.callback_metrics.get("val/acc", 0.0))
            aacc = float(trainer.callback_metrics.get("val/air_acc", 0.0))
            vl = float(trainer.callback_metrics.get("val/loss", 0.0))
            print(f"[AIR EP {ep:02d}] val/loss={vl:.4f} val/acc={acc*100:.2f}% val/air_acc={aacc*100:.2f}%", flush=True)
            if args.skip_hf_sync:
                return
            if ckpt_cb.best_model_path and Path(ckpt_cb.best_model_path).is_file():
                async_futs.append(hf_artifacts.upload_file_async(Path(ckpt_cb.best_model_path), "checkpoints/cv4_aircraft/best.ckpt", f"air_v4 best ep={ep} acc={acc:.4f}"))

    mod = AircraftLightningModule(
        len(dm.meta["classes"]), len(dm.meta["airframe_types"]), len(dm.meta["manufacturers"]),
        dm.meta["bg_class_id"], lr=args.lr, epochs=args.epochs, pretrained=True, backbone=args.backbone,
    )
    trainer = L.Trainer(
        accelerator=accel, devices=1, precision=prec, max_epochs=args.epochs,
        callbacks=[ckpt_cb, es_cb, lr_cb, SyncCb()],
        logger=CSVLogger(save_dir=str(args.work_dir / "logs"), name="aircraft_v4"),
        enable_progress_bar=False, gradient_clip_val=1.0,
    )
    trainer.fit(mod, datamodule=dm)
    hf_artifacts.flush_futures(async_futs)

    best_src = Path(ckpt_cb.best_model_path) if ckpt_cb.best_model_path else (ckpt_dir / "last.ckpt")
    best_ckpt = torch.load(str(best_src), map_location="cpu", weights_only=False)
    mod.load_state_dict(best_ckpt["state_dict"], strict=True)
    mod.eval().to(torch.device("cuda" if torch.cuda.is_available() else "cpu"))

    # Collect validation embeddings for open-set cosine/margin calibration
    embs_l, y_l = [], []
    with torch.inference_mode():
        for x, cid, _, _ in dm.val_dataloader():
            e, _, _, _ = mod.net(x.to(mod.device, non_blocking=True))
            embs_l.append(e.cpu().numpy())
            y_l.append(cid.numpy())
    protos = mod.arcface.export_prototypes_np()
    cal = calibrate_open_set_thresholds(np.concatenate(embs_l), np.concatenate(y_l), protos, dm.meta["bg_class_id"])
    print(f"[AIR-S2] Open-Set Calibration: {json.dumps(cal)}", flush=True)

    bundle_path = args.work_dir / "best_calibrated.pt"
    torch.save({
        "net_state": mod.net.state_dict(),
        "prototypes": protos,
        "backbone": args.backbone,
        "num_airframes": len(dm.meta["airframe_types"]),
        "num_mfrs": len(dm.meta["manufacturers"]),
        "bg_class_id": dm.meta["bg_class_id"],
        "calibration": cal,
    }, str(bundle_path))
    if not args.skip_hf_sync:
        hf_artifacts.upload_file(bundle_path, "checkpoints/cv4_aircraft/best_calibrated.pt", "aircraft_v4 calibrated")
        for fn in ("aircraft_classes_v4.txt", "aircraft_types_v4.txt", "aircraft_manufacturers_v4.txt"):
            hf_artifacts.upload_file(dm.ds_dir / fn, f"exports/cv4/{fn}", f"aircraft_v4 {fn}")
    print(f"[AIR-S2] Complete. Bundle at {bundle_path}", flush=True)


if __name__ == "__main__":
    main()
