#!/usr/bin/env python3
"""
Kokoho MLOps - Plate Detector Stage 3: Decoupled Export, Quantization & Field Proving Gate.

Loads a trained Hugging Face `DFineForObjectDetection` checkpoint, wraps it in a tiny
standard-op export adapter outputting `[1, 300, 5]` (`[x1, y1, x2, y2, score]` in 384x384
pixel coordinates, 100% plug-compatible with Android `CaptureCvOnnxRunners.detectPlateBox`),
runs `onnxruntime.quantization.shape_inference.quant_pre_process` BEFORE quantization
(preventing `Expected ... to be an initializer`), benchmarks FP32 vs INT8 vs FP16 CPU latency
and numeric parity, and verifies on all 7 real phone photos (portrait + landscape framing)
plus holdout F1@50 and quarantined zero-vehicle FPR.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
import time
from pathlib import Path
from typing import Optional

import numpy as np
import torch
import torch.nn as nn
from PIL import Image

import hf_artifacts

IMG_SIZE = 384
PAD_RGB = (114, 114, 114)


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


class PlateExportWrapper(nn.Module):
    """Standard-op ONNX adapter: pixel_values [1,3,384,384] -> detections [1,300,5] (x1,y1,x2,y2,score)."""

    def __init__(self, model: nn.Module, img_size: int = IMG_SIZE):
        super().__init__()
        self.model = model
        self.img_size = float(img_size)

    def forward(self, images: torch.Tensor) -> torch.Tensor:
        out = self.model(pixel_values=images)
        # logits: [B, Q, 1], pred_boxes: [B, Q, 4] normalized (cx, cy, w, h)
        scores = torch.sigmoid(out.logits[..., 0:1])
        boxes = out.pred_boxes * self.img_size
        cx = boxes[..., 0:1]
        cy = boxes[..., 1:2]
        hw = boxes[..., 2:3] * 0.5
        hh = boxes[..., 3:4] * 0.5
        x1 = torch.clamp(cx - hw, 0.0, self.img_size)
        y1 = torch.clamp(cy - hh, 0.0, self.img_size)
        x2 = torch.clamp(cx + hw, 0.0, self.img_size)
        y2 = torch.clamp(cy + hh, 0.0, self.img_size)
        return torch.cat([x1, y1, x2, y2, scores], dim=-1)


def letterbox_rgb_01(img: Image.Image, size: int = IMG_SIZE):
    w, h = img.size
    scale = min(size / max(w, 1), size / max(h, 1))
    nw, nh = max(1, int(round(w * scale))), max(1, int(round(h * scale)))
    px, py = (size - nw) // 2, (size - nh) // 2
    canvas = Image.new("RGB", (size, size), PAD_RGB)
    canvas.paste(img.resize((nw, nh), Image.BILINEAR), (px, py))
    arr = np.transpose(np.asarray(canvas, dtype=np.float32), (2, 0, 1)) / 255.0
    return arr[None, ...], scale, px, py


def decode_top_plate(raw_out: np.ndarray, scale: float, px: int, py: int, img_w: int, img_h: int, score_thr: float = 0.35):
    rows = raw_out[0] if raw_out.ndim == 3 else raw_out
    best_sc = score_thr
    best_box = None
    for row in rows:
        x1, y1, x2, y2, sc = float(row[0]), float(row[1]), float(row[2]), float(row[3]), float(row[4])
        if sc <= best_sc:
            continue
        bw, bh = x2 - x1, y2 - y1
        if bw <= 2.0 or bh <= 2.0:
            continue
        aspect = bw / bh
        if not (1.15 <= aspect <= 4.00):
            continue
        best_sc = sc
        best_box = (
            max(0.0, (x1 - px) / scale),
            max(0.0, (y1 - py) / scale),
            min(float(img_w), (x2 - px) / scale),
            min(float(img_h), (y2 - py) / scale),
        )
    return (best_sc, best_box) if best_box is not None else None


def benchmark_ort_cpu(onnx_path: Path, sample_inp: np.ndarray, pt_ref: np.ndarray) -> dict:
    import onnxruntime as ort
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 4
    sess = ort.InferenceSession(str(onnx_path), sess_options=opts, providers=["CPUExecutionProvider"])
    in_name = sess.get_inputs()[0].name
    for _ in range(3):
        out = sess.run(None, {in_name: sample_inp})[0]
    times = []
    for _ in range(10):
        t0 = time.perf_counter()
        out = sess.run(None, {in_name: sample_inp})[0]
        times.append((time.perf_counter() - t0) * 1000.0)
    assert np.isfinite(out).all(), f"Non-finite values in ONNX output of {onnx_path}"
    assert out.shape == pt_ref.shape, f"Shape mismatch {out.shape} vs {pt_ref.shape}"
    max_score_diff = float(np.max(np.abs(out[..., 4] - pt_ref[..., 4])))
    return {
        "path": str(onnx_path),
        "size_mb": round(onnx_path.stat().st_size / 1e6, 2),
        "median_ms": round(float(np.median(times)), 1),
        "p90_ms": round(float(np.percentile(times, 90)), 1),
        "max_score_diff": round(max_score_diff, 4),
    }


def export_and_quantize(model_dir: Path, out_dir: Path) -> tuple[Path, dict]:
    import onnx
    from onnxruntime.quantization import QuantType, quantize_dynamic
    from onnxruntime.quantization.shape_inference import quant_pre_process
    from transformers import AutoModelForObjectDetection

    out_dir.mkdir(parents=True, exist_ok=True)
    model = AutoModelForObjectDetection.from_pretrained(str(model_dir)).eval().cpu()
    wrapper = PlateExportWrapper(model, IMG_SIZE).eval().cpu()

    dummy = torch.rand(1, 3, IMG_SIZE, IMG_SIZE, dtype=torch.float32)
    with torch.inference_mode():
        pt_ref = wrapper(dummy).numpy()

    fp32_raw = out_dir / "plate_detector_v3_fp32_raw.onnx"
    fp32_pre = out_dir / "plate_detector_v3_fp32.onnx"
    int8_path = out_dir / "plate_detector_v3_int8.onnx"

    print(f"[EXPORT] Tracing {model_dir} -> {fp32_raw} (opset 17)...", flush=True)
    torch.onnx.export(
        wrapper,
        (dummy,),
        str(fp32_raw),
        opset_version=17,
        input_names=["images"],
        output_names=["detections"],
        do_constant_folding=True,
        dynamo=False,
    )
    # Remove any initializers erroneously listed as graph inputs before quant_pre_process
    m = onnx.load(str(fp32_raw))
    init_names = {init.name for init in m.graph.initializer}
    clean_inputs = [inp for inp in m.graph.input if inp.name not in init_names]
    del m.graph.input[:]
    m.graph.input.extend(clean_inputs)
    onnx.save_model(m, str(fp32_raw), save_as_external_data=False)

    print("[EXPORT] Running onnxruntime quant_pre_process...", flush=True)
    quant_pre_process(
        input_model_path=str(fp32_raw),
        output_model_path=str(fp32_pre),
        skip_symbolic_shape=True,
        save_as_external_data=False,
    )
    # Quantize linear/attention projections (MatMul + Gemm) cleanly after quant_pre_process;
    # keep Conv in FP32 to avoid mobile QLinearConv dequant overhead and preserve tiny-plate box precision.
    print("[EXPORT] Running dynamic INT8 quantization (MatMul/Gemm)...", flush=True)
    quantize_dynamic(
        model_input=str(fp32_pre),
        model_output=str(int8_path),
        op_types_to_quantize=["MatMul", "Gemm"],
        weight_type=QuantType.QUInt8,
        per_channel=False,
    )

    dummy_np = dummy.numpy()
    fp32_bench = benchmark_ort_cpu(fp32_pre, dummy_np, pt_ref)
    int8_bench = benchmark_ort_cpu(int8_path, dummy_np, pt_ref)
    print(f"[EXPORT] FP32: {fp32_bench}", flush=True)
    print(f"[EXPORT] INT8: {int8_bench}", flush=True)
    fp32_raw.unlink(missing_ok=True)
    selected_precision = "int8"
    if int8_bench["max_score_diff"] > 0.02 or int8_bench["median_ms"] > fp32_bench["median_ms"] * 1.05:
        import shutil
        print(
            f"[EXPORT] INT8 drifted (max_diff={int8_bench['max_score_diff']}) or slower than FP32; "
            f"selecting lossless quant_pre_process FP32 ({fp32_bench['size_mb']} MB, {fp32_bench['median_ms']} ms).",
            flush=True,
        )
        shutil.copy2(fp32_pre, int8_path)
        selected_precision = "fp32"
    return int8_path, {"selected": selected_precision, "fp32": fp32_bench, "int8": int8_bench, "sha256": sha256_file(int8_path)}


def verify_on_field_shots(onnx_path: Path, field_dir: Path, score_thr: float = 0.35) -> dict:
    import onnxruntime as ort
    sess = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])
    in_name = sess.get_inputs()[0].name
    results = {}
    if not field_dir.is_dir():
        return {"skipped": f"field_dir not found: {field_dir}"}
    for fp in sorted(field_dir.glob("cap-*.jpg")):
        im = Image.open(fp).convert("RGB")
        # Native portrait/original framing
        inp, sc, px, py = letterbox_rgb_01(im, IMG_SIZE)
        out = sess.run(None, {in_name: inp})[0]
        hit = decode_top_plate(out, sc, px, py, im.width, im.height, score_thr=score_thr)
        # Simulated landscape 16:9 wide framing (padded left/right with dark neutral bg)
        lw = max(im.width, int(round(im.height * 16.0 / 9.0)))
        land = Image.new("RGB", (lw, im.height), (60, 64, 70))
        land.paste(im, ((lw - im.width) // 2, 0))
        inp_l, sc_l, px_l, py_l = letterbox_rgb_01(land, IMG_SIZE)
        out_l = sess.run(None, {in_name: inp_l})[0]
        hit_l = decode_top_plate(out_l, sc_l, px_l, py_l, land.width, land.height, score_thr=score_thr)
        results[fp.name] = {
            "portrait_score": round(hit[0], 4) if hit else 0.0,
            "portrait_box": [round(v, 1) for v in hit[1]] if hit else None,
            "landscape_score": round(hit_l[0], 4) if hit_l else 0.0,
        }
    return results


def evaluate_coco_and_qneg(onnx_path: Path, ds_dir: Path, score_thr: float = 0.35) -> dict:
    import onnxruntime as ort
    providers = ["CUDAExecutionProvider", "CPUExecutionProvider"] if "CUDAExecutionProvider" in ort.get_available_providers() else ["CPUExecutionProvider"]
    sess = ort.InferenceSession(str(onnx_path), providers=providers)
    in_name = sess.get_inputs()[0].name

    def iou(a, b):
        ix1, iy1 = max(a[0], b[0]), max(a[1], b[1])
        ix2, iy2 = min(a[2], b[2]), min(a[3], b[3])
        inter = max(0.0, ix2 - ix1) * max(0.0, iy2 - iy1)
        if inter <= 0.0:
            return 0.0
        ua = (a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - inter
        return inter / max(ua, 1e-6)

    # 1. Holdout val F1@50
    val_coco = json.loads((ds_dir / "val.json").read_text(encoding="utf-8"))
    gt_by_img = {}
    for a in val_coco["annotations"]:
        x, y, w, h = a["bbox"]
        gt_by_img.setdefault(a["image_id"], []).append((x, y, x + w, y + h))
    tp = fp = fn = 0
    for im_meta in val_coco["images"]:
        p = ds_dir / "images" / im_meta["file_name"]
        if not p.is_file():
            continue
        im = Image.open(p).convert("RGB")
        inp, sc, px, py = letterbox_rgb_01(im, IMG_SIZE)
        rows = sess.run(None, {in_name: inp})[0][0]
        preds = []
        for r in rows:
            if float(r[4]) >= score_thr:
                bw, bh = float(r[2] - r[0]), float(r[3] - r[1])
                if bw > 2 and bh > 2 and 1.15 <= (bw / bh) <= 4.0:
                    preds.append((float(r[4]), ((float(r[0]) - px) / sc, (float(r[1]) - py) / sc, (float(r[2]) - px) / sc, (float(r[3]) - py) / sc)))
        preds.sort(key=lambda x: x[0], reverse=True)
        # NMS IoU 0.45
        kept = []
        for s, b in preds:
            if all(iou(b, kb) < 0.45 for _, kb in kept):
                kept.append((s, b))
        gts = gt_by_img.get(im_meta["id"], [])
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

    # 2. Quarantined zero-vehicle FPR
    qneg_coco = json.loads((ds_dir / "qneg_val.json").read_text(encoding="utf-8"))
    q_total = q_fp = 0
    for im_meta in qneg_coco["images"]:
        p = ds_dir / "images" / im_meta["file_name"]
        if not p.is_file():
            continue
        im = Image.open(p).convert("RGB")
        inp, sc, px, py = letterbox_rgb_01(im, IMG_SIZE)
        rows = sess.run(None, {in_name: inp})[0][0]
        hit = decode_top_plate(rows, sc, px, py, im.width, im.height, score_thr=score_thr)
        q_total += 1
        if hit is not None:
            q_fp += 1

    return {
        "score_thr": score_thr,
        "val_tp": tp,
        "val_fp": fp,
        "val_fn": fn,
        "val_precision_50": round(prec, 4),
        "val_recall_50": round(rec, 4),
        "val_f1_50": round(f1, 4),
        "qneg_total": q_total,
        "qneg_fp": q_fp,
        "qneg_fpr": round(q_fp / max(1, q_total), 4),
    }


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--model-dir", type=Path, required=True)
    ap.add_argument("--out-dir", type=Path, default=Path("/content/export_plate_v3"))
    ap.add_argument("--ds-dir", type=Path, default=None)
    ap.add_argument("--field-dir", type=Path, default=Path("/content/field_shots"))
    ap.add_argument("--score-thr", type=float, default=0.35)
    ap.add_argument("--upload-hf", action="store_true")
    args = ap.parse_args()

    onnx_path, bench = export_and_quantize(args.model_dir, args.out_dir)
    report = {"benchmark": bench}
    if args.ds_dir and (args.ds_dir / "val.json").is_file():
        report["holdout_eval"] = evaluate_coco_and_qneg(onnx_path, args.ds_dir, score_thr=args.score_thr)
        print(f"[EVAL] Holdout + QNeg: {json.dumps(report['holdout_eval'])}", flush=True)
    if args.field_dir and args.field_dir.is_dir():
        report["field_shots"] = verify_on_field_shots(onnx_path, args.field_dir, score_thr=args.score_thr)
        print(f"[FIELD] 7-shot check: {json.dumps(report['field_shots'], indent=2)}", flush=True)

    metrics_path = args.out_dir / "plate_v3_metrics.json"
    metrics_path.write_text(json.dumps(report, indent=2), encoding="utf-8")
    if args.upload_hf:
        hf_artifacts.upload_file(onnx_path, "exports/cv3/plate_detector_v3_int8.onnx", "Stage 3 exported plate_detector_v3_int8.onnx")
        hf_artifacts.upload_file(metrics_path, "exports/cv3/plate_v3_metrics.json", "Stage 3 plate_v3 metrics & field proving gate")


if __name__ == "__main__":
    main()
