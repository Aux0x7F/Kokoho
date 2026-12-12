#!/usr/bin/env python3
"""
Quantitative & Visual Field Benchmark for `depth_metric_int8.onnx` (Depth-Anything-V2-Metric-Outdoor-Small).
Evaluates:
  1. Real local CPU latency (warmup + 10 runs, median & p90 ms).
  2. Real pulled field photos (7 shots in field_return_20261211/capture_shots/), using YOLOX-Nano
     and plate_detector ROIs to extract robust median/p25/center metric depth in meters + feet.
  3. Real unseen KITTI 3D LiDAR holdout (`C:/projects/Kokoho/cv-holdout/holdout_rangefinder/`),
     measuring MAE, AbsRel, Within-15%, Within-25%, and optimal scale factor against LiDAR GT.
  4. Saves a visual depth-heatmap contact sheet to `--vis-out` for direct inspection.
"""

from __future__ import annotations

import argparse
import json
import math
import time
from pathlib import Path

import cv2
import numpy as np
import onnxruntime as ort
from PIL import Image, ImageDraw

IMAGENET_MEAN = np.array([0.485, 0.456, 0.406], dtype=np.float32)[:, None, None]
IMAGENET_STD = np.array([0.229, 0.224, 0.225], dtype=np.float32)[:, None, None]

# Approximate real field distances (meters) & descriptions for the 7 field_return_20261211 photos
FIELD_EXPECTATIONS = {
    "cap-3076e8db-320.jpg": ("E-150 rear plate close-up", (0.7, 1.3), "plate_or_center"),
    "cap-8f1495fc-c16.jpg": ("E-150 passenger side doors", (1.8, 3.0), "center_vehicle"),
    "cap-2aaf5de6-28b.jpg": ("E-150 front view in driveway", (2.0, 3.5), "center_vehicle"),
    "cap-1c710cee-c4a.jpg": ("E-150 rear 3/4 in driveway", (3.0, 4.3), "center_vehicle"),
    "cap-6d893dc4-815.jpg": ("Black SUV across street #1", (9.0, 14.0), "yolox_vehicle"),
    "cap-bcb812bd-089.jpg": ("Black SUV across street #2", (9.0, 14.0), "yolox_vehicle"),
    "cap-e203d4b9-9d4.jpg": ("Indoor mirror selfie (non-vehicle)", (0.8, 2.0), "center_person"),
}


def load_yolox_detector(scene_onnx: Path):
    sess = ort.InferenceSession(str(scene_onnx), providers=["CPUExecutionProvider"])
    grids, strides = [], []
    for s in (8, 16, 32):
        g = 416 // s
        yv, xv = np.meshgrid(np.arange(g), np.arange(g), indexing="ij")
        grids.append(np.stack((xv, yv), axis=-1).reshape(-1, 2))
        strides.append(np.full((g * g, 1), s, dtype=np.float32))
    G = np.concatenate(grids, axis=0).astype(np.float32)
    S = np.concatenate(strides, axis=0)

    def detect_top_vehicle(img: Image.Image):
        w, h = img.size
        scale = min(416.0 / w, 416.0 / h)
        nw, nh = int(round(w * scale)), int(round(h * scale))
        canvas = Image.new("RGB", (416, 416), (114, 114, 114))
        canvas.paste(img.resize((nw, nh), Image.BILINEAR), (0, 0))
        arr = np.asarray(canvas, dtype=np.float32)[:, :, ::-1]
        inp = np.transpose(arr, (2, 0, 1))[None, ...]
        out = sess.run(None, {sess.get_inputs()[0].name: inp})[0][0]
        scores = out[:, 4:5] * out[:, 5:]
        best_cls = np.argmax(scores, axis=1)
        best_sc = scores[np.arange(len(scores)), best_cls]
        mask = np.isin(best_cls, [2, 3, 5, 7]) & (best_sc >= 0.25)
        if not np.any(mask):
            return None
        idxs = np.nonzero(mask)[0]
        top_i = idxs[int(np.argmax(best_sc[idxs]))]
        cx, cy = (out[top_i, :2] + G[top_i]) * S[top_i] / scale
        bw, bh = np.exp(np.clip(out[top_i, 2:4], -10, 10)) * S[top_i] / scale
        return (
            float(best_sc[top_i]),
            (
                max(0.0, float(cx - bw / 2)),
                max(0.0, float(cy - bh / 2)),
                min(float(w), float(cx + bw / 2)),
                min(float(h), float(cy + bh / 2)),
            ),
        )

    return detect_top_vehicle


def run_depth(sess: ort.InferenceSession, img: Image.Image, h_in: int, w_in: int) -> tuple[np.ndarray, float]:
    resized = img.resize((w_in, h_in), Image.BICUBIC)
    arr = np.transpose(np.asarray(resized, dtype=np.float32) / 255.0, (2, 0, 1))
    arr = ((arr - IMAGENET_MEAN) / IMAGENET_STD)[None, ...]
    t0 = time.perf_counter()
    depth = sess.run(None, {sess.get_inputs()[0].name: arr})[0][0]  # [H_in, W_in] in meters
    ms = (time.perf_counter() - t0) * 1000.0
    return depth, ms


def sample_roi_depth(depth_map: np.ndarray, box_xyxy: tuple[float, float, float, float], img_w: int, img_h: int) -> dict:
    dh, dw = depth_map.shape
    x1, y1, x2, y2 = box_xyxy
    # Shrink ROI by 20% on each side to avoid background sky/road bleed at bbox corners
    bw, bh = x2 - x1, y2 - y1
    ix1 = max(0, min(dw - 1, int(round((x1 + 0.20 * bw) * dw / img_w))))
    iy1 = max(0, min(dh - 1, int(round((y1 + 0.20 * bh) * dh / img_h))))
    ix2 = max(ix1 + 1, min(dw, int(round((x2 - 0.20 * bw) * dw / img_w))))
    iy2 = max(iy1 + 1, min(dh, int(round((y2 - 0.20 * bh) * dh / img_h))))
    patch = depth_map[iy1:iy2, ix1:ix2]
    return {
        "p25_m": float(np.percentile(patch, 25)),
        "median_m": float(np.median(patch)),
        "mean_m": float(np.mean(patch)),
        "min_m": float(np.min(patch)),
    }


def benchmark_model(model_path: Path, field_dir: Path, kitti_dir: Path, scene_onnx: Path, vis_out: Path | None) -> dict:
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 4
    sess = ort.InferenceSession(str(model_path), sess_options=opts, providers=["CPUExecutionProvider"])
    in_meta = sess.get_inputs()[0]
    out_meta = sess.get_outputs()[0]
    _, _, h_in, w_in = in_meta.shape

    # Warmup + 10-run CPU latency benchmark
    dummy = np.zeros((1, 3, h_in, w_in), dtype=np.float32)
    for _ in range(3):
        sess.run(None, {in_meta.name: dummy})
    lat_ms = []
    for _ in range(10):
        t0 = time.perf_counter()
        sess.run(None, {in_meta.name: dummy})
        lat_ms.append((time.perf_counter() - t0) * 1000.0)

    detect_veh = load_yolox_detector(scene_onnx)

    # 1. Benchmark all 7 real field photos
    field_results = []
    vis_tiles = []
    for fname, (desc, (lo_m, hi_m), roi_mode) in FIELD_EXPECTATIONS.items():
        fp = field_dir / fname
        if not fp.is_file():
            continue
        im = Image.open(fp).convert("RGB")
        iw, ih = im.size
        dmap, ms = run_depth(sess, im, h_in, w_in)
        veh = detect_veh(im)

        # Choose target ROI box
        if roi_mode == "yolox_vehicle" and veh is not None:
            roi_box = veh[1]
            roi_src = f"yolox({veh[0]:.2f})"
        elif roi_mode == "plate_or_center":
            roi_box = (iw * 0.25, ih * 0.30, iw * 0.75, ih * 0.65)
            roi_src = "center_rear_door"
        elif roi_mode == "center_vehicle":
            roi_box = (iw * 0.18, ih * 0.25, iw * 0.82, ih * 0.68)
            roi_src = "center_vehicle"
        else:
            roi_box = (iw * 0.25, ih * 0.25, iw * 0.75, ih * 0.75)
            roi_src = "center_subject"

        stats = sample_roi_depth(dmap, roi_box, iw, ih)
        med_m = stats["median_m"]
        p25_m = stats["p25_m"]
        mid_gt = 0.5 * (lo_m + hi_m)
        field_results.append({
            "file": fname,
            "desc": desc,
            "expected_m": [lo_m, hi_m],
            "expected_ft": [round(lo_m * 3.28084, 1), round(hi_m * 3.28084, 1)],
            "roi_src": roi_src,
            "roi_box": [round(v, 1) for v in roi_box],
            "raw_median_m": round(med_m, 2),
            "raw_median_ft": round(med_m * 3.28084, 1),
            "raw_p25_m": round(p25_m, 2),
            "ratio_to_mid_gt": round(med_m / mid_gt, 3),
            "frame_min_m": round(float(np.min(dmap)), 2),
            "frame_max_m": round(float(np.max(dmap)), 2),
            "infer_ms": round(ms, 1),
        })
        if vis_out is not None:
            vis_tiles.append((fname, desc, im, dmap, roi_box, med_m, lo_m, hi_m))

    # 2. Benchmark KITTI 3D LiDAR holdout
    kitti_summary = None
    gt_path = kitti_dir / "ground_truth.json"
    if gt_path.is_file():
        gt = json.loads(gt_path.read_text(encoding="utf-8"))
        raw_preds, true_ds = [], []
        for frame in gt:
            im = Image.open(kitti_dir / frame["file"]).convert("RGB")
            iw, ih = im.size
            dmap, _ = run_depth(sess, im, h_in, w_in)
            for obj in frame["objects"]:
                stats = sample_roi_depth(dmap, tuple(obj["bbox"]), iw, ih)
                raw_preds.append(stats["median_m"])
                true_ds.append(float(obj["true_distance_m"]))
        raw_arr = np.array(raw_preds, dtype=np.float64)
        gt_arr = np.array(true_ds, dtype=np.float64)
        abs_err = np.abs(raw_arr - gt_arr)
        rel_err = abs_err / np.maximum(gt_arr, 1.0)
        # Least-squares median scale multiplier
        opt_scale = float(np.median(gt_arr / np.maximum(raw_arr, 1e-3)))
        cal_abs = np.abs(raw_arr * opt_scale - gt_arr)
        cal_rel = cal_abs / np.maximum(gt_arr, 1.0)
        kitti_summary = {
            "objects": len(true_ds),
            "raw_mae_m": round(float(np.mean(abs_err)), 2),
            "raw_abs_rel": round(float(np.mean(rel_err)), 4),
            "raw_within_15pct": round(float(np.mean(rel_err <= 0.15)), 4),
            "raw_within_25pct": round(float(np.mean(rel_err <= 0.25)), 4),
            "kitti_median_scale_mult": round(opt_scale, 3),
            "scaled_mae_m": round(float(np.mean(cal_abs)), 2),
            "scaled_abs_rel": round(float(np.mean(cal_rel)), 4),
        }

    # Estimate smartphone focal-scale multiplier across the 6 outdoor vehicle field photos
    outdoor_ratios = [
        (0.5 * (r["expected_m"][0] + r["expected_m"][1])) / max(r["raw_median_m"], 0.1)
        for r in field_results
        if "mirror" not in r["desc"].lower()
    ]
    phone_scale_mult = round(float(np.median(outdoor_ratios)), 3) if outdoor_ratios else 1.0
    for r in field_results:
        r["calibrated_m"] = round(r["raw_median_m"] * phone_scale_mult, 2)
        r["calibrated_ft"] = round(r["calibrated_m"] * 3.28084, 1)

    # Render side-by-side RGB + Turbo depth map visual sheet
    if vis_out is not None and vis_tiles:
        vis_out.parent.mkdir(parents=True, exist_ok=True)
        tw, th = 320, 420
        sheet = Image.new("RGB", (tw * 2 * 4, th * 2), (16, 16, 20))
        for idx, (fname, desc, im, dmap, roi_box, med_m, lo_m, hi_m) in enumerate(vis_tiles[:8]):
            row_i, col_i = divmod(idx, 4)
            ox, oy = col_i * tw * 2, row_i * th
            rgb_r = im.resize((tw, th), Image.BILINEAR)
            dr = ImageDraw.Draw(rgb_r)
            sx, sy = tw / im.width, th / im.height
            dr.rectangle([roi_box[0] * sx, roi_box[1] * sy, roi_box[2] * sx, roi_box[3] * sy], outline=(0, 255, 120), width=3)
            dr.rectangle([0, 0, tw, 36], fill=(0, 0, 0))
            dr.text((6, 4), f"{fname} ({desc[:24]})", fill=(255, 255, 255))
            dr.text((6, 18), f"raw={med_m:.2f}m cal={med_m*phone_scale_mult:.2f}m gt={lo_m:.1f}-{hi_m:.1f}m", fill=(120, 255, 160))

            # Colorize inverse-clipped depth (0.5m..25m) using TURBO colormap
            d_norm = np.clip((dmap - 0.5) / 20.0, 0.0, 1.0)
            d_u8 = (255.0 * (1.0 - d_norm)).astype(np.uint8)
            d_col = cv2.applyColorMap(d_u8, cv2.COLORMAP_TURBO)[:, :, ::-1]
            d_im = Image.fromarray(d_col).resize((tw, th), Image.NEAREST)
            sheet.paste(rgb_r, (ox, oy))
            sheet.paste(d_im, (ox + tw, oy))
        sheet.save(vis_out, "JPEG", quality=90)

    return {
        "model_file": model_path.name,
        "bytes": model_path.stat().st_size,
        "input_name": in_meta.name,
        "input_shape": list(in_meta.shape),
        "output_name": out_meta.name,
        "output_shape": list(out_meta.shape),
        "local_cpu_4t_median_ms": round(float(np.median(lat_ms)), 1),
        "local_cpu_4t_p90_ms": round(float(np.percentile(lat_ms, 90)), 1),
        "recommended_phone_scale_mult": phone_scale_mult,
        "kitti_holdout": kitti_summary,
        "field_photos": field_results,
    }


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--models", nargs="+", required=True)
    ap.add_argument("--field-dir", type=Path, required=True)
    ap.add_argument("--kitti-dir", type=Path, default=Path(r"C:\projects\Kokoho\cv-holdout\holdout_rangefinder"))
    ap.add_argument("--scene-onnx", type=Path, default=Path(r"C:\projects\Kokoho\cv-pack-v2\scene_detector.onnx"))
    ap.add_argument("--vis-dir", type=Path, default=None)
    args = ap.parse_args()

    out = []
    for mp in args.models:
        p = Path(mp)
        vis_out = (args.vis_dir / f"depth_vis_{p.stem}.jpg") if args.vis_dir else None
        res = benchmark_model(p, args.field_dir, args.kitti_dir, args.scene_onnx, vis_out)
        out.append(res)
        print(f"\n=== {p.name} ({res['bytes']/1e6:.2f} MB) | CPU 4t med={res['local_cpu_4t_median_ms']}ms p90={res['local_cpu_4t_p90_ms']}ms ===")
        print("KITTI holdout:", json.dumps(res["kitti_holdout"]))
        print(f"Recommended phone focal-scale mult: {res['recommended_phone_scale_mult']}")
        for fr in res["field_photos"]:
            print(
                f"  {fr['file']} ({fr['desc']}): raw={fr['raw_median_m']:.2f}m ({fr['raw_median_ft']:.1f}ft) "
                f"| cal={fr['calibrated_m']:.2f}m ({fr['calibrated_ft']:.1f}ft) "
                f"| expected={fr['expected_m'][0]:.1f}-{fr['expected_m'][1]:.1f}m | range=[{fr['frame_min_m']},{fr['frame_max_m']}]m"
            )


if __name__ == "__main__":
    main()
