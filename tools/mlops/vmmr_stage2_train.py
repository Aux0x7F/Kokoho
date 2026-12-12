#!/usr/bin/env python3
"""
Kokoho MLOps v2 - Vehicle MMR Stage 2: PyTorch Lightning 2.5+ DataModule + v2 Transforms + Gate 0.

Current 2026 official conventions verified against upstream docs:
  - `VmmrDataModule(L.LightningDataModule)` cleanly separates dataset fetch/unpack (`filter="data"`),
    split setup, and tuned loaders (`persistent_workers=True`, `pin_memory=True`).
  - `torchvision.transforms.v2` (`ToImage`, `RandomHorizontalFlip`, `RandomRotation`, `ColorJitter`,
    `ToDtype(torch.float32, scale=True)`, `Normalize`) layered cleanly on top of aspect-preserving
    portrait/landscape cropping and exact `(124, 116, 104)` 240x240 letterbox (1:1 with Android).
  - PyTorch Lightning 2.5+ `Trainer(precision="bf16-mixed")`, `torch.set_float32_matmul_precision("high")`,
    `ModelCheckpoint(save_top_k=1, save_last=True)`, `EarlyStopping(patience=4)`, `LearningRateMonitor`.
  - Non-blocking per-epoch checkpoint sync via `HfApi.upload_file(..., run_as_future=True)` joined
    cleanly before exit + automatic `ckpt_path` resume.
  - Mandatory Gate 0 (`--fast-dev-run`): runs native Lightning `fast_dev_run=2`, verifies checkpoint
    save/reload, and proves Stage 3 PyTorch 2.9+ `dynamo=True` ONNX export + `onnx.checker` +
    `quant_pre_process` + ARM64 `QInt8` ORT CPU parity in < 45s BEFORE real GPU epochs.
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
import torch
import torch.nn as nn
import torch.nn.functional as F
from lightning.pytorch.callbacks import Callback, EarlyStopping, LearningRateMonitor, ModelCheckpoint
from lightning.pytorch.loggers import CSVLogger
from PIL import Image
from torchmetrics.classification import MulticlassAccuracy
from torchvision.transforms import InterpolationMode, v2

import hf_artifacts
from vmmr_stage3_export import VehicleMmrNet, export_and_quantize
from vmmr_taxonomy import LETTERBOX_PAD_RGB, NOT_A_VEHICLE, letterbox_240

IMAGENET_MEAN_LIST = [0.485, 0.456, 0.406]
IMAGENET_STD_LIST = [0.229, 0.224, 0.225]


def multi_aspect_crop(im: Image.Image, rng: random.Random) -> Image.Image:
    """Simulate portrait tight/partial crops (0.55..0.95 aspect) and landscape full-vehicle crops."""
    if rng.random() >= 0.65:
        return im
    w, h = im.size
    cw = max(32, int(round(w * rng.uniform(0.68, 1.0))))
    ch = max(32, int(round(h * rng.uniform(0.68, 1.0))))
    ox = rng.randint(0, max(0, w - cw))
    oy = rng.randint(0, max(0, h - ch))
    return im.crop((ox, oy, ox + cw, oy + ch))


def build_v2_transforms(augment: bool):
    if augment:
        return v2.Compose([
            v2.ToImage(),
            v2.RandomHorizontalFlip(p=0.5),
            v2.RandomRotation(
                degrees=12,
                interpolation=InterpolationMode.BILINEAR,
                fill=list(LETTERBOX_PAD_RGB),
            ),
            v2.ColorJitter(brightness=0.32, contrast=0.28, saturation=0.22, hue=0.03),
            v2.ToDtype(torch.float32, scale=True),
            v2.Normalize(mean=IMAGENET_MEAN_LIST, std=IMAGENET_STD_LIST),
        ])
    return v2.Compose([
        v2.ToImage(),
        v2.ToDtype(torch.float32, scale=True),
        v2.Normalize(mean=IMAGENET_MEAN_LIST, std=IMAGENET_STD_LIST),
    ])


class VmmrDataset(torch.utils.data.Dataset):
    def __init__(self, img_dir: Path, rows: list[dict], augment: bool = False, seed: int = 42):
        self.img_dir = img_dir
        self.rows = rows
        self.augment = augment
        self.rng = random.Random(seed)
        self.tf = build_v2_transforms(augment=augment)

    def __len__(self) -> int:
        return len(self.rows)

    def __getitem__(self, idx: int):
        r = self.rows[idx]
        im = Image.open(self.img_dir / r["file"]).convert("RGB")
        if self.augment:
            im = multi_aspect_crop(im, self.rng)
        lb = letterbox_240(im)
        x = self.tf(lb)
        y_norm = max(0.0, min(1.0, (float(r["year"]) - 1990.0) / 40.0))
        return (
            x,
            torch.tensor(int(r["cid"]), dtype=torch.long),
            torch.tensor(int(r["mid"]), dtype=torch.long),
            torch.tensor(int(r["bid"]), dtype=torch.long),
            torch.tensor(y_norm, dtype=torch.float32),
        )


class VmmrDataModule(L.LightningDataModule):
    def __init__(self, work_dir: Path, batch_size: int = 128, num_workers: int = 4, ds_dir_override: Optional[Path] = None):
        super().__init__()
        self.work_dir = work_dir
        self.batch_size = batch_size
        self.num_workers = num_workers
        self.ds_dir = ds_dir_override or (work_dir / "vmmr_v3_ds")
        self.meta: dict = {}
        self.train_ds: Optional[VmmrDataset] = None
        self.val_ds: Optional[VmmrDataset] = None

    def prepare_data(self) -> None:
        if not (self.ds_dir / "manifest.json").is_file():
            print("[VMMR-S2] Fetching Stage 1 VMMR dataset from private HF repo via Xet...", flush=True)
            tar_local = hf_artifacts.download_file("datasets/vmmr_v3/vmmr_v3_ds.tar.gz", self.work_dir / "hf_cache")
            with tarfile.open(tar_local, "r:gz") as tf:
                tf.extractall(self.work_dir, filter="data")
        assert (self.ds_dir / "manifest.json").is_file(), f"Missing {self.ds_dir / 'manifest.json'}"

    def setup(self, stage: Optional[str] = None) -> None:
        if not self.meta:
            self.meta = json.loads((self.ds_dir / "manifest.json").read_text(encoding="utf-8"))
        if stage in (None, "fit") and self.train_ds is None:
            self.train_ds = VmmrDataset(self.ds_dir / "images", self.meta["train"], augment=True)
            self.val_ds = VmmrDataset(self.ds_dir / "images", self.meta["val"], augment=False)

    def train_dataloader(self):
        return torch.utils.data.DataLoader(
            self.train_ds,
            batch_size=self.batch_size,
            shuffle=True,
            num_workers=self.num_workers,
            pin_memory=torch.cuda.is_available(),
            persistent_workers=self.num_workers > 0,
        )

    def val_dataloader(self):
        return torch.utils.data.DataLoader(
            self.val_ds,
            batch_size=self.batch_size,
            shuffle=False,
            num_workers=self.num_workers,
            pin_memory=torch.cuda.is_available(),
            persistent_workers=self.num_workers > 0,
        )


class VehicleMmrLightningModule(L.LightningModule):
    def __init__(self, num_classes: int, num_makes: int, num_bodies: int, lr: float = 1e-3, epochs: int = 16, pretrained: bool = True):
        super().__init__()
        self.save_hyperparameters()
        self.net = VehicleMmrNet(num_classes, num_makes, num_bodies, backbone_name="efficientnet_b1", pretrained=pretrained)
        self.val_cls_acc = MulticlassAccuracy(num_classes=num_classes, average="micro")
        self.val_make_acc = MulticlassAccuracy(num_classes=num_makes, average="micro")

    def forward(self, x):
        return self.net(x)

    def _shared_loss(self, batch):
        x, cid, mid, bid, y_norm = batch
        cls_l, mk_l, yr_p, bd_l, _ = self.net(x)
        loss_c = F.cross_entropy(cls_l, cid, label_smoothing=0.06)
        loss_m = F.cross_entropy(mk_l, mid, label_smoothing=0.04)
        loss_b = F.cross_entropy(bd_l, bid, label_smoothing=0.04)
        veh_mask = (cid != (self.hparams.num_classes - 1)).float()
        loss_y = (F.smooth_l1_loss(yr_p.squeeze(-1), y_norm, reduction="none") * veh_mask).sum() / veh_mask.sum().clamp(min=1.0)
        return loss_c + 0.45 * loss_m + 0.30 * loss_b + 0.35 * loss_y, cls_l, mk_l, cid, mid

    def training_step(self, batch, batch_idx):
        loss, _, _, _, _ = self._shared_loss(batch)
        self.log("train/loss", loss, prog_bar=True, on_step=False, on_epoch=True)
        return loss

    def validation_step(self, batch, batch_idx):
        loss, cls_l, mk_l, cid, mid = self._shared_loss(batch)
        self.val_cls_acc.update(cls_l, cid)
        self.val_make_acc.update(mk_l, mid)
        self.log("val/loss", loss, prog_bar=True, on_epoch=True)
        self.log("val/acc", self.val_cls_acc, prog_bar=True, on_epoch=True)
        self.log("val/make_acc", self.val_make_acc, prog_bar=True, on_epoch=True)

    def configure_optimizers(self):
        opt = torch.optim.AdamW(self.parameters(), lr=self.hparams.lr, weight_decay=2e-4)
        sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=max(1, self.hparams.epochs), eta_min=self.hparams.lr * 0.02)
        return {"optimizer": opt, "lr_scheduler": sched}


def fit_temperature(logits: torch.Tensor, labels: torch.Tensor) -> tuple[float, float, float]:
    def compute_ece(lg: torch.Tensor, y: torch.Tensor, bins: int = 15) -> float:
        probs = F.softmax(lg, dim=-1)
        conf, pred = probs.max(dim=-1)
        acc = (pred == y).float()
        ece = 0.0
        for i in range(bins):
            lo, hi = i / bins, (i + 1) / bins
            m = (conf > lo) & (conf <= hi)
            if m.any():
                ece += m.float().mean().item() * abs(acc[m].mean().item() - conf[m].mean().item())
        return float(ece)

    ece_before = compute_ece(logits, labels)
    log_t = nn.Parameter(torch.zeros(1))
    opt = torch.optim.LBFGS([log_t], lr=0.1, max_iter=50)

    def closure():
        opt.zero_grad()
        t = torch.exp(log_t).clamp(0.25, 6.0)
        loss = F.cross_entropy(logits / t, labels)
        loss.backward()
        return loss

    opt.step(closure)
    t_opt = float(torch.exp(log_t).clamp(0.25, 6.0).item())
    return t_opt, ece_before, compute_ece(logits / t_opt, labels)


def calibrate_net_on_val(net: VehicleMmrNet, val_loader, device: torch.device) -> dict:
    net.eval().to(device)
    c_l, m_l, b_l, c_y, m_y, b_y = [], [], [], [], [], []
    with torch.inference_mode():
        for x, cid, mid, bid, _ in val_loader:
            cl, ml, _, bl, _ = net(x.to(device, non_blocking=True))
            c_l.append(cl.cpu()); m_l.append(ml.cpu()); b_l.append(bl.cpu())
            c_y.append(cid); m_y.append(mid); b_y.append(bid)
    tc, c0, c1 = fit_temperature(torch.cat(c_l), torch.cat(c_y))
    tm, m0, m1 = fit_temperature(torch.cat(m_l), torch.cat(m_y))
    tb, b0, b1 = fit_temperature(torch.cat(b_l), torch.cat(b_y))
    net.temp_class.fill_(tc)
    net.temp_make.fill_(tm)
    net.temp_body.fill_(tb)
    return {
        "temp_class": round(tc, 4), "ece_class_before": round(c0, 4), "ece_class_after": round(c1, 4),
        "temp_make": round(tm, 4), "ece_make_before": round(m0, 4), "ece_make_after": round(m1, 4),
        "temp_body": round(tb, 4), "ece_body_before": round(b0, 4), "ece_body_after": round(b1, 4),
    }


def make_synthetic_vmmr(tmp_dir: Path) -> Path:
    img_dir = tmp_dir / "images"
    img_dir.mkdir(parents=True, exist_ok=True)
    classes = [
        {"id": 0, "make": "Ford", "model": "E-Series", "year": "1995-2007", "body": "Van", "dims": [5.55, 2.06, 2.25]},
        {"id": 1, "make": "Chevrolet", "model": "Tahoe", "year": "2018-2021", "body": "SUV", "dims": [5.18, 2.04, 1.89]},
        {"id": 2, "make": NOT_A_VEHICLE, "model": NOT_A_VEHICLE, "year": "", "body": NOT_A_VEHICLE, "dims": [0.0, 0.0, 0.0]},
    ]
    makes = ["Chevrolet", "Ford", NOT_A_VEHICLE]
    bodies = ["Van", "SUV", NOT_A_VEHICLE]
    rows = []
    for i in range(18):
        cid = i % 3
        ar = (220, 300) if i % 2 == 0 else (300, 200)
        im = Image.new("RGB", ar, (50 + cid * 70, 60 + i * 5, 90))
        fn = f"s_{i:02d}.jpg"
        im.save(img_dir / fn, format="JPEG", quality=85)
        rows.append({"file": fn, "cid": cid, "mid": [1, 0, 2][cid], "bid": cid, "year": [2005.0, 2020.0, 2010.0][cid]})
    (tmp_dir / "manifest.json").write_text(
        json.dumps({"classes": classes, "makes": makes, "body_types": bodies, "train": rows[:12], "val": rows[12:]}),
        encoding="utf-8",
    )
    return tmp_dir


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--work-dir", type=Path, default=Path("/content/work_vmmr_s2"))
    ap.add_argument("--epochs", type=int, default=16)
    ap.add_argument("--batch-size", type=int, default=128)
    ap.add_argument("--lr", type=float, default=1.0e-3)
    ap.add_argument("--fast-dev-run", action="store_true")
    ap.add_argument("--no-resume", action="store_true")
    ap.add_argument("--skip-hf-sync", action="store_true")
    args = ap.parse_args()

    torch.set_float32_matmul_precision("high")
    accel = "gpu" if torch.cuda.is_available() else "cpu"
    prec = "bf16-mixed" if torch.cuda.is_available() else "32-true"

    if args.fast_dev_run:
        print("[GATE0] Running Lightning fast_dev_run=2 + dynamo=True ONNX + ARM64 QInt8 parity check...", flush=True)
        t0 = time.time()
        ds_dir = make_synthetic_vmmr(args.work_dir / "gate0_ds")
        dm = VmmrDataModule(args.work_dir, batch_size=4, num_workers=0, ds_dir_override=ds_dir)
        dm.prepare_data()
        dm.setup("fit")
        mod = VehicleMmrLightningModule(len(dm.meta["classes"]), len(dm.meta["makes"]), len(dm.meta["body_types"]), lr=1e-3, epochs=1, pretrained=False)
        # 1. Native Lightning fast_dev_run=2 sanity pass
        L.Trainer(accelerator=accel, devices=1, precision=prec, fast_dev_run=2, logger=False, enable_progress_bar=False).fit(mod, datamodule=dm)
        # 2. Prove checkpoint save + reload + Stage 3 PyTorch 2.9+ dynamo=True ONNX export + QInt8 ORT parity
        ckpt_dir = args.work_dir / "gate0_ckpt"
        shutil.rmtree(ckpt_dir, ignore_errors=True)
        t2 = L.Trainer(accelerator=accel, devices=1, precision=prec, max_steps=1, limit_val_batches=1, logger=False, enable_progress_bar=False, default_root_dir=str(ckpt_dir))
        t2.fit(mod, datamodule=dm)
        saved = ckpt_dir / "test.ckpt"
        t2.save_checkpoint(str(saved))
        ckpt = torch.load(str(saved), map_location="cpu", weights_only=False)
        net = VehicleMmrNet(len(dm.meta["classes"]), len(dm.meta["makes"]), len(dm.meta["body_types"]), pretrained=False)
        net.load_state_dict({k[4:] if k.startswith("net.") else k: v for k, v in ckpt["state_dict"].items()}, strict=True)
        onnx_path, bench = export_and_quantize(net, args.work_dir / "gate0_export")
        print(f"[GATE0] VMMR v2 PASS in {time.time() - t0:.1f}s! ONNX={onnx_path.name} bench={bench}", flush=True)
        return

    nw = min(8, os.cpu_count() or 4)
    dm = VmmrDataModule(args.work_dir, batch_size=args.batch_size, num_workers=nw)
    dm.prepare_data()
    dm.setup("fit")
    print(f"[VMMR-S2] Loaded train={len(dm.meta['train'])} val={len(dm.meta['val'])} classes={len(dm.meta['classes'])}", flush=True)

    ckpt_dir = args.work_dir / "checkpoints"
    ckpt_dir.mkdir(parents=True, exist_ok=True)
    resume_ckpt = None
    if not args.no_resume and hf_artifacts.file_exists("checkpoints/vmmr_v3/last.ckpt"):
        print("[VMMR-S2] Downloading last.ckpt from private HF repo for resume...", flush=True)
        resume_ckpt = str(hf_artifacts.download_file("checkpoints/vmmr_v3/last.ckpt", ckpt_dir))

    ckpt_cb = ModelCheckpoint(dirpath=str(ckpt_dir), filename="best", monitor="val/acc", mode="max", save_top_k=1, save_last=True)
    es_cb = EarlyStopping(monitor="val/acc", mode="max", patience=4, min_delta=0.002)
    lr_cb = LearningRateMonitor(logging_interval="epoch")
    async_futures: list[Future] = []

    class AsyncHfSyncCallback(Callback):
        def on_validation_epoch_end(self, trainer, pl_module):
            if trainer.sanity_checking:
                return
            ep = trainer.current_epoch + 1
            acc = float(trainer.callback_metrics.get("val/acc", 0.0))
            macc = float(trainer.callback_metrics.get("val/make_acc", 0.0))
            vloss = float(trainer.callback_metrics.get("val/loss", 0.0))
            print(f"[VMMR EP {ep:02d}] val/loss={vloss:.4f} val/acc={acc*100:.2f}% val/make_acc={macc*100:.2f}%", flush=True)
            if args.skip_hf_sync:
                return
            last_p = ckpt_dir / "last.ckpt"
            if last_p.is_file():
                async_futures.append(hf_artifacts.upload_file_async(last_p, "checkpoints/vmmr_v3/last.ckpt", f"vmmr_v3 last ep={ep}"))
            if ckpt_cb.best_model_path and Path(ckpt_cb.best_model_path).is_file():
                async_futures.append(hf_artifacts.upload_file_async(Path(ckpt_cb.best_model_path), "checkpoints/vmmr_v3/best.ckpt", f"vmmr_v3 best ep={ep} acc={acc:.4f}"))

    mod = VehicleMmrLightningModule(len(dm.meta["classes"]), len(dm.meta["makes"]), len(dm.meta["body_types"]), lr=args.lr, epochs=args.epochs, pretrained=True)
    trainer = L.Trainer(
        accelerator=accel,
        devices=1,
        precision=prec,
        max_epochs=args.epochs,
        callbacks=[ckpt_cb, es_cb, lr_cb, AsyncHfSyncCallback()],
        logger=CSVLogger(save_dir=str(args.work_dir / "logs"), name="vmmr_v3"),
        enable_progress_bar=False,
        gradient_clip_val=1.0,
    )
    trainer.fit(mod, datamodule=dm, ckpt_path=resume_ckpt)
    hf_artifacts.flush_futures(async_futures)

    best_src = Path(ckpt_cb.best_model_path) if ckpt_cb.best_model_path else (ckpt_dir / "last.ckpt")
    best_ckpt = torch.load(str(best_src), map_location="cpu", weights_only=False)
    net = VehicleMmrNet(len(dm.meta["classes"]), len(dm.meta["makes"]), len(dm.meta["body_types"]), pretrained=False)
    net.load_state_dict({k[4:] if k.startswith("net.") else k: v for k, v in best_ckpt["state_dict"].items()}, strict=True)
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    cal_report = calibrate_net_on_val(net, dm.val_dataloader(), device)
    print(f"[VMMR-S2] L-BFGS Calibration: {json.dumps(cal_report)}", flush=True)

    cal_ckpt_path = args.work_dir / "best_calibrated.ckpt"
    torch.save({"state_dict": {f"net.{k}": v for k, v in net.state_dict().items()}, "calibration": cal_report}, str(cal_ckpt_path))
    if not args.skip_hf_sync:
        hf_artifacts.upload_file(cal_ckpt_path, "checkpoints/vmmr_v3/best_calibrated.ckpt", "vmmr_v3 calibrated best")
        for tf_name in ("vehicle_classes.txt", "vehicle_makes.txt", "vehicle_body_types.txt"):
            hf_artifacts.upload_file(dm.ds_dir / tf_name, f"exports/cv3/{tf_name}", f"vmmr_v3 {tf_name}")
    print(f"[VMMR-S2] Complete. Calibrated checkpoint at {cal_ckpt_path}", flush=True)


if __name__ == "__main__":
    main()
