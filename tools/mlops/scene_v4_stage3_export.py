#!/usr/bin/env python3
"""
Kokoho MLOps v2 - Scene Detector v4 Stage 3: 6-Class D-FINE Nano ONNX Export & ARM64 QInt8.

Outputs `[1, 300, 6]` = `[x1, y1, x2, y2, score, class_id]` in 384x384 pixel coordinates,
matching Android `CaptureCvOnnxRunners.detectSceneObjectsV4` 1:1.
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

import hf_artifacts

IMG_SIZE = 384
SCENE_CLASSES = ["VEHICLE", "TACTICAL_APC", "AIRCRAFT", "HELICOPTER", "DRONE", "PERSON"]


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


class SceneV4ExportWrapper(nn.Module):
    """Exports `[1, 300, 6]` (`[x1, y1, x2, y2, best_score, best_class_id]`) in 384x384 pixel coords."""

    def __init__(self, model: nn.Module, img_size: int = IMG_SIZE):
        super().__init__()
        self.model = model
        self.img_size = float(img_size)

    def forward(self, images: torch.Tensor) -> torch.Tensor:
        out = self.model(pixel_values=images)
        probs = torch.sigmoid(out.logits)  # [B, Q, 6]
        best_scores, best_cls = probs.max(dim=-1, keepdim=True)
        boxes = out.pred_boxes * self.img_size
        cx, cy = boxes[..., 0:1], boxes[..., 1:2]
        hw, hh = boxes[..., 2:3] * 0.5, boxes[..., 3:4] * 0.5
        x1 = torch.clamp(cx - hw, 0.0, self.img_size)
        y1 = torch.clamp(cy - hh, 0.0, self.img_size)
        x2 = torch.clamp(cx + hw, 0.0, self.img_size)
        y2 = torch.clamp(cy + hh, 0.0, self.img_size)
        return torch.cat([x1, y1, x2, y2, best_scores, best_cls.float()], dim=-1)


def export_scene_v4(model_dir: Path, out_dir: Path) -> tuple[Path, dict]:
    import onnx
    import onnxruntime as ort
    from onnxruntime.quantization import QuantType, quantize_dynamic
    from onnxruntime.quantization.shape_inference import quant_pre_process
    from transformers import AutoModelForObjectDetection

    out_dir.mkdir(parents=True, exist_ok=True)
    model = AutoModelForObjectDetection.from_pretrained(str(model_dir)).eval().cpu()
    wrapper = SceneV4ExportWrapper(model, IMG_SIZE).eval().cpu()
    dummy = torch.rand(1, 3, IMG_SIZE, IMG_SIZE, dtype=torch.float32)
    with torch.inference_mode():
        pt_ref = wrapper(dummy).numpy()

    fp32_raw = out_dir / "scene_detector_v4_fp32_raw.onnx"
    fp32_pre = out_dir / "scene_detector_v4_fp32.onnx"
    int8_path = out_dir / "scene_detector_v4_int8.onnx"

    print("[EXPORT] Exporting scene_detector_v4 via opset 18...", flush=True)
    try:
        prog = torch.onnx.export(wrapper, (dummy,), input_names=["images"], output_names=["detections"], opset_version=18, dynamo=True, optimize=True)
        prog.save(str(fp32_raw), external_data=False)
    except Exception as exc:
        print(f"[EXPORT] dynamo fallback for D-FINE ({exc}); using opset 17 export...", flush=True)
        torch.onnx.export(wrapper, (dummy,), str(fp32_raw), opset_version=17, input_names=["images"], output_names=["detections"], do_constant_folding=True, dynamo=False)
        m = onnx.load(str(fp32_raw))
        inits = {i.name for i in m.graph.initializer}
        clean = [inp for inp in m.graph.input if inp.name not in inits]
        del m.graph.input[:]
        m.graph.input.extend(clean)
        onnx.save_model(m, str(fp32_raw), save_as_external_data=False)

    quant_pre_process(str(fp32_raw), str(fp32_pre), skip_symbolic_shape=True, save_as_external_data=False)
    m_pre = onnx.load(str(fp32_pre))
    exclude_nodes = [n.name for n in m_pre.graph.node if "integral" in n.name.lower()]
    quantize_dynamic(
        model_input=str(fp32_pre),
        model_output=str(int8_path),
        op_types_to_quantize=["MatMul", "Gemm"],
        nodes_to_exclude=exclude_nodes,
        per_channel=False,
        weight_type=QuantType.QInt8,
    )
    onnx.checker.check_model(str(int8_path))

    def bench(p: Path) -> dict:
        sess = ort.InferenceSession(str(p), providers=["CPUExecutionProvider"])
        in_name = sess.get_inputs()[0].name
        arr = dummy.numpy()
        for _ in range(3):
            out = sess.run(None, {in_name: arr})[0]
        ts = []
        for _ in range(10):
            t0 = time.perf_counter()
            out = sess.run(None, {in_name: arr})[0]
            ts.append((time.perf_counter() - t0) * 1000.0)
        diff = float(np.max(np.abs(out[..., 4] - pt_ref[..., 4])))
        return {"size_mb": round(p.stat().st_size / 1e6, 2), "median_ms": round(float(np.median(ts)), 1), "max_score_diff": round(diff, 4)}

    b_fp32 = bench(fp32_pre)
    b_int8 = bench(int8_path)
    selected = "qint8"
    if b_int8["max_score_diff"] > 0.025 or b_int8["median_ms"] > b_fp32["median_ms"] * 1.1:
        selected = "fp32_fallback"
        int8_path.write_bytes(fp32_pre.read_bytes())

    summary = {"selected": selected, "fp32": b_fp32, "qint8": b_int8, "sha256": sha256_file(int8_path), "classes": SCENE_CLASSES}
    print(f"[EXPORT] scene_detector_v4 selected={selected} qint8={b_int8}", flush=True)
    return int8_path, summary


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--model-dir", type=Path, required=True)
    ap.add_argument("--out-dir", type=Path, default=Path("/content/export_scene_v4"))
    ap.add_argument("--upload-hf", action="store_true")
    args = ap.parse_args()

    onnx_p, bench = export_scene_v4(args.model_dir, args.out_dir)
    mp = args.out_dir / "scene_v4_metrics.json"
    mp.write_text(json.dumps(bench, indent=2), encoding="utf-8")
    if args.upload_hf:
        hf_artifacts.upload_file(onnx_p, "exports/cv4/scene_detector_v4_int8.onnx", "cv4 6-class scene detector")
        hf_artifacts.upload_file(mp, "exports/cv4/scene_v4_metrics.json", "cv4 scene metrics")
    print("[SCENE-S3] Complete.", flush=True)


if __name__ == "__main__":
    main()
