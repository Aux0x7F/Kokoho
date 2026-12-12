#!/usr/bin/env python3
"""
Kokoho MLOps v2 - Vehicle MMR Stage 1: Multi-Decade Street + Quarantined NOT_A_VEHICLE Builder.

Designed to run strictly on a Colab CPU (--high-mem) runtime (ZERO GPU credits spent on I/O):
  1. VMMRdb (CC BY 4.0, 1995-2016 US street photos, Dropbox zip):
     Pre-indexes ZipInfo entries in memory, enforces per-class caps BEFORE decompression, sorts
     selected members by `header_offset` for sequential SSD reads, and resizes in parallel via
     `ProcessPoolExecutor` with progress logs every 5,000 entries.
  2. Unit293/car_models_3887 (Option A, 2015-2024 modern coverage):
     Downloads `data_full.csv` (31 MB) and `train.zip` (5.98 GB) ONCE via Xet high-performance
     `hf_hub_download(..., repo_type="dataset")` (`HF_XET_HIGH_PERFORMANCE=1`, NEVER `streaming=True`),
     joins exact CSV columns (`brand, model, from_year, to_year, body_style, dir_path, image_file_names`),
     scans `train.zip` sequentially sorted by `header_offset` with `ProcessPoolExecutor` and a hard
     12-minute wall-clock guard.
  3. tanganke/stanford_cars (HF Xet parquet, clean `train` + `test` splits, 16,185 US street photos).
  4. Strict 3-Gate Quarantined `NOT_A_VEHICLE` class: COCO 2017 exhaustive zero-vehicle images
     vetoed by independent Apache-2.0 Megvii YOLOX-Nano (`conf < 0.15`), exporting 64-tile
     `vmmr_neg_contact_sheet.jpg` + `vmmr_neg_audit.json`.

Persists the final `vmmr_v3_ds.tar.gz` once to `Aux-0x7F/kokoho-cv3-artifacts/datasets/vmmr_v3/`.
"""

from __future__ import annotations

import argparse
import ast
import concurrent.futures
import csv
import io
import json
import os
import random
import re
import tarfile
import time
import urllib.request
import zipfile
from collections import defaultdict
from pathlib import Path

os.environ.setdefault("HF_XET_HIGH_PERFORMANCE", "1")

import hf_artifacts
from vmmr_taxonomy import (
    BODY_TO_IDX,
    BODY_TYPES,
    DEFAULT_DIMS,
    DOMAIN_FLEET_MODELS,
    NOT_A_VEHICLE,
    US_TARGET_MAKES,
    canonical_make,
    infer_body_type,
    normalize_model_name,
    year_bucket,
)

YOLOX_NANO_URL = "https://github.com/Megvii-BaseDetection/YOLOX/releases/download/0.1.1rc0/yolox_nano.onnx"
VMMRDB_DROPBOX_URL = "https://www.dropbox.com/s/uwa7c5uz7cac7cw/VMMRdb.zip?dl=1"
COCO_VAL_ZIP_URL = "http://images.cocodataset.org/zips/val2017.zip"
COCO_ANN_ZIP_URL = "http://images.cocodataset.org/annotations/annotations_trainval2017.zip"
COCO_FORBIDDEN_CAT_IDS = {3, 4, 6, 7, 8}
YOLOX_VEHICLE_CLASS_IDS = {2, 3, 5, 7}


def download_file(url: str, dst: Path, desc: str = "") -> Path:
    dst.parent.mkdir(parents=True, exist_ok=True)
    if dst.is_file() and dst.stat().st_size > 1024:
        print(f"[DL] Cached {dst.name} ({dst.stat().st_size / 1e6:.1f} MB)", flush=True)
        return dst
    tmp = dst.with_suffix(dst.suffix + ".part")
    print(f"[DL] {desc or dst.name} <- {url}", flush=True)
    t0 = time.time()
    req = urllib.request.Request(url, headers={"User-Agent": "KokohoMLOps/3.1"})
    with urllib.request.urlopen(req, timeout=240) as r, tmp.open("wb") as out:
        total = int(r.headers.get("Content-Length") or 0)
        done = 0
        last_pct = -10
        while True:
            buf = r.read(4 << 20)
            if not buf:
                break
            out.write(buf)
            done += len(buf)
            if total > 0:
                pct = int(100 * done / total)
                if pct >= last_pct + 15:
                    rate = (done / 1e6) / max(0.1, time.time() - t0)
                    print(f"     {dst.name}: {pct}% ({done/1e6:.1f}/{total/1e6:.1f} MB, {rate:.1f} MB/s)", flush=True)
                    last_pct = pct
    tmp.replace(dst)
    print(f"[DL] Done {dst.name} in {time.time() - t0:.1f}s", flush=True)
    return dst


def _worker_resize_bytes(task: tuple[bytes, str, int]) -> bool:
    """Top-level picklable worker for ProcessPoolExecutor JPEG decode + <=320px resize."""
    raw, dst_str, max_side = task
    from PIL import Image
    try:
        im = Image.open(io.BytesIO(raw)).convert("RGB")
        w, h = im.size
        if min(w, h) < 28:
            return False
        if max(w, h) > max_side:
            s = max_side / float(max(w, h))
            im = im.resize((max(1, int(round(w * s))), max(1, int(round(h * s)))), Image.BILINEAR)
        im.save(dst_str, format="JPEG", quality=88)
        return True
    except Exception:
        return False


def save_resized_pil(img, dst: Path, max_side: int = 320) -> bool:
    from PIL import Image
    try:
        im = img.convert("RGB")
        w, h = im.size
        if min(w, h) < 28:
            return False
        if max(w, h) > max_side:
            s = max_side / float(max(w, h))
            im = im.resize((max(1, int(round(w * s))), max(1, int(round(h * s)))), Image.BILINEAR)
        im.save(dst, format="JPEG", quality=88)
        return True
    except Exception:
        return False


def make_yolox_veto(yolox_onnx: Path):
    import numpy as np
    import onnxruntime as ort
    from PIL import Image
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = min(8, os.cpu_count() or 4)
    sess = ort.InferenceSession(str(yolox_onnx), sess_options=opts, providers=["CPUExecutionProvider"])
    in_name = sess.get_inputs()[0].name

    def max_veh_score(im: Image.Image) -> float:
        w, h = im.size
        sc = min(416.0 / max(w, 1), 416.0 / max(h, 1))
        nw, nh = max(1, int(round(w * sc))), max(1, int(round(h * sc)))
        canvas = Image.new("RGB", (416, 416), (114, 114, 114))
        canvas.paste(im.resize((nw, nh), Image.BILINEAR), (0, 0))
        arr = np.asarray(canvas, dtype=np.float32)[:, :, ::-1]
        inp = np.transpose(arr, (2, 0, 1))[None, ...]
        out = sess.run(None, {in_name: inp})[0][0]
        veh = out[:, 4:5] * out[:, [5 + c for c in sorted(YOLOX_VEHICLE_CLASS_IDS)]]
        return float(veh.max()) if veh.size else 0.0

    return max_veh_score


def make_neg_contact_sheet(paths: list[Path], out_path: Path) -> None:
    from PIL import Image, ImageDraw
    tw, th = 192, 144
    sheet = Image.new("RGB", (8 * tw, 8 * th), (18, 22, 30))
    draw = ImageDraw.Draw(sheet)
    for idx, p in enumerate(paths[:64]):
        r, c = divmod(idx, 8)
        ox, oy = c * tw, r * th
        try:
            im = Image.open(p).convert("RGB")
            s = min(tw / max(im.width, 1), th / max(im.height, 1))
            nw, nh = max(1, int(round(im.width * s))), max(1, int(round(im.height * s)))
            sheet.paste(im.resize((nw, nh), Image.BILINEAR), (ox + (tw - nw) // 2, oy + (th - nh) // 2))
            draw.rectangle([ox, oy, ox + tw, oy + 15], fill=(10, 14, 22))
            draw.text((ox + 4, oy + 2), f"#{idx+1} NOT_A_VEHICLE", fill=(140, 235, 175))
        except Exception:
            pass
    out_path.parent.mkdir(parents=True, exist_ok=True)
    sheet.save(out_path, format="JPEG", quality=88)


def _extract_zip_batch_sequential(
    zf: zipfile.ZipFile,
    planned: list[tuple[zipfile.ZipInfo, tuple[str, str, str, str], float, str]],
    img_dir: Path,
    buckets: dict,
    tag: str,
    pool: concurrent.futures.ProcessPoolExecutor,
    wall_timeout_s: float = 720.0,
) -> int:
    """Read planned ZipInfo entries in strict header_offset order and resize in parallel batches."""
    planned.sort(key=lambda item: item[0].header_offset)
    t0 = time.time()
    kept = 0
    batch_sz = 256
    total = len(planned)
    for start in range(0, total, batch_sz):
        if time.time() - t0 > wall_timeout_s:
            print(f"[VMMR-S1] {tag} hit wall-clock guard ({wall_timeout_s:.0f}s) after {kept}/{total}; stopping cleanly.", flush=True)
            break
        chunk = planned[start : start + batch_sz]
        tasks = []
        meta = []
        for zinfo, key, yr_mid, rel in chunk:
            try:
                raw = zf.read(zinfo)
            except Exception:
                continue
            dst = str(img_dir / rel)
            tasks.append((raw, dst, 320))
            meta.append((key, rel, yr_mid))
        if tasks:
            ok_flags = list(pool.map(_worker_resize_bytes, tasks, chunksize=16))
            for ok, (key, rel, yr_mid) in zip(ok_flags, meta):
                if ok:
                    buckets[key].append((rel, yr_mid))
                    kept += 1
        done = min(start + batch_sz, total)
        if done == total or (done // 5000) > (start // 5000):
            print(f"[VMMR-S1] {tag}: {done}/{total} extracted, {kept} saved ({time.time() - t0:.1f}s)", flush=True)
    return kept


def _parse_int_year(raw: str) -> int:
    m = re.search(r"(19|20)\d{2}", str(raw or ""))
    return int(m.group(0)) if m else 0


def _parse_unit293_filenames(raw: str) -> list[str]:
    s = (raw or "").strip()
    if not s:
        return []
    if s.startswith("["):
        try:
            vals = ast.literal_eval(s)
            if isinstance(vals, (list, tuple)):
                return [str(v).strip() for v in vals if str(v).strip()]
        except Exception:
            pass
    return [tok.strip().strip("'\"") for tok in s.split(",") if tok.strip()]


def build_vmmr_dataset(
    work_dir: Path,
    include_unit293: bool = True,
    max_per_class: int = 380,
    min_per_class: int = 25,
    max_classes: int = 360,
    max_negs: int = 2600,
    seed: int = 42,
) -> Path:
    from datasets import load_dataset
    from PIL import Image

    rng = random.Random(seed)
    dl_dir = work_dir / "dl"
    ds_dir = work_dir / "vmmr_v3_ds"
    img_dir = ds_dir / "images"
    img_dir.mkdir(parents=True, exist_ok=True)

    buckets: dict[tuple[str, str, str, str], list[tuple[str, float]]] = defaultdict(list)
    planned_counts: dict[tuple[str, str, str, str], int] = defaultdict(int)
    img_seq = 0
    n_workers = max(2, min(8, os.cpu_count() or 4))

    def class_cap(mk: str, md: str) -> int:
        return max_per_class * 2 if (mk, md) in DOMAIN_FLEET_MODELS else max_per_class

    with concurrent.futures.ProcessPoolExecutor(max_workers=n_workers) as pool:
        # 1. VMMRdb (CC BY 4.0, 1995-2016 US street photos) - sequential offset scan + parallel resize
        vmmr_zip = download_file(VMMRDB_DROPBOX_URL, dl_dir / "VMMRdb.zip", "VMMRdb full zip")
        print("[VMMR-S1] Indexing VMMRdb.zip headers in memory...", flush=True)
        with zipfile.ZipFile(vmmr_zip) as zf:
            infos = [zi for zi in zf.infolist() if not zi.is_dir() and zi.filename.lower().endswith((".jpg", ".jpeg", ".png"))]
            rng.shuffle(infos)
            planned = []
            for zi in infos:
                parts = Path(zi.filename).parts
                if len(parts) < 2:
                    continue
                folder = parts[-2].lower()
                toks = folder.split("_")
                if len(toks) < 3 or not toks[-1].isdigit():
                    continue
                yr = int(toks[-1])
                if yr < 1995 or yr > 2026:
                    continue
                mk = canonical_make(toks[0])
                if mk not in US_TARGET_MAKES:
                    continue
                md = normalize_model_name(mk, " ".join(toks[1:-1]))
                if not md or len(md) < 2:
                    continue
                yr_str, yr_mid = year_bucket(yr, yr, mk, md)
                body = infer_body_type(folder, mk, md)
                key = (mk, md, yr_str, body)
                if planned_counts[key] >= class_cap(mk, md):
                    continue
                planned_counts[key] += 1
                img_seq += 1
                planned.append((zi, key, yr_mid, f"vmmr_{img_seq:07d}.jpg"))
            print(f"[VMMR-S1] VMMRdb planned {len(planned)} images across {len(planned_counts)} classes (from {len(infos)} entries)", flush=True)
            _extract_zip_batch_sequential(zf, planned, img_dir, buckets, "VMMRdb", pool, wall_timeout_s=720.0)
        # Free 12.35 GB zip immediately after extraction to keep disk lean
        vmmr_zip.unlink(missing_ok=True)

        # 2. Unit293/car_models_3887 (Option A: Xet hf_hub_download once -> exact CSV join -> sequential zip scan)
        if include_unit293:
            try:
                t_u0 = time.time()
                csv_path = hf_artifacts.download_dataset_file("Unit293/car_models_3887", "data_full.csv", dl_dir / "unit293")
                u_zip_path = hf_artifacts.download_dataset_file("Unit293/car_models_3887", "train.zip", dl_dir / "unit293")
                # Build lookup from normalized dir_path and filename -> (mk, md, yr_str, yr_mid, body)
                by_fname: dict[str, tuple[tuple[str, str, str, str], float]] = {}
                by_dir: dict[str, tuple[tuple[str, str, str, str], float]] = {}
                with csv_path.open("r", encoding="utf-8", errors="ignore", newline="") as f:
                    for row in csv.DictReader(f):
                        mk = canonical_make(row.get("brand") or "")
                        if mk not in US_TARGET_MAKES:
                            continue
                        yf = _parse_int_year(row.get("from_year") or "")
                        yt = _parse_int_year(row.get("to_year") or "") or yf
                        if max(yf, yt) < 2012:
                            continue  # VMMRdb already covers 1995-2016 US street photos
                        md = normalize_model_name(mk, row.get("model") or "")
                        if not md or len(md) < 2:
                            continue
                        yr_str, yr_mid = year_bucket(yf, yt, mk, md)
                        body = infer_body_type(f"{row.get('body_style', '')} {row.get('segment', '')}", mk, md)
                        entry = ((mk, md, yr_str, body), yr_mid)
                        dpath = (row.get("dir_path") or "").strip().strip("/\\").lower()
                        if dpath:
                            by_dir[Path(dpath).name] = entry
                        for fn in _parse_unit293_filenames(row.get("image_file_names") or ""):
                            by_fname[Path(fn).name.lower()] = entry
                print(f"[VMMR-S1] Unit293 CSV indexed: {len(by_fname)} filenames, {len(by_dir)} dirs ({time.time()-t_u0:.1f}s)", flush=True)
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
                        if planned_counts[key] >= class_cap(key[0], key[1]):
                            continue
                        planned_counts[key] += 1
                        img_seq += 1
                        u_planned.append((zi, key, yr_mid, f"u293_{img_seq:07d}.jpg"))
                    print(f"[VMMR-S1] Unit293 planned {len(u_planned)} modern images (from {len(u_infos)} zip entries)", flush=True)
                    _extract_zip_batch_sequential(zf, u_planned, img_dir, buckets, "Unit293", pool, wall_timeout_s=720.0)
                u_zip_path.unlink(missing_ok=True)
            except Exception as exc:
                print(f"[VMMR-S1] Unit293 warning (continuing cleanly): {exc}", flush=True)

    # 3. tanganke/stanford_cars (HF Xet parquet, train + test only)
    try:
        t_s0 = time.time()
        print("[VMMR-S1] Loading tanganke/stanford_cars (train + test parquet)...", flush=True)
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
                mk = canonical_make(toks[0])
                if mk not in US_TARGET_MAKES:
                    continue
                md = normalize_model_name(mk, " ".join(toks[1:-1]))
                if not md or len(md) < 2:
                    continue
                yr_str, yr_mid = year_bucket(yr, yr, mk, md)
                body = infer_body_type(cname, mk, md)
                key = (mk, md, yr_str, body)
                if len(buckets[key]) >= class_cap(mk, md):
                    continue
                img_seq += 1
                rel = f"scars_{img_seq:07d}.jpg"
                if save_resized_pil(row["image"], img_dir / rel, max_side=320):
                    buckets[key].append((rel, yr_mid))
                    sc_kept += 1
        print(f"[VMMR-S1] Stanford Cars added {sc_kept} street images in {time.time() - t_s0:.1f}s", flush=True)
    except Exception as exc:
        print(f"[VMMR-S1] Stanford Cars skipped ({exc})", flush=True)

    # Select top classes (always retaining DOMAIN_FLEET_MODELS with >= 15 samples)
    eligible = []
    for key, items in buckets.items():
        is_fleet = (key[0], key[1]) in DOMAIN_FLEET_MODELS
        if len(items) >= (15 if is_fleet else min_per_class):
            eligible.append((key, items, is_fleet))
    eligible.sort(key=lambda x: (x[2], len(x[1])), reverse=True)
    kept = eligible[: max_classes - 1]
    print(f"[VMMR-S1] Kept {len(kept)} vehicle classes ({sum(len(x[1]) for x in kept)} vehicle images)", flush=True)

    # 4. Quarantined NOT_A_VEHICLE class (COCO exhaustive zero-vehicle + YOLOX < 0.15 veto)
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
    neg_paths: list[Path] = []
    vetoed = 0
    t_n0 = time.time()
    with zipfile.ZipFile(coco_val_zip) as zf:
        for idx, meta in enumerate(cand_imgs, start=1):
            if len(neg_items) >= max_negs:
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
            dst = img_dir / rel
            if save_resized_pil(im, dst, max_side=320):
                neg_items.append((rel, 2010.0))
                neg_paths.append(dst)
            if idx % 500 == 0:
                print(f"[VMMR-S1] NOT_A_VEHICLE scan: {idx}/{len(cand_imgs)}, kept={len(neg_items)}, vetoed={vetoed} ({time.time()-t_n0:.1f}s)", flush=True)

    print(f"[VMMR-S1] NOT_A_VEHICLE quarantined: {len(neg_items)} kept, {vetoed} YOLOX-vetoed in {time.time()-t_n0:.1f}s", flush=True)
    make_neg_contact_sheet(neg_paths[:64], ds_dir / "vmmr_neg_contact_sheet.jpg")
    (ds_dir / "vmmr_neg_audit.json").write_text(
        json.dumps({"kept": len(neg_items), "yolox_vetoed": vetoed, "coco_candidates": len(cand_imgs)}, indent=2),
        encoding="utf-8",
    )

    classes = []
    makes_set = set()
    train_rows, val_rows = [], []

    all_entries = [(k, v) for k, v, _ in kept] + [((NOT_A_VEHICLE, NOT_A_VEHICLE, "", NOT_A_VEHICLE), neg_items)]
    for cid, ((mk, md, yr_str, body), items) in enumerate(all_entries):
        makes_set.add(mk)
        dims = DEFAULT_DIMS.get(body, DEFAULT_DIMS["Sedan"])
        classes.append({"id": cid, "make": mk, "model": md, "year": yr_str, "body": body, "dims": dims})

    makes_list = sorted([m for m in makes_set if m != NOT_A_VEHICLE]) + [NOT_A_VEHICLE]
    make_to_idx = {m: i for i, m in enumerate(makes_list)}

    for cid, ((mk, md, yr_str, body), items) in enumerate(all_entries):
        items_shuf = list(items)
        rng.shuffle(items_shuf)
        n_val = max(2, int(round(len(items_shuf) * 0.10)))
        mk_i = make_to_idx[mk]
        bd_i = BODY_TO_IDX.get(body, 0)
        for rel, y_mid in items_shuf[:n_val]:
            val_rows.append({"file": rel, "cid": cid, "mid": mk_i, "bid": bd_i, "year": round(y_mid, 1)})
        for rel, y_mid in items_shuf[n_val:]:
            train_rows.append({"file": rel, "cid": cid, "mid": mk_i, "bid": bd_i, "year": round(y_mid, 1)})

    used_files = {r["file"] for r in train_rows} | {r["file"] for r in val_rows}
    for p in img_dir.glob("*.jpg"):
        if p.name not in used_files:
            p.unlink(missing_ok=True)

    (ds_dir / "vehicle_classes.txt").write_text(
        "\n".join(
            f"{c['make']}|{c['model']}|{c['year']}|{c['body']}|{c['dims'][0]:.2f}|{c['dims'][1]:.2f}|{c['dims'][2]:.2f}"
            for c in classes
        ) + "\n",
        encoding="utf-8",
    )
    (ds_dir / "vehicle_makes.txt").write_text("\n".join(makes_list) + "\n", encoding="utf-8")
    (ds_dir / "vehicle_body_types.txt").write_text("\n".join(BODY_TYPES) + "\n", encoding="utf-8")
    (ds_dir / "manifest.json").write_text(
        json.dumps({"classes": classes, "makes": makes_list, "body_types": BODY_TYPES, "train": train_rows, "val": val_rows}),
        encoding="utf-8",
    )

    tar_path = work_dir / "vmmr_v3_ds.tar.gz"
    print(f"[VMMR-S1] Packing {tar_path} (train={len(train_rows)} val={len(val_rows)} classes={len(classes)})...", flush=True)
    with tarfile.open(tar_path, "w:gz") as tf:
        tf.add(ds_dir, arcname="vmmr_v3_ds")
    print(f"[VMMR-S1] Packed {tar_path.stat().st_size / 1e6:.1f} MB", flush=True)
    return tar_path


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--work-dir", type=Path, default=Path("/content/work_vmmr_s1"))
    ap.add_argument("--force", action="store_true")
    ap.add_argument("--no-unit293", action="store_true")
    ap.add_argument("--skip-upload", action="store_true")
    args = ap.parse_args()

    remote_tar = "datasets/vmmr_v3/vmmr_v3_ds.tar.gz"
    if not args.force and not args.skip_upload and hf_artifacts.file_exists(remote_tar):
        print(f"[VMMR-S1] Dataset already persisted at {hf_artifacts.repo_id()}/{remote_tar}; skipping rebuild.", flush=True)
        return

    t0 = time.time()
    tar_path = build_vmmr_dataset(args.work_dir, include_unit293=not args.no_unit293)
    if not args.skip_upload:
        hf_artifacts.upload_file(tar_path, remote_tar, "Stage 1 multi-decade VMMR + Unit293 + NOT_A_VEHICLE dataset")
        hf_artifacts.upload_file(args.work_dir / "vmmr_v3_ds" / "vmmr_neg_contact_sheet.jpg", "datasets/vmmr_v3/vmmr_neg_contact_sheet.jpg", "VMMR NOT_A_VEHICLE 64-tile audit sheet")
        hf_artifacts.upload_file(args.work_dir / "vmmr_v3_ds" / "vmmr_neg_audit.json", "datasets/vmmr_v3/vmmr_neg_audit.json", "VMMR NOT_A_VEHICLE audit report")
    print(f"[VMMR-S1] Complete in {time.time() - t0:.1f}s", flush=True)


if __name__ == "__main__":
    main()
