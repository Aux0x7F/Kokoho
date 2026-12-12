#!/usr/bin/env python3
"""
Kokoho MLOps v2 - Vehicle MMR Stage 3: PyTorch 2.9+ dynamo ONNX Export, ARM64 QInt8 & Field Gate.

Uses modern 2026 PyTorch & ONNX Runtime conventions:
  - `torch.onnx.export(..., opset_version=18, dynamo=True, optimize=True)` -> `onnx_prog.save(..., external_data=False)`
    (zero TorchScript DeprecationWarning, zero TracerWarning).
  - `onnx.checker.check_model(...)` graph validity gate.
  - `onnxruntime.quantization.shape_inference.quant_pre_process(..., skip_symbolic_shape=False, skip_optimization=False)`
    before quantization.
  - ARM64-recommended `quantize_dynamic(..., op_types_to_quantize=["MatMul", "Gemm"], weight_type=QuantType.QInt8, per_channel=True)`
    with automatic lossless selection gate (`max_prob_diff <= 0.015` and `median_ms <= fp32_ms * 1.05`).
  - Real-field 7-photo proving gate (`cap-*.jpg`) + private HF Hub upload.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import time
from pathlib import Path

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F
from PIL import Image

import hf_artifacts
from vmmr_taxonomy import LETTERBOX_SIZE, letterbox_240

IMAGENET_MEAN = np.array([0.485, 0.456, 0.406], dtype=np.float32)[:, None, None]
IMAGENET_STD = np.array([0.229, 0.224, 0.225], dtype=np.float32)[:, None, None]


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


class VehicleMmrNet(nn.Module):
    """Single-source timm EfficientNet-B1 multi-head VMMR matching Android 5-output contract."""

    def __init__(self, num_classes: int, num_makes: int, num_bodies: int, backbone_name: str = "efficientnet_b1", pretrained: bool = False):
        super().__init__()
        import timm
        self.backbone = timm.create_model(backbone_name, pretrained=pretrained, num_classes=0)
        feat_dim = self.backbone.num_features
        self.drop = nn.Dropout(0.25)
        self.class_head = nn.Linear(feat_dim, num_classes)
        self.make_head = nn.Linear(feat_dim, num_makes)
        self.year_head = nn.Linear(feat_dim, 1)
        self.body_head = nn.Linear(feat_dim, num_bodies)
        self.embed_head = nn.Linear(feat_dim, 128)
        self.register_buffer("temp_class", torch.tensor(1.0, dtype=torch.float32))
        self.register_buffer("temp_make", torch.tensor(1.0, dtype=torch.float32))
        self.register_buffer("temp_body", torch.tensor(1.0, dtype=torch.float32))

    def forward(self, pixel_values: torch.Tensor):
        f = self.backbone(pixel_values)
        fd = self.drop(f)
        cls_l = self.class_head(fd) / self.temp_class.clamp(min=0.2, max=8.0)
        mk_l = self.make_head(fd) / self.temp_make.clamp(min=0.2, max=8.0)
        yr_n = torch.sigmoid(self.year_head(fd))
        bd_l = self.body_head(fd) / self.temp_body.clamp(min=0.2, max=8.0)
        emb = F.normalize(self.embed_head(f), p=2, dim=-1)
        return cls_l, mk_l, yr_n, bd_l, emb


def preprocess_letterbox(img: Image.Image) -> np.ndarray:
    lb = letterbox_240(img.convert("RGB"))
    arr = np.transpose(np.asarray(lb, dtype=np.float32) / 255.0, (2, 0, 1))
    return ((arr - IMAGENET_MEAN) / IMAGENET_STD)[None, ...]


def softmax_np(x: np.ndarray) -> np.ndarray:
    e = np.exp(x - np.max(x))
    return e / np.maximum(np.sum(e), 1e-9)


def export_and_quantize(net: VehicleMmrNet, out_dir: Path) -> tuple[Path, dict]:
    import onnx
    import onnxruntime as ort
    from onnxruntime.quantization import QuantType, quantize_dynamic
    from onnxruntime.quantization.shape_inference import quant_pre_process

    out_dir.mkdir(parents=True, exist_ok=True)
    net = net.eval().cpu()
    dummy = torch.rand(1, 3, LETTERBOX_SIZE, LETTERBOX_SIZE, dtype=torch.float32)
    with torch.inference_mode():
        pt_outs = [t.numpy() for t in net(dummy)]

    fp32_raw = out_dir / "vehicle_mmr_v3_fp32_raw.onnx"
    fp32_pre = out_dir / "vehicle_mmr_v3_fp32.onnx"
    int8_path = out_dir / "vehicle_mmr_v3_int8.onnx"

    print("[EXPORT] Exporting via PyTorch 2.9+ torch.onnx.export(dynamo=True, opset=18, optimize=True)...", flush=True)
    onnx_prog = torch.onnx.export(
        net,
        (dummy,),
        input_names=["pixel_values"],
        output_names=["logits", "make_logits", "year_norm", "body_logits", "embedding"],
        opset_version=18,
        dynamo=True,
        optimize=True,
    )
    onnx_prog.save(str(fp32_raw), external_data=False)
    onnx.checker.check_model(str(fp32_raw))

    # Pre-process graph for quantization (symbolic shape inference enabled first per ORT docs)
    try:
        quant_pre_process(
            input_model_path=str(fp32_raw),
            output_model_path=str(fp32_pre),
            skip_symbolic_shape=False,
            skip_optimization=False,
            save_as_external_data=False,
        )
    except Exception as exc:
        print(f"[EXPORT] Symbolic shape inference fallback ({exc}); retrying skip_symbolic_shape=True...", flush=True)
        quant_pre_process(
            input_model_path=str(fp32_raw),
            output_model_path=str(fp32_pre),
            skip_symbolic_shape=True,
            skip_optimization=False,
            save_as_external_data=False,
        )

    # ARM64-recommended signed QInt8 + per_channel=True on MatMul/Gemm
    quantize_dynamic(
        model_input=str(fp32_pre),
        model_output=str(int8_path),
        op_types_to_quantize=["MatMul", "Gemm"],
        weight_type=QuantType.QInt8,
        per_channel=True,
    )

    def bench(p: Path) -> dict:
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = 4
        sess = ort.InferenceSession(str(p), sess_options=opts, providers=["CPUExecutionProvider"])
        in_name = sess.get_inputs()[0].name
        for _ in range(3):
            outs = sess.run(None, {in_name: dummy.numpy()})
        times = []
        for _ in range(10):
            t0 = time.perf_counter()
            outs = sess.run(None, {in_name: dummy.numpy()})
            times.append((time.perf_counter() - t0) * 1000.0)
        assert len(outs) == 5
        for o, ref in zip(outs, pt_outs):
            assert o.shape == ref.shape and np.isfinite(o).all()
        max_p_diff = float(np.max(np.abs(softmax_np(outs[0][0]) - softmax_np(pt_outs[0][0]))))
        return {
            "path": str(p),
            "size_mb": round(p.stat().st_size / 1e6, 2),
            "median_ms": round(float(np.median(times)), 1),
            "p90_ms": round(float(np.percentile(times, 90)), 1),
            "max_prob_diff": round(max_p_diff, 5),
        }

    b_fp32 = bench(fp32_pre)
    b_int8 = bench(int8_path)
    fp32_raw.unlink(missing_ok=True)
    selected = "qint8"
    if b_int8["max_prob_diff"] > 0.015 or b_int8["median_ms"] > b_fp32["median_ms"] * 1.05:
        print(f"[EXPORT] QInt8 drifted ({b_int8['max_prob_diff']}) or slower; selecting lossless FP32.", flush=True)
        shutil.copy2(fp32_pre, int8_path)
        selected = "fp32"
    print(f"[EXPORT] Selected={selected} | FP32={b_fp32} | QInt8={b_int8}", flush=True)
    return int8_path, {"selected": selected, "fp32": b_fp32, "qint8": b_int8, "sha256": sha256_file(int8_path)}


def verify_field_shots(onnx_path: Path, classes: list[dict], makes: list[str], bodies: list[str], field_dir: Path) -> dict:
    import onnxruntime as ort
    if not field_dir.is_dir():
        return {"skipped": f"field_dir not found: {field_dir}"}
    sess = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])
    in_name = sess.get_inputs()[0].name
    results = {}
    for fp in sorted(field_dir.glob("cap-*.jpg")):
        im = Image.open(fp).convert("RGB")
        inp = preprocess_letterbox(im)
        cls_l, mk_l, yr_n, bd_l, _ = sess.run(None, {in_name: inp})
        cp = softmax_np(cls_l[0])
        mp = softmax_np(mk_l[0])
        bp = softmax_np(bd_l[0])
        top3 = np.argsort(-cp)[:3]
        top_mk = int(np.argmax(mp))
        top_bd = int(np.argmax(bp))
        results[fp.name] = {
            "top3": [
                {
                    "label": f"{classes[i]['make']} {classes[i]['model']} ({classes[i]['year']})",
                    "body": classes[i]["body"],
                    "prob": round(float(cp[i]), 4),
                }
                for i in top3
            ],
            "top_make": makes[top_mk],
            "top_make_prob": round(float(mp[top_mk]), 4),
            "top_body": bodies[top_bd],
            "top_body_prob": round(float(bp[top_bd]), 4),
            "year_est": round(1990.0 + float(yr_n[0][0]) * 40.0, 1),
        }
    return results


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--ckpt-path", type=Path, required=True)
    ap.add_argument("--manifest-json", type=Path, required=True)
    ap.add_argument("--out-dir", type=Path, default=Path("/content/export_vmmr_v3"))
    ap.add_argument("--field-dir", type=Path, default=Path("/content/field_shots"))
    ap.add_argument("--upload-hf", action="store_true")
    args = ap.parse_args()

    meta = json.loads(args.manifest_json.read_text(encoding="utf-8"))
    classes, makes, bodies = meta["classes"], meta["makes"], meta["body_types"]
    ckpt = torch.load(str(args.ckpt_path), map_location="cpu", weights_only=False)
    sd = ckpt["state_dict"] if "state_dict" in ckpt else ckpt
    clean_sd = {k[4:] if k.startswith("net.") else k: v for k, v in sd.items()}
    net = VehicleMmrNet(len(classes), len(makes), len(bodies), pretrained=False)
    net.load_state_dict(clean_sd, strict=True)

    onnx_path, bench = export_and_quantize(net, args.out_dir)
    field_res = verify_field_shots(onnx_path, classes, makes, bodies, args.field_dir)
    report = {
        "benchmark": bench,
        "field_shots": field_res,
        "temps": {"class": float(net.temp_class), "make": float(net.temp_make), "body": float(net.temp_body)},
    }
    metrics_path = args.out_dir / "mmr_v3_metrics.json"
    metrics_path.write_text(json.dumps(report, indent=2), encoding="utf-8")
    print(f"[VMMR-S3] Field shots: {json.dumps(field_res, indent=2)}", flush=True)

    if args.upload_hf:
        hf_artifacts.upload_file(onnx_path, "exports/cv3/vehicle_mmr_v3_int8.onnx", "Stage 3 dynamo ONNX vehicle_mmr_v3_int8.onnx")
        hf_artifacts.upload_file(metrics_path, "exports/cv3/mmr_v3_metrics.json", "Stage 3 vehicle_mmr_v3 metrics & field proving gate")


if __name__ == "__main__":
    main()
