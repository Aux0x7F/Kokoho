#!/usr/bin/env python3
"""
Assemble and verify the complete Kokoho `1.6.0-cv3` offline CV model pack.

Emits the exact `models` manifest schema consumed by Android `CaptureCvAnalyzer.downloadPack`:
  - Verifies every ONNX file loads cleanly in local ONNX Runtime CPU.
  - Computes exact SHA-256 digests and byte sizes.
  - Embeds zero-stretch center-crop-to-fill metric depth calibration (`cal_a=0.0323, cal_b=1.993, ref_hfov_deg=55.0`).
  - Writes `cv-pack-v3/manifest.json`.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import urllib.request
from pathlib import Path

import onnxruntime as ort

PACK_VERSION = "1.6.0-cv3"
STAGING_CV_BASE = "https://kokoho-next.tucsoncommunity.online/v1/models/cv-pack"

CARRYOVER_FILES = [
    "scene_detector.onnx",
    "plate_ocr.onnx",
    "plate_ocr_config.json",
    "rangefinder_int8.onnx",
    "face_detector_yunet.onnx",
    "face_periocular_int8.onnx",
]

REQUIRED_CV3_FILES = [
    "plate_detector_v3_int8.onnx",
    "vehicle_mmr_v3_int8.onnx",
    "depth_metric_int8.onnx",
    "vehicle_classes.txt",
    "vehicle_makes.txt",
    "vehicle_body_types.txt",
]


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def ensure_carryover(pack_dir: Path, fallback_dirs: list[Path]) -> None:
    for fn in CARRYOVER_FILES:
        dst = pack_dir / fn
        if dst.is_file() and dst.stat().st_size > 100:
            continue
        copied = False
        for d in fallback_dirs:
            cand = d / fn
            if cand.is_file() and cand.stat().st_size > 100:
                shutil.copy2(cand, dst)
                print(f"[PACK] Copied carryover {fn} <- {cand}")
                copied = True
                break
        if not copied:
            url = f"{STAGING_CV_BASE}/{fn}"
            print(f"[PACK] Downloading carryover {fn} <- {url}")
            req = urllib.request.Request(url, headers={"User-Agent": "KokohoPackAssembler/3.0"})
            with urllib.request.urlopen(req, timeout=120) as r:
                dst.write_bytes(r.read())


def verify_onnx_load(p: Path) -> dict:
    sess = ort.InferenceSession(str(p), providers=["CPUExecutionProvider"])
    ins = [{"name": i.name, "shape": [str(x) for x in i.shape], "type": i.type} for i in sess.get_inputs()]
    outs = [{"name": o.name, "shape": [str(x) for x in o.shape], "type": o.type} for o in sess.get_outputs()]
    return {"inputs": ins, "outputs": outs}


def file_meta(pack_dir: Path, fn: str) -> dict:
    fp = pack_dir / fn
    return {"file": fn, "bytes": fp.stat().st_size, "sha256": sha256_file(fp)}


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--pack-dir", type=Path, default=Path(r"C:\projects\Kokoho\cv-pack-v3"))
    ap.add_argument("--fallback-dir", type=Path, action="append", default=[Path(r"C:\projects\Kokoho\cv-pack-v2"), Path(r"C:\projects\Kokoho\cv-pack")])
    args = ap.parse_args()

    pack_dir = args.pack_dir
    pack_dir.mkdir(parents=True, exist_ok=True)
    ensure_carryover(pack_dir, args.fallback_dir)

    all_files = REQUIRED_CV3_FILES + CARRYOVER_FILES
    missing = [f for f in all_files if not (pack_dir / f).is_file()]
    if missing:
        raise FileNotFoundError(f"Missing required CV3 pack files in {pack_dir}: {missing}")

    total_bytes = 0
    for fn in all_files:
        fp = pack_dir / fn
        total_bytes += fp.stat().st_size
        if fn.endswith(".onnx"):
            meta = verify_onnx_load(fp)
            print(f"[VERIFY] OK {fn} ({fp.stat().st_size/1e6:.2f} MB) inputs={[i['name'] for i in meta['inputs']]} outputs={[o['name'] for o in meta['outputs']]}")
        else:
            print(f"[VERIFY] OK {fn} ({fp.stat().st_size} bytes)")

    manifest = {
        "pack_version": PACK_VERSION,
        "version": PACK_VERSION,
        "license": "100% Permissive FOSS (Apache-2.0 / MIT / CC-BY-4.0)",
        "total_bytes": total_bytes,
        "models": {
            "scene_detector": {
                **file_meta(pack_dir, "scene_detector.onnx"),
                "license": "Apache-2.0 (Megvii YOLOX-Nano)",
            },
            "plate_detector": {
                **file_meta(pack_dir, "plate_detector_v3_int8.onnx"),
                "license": "Apache-2.0 (D-FINE Nano, 3-Gate Quarantined Hard-Negative)",
            },
            "plate_ocr": {
                **file_meta(pack_dir, "plate_ocr.onnx"),
                "config_file": "plate_ocr_config.json",
                "config_sha256": sha256_file(pack_dir / "plate_ocr_config.json"),
                "license": "MIT (fast-plate-ocr)",
            },
            "vehicle_mmr": {
                **file_meta(pack_dir, "vehicle_mmr_v3_int8.onnx"),
                "classes_file": "vehicle_classes.txt",
                "classes_sha256": sha256_file(pack_dir / "vehicle_classes.txt"),
                "makes_file": "vehicle_makes.txt",
                "makes_sha256": sha256_file(pack_dir / "vehicle_makes.txt"),
                "body_types_file": "vehicle_body_types.txt",
                "body_types_sha256": sha256_file(pack_dir / "vehicle_body_types.txt"),
                "license": "Apache-2.0 (timm EfficientNet-B1 + VMMRdb/Unit293/Stanford + NOT_A_VEHICLE)",
            },
            "rangefinder": {
                **file_meta(pack_dir, "rangefinder_int8.onnx"),
                "license": "Apache-2.0",
            },
            "depth_metric": {
                **file_meta(pack_dir, "depth_metric_int8.onnx"),
                "ref_hfov_deg": 55.0,
                "cal_a": 0.0323,
                "cal_b": 1.993,
                "crop_mode": "center_crop_fill",
                "license": "Apache-2.0 (Depth-Anything-V2-Metric-Outdoor-Small)",
            },
            "face_detector": {
                **file_meta(pack_dir, "face_detector_yunet.onnx"),
                "license": "MIT (OpenCV YuNet)",
            },
            "face_periocular": {
                **file_meta(pack_dir, "face_periocular_int8.onnx"),
                "license": "Apache-2.0",
            },
        },
    }
    manifest_path = pack_dir / "manifest.json"
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"[PACK] Wrote {manifest_path} ({len(all_files)} files, {total_bytes/1e6:.2f} MB total)")


if __name__ == "__main__":
    main()
