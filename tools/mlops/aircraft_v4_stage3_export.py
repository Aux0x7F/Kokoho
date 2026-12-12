#!/usr/bin/env python3
"""
Kokoho MLOps v2 - Aircraft v4 Stage 3: PyTorch 2.9+ dynamo ONNX Export, ARM64 QInt8 & Prototype Bank.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import time
from pathlib import Path

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

import hf_artifacts
from aircraft_v4_taxonomy import AIRCRAFT_INPUT_SIZE
from proto_bank import read_prototype_bank, write_prototype_bank


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


class AircraftV4Net(nn.Module):
    """Single-source Apache-2.0 Aircraft encoder matching Android 4-output Sub-center ArcFace contract."""

    def __init__(self, num_airframes: int, num_mfrs: int, backbone_name: str = "tf_efficientnetv2_b3.in21k_ft_in1k", pretrained: bool = False):
        super().__init__()
        import timm
        self.backbone = timm.create_model(backbone_name, pretrained=pretrained, num_classes=0)
        feat_dim = self.backbone.num_features
        self.drop = nn.Dropout(0.20)
        self.embed_proj = nn.Sequential(
            nn.Linear(feat_dim, 256),
            nn.BatchNorm1d(256),
        )
        self.airframe_head = nn.Linear(feat_dim, num_airframes)
        self.mfr_head = nn.Linear(feat_dim, num_mfrs)
        self.bg_head = nn.Linear(feat_dim, 1)

    def forward(self, pixel_values: torch.Tensor):
        f = self.backbone(pixel_values)
        fd = self.drop(f)
        emb = F.normalize(self.embed_proj(f), p=2, dim=-1)
        air_l = self.airframe_head(fd)
        mfr_l = self.mfr_head(fd)
        bg_l = self.bg_head(fd)
        return emb, air_l, mfr_l, bg_l


def export_aircraft_v4(net: AircraftV4Net, prototypes: np.ndarray, out_dir: Path) -> tuple[Path, dict, dict]:
    import onnx
    import onnxruntime as ort
    from onnxruntime.quantization import QuantType, quantize_dynamic
    from onnxruntime.quantization.shape_inference import quant_pre_process

    out_dir.mkdir(parents=True, exist_ok=True)
    net = net.eval().cpu()
    dummy = torch.rand(1, 3, AIRCRAFT_INPUT_SIZE, AIRCRAFT_INPUT_SIZE, dtype=torch.float32)
    with torch.inference_mode():
        pt_outs = [t.numpy() for t in net(dummy)]

    fp32_raw = out_dir / "aircraft_v4_fp32_raw.onnx"
    fp32_pre = out_dir / "aircraft_v4_fp32.onnx"
    int8_path = out_dir / "aircraft_v4_int8.onnx"
    proto_path = out_dir / "aircraft_prototypes_v4.fp16"

    print("[EXPORT] Exporting aircraft_v4 via torch.onnx.export(dynamo=True, opset=18, optimize=True)...", flush=True)
    onnx_prog = torch.onnx.export(
        net,
        (dummy,),
        input_names=["pixel_values"],
        output_names=["embedding", "airframe_logits", "mfr_logits", "bg_logit"],
        opset_version=18,
        dynamo=True,
        optimize=True,
    )
    onnx_prog.save(str(fp32_raw), external_data=False)
    onnx.checker.check_model(str(fp32_raw))

    try:
        quant_pre_process(str(fp32_raw), str(fp32_pre), skip_symbolic_shape=False, skip_optimization=False)
    except Exception:
        quant_pre_process(str(fp32_raw), str(fp32_pre), skip_symbolic_shape=True, skip_optimization=False)
    onnx.checker.check_model(str(fp32_pre))

    quantize_dynamic(
        model_input=str(fp32_pre),
        model_output=str(int8_path),
        op_types_to_quantize=["MatMul", "Gemm"],
        per_channel=True,
        weight_type=QuantType.QInt8,
    )
    onnx.checker.check_model(str(int8_path))

    def bench_ort(p: Path) -> dict:
        sess = ort.InferenceSession(str(p), providers=["CPUExecutionProvider"])
        inp_name = sess.get_inputs()[0].name
        arr = dummy.numpy()
        for _ in range(3):
            sess.run(None, {inp_name: arr})
        times = []
        outs = None
        for _ in range(15):
            t0 = time.perf_counter()
            outs = sess.run(None, {inp_name: arr})
            times.append((time.perf_counter() - t0) * 1000.0)
        cos_sim = float(np.dot(pt_outs[0].reshape(-1), outs[0].reshape(-1)))
        return {
            "size_mb": round(p.stat().st_size / 1e6, 2),
            "median_ms": round(float(np.median(times)), 1),
            "p90_ms": round(float(np.percentile(times, 90)), 1),
            "emb_cosine_parity": round(cos_sim, 6),
        }

    b_fp32 = bench_ort(fp32_pre)
    b_int8 = bench_ort(int8_path)
    selected = "qint8"
    if b_int8["emb_cosine_parity"] < 0.995 or b_int8["median_ms"] > b_fp32["median_ms"] * 1.08:
        selected = "fp32_fallback"
        int8_path.write_bytes(fp32_pre.read_bytes())

    proto_meta = write_prototype_bank(proto_path, prototypes)
    rt = read_prototype_bank(proto_path)
    assert rt.shape == prototypes.shape, "Prototype round-trip mismatch"
    proto_meta["sha256"] = sha256_file(proto_path)

    bench = {
        "selected": selected,
        "fp32": b_fp32,
        "qint8": b_int8,
        "sha256": sha256_file(int8_path),
    }
    print(f"[EXPORT] aircraft_v4 selected={selected} qint8={b_int8} protos={proto_meta}", flush=True)
    return int8_path, proto_meta, bench


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--bundle-path", type=Path, required=True)
    ap.add_argument("--out-dir", type=Path, default=Path("/content/export_air_v4"))
    ap.add_argument("--upload-hf", action="store_true")
    args = ap.parse_args()

    ck = torch.load(str(args.bundle_path), map_location="cpu", weights_only=False)
    net = AircraftV4Net(ck["num_airframes"], ck["num_mfrs"], backbone_name=ck.get("backbone", "efficientnet_b1"), pretrained=False)
    net.load_state_dict(ck["net_state"], strict=True)
    onnx_p, proto_meta, bench = export_aircraft_v4(net, ck["prototypes"], args.out_dir)

    metrics = {
        "benchmark": bench,
        "prototypes": proto_meta,
        "calibration": ck.get("calibration", {}),
        "bg_class_id": ck.get("bg_class_id"),
    }
    mp = args.out_dir / "aircraft_v4_metrics.json"
    mp.write_text(json.dumps(metrics, indent=2), encoding="utf-8")

    if args.upload_hf:
        hf_artifacts.upload_file(onnx_p, "exports/cv4/aircraft_v4_int8.onnx", "cv4 aircraft onnx")
        hf_artifacts.upload_file(args.out_dir / "aircraft_prototypes_v4.fp16", "exports/cv4/aircraft_prototypes_v4.fp16", "cv4 aircraft prototypes")
        hf_artifacts.upload_file(mp, "exports/cv4/aircraft_v4_metrics.json", "cv4 aircraft metrics")
    print("[AIR-S3] Complete.", flush=True)


if __name__ == "__main__":
    main()
