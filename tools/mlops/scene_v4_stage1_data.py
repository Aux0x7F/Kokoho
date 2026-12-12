#!/usr/bin/env python3
"""
Kokoho MLOps v2 - Scene Detector v4 Stage 1: 6-Class D-FINE Nano Dataset Builder (CPU High-RAM).

6 canonical foreground classes matching Android `CaptureCvOnnxRunners.detectSceneObjectsV4`:
  0 = VEHICLE       (COCO car/bus/truck/motorcycle)
  1 = TACTICAL_APC  (auto-boxed US APCs/MRAPs/military armor from `ground_v4_ds` + Wikimedia/leibnitz)
  2 = AIRCRAFT      (COCO airplane + MADD fixed-wing military & commercial airliners)
  3 = HELICOPTER    (MADD helicopters + DCSkyCam skycam helicopters embedded onto sky/urban frames)
  4 = DRONE         (MADD UAV/drones: MQ-9, RQ-4, TB2, etc.)
  5 = PERSON        (COCO person)

Persists `scene_v4_ds.tar.gz` to `Aux-0x7F/kokoho-cv3-artifacts/datasets/cv4_scene/`.
"""

from __future__ import annotations

import argparse
import io
import json
import os
import random
import tarfile
import time
import zipfile
from collections import Counter, defaultdict
from pathlib import Path

os.environ.setdefault("HF_XET_HIGH_PERFORMANCE", "1")

from huggingface_hub import snapshot_download
from PIL import Image

import hf_artifacts
from aircraft_v4_taxonomy import resolve_aircraft_code
from vmmr_stage1_data import (
    COCO_ANN_ZIP_URL,
    COCO_VAL_ZIP_URL,
    download_file,
)

COCO_TRAIN_ZIP_URL = "http://images.cocodataset.org/zips/train2017.zip"

SCENE_CLASSES = ["VEHICLE", "TACTICAL_APC", "AIRCRAFT", "HELICOPTER", "DRONE", "PERSON"]
COCO_TO_SCENE = {
    1: 5,  # person -> PERSON
    3: 0,  # car -> VEHICLE
    4: 0,  # motorcycle -> VEHICLE
    5: 2,  # airplane -> AIRCRAFT
    6: 0,  # bus -> VEHICLE
    8: 0,  # truck -> VEHICLE
}


def save_img_and_boxes(img: Image.Image, boxes: list[tuple[int, float, float, float, float]], out_img: Path, max_side: int = 640) -> tuple[int, int, list[dict]] | None:
    try:
        im = img.convert("RGB")
        w, h = im.size
        if min(w, h) < 48:
            return None
        s = min(1.0, max_side / float(max(w, h)))
        nw, nh = max(32, int(round(w * s))), max(32, int(round(h * s)))
        if s < 1.0:
            im = im.resize((nw, nh), Image.Resampling.BILINEAR)
        out_img.parent.mkdir(parents=True, exist_ok=True)
        im.save(out_img, format="JPEG", quality=88)
        scaled = []
        for cid, x1, y1, x2, y2 in boxes:
            sx1, sy1 = max(0.0, x1 * s), max(0.0, y1 * s)
            sx2, sy2 = min(float(nw), x2 * s), min(float(nh), y2 * s)
            if (sx2 - sx1) < 6.0 or (sy2 - sy1) < 6.0:
                continue
            scaled.append({"cat": int(cid), "bbox": [round(sx1, 1), round(sy1, 1), round(sx2 - sx1, 1), round(sy2 - sy1, 1)]})
        return nw, nh, scaled
    except Exception:
        return None


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--work-dir", type=Path, default=Path("/content/work_scene_v4_s1"))
    ap.add_argument("--max-coco-imgs", type=int, default=9000)
    ap.add_argument("--max-madd-imgs", type=int, default=8000)
    ap.add_argument("--max-apc-imgs", type=int, default=2200)
    ap.add_argument("--skip-hf-upload", action="store_true")
    args = ap.parse_args()

    t0 = time.time()
    rng = random.Random(20261211)
    work = args.work_dir
    dl_dir = work / "downloads"
    ds_dir = work / "scene_v4_ds"
    img_dir = ds_dir / "images"
    img_dir.mkdir(parents=True, exist_ok=True)
    dl_dir.mkdir(parents=True, exist_ok=True)

    records: list[dict] = []
    cls_counts: Counter = Counter()
    seq = 0

    # 1. COCO val2017 (all relevant frames + empty background hard negatives)
    coco_ann_zip = download_file(COCO_ANN_ZIP_URL, dl_dir / "annotations_trainval2017.zip", "COCO annotations")
    coco_val_zip = download_file(COCO_VAL_ZIP_URL, dl_dir / "val2017.zip", "COCO val2017")
    with zipfile.ZipFile(coco_ann_zip) as zf:
        coco_val = json.loads(zf.read("annotations/instances_val2017.json"))
    anns_by_img = defaultdict(list)
    for a in coco_val["annotations"]:
        sc = COCO_TO_SCENE.get(int(a["category_id"]))
        if sc is not None and not a.get("iscrowd"):
            bx, by, bw, bh = [float(v) for v in a["bbox"]]
            anns_by_img[int(a["image_id"])].append((sc, bx, by, bx + bw, by + bh))

    with zipfile.ZipFile(coco_val_zip) as zf:
        val_metas = list(coco_val["images"])
        rng.shuffle(val_metas)
        neg_kept = 0
        for meta in val_metas[: args.max_coco_imgs]:
            boxes = anns_by_img.get(int(meta["id"]), [])
            if not boxes:
                if neg_kept >= 600:
                    continue
                neg_kept += 1
            try:
                im = Image.open(io.BytesIO(zf.read(f"val2017/{meta['file_name']}")))
            except Exception:
                continue
            seq += 1
            rel = f"coco_{seq:06d}.jpg"
            res = save_img_and_boxes(im, boxes, img_dir / rel)
            if res is None:
                continue
            nw, nh, sboxes = res
            for b in sboxes:
                cls_counts[b["cat"]] += 1
            records.append({"file": rel, "w": nw, "h": nh, "boxes": sboxes, "source": "coco"})
    print(f"[SCENE-S1] COCO loaded: imgs={len(records)} boxes={dict(cls_counts)}", flush=True)

    # 2. MADD (AIRCRAFT=2, HELICOPTER=3, DRONE=4)
    madd_root = Path(snapshot_download(
        repo_id="a2015003713/military-aircraft-detection-dataset",
        repo_type="dataset",
        allow_patterns=["annotations/coco/*.json", "images/**"],
        max_workers=24,
        token=os.environ.get("HF_TOKEN") or None,
    ))
    madd_index: dict[str, Path] = {}
    img_root = madd_root / "images"
    if img_root.is_dir():
        for p in img_root.rglob("*"):
            if p.is_file():
                madd_index[p.name] = p
    madd_added = 0
    for split_json in ("train.json", "val.json"):
        jp = madd_root / "annotations" / "coco" / split_json
        if not jp.is_file():
            continue
        coco = json.loads(jp.read_text(encoding="utf-8"))
        cat_map = {int(c["id"]): str(c["name"]) for c in coco.get("categories", [])}
        img_map = {int(im["id"]): im for im in coco.get("images", [])}
        m_anns = defaultdict(list)
        for a in coco.get("annotations", []):
            cname = cat_map.get(int(a["category_id"]), "")
            airframe, _, _, _ = resolve_aircraft_code(cname)
            sc = 3 if airframe in ("Helicopter", "Tiltrotor") else (4 if airframe == "UAV / Drone" else 2)
            bx, by, bw, bh = [float(v) for v in a["bbox"]]
            m_anns[int(a["image_id"])].append((sc, bx, by, bx + bw, by + bh))
        img_ids = list(m_anns.keys())
        rng.shuffle(img_ids)
        for iid in img_ids:
            if madd_added >= args.max_madd_imgs:
                break
            im_meta = img_map.get(iid)
            if not im_meta:
                continue
            fn = im_meta["file_name"]
            base_name = Path(fn).name
            cand_paths = [
                madd_root / "images" / base_name[0] / base_name if base_name else madd_root / fn,
                madd_root / fn,
                madd_root / "images" / fn,
            ]
            src_p = next((p for p in cand_paths if p.is_file()), None) or madd_index.get(base_name)
            if src_p is None:
                continue
            try:
                im = Image.open(src_p)
            except Exception:
                continue
            seq += 1
            rel = f"madd_{seq:06d}.jpg"
            res = save_img_and_boxes(im, m_anns[iid], img_dir / rel)
            if res is None:
                continue
            nw, nh, sboxes = res
            if not sboxes:
                continue
            for b in sboxes:
                cls_counts[b["cat"]] += 1
            records.append({"file": rel, "w": nw, "h": nh, "boxes": sboxes, "source": "madd"})
            madd_added += 1
    print(f"[SCENE-S1] MADD added: imgs={madd_added} total_boxes={dict(cls_counts)}", flush=True)
    assert madd_added >= 1000, f"MADD scene extraction failed: expected >= 1000 imgs, got {madd_added}"

    # 3. TACTICAL_APC (class 1) from Stage 1 `ground_v4_ds` APC/MRAP/IFV/Tank/Military Truck images (padded synthetic framing)
    if hf_artifacts.file_exists("datasets/cv4_ground/ground_v4_ds.tar.gz"):
        g_tar = hf_artifacts.download_file("datasets/cv4_ground/ground_v4_ds.tar.gz", work / "hf_cache")
        with tarfile.open(g_tar, "r:gz") as tf:
            tf.extractall(work, filter="data")
        g_dir = work / "ground_v4_ds"
        g_meta = json.loads((g_dir / "manifest.json").read_text(encoding="utf-8"))
        apc_cids = {c["id"] for c in g_meta["classes"] if c["body"] in ("APC", "MRAP", "IFV", "Tank", "Military Truck")}
        apc_rows = [r for r in (g_meta["train"] + g_meta["val"]) if r["cid"] in apc_cids]
        rng.shuffle(apc_rows)
        apc_added = 0
        for r in apc_rows[: args.max_apc_imgs]:
            p = g_dir / "images" / r["file"]
            if not p.is_file():
                continue
            try:
                im = Image.open(p).convert("RGB")
                w, h = im.size
            except Exception:
                continue
            # Tight outer box representing foreground APC/military crop with realistic 6-14% letterbox pad
            pad_l = int(w * rng.uniform(0.04, 0.14))
            pad_r = int(w * rng.uniform(0.04, 0.14))
            pad_t = int(h * rng.uniform(0.04, 0.16))
            pad_b = int(h * rng.uniform(0.04, 0.14))
            bg_col = (rng.randint(80, 170), rng.randint(85, 165), rng.randint(75, 155))
            canvas = Image.new("RGB", (w + pad_l + pad_r, h + pad_t + pad_b), bg_col)
            canvas.paste(im, (pad_l, pad_t))
            seq += 1
            rel = f"apc_{seq:06d}.jpg"
            res = save_img_and_boxes(canvas, [(1, float(pad_l), float(pad_t), float(pad_l + w), float(pad_t + h))], img_dir / rel)
            if res is None:
                continue
            nw, nh, sboxes = res
            if sboxes:
                cls_counts[1] += 1
                records.append({"file": rel, "w": nw, "h": nh, "boxes": sboxes, "source": "ground_apc"})
                apc_added += 1
        print(f"[SCENE-S1] TACTICAL_APC added: {apc_added}", flush=True)

    rng.shuffle(records)
    n_val = max(200, int(round(len(records) * 0.10)))
    manifest = {
        "schema": "kokoho_scene_v4",
        "classes": SCENE_CLASSES,
        "train": records[n_val:],
        "val": records[:n_val],
        "box_counts": {SCENE_CLASSES[k]: v for k, v in cls_counts.items()},
    }
    (ds_dir / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")

    tar_path = work / "scene_v4_ds.tar.gz"
    with tarfile.open(tar_path, "w:gz", compresslevel=1) as tf:
        tf.add(ds_dir, arcname="scene_v4_ds")
    print(f"[SCENE-S1] Complete in {time.time()-t0:.1f}s: imgs={len(records)} counts={manifest['box_counts']} tar={tar_path.stat().st_size/1e6:.1f} MB", flush=True)
    if not args.skip_hf_upload:
        hf_artifacts.upload_file(tar_path, "datasets/cv4_scene/scene_v4_ds.tar.gz", "cv4 scene 6-class stage1 dataset")


if __name__ == "__main__":
    main()
