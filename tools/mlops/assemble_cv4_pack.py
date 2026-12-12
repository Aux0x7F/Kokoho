#!/usr/bin/env python3
r"""
Assemble and verify the complete Kokoho `1.6.0-cv4` offline CV model pack.

Preserves `C:\projects\Kokoho\cv-pack-v3` 100% untouched!
Writes strictly into `C:\projects\Kokoho\cv-pack-v4\`, verifies every ONNX graph and
FP16 prototype bank loads cleanly in local ONNX Runtime CPU, and emits `manifest.json`
matching Android `CaptureCvAnalyzer.downloadPack`.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import shutil
from pathlib import Path

import onnxruntime as ort
from proto_bank import read_prototype_bank

PACK_VERSION = "1.6.0-cv4"

CARRYOVER_V3_FILES = [
    "plate_detector_v3_int8.onnx",
    "plate_ocr.onnx",
    "plate_ocr_config.json",
    "depth_metric_int8.onnx",
    "rangefinder_int8.onnx",
    "face_detector_yunet.onnx",
    "face_periocular_int8.onnx",
]


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def file_meta(pack_dir: Path, fn: str) -> dict:
    fp = pack_dir / fn
    return {"file": fn, "bytes": fp.stat().st_size, "sha256": sha256_file(fp)}


def verify_onnx(p: Path) -> None:
    sess = ort.InferenceSession(str(p), providers=["CPUExecutionProvider"])
    ins = [i.name for i in sess.get_inputs()]
    outs = [o.name for o in sess.get_outputs()]
    print(f"[VERIFY] OK {p.name} ({p.stat().st_size/1e6:.2f} MB) inputs={ins} outputs={outs}")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--pack-dir", type=Path, default=Path(r"C:\projects\Kokoho\cv-pack-v4"))
    ap.add_argument("--v3-dir", type=Path, default=Path(r"C:\projects\Kokoho\cv-pack-v3"))
    args = ap.parse_args()

    pack_dir = args.pack_dir
    pack_dir.mkdir(parents=True, exist_ok=True)

    # Copy proven v3 carryover files (never mutating v3-dir!)
    for fn in CARRYOVER_V3_FILES:
        dst = pack_dir / fn
        if not dst.is_file():
            src = args.v3_dir / fn
            if not src.is_file():
                raise FileNotFoundError(f"Missing carryover v3 file {src}")
            shutil.copy2(src, dst)

    # Automatic fallback safety: if any v4 model is absent (e.g. held back on proving gate), keep v3 equivalent
    use_scene_v4 = (pack_dir / "scene_detector_v4_int8.onnx").is_file()
    if not use_scene_v4 and not (pack_dir / "scene_detector.onnx").is_file():
        shutil.copy2(args.v3_dir / "scene_detector.onnx", pack_dir / "scene_detector.onnx")

    use_ground_v4 = (pack_dir / "ground_vmmr_v4_int8.onnx").is_file() and (pack_dir / "ground_prototypes_v4.fp16").is_file()
    if not use_ground_v4:
        for fn in ("vehicle_mmr_v3_int8.onnx", "vehicle_classes.txt", "vehicle_makes.txt", "vehicle_body_types.txt"):
            if not (pack_dir / fn).is_file():
                shutil.copy2(args.v3_dir / fn, pack_dir / fn)

    use_air_v4 = (pack_dir / "aircraft_v4_int8.onnx").is_file() and (pack_dir / "aircraft_prototypes_v4.fp16").is_file()

    models: dict[str, dict] = {}
    all_files: list[str] = []

    if use_scene_v4:
        models["scene_detector"] = {
            **file_meta(pack_dir, "scene_detector_v4_int8.onnx"),
            "classes": ["VEHICLE", "TACTICAL_APC", "AIRCRAFT", "HELICOPTER", "DRONE", "PERSON"],
            "license": "Apache-2.0 (D-FINE Nano 6-class Scene + APC + Heli + Drone)",
        }
        all_files.append("scene_detector_v4_int8.onnx")
    else:
        models["scene_detector"] = {
            **file_meta(pack_dir, "scene_detector.onnx"),
            "license": "Apache-2.0 (Megvii YOLOX-Nano v3 carryover)",
        }
        all_files.append("scene_detector.onnx")

    models["plate_detector"] = {
        **file_meta(pack_dir, "plate_detector_v3_int8.onnx"),
        "license": "Apache-2.0 (D-FINE Nano 3-Gate Hard-Negative)",
    }
    models["plate_ocr"] = {
        **file_meta(pack_dir, "plate_ocr.onnx"),
        "config_file": "plate_ocr_config.json",
        "config_sha256": sha256_file(pack_dir / "plate_ocr_config.json"),
        "license": "MIT (fast-plate-ocr)",
    }
    all_files += ["plate_detector_v3_int8.onnx", "plate_ocr.onnx", "plate_ocr_config.json"]

    if use_ground_v4:
        p_arr = read_prototype_bank(pack_dir / "ground_prototypes_v4.fp16")
        print(f"[VERIFY] OK ground_prototypes_v4.fp16 shape={p_arr.shape}")
        g_metrics = {}
        if (pack_dir / "ground_v4_metrics.json").is_file():
            g_metrics = json.loads((pack_dir / "ground_v4_metrics.json").read_text(encoding="utf-8")).get("calibration", {})
        models["vehicle_mmr"] = {
            **file_meta(pack_dir, "ground_vmmr_v4_int8.onnx"),
            "prototypes_file": "ground_prototypes_v4.fp16",
            "prototypes_sha256": sha256_file(pack_dir / "ground_prototypes_v4.fp16"),
            "classes_file": "ground_classes_v4.txt",
            "classes_sha256": sha256_file(pack_dir / "ground_classes_v4.txt"),
            "makes_file": "ground_makes_v4.txt",
            "makes_sha256": sha256_file(pack_dir / "ground_makes_v4.txt"),
            "body_types_file": "ground_body_types_v4.txt",
            "body_types_sha256": sha256_file(pack_dir / "ground_body_types_v4.txt"),
            "min_cosine": float(g_metrics.get("min_cosine", 0.58)),
            "min_margin": float(g_metrics.get("min_margin", 0.03)),
            "max_bg_prob": 0.35,
            "license": "Apache-2.0 (EfficientNetV2-S Sub-center ArcFace + Uncapped VMMR + US APCs/Military)",
        }
        all_files += [
            "ground_vmmr_v4_int8.onnx", "ground_prototypes_v4.fp16",
            "ground_classes_v4.txt", "ground_makes_v4.txt", "ground_body_types_v4.txt",
        ]
    else:
        models["vehicle_mmr"] = {
            **file_meta(pack_dir, "vehicle_mmr_v3_int8.onnx"),
            "classes_file": "vehicle_classes.txt",
            "classes_sha256": sha256_file(pack_dir / "vehicle_classes.txt"),
            "makes_file": "vehicle_makes.txt",
            "makes_sha256": sha256_file(pack_dir / "vehicle_makes.txt"),
            "body_types_file": "vehicle_body_types.txt",
            "body_types_sha256": sha256_file(pack_dir / "vehicle_body_types.txt"),
            "license": "Apache-2.0 (v3 fallback)",
        }
        all_files += ["vehicle_mmr_v3_int8.onnx", "vehicle_classes.txt", "vehicle_makes.txt", "vehicle_body_types.txt"]

    if use_air_v4:
        a_arr = read_prototype_bank(pack_dir / "aircraft_prototypes_v4.fp16")
        print(f"[VERIFY] OK aircraft_prototypes_v4.fp16 shape={a_arr.shape}")
        a_metrics = {}
        if (pack_dir / "aircraft_v4_metrics.json").is_file():
            a_metrics = json.loads((pack_dir / "aircraft_v4_metrics.json").read_text(encoding="utf-8")).get("calibration", {})
        if (pack_dir / "aircraft_manufacturers_v4.txt").is_file() and not (pack_dir / "aircraft_mfrs_v4.txt").is_file():
            shutil.copy2(pack_dir / "aircraft_manufacturers_v4.txt", pack_dir / "aircraft_mfrs_v4.txt")
        air_entry = {
            **file_meta(pack_dir, "aircraft_v4_int8.onnx"),
            "prototypes_file": "aircraft_prototypes_v4.fp16",
            "prototypes_sha256": sha256_file(pack_dir / "aircraft_prototypes_v4.fp16"),
            "classes_file": "aircraft_classes_v4.txt",
            "classes_sha256": sha256_file(pack_dir / "aircraft_classes_v4.txt"),
            "min_cosine": float(a_metrics.get("min_cosine", 0.38)),
            "min_margin": float(a_metrics.get("min_margin", 0.05)),
            "max_bg_prob": 0.35,
            "license": "Apache-2.0 (EfficientNetV2-B3 Sub-center ArcFace + DCSkyCam/MADD/Wikimedia)",
        }
        all_files += ["aircraft_v4_int8.onnx", "aircraft_prototypes_v4.fp16", "aircraft_classes_v4.txt"]
        if (pack_dir / "aircraft_types_v4.txt").is_file():
            air_entry["airframe_types_file"] = "aircraft_types_v4.txt"
            air_entry["airframe_types_sha256"] = sha256_file(pack_dir / "aircraft_types_v4.txt")
            all_files.append("aircraft_types_v4.txt")
        if (pack_dir / "aircraft_mfrs_v4.txt").is_file():
            air_entry["manufacturers_file"] = "aircraft_mfrs_v4.txt"
            air_entry["manufacturers_sha256"] = sha256_file(pack_dir / "aircraft_mfrs_v4.txt")
            all_files.append("aircraft_mfrs_v4.txt")
        models["aircraft_v4"] = air_entry

    models["rangefinder"] = {
        **file_meta(pack_dir, "rangefinder_int8.onnx"),
        "license": "Apache-2.0",
    }
    models["depth_metric"] = {
        **file_meta(pack_dir, "depth_metric_int8.onnx"),
        "ref_hfov_deg": 55.0,
        "cal_a": 0.0323,
        "cal_b": 1.993,
        "crop_mode": "center_crop_fill",
        "license": "Apache-2.0 (Depth-Anything-V2-Metric-Outdoor-Small)",
    }
    models["face_detector"] = {
        **file_meta(pack_dir, "face_detector_yunet.onnx"),
        "license": "MIT (OpenCV YuNet)",
    }
    models["face_periocular"] = {
        **file_meta(pack_dir, "face_periocular_int8.onnx"),
        "license": "Apache-2.0",
    }
    all_files += ["rangefinder_int8.onnx", "depth_metric_int8.onnx", "face_detector_yunet.onnx", "face_periocular_int8.onnx"]

    total_bytes = 0
    for fn in all_files:
        fp = pack_dir / fn
        total_bytes += fp.stat().st_size
        if fn.endswith(".onnx"):
            verify_onnx(fp)

    manifest = {
        "pack_version": PACK_VERSION,
        "version": PACK_VERSION,
        "license": "Permissive FOSS (Apache-2.0 / MIT / CC-BY-4.0 / PD-USGov)",
        "total_bytes": total_bytes,
        "models": models,
    }
    mp = pack_dir / "manifest.json"
    mp.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"[PACK-V4] Wrote {mp} ({len(all_files)} files, {total_bytes/1e6:.2f} MB total)")


if __name__ == "__main__":
    main()
