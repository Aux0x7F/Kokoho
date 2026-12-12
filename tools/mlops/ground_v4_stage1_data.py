#!/usr/bin/env python3
"""
Kokoho MLOps v2 - Ground VMMR v4 Stage 1: Uncapped All-Vehicles + Military/APCs + 3-Gate Negatives.

Runs on Colab CPU High-RAM (`0.26/hr`, ZERO GPU credits spent on I/O):
  1. VMMRdb (CC BY 4.0, 9,170 raw classes 1995-2016) - UNCAPPED across ALL makes/models!
  2. Unit293/car_models_3887 (Xet single-download train.zip + data_full.csv) - UNCAPPED across ALL makes!
  3. tanganke/stanford_cars (HF Xet parquet)
  4. leibnitz-lab/military_vehicles (MIT, 24 fine-grained armor classes)
  5. Wikimedia Commons (PD-USGov / CC0 / CC-BY) US APCs/MRAPs/Military + 2013-2026 modern vehicles
  6. 3-Gate Quarantined `NOT_A_VEHICLE` (COCO zero-vehicle + YOLOX < 0.15 veto)

Uploads `ground_v4_ds.tar.gz` + `audit_ground_v4_contact_sheet.jpg` to
`Aux-0x7F/kokoho-cv3-artifacts/datasets/cv4_ground/`.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import csv
import io
import json
import os
import random
import re
import tarfile
import time
import zipfile
from collections import Counter, defaultdict
from pathlib import Path

os.environ.setdefault("HF_XET_HIGH_PERFORMANCE", "1")

from datasets import load_dataset
from huggingface_hub import snapshot_download
from PIL import Image

import hf_artifacts
from ground_v4_taxonomy import (
    BODY_TO_IDX_V4,
    BODY_TYPES_V4,
    DEFAULT_DIMS_V4,
    LEIBNITZ_FINE_MAP,
    NOT_A_VEHICLE,
    WIKIMEDIA_GROUND_SPECS,
    canonical_make_v4,
    infer_body_v4,
    normalize_model_v4,
    year_bucket,
)
from siglip2_auditor import make_contact_sheet
from vmmr_stage1_data import (
    COCO_ANN_ZIP_URL,
    COCO_FORBIDDEN_CAT_IDS,
    COCO_VAL_ZIP_URL,
    VMMRDB_DROPBOX_URL,
    YOLOX_NANO_URL,
    _extract_zip_batch_sequential,
    _parse_int_year,
    _parse_unit293_filenames,
    download_file,
    make_yolox_veto,
    save_resized_pil,
)
from vmmr_taxonomy import DOMAIN_FLEET_MODELS
from wikimedia_dvids_harvester import harvest_spec_list


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--work-dir", type=Path, default=Path("/content/work_ground_v4_s1"))
    ap.add_argument("--max-classes", type=int, default=3500)
    ap.add_argument("--min-per-class", type=int, default=18)
    ap.add_argument("--max-per-class", type=int, default=200)
    ap.add_argument("--max-negs", type=int, default=3200)
    ap.add_argument("--skip-wikimedia", action="store_true")
    ap.add_argument("--skip-hf-upload", action="store_true")
    args = ap.parse_args()

    t0 = time.time()
    rng = random.Random(20261211)
    work = args.work_dir
    dl_dir = work / "downloads"
    ds_dir = work / "ground_v4_ds"
    img_dir = ds_dir / "images"
    img_dir.mkdir(parents=True, exist_ok=True)
    dl_dir.mkdir(parents=True, exist_ok=True)

    # key=(make, model, yr_str, body) -> list of (rel, yr_mid, source, audit_flag)
    raw_buckets: dict[tuple[str, str, str, str], list[tuple[str, float]]] = defaultdict(list)
    meta_extra: dict[str, tuple[str, bool, str]] = {}  # rel -> (source, audit, prompt)
    planned_counts: dict[tuple[str, str, str, str], int] = defaultdict(int)
    img_seq = 0

    def cap_for(mk: str, md: str, body: str) -> int:
        if body in ("APC", "MRAP", "IFV", "Tank", "Military Truck") or (mk, md) in DOMAIN_FLEET_MODELS:
            return int(args.max_per_class * 1.4)
        return args.max_per_class

    workers = min(8, os.cpu_count() or 4)
    with concurrent.futures.ProcessPoolExecutor(max_workers=workers) as pool:
        # 1. VMMRdb (UNCAPPED across ALL makes/models!)
        vmmr_zip = download_file(VMMRDB_DROPBOX_URL, dl_dir / "VMMRdb.zip", "VMMRdb.zip")
        with zipfile.ZipFile(vmmr_zip) as zf:
            infos = [zi for zi in zf.infolist() if not zi.is_dir() and zi.filename.lower().endswith((".jpg", ".jpeg", ".png"))]
            rng.shuffle(infos)
            planned = []
            for zi in infos:
                parts = [p for p in zi.filename.replace("\\", "/").split("/") if p]
                if len(parts) < 2:
                    continue
                folder = parts[-2]
                m_yr = re.search(r"(19|20)\d{2}$", folder)
                yr = int(m_yr.group(0)) if m_yr else 0
                if yr < 1990 or yr > 2026:
                    continue
                tokens = folder.split("_")
                if len(tokens) < 3:
                    continue
                mk = canonical_make_v4(tokens[0])
                if not mk or len(mk) < 2:
                    continue
                md = normalize_model_v4(mk, " ".join(tokens[1:-1]))
                if not md or len(md) < 2:
                    continue
                yr_str, yr_mid = year_bucket(yr, yr, mk, md)
                body = infer_body_v4(folder, mk, md)
                key = (mk, md, yr_str, body)
                if planned_counts[key] >= cap_for(mk, md, body):
                    continue
                planned_counts[key] += 1
                img_seq += 1
                rel = f"vmmr_{img_seq:07d}.jpg"
                planned.append((zi, key, yr_mid, rel))
                meta_extra[rel] = ("vmmrdb", False, "")
            print(f"[GND-S1] VMMRdb planned {len(planned)} images across {len(planned_counts)} keys", flush=True)
            _extract_zip_batch_sequential(zf, planned, img_dir, raw_buckets, "VMMRdb", pool, wall_timeout_s=900.0)
        vmmr_zip.unlink(missing_ok=True)

        # 2. Unit293/car_models_3887 (UNCAPPED across ALL makes & years >= 2005!)
        try:
            csv_path = hf_artifacts.download_dataset_file("Unit293/car_models_3887", "data_full.csv", dl_dir / "unit293")
            u_zip_path = hf_artifacts.download_dataset_file("Unit293/car_models_3887", "train.zip", dl_dir / "unit293")
            by_fname: dict[str, tuple[tuple[str, str, str, str], float]] = {}
            by_dir: dict[str, tuple[tuple[str, str, str, str], float]] = {}
            with csv_path.open("r", encoding="utf-8", errors="ignore", newline="") as f:
                for row in csv.DictReader(f):
                    mk = canonical_make_v4(row.get("brand") or "")
                    if not mk or len(mk) < 2:
                        continue
                    yf = _parse_int_year(row.get("from_year") or "")
                    yt = _parse_int_year(row.get("to_year") or "") or yf
                    if max(yf, yt) < 2005:
                        continue
                    md = normalize_model_v4(mk, row.get("model") or "")
                    if not md or len(md) < 2:
                        continue
                    yr_str, yr_mid = year_bucket(yf, yt, mk, md)
                    body = infer_body_v4(f"{row.get('body_style', '')} {row.get('segment', '')}", mk, md)
                    entry = ((mk, md, yr_str, body), yr_mid)
                    dpath = (row.get("dir_path") or "").strip().strip("/\\").lower()
                    if dpath:
                        by_dir[Path(dpath).name] = entry
                    for fn in _parse_unit293_filenames(row.get("image_file_names") or ""):
                        by_fname[Path(fn).name.lower()] = entry
            with zipfile.ZipFile(u_zip_path) as zf:
                u_infos = [zi for zi in zf.infolist() if not zi.is_dir() and zi.filename.lower().endswith((".jpg", ".jpeg", ".png"))]
                rng.shuffle(u_infos)
                u_planned = []
                for zi in u_infos:
                    p = Path(zi.filename)
                    hit = by_fname.get(p.name.lower())
                    if hit is None and len(p.parts) >= 2:
                        hit = by_dir.get(p.parts[-2].lower())
                    if hit is None:
                        continue
                    key, yr_mid = hit
                    if planned_counts[key] >= cap_for(key[0], key[1], key[3]):
                        continue
                    planned_counts[key] += 1
                    img_seq += 1
                    rel = f"u293_{img_seq:07d}.jpg"
                    u_planned.append((zi, key, yr_mid, rel))
                    meta_extra[rel] = ("unit293", False, "")
                print(f"[GND-S1] Unit293 planned {len(u_planned)} images across {len(planned_counts)} keys", flush=True)
                _extract_zip_batch_sequential(zf, u_planned, img_dir, raw_buckets, "Unit293", pool, wall_timeout_s=900.0)
            u_zip_path.unlink(missing_ok=True)
        except Exception as exc:
            print(f"[GND-S1] Unit293 warning: {exc}", flush=True)

    # 3. Stanford Cars (ALL makes)
    try:
        sc_kept = 0
        for sp in ("train", "test"):
            sc_ds = load_dataset("tanganke/stanford_cars", split=sp)
            names = sc_ds.features["label"].names
            for row in sc_ds:
                cname = names[int(row["label"])]
                m_yr = re.search(r"(19|20)\d{2}$", cname)
                yr = int(m_yr.group(0)) if m_yr else 2012
                toks = cname.split()
                if len(toks) < 2:
                    continue
                mk = canonical_make_v4(toks[0])
                md = normalize_model_v4(mk, " ".join(toks[1:-1]))
                if not md or len(md) < 2:
                    continue
                yr_str, yr_mid = year_bucket(yr, yr, mk, md)
                body = infer_body_v4(cname, mk, md)
                key = (mk, md, yr_str, body)
                if len(raw_buckets[key]) >= cap_for(mk, md, body):
                    continue
                img_seq += 1
                rel = f"scars_{img_seq:07d}.jpg"
                if save_resized_pil(row["image"], img_dir / rel, max_side=320):
                    raw_buckets[key].append((rel, yr_mid))
                    meta_extra[rel] = ("stanford", False, "")
                    sc_kept += 1
        print(f"[GND-S1] Stanford Cars added {sc_kept}", flush=True)
    except Exception as exc:
        print(f"[GND-S1] Stanford Cars warning: {exc}", flush=True)

    # 4. Global Military Armor (`leibnitz-lab/military_vehicles`, MIT)
    try:
        mil_root = Path(snapshot_download(
            repo_id="leibnitz-lab/military_vehicles",
            repo_type="dataset",
            allow_patterns=["train_fine/**", "test_fine/**"],
            token=os.environ.get("HF_TOKEN") or None,
        ))
        mil_kept = 0
        for split_dir in ("train_fine", "test_fine"):
            sd = mil_root / split_dir
            if not sd.is_dir():
                continue
            for cls_dir in sorted(sd.iterdir()):
                if not cls_dir.is_dir():
                    continue
                mapped = LEIBNITZ_FINE_MAP.get(cls_dir.name)
                if mapped is None:
                    continue
                mk, md, body = mapped
                key = (mk, md, "Military", body)
                imgs = list(cls_dir.glob("*.jpg")) + list(cls_dir.glob("*.jpeg")) + list(cls_dir.glob("*.png"))
                rng.shuffle(imgs)
                for p in imgs:
                    if len(raw_buckets[key]) >= cap_for(mk, md, body):
                        break
                    img_seq += 1
                    rel = f"mil_{img_seq:07d}.jpg"
                    try:
                        if save_resized_pil(Image.open(p), img_dir / rel, max_side=320):
                            raw_buckets[key].append((rel, 2010.0))
                            meta_extra[rel] = ("leibnitz_mil", False, "")
                            mil_kept += 1
                    except Exception:
                        continue
        print(f"[GND-S1] leibnitz-lab/military_vehicles added {mil_kept} armor images", flush=True)
    except Exception as exc:
        print(f"[GND-S1] Military armor warning: {exc}", flush=True)

    # 5. Wikimedia Commons (PD-USGov / CC0 / CC-BY): US APCs/MRAPs/Military + 2013-2026 Modern Cars
    audit_tiles: list[tuple[Path, str]] = []
    if not args.skip_wikimedia:
        wiki_dir = work / "wiki_ground_raw"
        harvested = harvest_spec_list(WIKIMEDIA_GROUND_SPECS, wiki_dir, max_workers=2)
        w_kept = 0
        for rec in harvested:
            mk = rec["make"]
            md = rec["model"]
            yr_str = rec["year"]
            y_mid = float(rec["y_mid"])
            body = rec["body"]
            key = (mk, md, yr_str, body)
            img_seq += 1
            rel = f"wiki_{img_seq:07d}.jpg"
            try:
                if save_resized_pil(Image.open(wiki_dir / rec["file"]), img_dir / rel, max_side=320):
                    raw_buckets[key].append((rel, y_mid))
                    prompt = f"an exterior photo of a {mk} {md} {body.lower()} outdoors"
                    meta_extra[rel] = ("wikimedia", True, prompt)
                    w_kept += 1
                    if len(audit_tiles) < 64:
                        audit_tiles.append((img_dir / rel, f"{mk[:7]} {md[:12]}"))
            except Exception:
                continue
        print(f"[GND-S1] Wikimedia Commons added {w_kept} permissive US APC + modern car images", flush=True)

    # Filter & rank classes (ALWAYS retain tactical/APC + domain fleet with >= 10 images; others >= min_per_class)
    eligible = []
    for key, items in raw_buckets.items():
        is_priority = (
            key[3] in ("APC", "MRAP", "IFV", "Tank", "Military Truck")
            or (key[0], key[1]) in DOMAIN_FLEET_MODELS
            or (key[0] == "Mazda" and key[1].startswith("CX-"))
        )
        thresh = 10 if is_priority else args.min_per_class
        if len(items) >= thresh:
            eligible.append((key, items, is_priority))
    eligible.sort(key=lambda x: (x[2], len(x[1])), reverse=True)
    kept = eligible[: args.max_classes - 1]
    print(f"[GND-S1] Retained {len(kept)} ground classes ({sum(len(x[1]) for x in kept)} positive images)", flush=True)

    # 6. Quarantined NOT_A_VEHICLE (COCO zero-vehicle + YOLOX < 0.15 veto)
    yolox_onnx = download_file(YOLOX_NANO_URL, dl_dir / "yolox_nano.onnx", "YOLOX-Nano")
    max_veh_score = make_yolox_veto(yolox_onnx)
    coco_ann_zip = download_file(COCO_ANN_ZIP_URL, dl_dir / "annotations_trainval2017.zip", "COCO annotations")
    coco_val_zip = download_file(COCO_VAL_ZIP_URL, dl_dir / "val2017.zip", "COCO val2017")
    with zipfile.ZipFile(coco_ann_zip) as zf:
        coco_val = json.loads(zf.read("annotations/instances_val2017.json"))
    forb = {a["image_id"] for a in coco_val["annotations"] if a["category_id"] in COCO_FORBIDDEN_CAT_IDS}
    cand_imgs = [im for im in coco_val["images"] if im["id"] not in forb]
    rng.shuffle(cand_imgs)
    neg_items: list[tuple[str, float]] = []
    vetoed = 0
    with zipfile.ZipFile(coco_val_zip) as zf:
        for meta in cand_imgs:
            if len(neg_items) >= args.max_negs:
                break
            try:
                im = Image.open(io.BytesIO(zf.read(f"val2017/{meta['file_name']}"))).convert("RGB")
            except Exception:
                continue
            if max_veh_score(im) >= 0.15:
                vetoed += 1
                continue
            img_seq += 1
            rel = f"neg_{img_seq:07d}.jpg"
            if save_resized_pil(im, img_dir / rel, max_side=320):
                neg_items.append((rel, 2010.0))
                meta_extra[rel] = ("coco_qneg", False, "")
    print(f"[GND-S1] NOT_A_VEHICLE quarantined: kept={len(neg_items)}, vetoed={vetoed}", flush=True)

    all_entries = [(k, v) for k, v, _ in kept] + [((NOT_A_VEHICLE, NOT_A_VEHICLE, "", NOT_A_VEHICLE), neg_items)]
    bg_cid = len(all_entries) - 1
    classes = []
    makes_set = set()
    for cid, ((mk, md, yr_str, body), _) in enumerate(all_entries):
        makes_set.add(mk)
        dims = DEFAULT_DIMS_V4.get(body, DEFAULT_DIMS_V4["Sedan"])
        classes.append({"id": cid, "make": mk, "model": md, "year": yr_str, "body": body, "dims": dims})

    makes_list = sorted([m for m in makes_set if m != NOT_A_VEHICLE]) + [NOT_A_VEHICLE]
    make_to_idx = {m: i for i, m in enumerate(makes_list)}

    train_rows, val_rows = [], []
    for cid, ((mk, md, yr_str, body), items) in enumerate(all_entries):
        items_s = list(items)
        rng.shuffle(items_s)
        n_val = max(2, int(round(len(items_s) * 0.10)))
        mk_i = make_to_idx[mk]
        bd_i = BODY_TO_IDX_V4.get(body, 0)
        for idx, (rel, y_mid) in enumerate(items_s):
            src, aud, prompt = meta_extra.get(rel, ("unknown", False, ""))
            row = {
                "file": rel, "cid": cid, "mid": mk_i, "bid": bd_i,
                "year": round(y_mid, 1), "source": src, "audit": aud, "prompt": prompt,
            }
            if idx < n_val:
                val_rows.append(row)
            else:
                train_rows.append(row)

    (ds_dir / "ground_classes_v4.txt").write_text(
        "\n".join(
            f"{c['make']}|{c['model']}|{c['year']}|{c['body']}|{c['dims'][0]:.2f}|{c['dims'][1]:.2f}|{c['dims'][2]:.2f}"
            for c in classes
        ) + "\n",
        encoding="utf-8",
    )
    (ds_dir / "ground_makes_v4.txt").write_text("\n".join(makes_list) + "\n", encoding="utf-8")
    (ds_dir / "ground_body_types_v4.txt").write_text("\n".join(BODY_TYPES_V4) + "\n", encoding="utf-8")
    (ds_dir / "manifest.json").write_text(json.dumps({
        "schema": "kokoho_ground_v4",
        "classes": classes,
        "makes": makes_list,
        "body_types": BODY_TYPES_V4,
        "bg_class_id": bg_cid,
        "train": train_rows,
        "val": val_rows,
        "summary": {
            "num_classes": len(classes),
            "train_count": len(train_rows),
            "val_count": len(val_rows),
            "by_source": dict(Counter(r["source"] for r in train_rows + val_rows)),
        },
    }), encoding="utf-8")

    cs_path = work / "audit_ground_v4_contact_sheet.jpg"
    if audit_tiles:
        make_contact_sheet(audit_tiles, cs_path)

    tar_path = work / "ground_v4_ds.tar.gz"
    with tarfile.open(tar_path, "w:gz") as tf:
        tf.add(ds_dir, arcname="ground_v4_ds")

    print(
        f"[GND-S1] Complete in {time.time()-t0:.1f}s: classes={len(classes)} "
        f"train={len(train_rows)} val={len(val_rows)} tar={tar_path.stat().st_size/1e6:.1f} MB",
        flush=True,
    )
    if not args.skip_hf_upload:
        hf_artifacts.upload_file(tar_path, "datasets/cv4_ground/ground_v4_ds.tar.gz", "cv4 ground stage1 dataset")
        if cs_path.is_file():
            hf_artifacts.upload_file(cs_path, "datasets/cv4_ground/audit_ground_v4_contact_sheet.jpg", "cv4 ground wikimedia audit sheet")


if __name__ == "__main__":
    main()
