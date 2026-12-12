#!/usr/bin/env python3
"""
Kokoho MLOps - Plate Detector Stage 1: Quarantined Zero-Poisoning COCO Dataset Builder.

Builds the 3-Gate Anti-Poisoning license-plate dataset ONCE, saves standard COCO JSON
(`train.json`, `val.json`, `qneg_val.json`) plus the 64-tile visual audit contact sheet,
and uploads the verified dataset tarball to the private HF repo `Aux-0x7F/kokoho-cv3-artifacts`.

Strict 3-Gate Anti-Poisoning Quarantine:
  - Gate 1A: Exhaustive COCO 2017 zero-vehicle images (0 car/truck/bus/motorcycle/train annotations).
  - Gate 1B: Tight Open Images V7 distractor crops (TrafficSign, Billboard, MobilePhone, Poster,
             StopSign, Mirror, Book) verified at strictly 0.0 IoU with all vehicle/plate boxes.
  - Gate 2:  Independent Apache-2.0 Megvii YOLOX-Nano vehicle veto (reject any candidate with
             vehicle score >= 0.15) + baseline MIT plate_detector hard-negative ranking.
  - Gate 3:  Exports 64-tile `hn_audit_contact_sheet.jpg` + `hn_audit_report.json` for audit.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import csv
import io
import json
import os
import random
import shutil
import subprocess
import sys
import tarfile
import time
import urllib.request
import zipfile
from collections import Counter, defaultdict
from pathlib import Path

import hf_artifacts

YOLOX_NANO_URL = "https://github.com/Megvii-BaseDetection/YOLOX/releases/download/0.1.1rc0/yolox_nano.onnx"
COCO_VAL_ZIP_URL = "http://images.cocodataset.org/zips/val2017.zip"
COCO_ANN_ZIP_URL = "http://images.cocodataset.org/annotations/annotations_trainval2017.zip"
OI_VAL_BOXES_URL = "https://storage.googleapis.com/openimages/v5/validation-annotations-bbox.csv"
OI_TEST_BOXES_URL = "https://storage.googleapis.com/openimages/v5/test-annotations-bbox.csv"
OI_TRAIN_BOXES_URL = "https://storage.googleapis.com/openimages/v6/oidv6-train-annotations-bbox.csv"
OI_S3_BASE = "https://open-images-dataset.s3.amazonaws.com"

COCO_FORBIDDEN_CAT_IDS = {3, 4, 6, 7, 8}
YOLOX_VEHICLE_CLASS_IDS = {2, 3, 5, 7}
OI_PLATE_MID = "/m/01jfm_"
OI_FORBIDDEN_VEHICLE_MIDS = {
    "/m/01jfm_", "/m/0k4j", "/m/07r04", "/m/01bjv", "/m/04_sv",
    "/m/0h2r6", "/m/07yv9", "/m/01prls", "/m/012n7d", "/m/01lcw4", "/m/0pg52",
}
OI_DISTRACTOR_MIDS = {
    "/m/01mqdt": "TrafficSign",
    "/m/01knjb": "Billboard",
    "/m/050k8": "MobilePhone",
    "/m/01n5jq": "Poster",
    "/m/02pv19": "StopSign",
    "/m/054_l": "Mirror",
    "/m/0bt_c3": "Book",
}


def ensure_deps() -> None:
    import torch
    ort_pkg = "onnxruntime-gpu" if torch.cuda.is_available() else "onnxruntime"
    needed = []
    for pkg, mod in [
        (ort_pkg, "onnxruntime"),
        ("Pillow", "PIL"),
        ("numpy", "numpy"),
        ("datasets", "datasets"),
        ("huggingface_hub", "huggingface_hub"),
        ("open-image-models", "open_image_models"),
    ]:
        try:
            m = __import__(mod)
            if mod == "onnxruntime" and ort_pkg == "onnxruntime-gpu":
                if "CUDAExecutionProvider" not in m.get_available_providers():
                    needed.append(pkg)
        except Exception:
            needed.append(pkg)
    if needed:
        print(f"[STAGE1] Installing deps: {needed}", flush=True)
        subprocess.check_call([sys.executable, "-m", "pip", "install", "-q", *needed])


def download_file(url: str, dst: Path, desc: str = "") -> Path:
    dst.parent.mkdir(parents=True, exist_ok=True)
    if dst.is_file() and dst.stat().st_size > 1024:
        return dst
    tmp = dst.with_suffix(dst.suffix + ".part")
    print(f"[DL] {desc or dst.name} <- {url}", flush=True)
    req = urllib.request.Request(url, headers={"User-Agent": "KokohoMLOps/3.0"})
    with urllib.request.urlopen(req, timeout=120) as r, tmp.open("wb") as out:
        while True:
            buf = r.read(1 << 20)
            if not buf:
                break
            out.write(buf)
    tmp.replace(dst)
    return dst


def fetch_baseline_plate_onnx(dst: Path) -> Path:
    dst.parent.mkdir(parents=True, exist_ok=True)
    if dst.is_file() and dst.stat().st_size > 100_000:
        return dst
    try:
        from open_image_models import create_detector
        det = create_detector("yolo-v9-t-384-license-plate-end2end")
    except Exception:
        from open_image_models import LicensePlateDetector
        det = LicensePlateDetector(detection_model="yolo-v9-t-384-license-plate-end2end")
    for obj in (det, getattr(det, "model", None), getattr(det, "_model", None)):
        if obj is None:
            continue
        for attr in ("model_path", "_model_path", "onnx_path"):
            v = getattr(obj, attr, None)
            if v and Path(str(v)).is_file():
                shutil.copy2(str(v), dst)
                return dst
    for root in (Path.home() / ".cache", Path("/root/.cache")):
        if root.exists():
            hits = list(root.rglob("*yolo-v9-t-384*plate*.onnx"))
            if hits:
                shutil.copy2(hits[0], dst)
                return dst
    raise FileNotFoundError("Could not locate open-image-models baseline plate detector ONNX")


def _ort_providers() -> list[str]:
    import onnxruntime as ort
    avail = ort.get_available_providers()
    return ["CUDAExecutionProvider", "CPUExecutionProvider"] if "CUDAExecutionProvider" in avail else ["CPUExecutionProvider"]


class YoloxVehicleVeto:
    def __init__(self, onnx_path: Path):
        import numpy as np
        import onnxruntime as ort
        self.sess = ort.InferenceSession(str(onnx_path), providers=_ort_providers())
        self.in_name = self.sess.get_inputs()[0].name
        grids, strides = [], []
        for s in (8, 16, 32):
            g = 416 // s
            yv, xv = np.meshgrid(np.arange(g), np.arange(g), indexing="ij")
            grids.append(np.stack((xv, yv), axis=-1).reshape(-1, 2))
            strides.append(np.full((g * g, 1), s, dtype=np.float32))
        self.grids = np.concatenate(grids, axis=0).astype(np.float32)
        self.strides = np.concatenate(strides, axis=0)

    def max_vehicle_score(self, img) -> float:
        import numpy as np
        from PIL import Image
        w, h = img.size
        scale = min(416.0 / max(w, 1), 416.0 / max(h, 1))
        nw, nh = max(1, int(round(w * scale))), max(1, int(round(h * scale)))
        canvas = Image.new("RGB", (416, 416), (114, 114, 114))
        canvas.paste(img.resize((nw, nh), Image.BILINEAR), (0, 0))
        arr = np.asarray(canvas, dtype=np.float32)[:, :, ::-1]
        inp = np.transpose(arr, (2, 0, 1))[None, ...]
        out = self.sess.run(None, {self.in_name: inp})[0][0]
        obj = out[:, 4:5]
        veh = obj * out[:, [5 + c for c in sorted(YOLOX_VEHICLE_CLASS_IDS)]]
        return float(veh.max()) if veh.size else 0.0


class BaselinePlateMiner:
    def __init__(self, onnx_path: Path):
        import onnxruntime as ort
        self.sess = ort.InferenceSession(str(onnx_path), providers=_ort_providers())
        self.in_name = self.sess.get_inputs()[0].name

    def top_fp(self, img, conf_thr: float = 0.20):
        import numpy as np
        from PIL import Image
        w, h = img.size
        scale = min(384.0 / max(w, 1), 384.0 / max(h, 1))
        nw, nh = max(1, int(round(w * scale))), max(1, int(round(h * scale)))
        px, py = (384 - nw) // 2, (384 - nh) // 2
        canvas = Image.new("RGB", (384, 384), (114, 114, 114))
        canvas.paste(img.resize((nw, nh), Image.BILINEAR), (px, py))
        inp = (np.transpose(np.asarray(canvas, dtype=np.float32), (2, 0, 1)) / 255.0)[None, ...]
        raw = self.sess.run(None, {self.in_name: inp})[0]
        best_sc = 0.0
        best_box = None
        arr = np.asarray(raw, dtype=np.float32)
        rows = arr.reshape(-1, arr.shape[-1]) if arr.ndim >= 2 else np.zeros((0, 7), dtype=np.float32)
        for row in rows:
            if row.shape[0] >= 7:
                sc, x1, y1, x2, y2 = float(row[6]), float(row[1]), float(row[2]), float(row[3]), float(row[4])
            elif row.shape[0] >= 5:
                sc, x1, y1, x2, y2 = float(row[4]), float(row[0]), float(row[1]), float(row[2]), float(row[3])
            else:
                continue
            if sc >= conf_thr and sc > best_sc and (x2 - x1) > 3 and (y2 - y1) > 2:
                best_sc = sc
                best_box = (
                    max(0.0, (x1 - px) / scale),
                    max(0.0, (y1 - py) / scale),
                    min(float(w), (x2 - px) / scale),
                    min(float(h), (y2 - py) / scale),
                )
        return best_sc, best_box


def save_resized_jpeg(img, dst: Path, max_side: int = 640) -> tuple[int, int, float]:
    from PIL import Image
    img = img.convert("RGB")
    w, h = img.size
    scale = 1.0
    if max(w, h) > max_side:
        scale = max_side / float(max(w, h))
        nw, nh = max(1, int(round(w * scale))), max(1, int(round(h * scale)))
        img = img.resize((nw, nh), Image.BILINEAR)
    dst.parent.mkdir(parents=True, exist_ok=True)
    img.save(dst, format="JPEG", quality=90)
    return img.size[0], img.size[1], scale


def fetch_oi_s3(split: str, image_id: str) -> bytes | None:
    url = f"{OI_S3_BASE}/{split}/{image_id}.jpg"
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "KokohoMLOps/3.0"})
        with urllib.request.urlopen(req, timeout=15) as r:
            return r.read()
    except Exception:
        return None


def make_contact_sheet(records: list[dict], out_path: Path) -> None:
    from PIL import Image, ImageDraw
    tile_w, tile_h = 224, 168
    cols, rows = 8, 8
    sheet = Image.new("RGB", (cols * tile_w, rows * tile_h), (18, 22, 30))
    draw = ImageDraw.Draw(sheet)
    for idx, rec in enumerate(records[:64]):
        r, c = divmod(idx, cols)
        ox, oy = c * tile_w, r * tile_h
        try:
            im = Image.open(rec["abs_path"]).convert("RGB")
            iw, ih = im.size
            s = min(tile_w / max(iw, 1), tile_h / max(ih, 1))
            nw, nh = max(1, int(round(iw * s))), max(1, int(round(ih * s)))
            px, py = ox + (tile_w - nw) // 2, oy + (tile_h - nh) // 2
            sheet.paste(im.resize((nw, nh), Image.BILINEAR), (px, py))
            if rec.get("fp_box"):
                x1, y1, x2, y2 = rec["fp_box"]
                draw.rectangle(
                    [px + x1 * s, py + y1 * s, px + x2 * s, py + y2 * s],
                    outline=(255, 64, 64),
                    width=2,
                )
            draw.rectangle([ox, oy, ox + tile_w, oy + 16], fill=(10, 14, 22))
            draw.text((ox + 4, oy + 2), f"#{idx+1} {rec['src']} fp={rec['fp_score']:.2f}", fill=(255, 220, 110))
        except Exception:
            pass
    out_path.parent.mkdir(parents=True, exist_ok=True)
    sheet.save(out_path, format="JPEG", quality=88)


def build_plate_dataset(work_dir: Path, max_oi_train_pos: int = 5500, max_coco_negs: int = 3500, max_oi_negs: int = 800, seed: int = 42) -> Path:
    from PIL import Image
    rng = random.Random(seed)
    dl_dir = work_dir / "dl"
    ds_dir = work_dir / "plate_v3_coco"
    img_dir = ds_dir / "images"
    img_dir.mkdir(parents=True, exist_ok=True)

    yolox_onnx = download_file(YOLOX_NANO_URL, dl_dir / "yolox_nano.onnx", "YOLOX-Nano")
    base_plate_onnx = fetch_baseline_plate_onnx(dl_dir / "baseline_plate.onnx")
    veto = YoloxVehicleVeto(yolox_onnx)
    miner = BaselinePlateMiner(base_plate_onnx)

    # 1. Positives: Open Images V7 (val + test + train)
    oi_val_csv = download_file(OI_VAL_BOXES_URL, dl_dir / "oi_val.csv", "OI val boxes")
    oi_test_csv = download_file(OI_TEST_BOXES_URL, dl_dir / "oi_test.csv", "OI test boxes")
    oi_train_csv = download_file(OI_TRAIN_BOXES_URL, dl_dir / "oi_train.csv", "OI train boxes")

    def parse_oi_plates(csv_path: Path, split: str, limit: int):
        boxes_by_id = defaultdict(list)
        with csv_path.open("r", encoding="utf-8") as f:
            reader = csv.DictReader(f)
            for row in reader:
                if row.get("LabelName") != OI_PLATE_MID:
                    continue
                if row.get("IsGroupOf") == "1" or row.get("IsDepiction") == "1":
                    continue
                x1, x2 = float(row["XMin"]), float(row["XMax"])
                y1, y2 = float(row["YMin"]), float(row["YMax"])
                if x2 > x1 + 0.008 and y2 > y1 + 0.006:
                    boxes_by_id[row["ImageID"]].append((x1, y1, x2, y2))
        ids = list(boxes_by_id.keys())
        rng.shuffle(ids)
        if limit > 0:
            ids = ids[:limit]
        return [(split, iid, boxes_by_id[iid]) for iid in ids]

    pos_specs = (
        parse_oi_plates(oi_val_csv, "validation", 1200)
        + parse_oi_plates(oi_test_csv, "test", 1500)
        + parse_oi_plates(oi_train_csv, "train", max_oi_train_pos)
    )
    print(f"[STAGE1] Downloading {len(pos_specs)} Open Images V7 plate positives...", flush=True)

    train_items, val_items = [], []

    def dl_pos(spec):
        split, iid, nboxes = spec
        raw = fetch_oi_s3(split, iid)
        if not raw:
            return None
        try:
            im = Image.open(io.BytesIO(raw)).convert("RGB")
        except Exception:
            return None
        rel = f"pos_oi_{split}_{iid}.jpg"
        dst = img_dir / rel
        w, h, _ = save_resized_jpeg(im, dst, max_side=640)
        px_boxes = []
        for x1, y1, x2, y2 in nboxes:
            bx1, by1, bx2, by2 = x1 * w, y1 * h, x2 * w, y2 * h
            if (bx2 - bx1) >= 6.0 and (by2 - by1) >= 4.0:
                px_boxes.append([bx1, by1, bx2 - bx1, by2 - by1])  # COCO [x, y, w, h]
        if not px_boxes:
            dst.unlink(missing_ok=True)
            return None
        return {"file_name": rel, "width": w, "height": h, "boxes": px_boxes, "split": "val" if split == "validation" else "train", "src": f"oi_{split}"}

    with concurrent.futures.ThreadPoolExecutor(max_workers=32) as ex:
        for res in ex.map(dl_pos, pos_specs):
            if res is None:
                continue
            (val_items if res["split"] == "val" else train_items).append(res)

    # Supplement with keremberke/license-plate-object-detection (HF)
    try:
        from datasets import load_dataset
        print("[STAGE1] Loading keremberke/license-plate-object-detection...", flush=True)
        for sp_name, dst_bucket in [("train", train_items), ("validation", val_items)]:
            ds = load_dataset("keremberke/license-plate-object-detection", "full", split=sp_name)
            for idx, ex in enumerate(ds):
                im = ex["image"].convert("RGB")
                objs = ex.get("objects", {})
                bboxes = objs.get("bbox", [])
                if not bboxes:
                    continue
                rel = f"pos_kb_{sp_name}_{idx:05d}.jpg"
                w, h, sc = save_resized_jpeg(im, img_dir / rel, max_side=640)
                px_boxes = []
                for b in bboxes:
                    x, y, bw, bh = [float(v) * sc for v in b]
                    if bw >= 6.0 and bh >= 4.0:
                        px_boxes.append([max(0.0, x), max(0.0, y), min(w - x, bw), min(h - y, bh)])
                if px_boxes:
                    dst_bucket.append({"file_name": rel, "width": w, "height": h, "boxes": px_boxes, "split": "val" if sp_name == "validation" else "train", "src": "keremberke"})
    except Exception as exc:
        print(f"[STAGE1] keremberke supplement skipped ({exc})", flush=True)

    print(f"[STAGE1] Positives ready: train={len(train_items)} val={len(val_items)}", flush=True)

    # 2. Gate 1A: Exhaustive COCO 2017 zero-vehicle images
    coco_ann_zip = download_file(COCO_ANN_ZIP_URL, dl_dir / "annotations_trainval2017.zip", "COCO annotations")
    coco_val_zip = download_file(COCO_VAL_ZIP_URL, dl_dir / "val2017.zip", "COCO val2017")
    with zipfile.ZipFile(coco_ann_zip) as zf:
        coco_val_json = json.loads(zf.read("annotations/instances_val2017.json"))
    forbidden_ids = {a["image_id"] for a in coco_val_json["annotations"] if a["category_id"] in COCO_FORBIDDEN_CAT_IDS}
    zero_veh_imgs = [im for im in coco_val_json["images"] if im["id"] not in forbidden_ids]
    rng.shuffle(zero_veh_imgs)
    zero_veh_imgs = zero_veh_imgs[:max_coco_negs]

    # 3. Gate 1B: 0.0-IoU Open Images distractor crops from validation CSV
    forbidden_by_id = defaultdict(list)
    distractors_by_id = defaultdict(list)
    with oi_val_csv.open("r", encoding="utf-8") as f:
        for row in csv.DictReader(f):
            mid = row.get("LabelName")
            box = (float(row["XMin"]), float(row["YMin"]), float(row["XMax"]), float(row["YMax"]))
            if mid in OI_FORBIDDEN_VEHICLE_MIDS:
                forbidden_by_id[row["ImageID"]].append(box)
            elif mid in OI_DISTRACTOR_MIDS:
                distractors_by_id[row["ImageID"]].append((OI_DISTRACTOR_MIDS[mid], box))
    oi_neg_specs = []
    for iid, dlist in distractors_by_id.items():
        fboxes = forbidden_by_id.get(iid, [])
        for label_name, dbox in dlist:
            # Strict 0.0 intersection with ANY vehicle or plate annotation
            overlaps = any(
                max(0.0, min(dbox[2], fb[2]) - max(dbox[0], fb[0])) * max(0.0, min(dbox[3], fb[3]) - max(dbox[1], fb[1])) > 0.0
                for fb in fboxes
            )
            if not overlaps and (dbox[2] - dbox[0]) > 0.12 and (dbox[3] - dbox[1]) > 0.12:
                oi_neg_specs.append((iid, label_name, dbox))
                break
    rng.shuffle(oi_neg_specs)
    oi_neg_specs = oi_neg_specs[:max_oi_negs]

    # Gate 2: Run YOLOX < 0.15 vehicle veto + baseline plate_detector hard-negative mining
    quarantined_negs = []
    veto_rejected = 0
    with zipfile.ZipFile(coco_val_zip) as zf:
        for im_meta in zero_veh_imgs:
            fname = f"val2017/{im_meta['file_name']}"
            try:
                im = Image.open(io.BytesIO(zf.read(fname))).convert("RGB")
            except Exception:
                continue
            if veto.max_vehicle_score(im) >= 0.15:
                veto_rejected += 1
                continue
            fp_sc, fp_box = miner.top_fp(im, conf_thr=0.20)
            rel = f"neg_coco_{im_meta['id']:012d}.jpg"
            w, h, sc = save_resized_jpeg(im, img_dir / rel, max_side=640)
            scaled_fp = tuple(v * sc for v in fp_box) if fp_box else None
            quarantined_negs.append({
                "file_name": rel,
                "abs_path": str(img_dir / rel),
                "width": w,
                "height": h,
                "boxes": [],
                "src": "coco_0veh",
                "fp_score": fp_sc,
                "fp_box": scaled_fp,
            })

    def dl_oi_neg(spec):
        iid, lbl, (x1, y1, x2, y2) = spec
        raw = fetch_oi_s3("validation", iid)
        if not raw:
            return None
        try:
            im = Image.open(io.BytesIO(raw)).convert("RGB")
            iw, ih = im.size
            crop = im.crop((int(x1 * iw), int(y1 * ih), max(int(x1 * iw) + 16, int(x2 * iw)), max(int(y1 * ih) + 16, int(y2 * ih))))
            return (iid, lbl, crop)
        except Exception:
            return None

    with concurrent.futures.ThreadPoolExecutor(max_workers=24) as ex:
        for res in ex.map(dl_oi_neg, oi_neg_specs):
            if res is None:
                continue
            iid, lbl, crop = res
            if veto.max_vehicle_score(crop) >= 0.15:
                veto_rejected += 1
                continue
            fp_sc, fp_box = miner.top_fp(crop, conf_thr=0.20)
            rel = f"neg_oi_{lbl}_{iid}.jpg"
            w, h, sc = save_resized_jpeg(crop, img_dir / rel, max_side=640)
            scaled_fp = tuple(v * sc for v in fp_box) if fp_box else None
            quarantined_negs.append({
                "file_name": rel,
                "abs_path": str(img_dir / rel),
                "width": w,
                "height": h,
                "boxes": [],
                "src": f"oi_{lbl}",
                "fp_score": fp_sc,
                "fp_box": scaled_fp,
            })

    quarantined_negs.sort(key=lambda r: r["fp_score"], reverse=True)
    mined_fp_count = sum(1 for r in quarantined_negs if r["fp_score"] >= 0.20)
    print(f"[STAGE1] Quarantined negatives: total={len(quarantined_negs)}, yolox_vetoed={veto_rejected}, baseline_fp>=0.20={mined_fp_count}", flush=True)

    # Gate 3: Contact sheet + audit report
    audit_sheet = ds_dir / "hn_audit_contact_sheet.jpg"
    make_contact_sheet(quarantined_negs[:64], audit_sheet)
    audit_report = {
        "gate1_coco_candidates": len(zero_veh_imgs),
        "gate1_oi_distractor_candidates": len(oi_neg_specs),
        "gate2_yolox_veto_rejected": veto_rejected,
        "gate2_quarantined_total": len(quarantined_negs),
        "gate2_baseline_fp_ge_020": mined_fp_count,
        "gate2_baseline_fpr_020": round(mined_fp_count / max(1, len(quarantined_negs)), 4),
        "sources": dict(Counter(r["src"] for r in quarantined_negs)),
    }
    (ds_dir / "hn_audit_report.json").write_text(json.dumps(audit_report, indent=2), encoding="utf-8")

    # Split quarantined negatives: 20% strictly held out for qneg_val.json (FPR evaluation), 80% for training (~18% neg ratio)
    rng.shuffle(quarantined_negs)
    n_qval = max(400, len(quarantined_negs) // 5)
    qneg_val = quarantined_negs[:n_qval]
    qneg_train = quarantined_negs[n_qval:]
    # Prioritize hardest negatives first + clean background sample up to ~20% of train positives
    qneg_train.sort(key=lambda r: r["fp_score"], reverse=True)
    target_train_negs = min(len(qneg_train), max(1200, int(len(train_items) * 0.22)))
    selected_train_negs = qneg_train[:target_train_negs]

    def write_coco_json(items: list[dict], dst_json: Path) -> None:
        images, anns = [], []
        ann_id = 1
        for img_id, it in enumerate(items, start=1):
            images.append({"id": img_id, "file_name": it["file_name"], "width": it["width"], "height": it["height"]})
            for bx, by, bw, bh in it["boxes"]:
                anns.append({
                    "id": ann_id,
                    "image_id": img_id,
                    "category_id": 0,
                    "bbox": [round(bx, 2), round(by, 2), round(bw, 2), round(bh, 2)],
                    "area": round(bw * bh, 2),
                    "iscrowd": 0,
                })
                ann_id += 1
        payload = {
            "images": images,
            "annotations": anns,
            "categories": [{"id": 0, "name": "license_plate"}],
        }
        dst_json.write_text(json.dumps(payload), encoding="utf-8")

    write_coco_json(train_items + selected_train_negs, ds_dir / "train.json")
    write_coco_json(val_items, ds_dir / "val.json")
    write_coco_json(qneg_val, ds_dir / "qneg_val.json")

    tar_path = work_dir / "plate_v3_coco.tar.gz"
    print(f"[STAGE1] Packing {tar_path}...", flush=True)
    with tarfile.open(tar_path, "w:gz") as tf:
        tf.add(ds_dir, arcname="plate_v3_coco")
    print(f"[STAGE1] Packed {tar_path.stat().st_size / 1e6:.1f} MB", flush=True)
    return tar_path


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--work-dir", type=Path, default=Path("/content/work_plate_s1"))
    ap.add_argument("--force", action="store_true")
    ap.add_argument("--skip-upload", action="store_true")
    ap.add_argument("--max-oi-train-pos", type=int, default=5500)
    ap.add_argument("--max-coco-negs", type=int, default=3500)
    ap.add_argument("--max-oi-negs", type=int, default=800)
    args = ap.parse_args()

    ensure_deps()
    remote_tar = "datasets/plate_v3/plate_v3_coco.tar.gz"
    if not args.force and not args.skip_upload and hf_artifacts.file_exists(remote_tar):
        print(f"[STAGE1] Dataset already persisted at {hf_artifacts.repo_id()}/{remote_tar}; skipping rebuild.", flush=True)
        return

    t0 = time.time()
    tar_path = build_plate_dataset(
        args.work_dir,
        max_oi_train_pos=args.max_oi_train_pos,
        max_coco_negs=args.max_coco_negs,
        max_oi_negs=args.max_oi_negs,
    )
    if not args.skip_upload:
        hf_artifacts.upload_file(tar_path, remote_tar, "Stage 1 quarantined plate_v3 COCO dataset")
        hf_artifacts.upload_file(args.work_dir / "plate_v3_coco" / "hn_audit_contact_sheet.jpg", "datasets/plate_v3/hn_audit_contact_sheet.jpg", "Gate 3 64-tile HN audit sheet")
        hf_artifacts.upload_file(args.work_dir / "plate_v3_coco" / "hn_audit_report.json", "datasets/plate_v3/hn_audit_report.json", "Gate 3 HN audit report")
    print(f"[STAGE1] Complete in {time.time() - t0:.1f}s", flush=True)


if __name__ == "__main__":
    main()
