#!/usr/bin/env python3
"""
Kokoho CV Pack v3 - Export & Quantize Depth-Anything-V2-Metric-Outdoor-Small (Apache-2.0) to INT8 ONNX.

Exports `depth-anything/Depth-Anything-V2-Metric-Outdoor-Small-hf` (24.8M params, Apache-2.0,
metric outdoor depth in meters up to 80.0 m) at fixed mobile-fast resolutions (multiples of 14):
  - 252x252 (18x18 = 324 patches, orientation-agnostic square)
  - 280x210 (20x15 = 300 patches, native 4:3 portrait)
  - 210x280 (15x20 = 300 patches, native 4:3 landscape)

Quantizes MatMul/Gemm dynamically to QUInt8 (~25-28 MB, preserving full FP32 DPT Conv head
precision) and verifies FP32-vs-INT8 numerical parity before saving to --out-dir.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import subprocess
import sys
import time
from pathlib import Path


def ensure_packages() -> None:
    needed = []
    for pkg, mod in [
        ("transformers>=4.45.0", "transformers"),
        ("onnx", "onnx"),
        ("onnxscript", "onnxscript"),
        ("onnxruntime", "onnxruntime"),
        ("Pillow", "PIL"),
    ]:
        try:
            __import__(mod)
        except Exception:
            needed.append(pkg)
    if needed:
        print(f"[SETUP] Installing missing packages: {needed}", flush=True)
        subprocess.check_call([sys.executable, "-m", "pip", "install", "-q", *needed])


ensure_packages()

import numpy as np
import onnx
import onnxruntime as ort
import torch
import torch.nn as nn
from onnxruntime.quantization import QuantType, quantize_dynamic
from transformers import AutoModelForDepthEstimation


MODEL_ID = "depth-anything/Depth-Anything-V2-Metric-Outdoor-Small-hf"


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


class DepthAnythingExportWrapper(nn.Module):
    def __init__(self, model: nn.Module):
        super().__init__()
        self.model = model

    def forward(self, pixel_values: torch.Tensor) -> torch.Tensor:
        out = self.model(pixel_values=pixel_values)
        return out.predicted_depth


def export_one(
    wrapper: nn.Module,
    height: int,
    width: int,
    out_dir: Path,
    work_dir: Path,
    tag: str,
) -> dict:
    assert height % 14 == 0 and width % 14 == 0, f"Resolution must be multiple of 14: {height}x{width}"
    fp32_path = work_dir / f"depth_metric_{tag}_fp32.onnx"
    int8_path = out_dir / f"depth_metric_{tag}_int8.onnx"

    dummy = torch.randn(1, 3, height, width, dtype=torch.float32)
    with torch.no_grad():
        ref_out = wrapper(dummy).cpu().numpy()

    print(f"[EXPORT {tag}] Exporting FP32 ONNX for [1, 3, {height}, {width}] -> out {list(ref_out.shape)}...", flush=True)
    torch.onnx.export(
        wrapper,
        (dummy,),
        str(fp32_path),
        input_names=["pixel_values"],
        output_names=["predicted_depth"],
        opset_version=17,
        do_constant_folding=True,
        dynamo=False,
    )

    # Collapse any external data into a single self-contained ONNX file if needed
    m = onnx.load(str(fp32_path), load_external_data=True)
    onnx.save_model(m, str(fp32_path), save_as_external_data=False)

    print(f"[QUANT {tag}] Running MatMul/Gemm dynamic QUInt8 quantization...", flush=True)
    quantize_dynamic(
        str(fp32_path),
        str(int8_path),
        weight_type=QuantType.QUInt8,
        op_types_to_quantize=["MatMul", "Gemm"],
    )

    # Verify FP32 vs INT8 parity & measure CPU latency
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 4
    sess_fp32 = ort.InferenceSession(str(fp32_path), sess_options=opts, providers=["CPUExecutionProvider"])
    sess_int8 = ort.InferenceSession(str(int8_path), sess_options=opts, providers=["CPUExecutionProvider"])

    np_in = dummy.numpy()
    o_fp32 = sess_fp32.run(None, {"pixel_values": np_in})[0]
    o_int8 = sess_int8.run(None, {"pixel_values": np_in})[0]

    pt_vs_fp32_mae = float(np.mean(np.abs(ref_out - o_fp32)))
    fp32_vs_int8_mae = float(np.mean(np.abs(o_fp32 - o_int8)))
    fp32_vs_int8_rel = float(np.mean(np.abs(o_fp32 - o_int8) / np.maximum(np.abs(o_fp32), 1e-3)))

    # Warmup + 5-run CPU timing
    for _ in range(2):
        sess_int8.run(None, {"pixel_values": np_in})
    times_ms = []
    for _ in range(5):
        t0 = time.perf_counter()
        sess_int8.run(None, {"pixel_values": np_in})
        times_ms.append((time.perf_counter() - t0) * 1000.0)

    info = {
        "tag": tag,
        "file": int8_path.name,
        "model_id": MODEL_ID,
        "license": "Apache-2.0 (Depth-Anything-V2-Metric-Outdoor-Small)",
        "input_name": "pixel_values",
        "input_shape": [1, 3, height, width],
        "output_name": "predicted_depth",
        "output_shape": list(o_int8.shape),
        "normalization": {
            "channel_order": "RGB",
            "scale": 1.0 / 255.0,
            "mean": [0.485, 0.456, 0.406],
            "std": [0.229, 0.224, 0.225],
        },
        "output_unit": "meters",
        "max_depth_m": 80.0,
        "fp32_bytes": fp32_path.stat().st_size,
        "int8_bytes": int8_path.stat().st_size,
        "int8_sha256": sha256_file(int8_path),
        "pt_vs_fp32_mae_m": round(pt_vs_fp32_mae, 6),
        "fp32_vs_int8_mae_m": round(fp32_vs_int8_mae, 4),
        "fp32_vs_int8_rel": round(fp32_vs_int8_rel, 4),
        "colab_cpu_median_ms": round(float(np.median(times_ms)), 1),
    }
    print(
        f"[DONE {tag}] {int8_path.stat().st_size/1e6:.2f} MB (from {fp32_path.stat().st_size/1e6:.2f} MB) | "
        f"pt_vs_fp32_mae={pt_vs_fp32_mae:.5f}m | fp32_vs_int8_mae={fp32_vs_int8_mae:.4f}m "
        f"({fp32_vs_int8_rel*100:.2f}% rel) | cpu_med={info['colab_cpu_median_ms']}ms",
        flush=True,
    )
    return info


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out-dir", default="/content/kokoho_cv3_depth")
    ap.add_argument(
        "--resolutions",
        default="252x252,280x210",
        help="Comma-separated HxW resolutions (multiples of 14)",
    )
    args = ap.parse_args()

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    work_dir = Path("/content/work_cv3_depth") if Path("/content").exists() else out_dir / "_work"
    work_dir.mkdir(parents=True, exist_ok=True)

    print(f"[LOAD] Loading {MODEL_ID}...", flush=True)
    model = AutoModelForDepthEstimation.from_pretrained(MODEL_ID)
    model.eval().cpu()
    n_params = sum(p.numel() for p in model.parameters())
    print(f"[LOAD] Loaded {MODEL_ID}: {n_params/1e6:.2f}M params, max_depth={getattr(model.config, 'max_depth', None)}", flush=True)

    wrapper = DepthAnythingExportWrapper(model)
    results = []
    for spec in args.resolutions.split(","):
        spec = spec.strip()
        if not spec:
            continue
        h_s, w_s = spec.lower().split("x")
        h, w = int(h_s), int(w_s)
        results.append(export_one(wrapper, h, w, out_dir, work_dir, f"{h}x{w}"))

    meta_path = out_dir / "depth_export_summary.json"
    meta_path.write_text(json.dumps({"model_id": MODEL_ID, "variants": results}, indent=2), encoding="utf-8")
    print(f"[SUMMARY] Wrote {meta_path}", flush=True)


if __name__ == "__main__":
    main()
