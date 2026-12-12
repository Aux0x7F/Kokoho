#!/usr/bin/env python3
"""
Kokoho MLOps v2 - Aircraft v4 Stage 1: CPU High-RAM Dataset Curation.

Combines three permissive/open sources:
  1. `dcskycam/helicopter-classification` (CC-BY-4.0, 8,100 ground-looking-up skycam crops + sky negatives)
  2. `a2015003713/military-aircraft-detection-dataset` (103 military aircraft + 11 airliners, GT-box cropped)
  3. Wikimedia Commons (PD-USGov / CC0 / CC-BY) US GA, DHS AMO, LE helicopters, and regional airliners

Uploads `aircraft_v4_ds.tar.gz` + `audit_air_v4_contact_sheet.jpg` to private HF repo
`Aux-0x7F/kokoho-cv3-artifacts/datasets/cv4_aircraft/`.
"""

from __future__ import annotations

import argparse
import csv
import json
import os
import random
import shutil
import tarfile
import time
from collections import Counter, defaultdict
from pathlib import Path

from huggingface_hub import snapshot_download
from PIL import Image

import hf_artifacts
from aircraft_v4_taxonomy import (
    AIRFRAME_TO_IDX,
    AIRFRAME_TYPES,
    NOT_AN_AIRCRAFT,
    WIKIMEDIA_AIR_SPECS,
    resolve_aircraft_code,
)
from siglip2_auditor import make_contact_sheet
from wikimedia_dvids_harvester import harvest_spec_list


def save_resized(img: Image.Image, out_path: Path, max_side: int = 384) -> bool:
    try:
        im = img.convert("RGB")
        w, h = im.size
        if min(w, h) < 28:
            return False
        if max(w, h) > max_side:
            s = max_side / float(max(w, h))
            im = im.resize((max(32, int(w * s)), max(32, int(h * s))), Image.Resampling.BILINEAR)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        im.save(out_path, format="JPEG", quality=88)
        return True
    except Exception:
        return False


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--work-dir", type=Path, default=Path("/content/work_air_v4_s1"))
    ap.add_argument("--max-per-class", type=int, default=450)
    ap.add_argument("--min-per-class", type=int, default=12)
    ap.add_argument("--skip-wikimedia", action="store_true")
    ap.add_argument("--skip-hf-upload", action="store_true")
    args = ap.parse_args()

    t0 = time.time()
    rng = random.Random(20261211)
    work = args.work_dir
    ds_dir = work / "aircraft_v4_ds"
    img_dir = ds_dir / "images"
    shutil.rmtree(ds_dir, ignore_errors=True)
    img_dir.mkdir(parents=True, exist_ok=True)

    # raw_samples: key=(airframe, mfr, model, span) -> list of (rel_file, source, needs_siglip_audit)
    by_class: dict[tuple[str, str, str, float], list[dict]] = defaultdict(list)
    neg_samples: list[dict] = []
    idx_counter = 0

    # 1. DCSkyCam Helicopter Classification (CC-BY-4.0, exact ground-to-sky Kokoho geometry!)
    print("[AIR-S1] Downloading dcskycam/helicopter-classification via Xet...", flush=True)
    dc_root = Path(snapshot_download(
        repo_id="dcskycam/helicopter-classification",
        repo_type="dataset",
        max_workers=24,
        token=os.environ.get("HF_TOKEN") or None,
    ))
    meta_csv = dc_root / "train" / "metadata.csv"
    dc_pos = 0
    dc_neg = 0
    with meta_csv.open("r", encoding="utf-8", errors="replace") as f:
        for row in csv.DictReader(f):
            fn = (row.get("file_name") or "").strip()
            htype = (row.get("helicopter_type") or "").strip().lower()
            sub = (row.get("heli_subtype") or "").strip()
            src_p = dc_root / "train" / fn
            if not src_p.is_file():
                continue
            rel = f"dc_{idx_counter:06d}.jpg"
            idx_counter += 1
            try:
                im = Image.open(src_p)
                if not save_resized(im, img_dir / rel):
                    continue
            except Exception:
                continue
            if htype == "helicopter" and sub and sub.lower() != "none":
                cls_key = resolve_aircraft_code(sub)
                by_class[cls_key].append({"file": rel, "source": "dcskycam", "audit": False})
                dc_pos += 1
            else:
                neg_samples.append({"file": rel, "source": "dcskycam_neg", "audit": False})
                dc_neg += 1
    print(f"[AIR-S1] DCSkyCam loaded: pos={dc_pos} sky_neg={dc_neg}", flush=True)

    # 2. Military Aircraft Detection Dataset (103 military + 11 commercial airliners)
    print("[AIR-S1] Downloading a2015003713/military-aircraft-detection-dataset via Xet...", flush=True)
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
    print(f"[AIR-S1] MADD image index built: {len(madd_index)} files", flush=True)

    madd_crops = 0
    for split_json in ("train.json", "val.json"):
        jp = madd_root / "annotations" / "coco" / split_json
        if not jp.is_file():
            continue
        coco = json.loads(jp.read_text(encoding="utf-8"))
        cat_map = {int(c["id"]): str(c["name"]) for c in coco.get("categories", [])}
        img_map = {int(im["id"]): im for im in coco.get("images", [])}
        anns_by_img = defaultdict(list)
        for a in coco.get("annotations", []):
            anns_by_img[int(a["image_id"])].append(a)

        for img_id, anns in anns_by_img.items():
            im_meta = img_map.get(img_id)
            if not im_meta:
                continue
            fn = im_meta["file_name"]
            base_name = Path(fn).name
            cand_paths = [
                madd_root / "images" / base_name[0] / base_name if base_name else madd_root / fn,
                madd_root / fn,
                madd_root / "images" / fn,
                madd_root / "images" / split_json.replace(".json", "") / fn,
            ]
            src_p = next((p for p in cand_paths if p.is_file()), None) or madd_index.get(base_name)
            if src_p is None:
                continue
            try:
                base_im = Image.open(src_p).convert("RGB")
                iw, ih = base_im.size
            except Exception:
                continue
            for a in anns:
                cat_name = cat_map.get(int(a["category_id"]), "")
                if not cat_name:
                    continue
                cls_key = resolve_aircraft_code(cat_name)
                if len(by_class[cls_key]) >= args.max_per_class * 2:
                    continue
                bx, by, bw, bh = [float(v) for v in a["bbox"]]
                if bw < 32 or bh < 24:
                    continue
                mx, my = bw * 0.10, bh * 0.10
                x1 = max(0, int(bx - mx))
                y1 = max(0, int(by - my))
                x2 = min(iw, int(bx + bw + mx))
                y2 = min(ih, int(by + bh + my))
                crop = base_im.crop((x1, y1, x2, y2))
                rel = f"madd_{idx_counter:06d}.jpg"
                idx_counter += 1
                if save_resized(crop, img_dir / rel):
                    by_class[cls_key].append({"file": rel, "source": "madd", "audit": False})
                    madd_crops += 1
    print(f"[AIR-S1] MADD GT-box crops extracted: {madd_crops} across {len(by_class)} total classes", flush=True)
    assert madd_crops >= 10000, f"MADD extraction failed: expected >= 10000 crops, got {madd_crops}"

    # 3. Wikimedia Commons (PD-USGov / CC0 / CC-BY) US GA, DHS AMO & LE helicopters
    wiki_count = 0
    if not args.skip_wikimedia:
        print("[AIR-S1] Harvesting Wikimedia Commons (PD-USGov/CC0/CC-BY) US GA & LE aircraft...", flush=True)
        wiki_dir = work / "wiki_air_raw"
        harvested = harvest_spec_list(WIKIMEDIA_AIR_SPECS, wiki_dir, max_workers=2)
        for rec in harvested:
            cls_key = resolve_aircraft_code(rec["code"])
            src_p = wiki_dir / rec["file"]
            rel = f"wiki_{idx_counter:06d}.jpg"
            idx_counter += 1
            try:
                if save_resized(Image.open(src_p), img_dir / rel):
                    by_class[cls_key].append({
                        "file": rel,
                        "source": "wikimedia",
                        "audit": True,
                        "license": rec.get("license", ""),
                    })
                    wiki_count += 1
            except Exception:
                continue
        print(f"[AIR-S1] Wikimedia Commons harvested: {wiki_count} permissive images", flush=True)

    # Filter & cap classes cleanly
    kept_classes = sorted(
        [(k, v) for k, v in by_class.items() if len(v) >= args.min_per_class],
        key=lambda kv: (kv[0][0], kv[0][1], kv[0][2]),
    )
    classes_meta = []
    manufacturers = sorted({k[1] for k, _ in kept_classes} | {NOT_AN_AIRCRAFT})
    mfr_to_idx = {m: i for i, m in enumerate(manufacturers)}

    train_rows: list[dict] = []
    val_rows: list[dict] = []
    audit_tiles: list[tuple[Path, str]] = []

    for cid, (cls_key, items) in enumerate(kept_classes):
        airframe, mfr, model, span = cls_key
        rng.shuffle(items)
        items = items[: args.max_per_class]
        classes_meta.append({
            "id": cid,
            "airframe": airframe,
            "manufacturer": mfr,
            "model": model,
            "wingspan_m": span,
            "count": len(items),
        })
        aid = AIRFRAME_TO_IDX[airframe]
        mid = mfr_to_idx[mfr]
        n_val = max(2, int(round(len(items) * 0.12)))
        for idx, it in enumerate(items):
            row = {
                "file": it["file"],
                "cid": cid,
                "aid": aid,
                "mid": mid,
                "source": it["source"],
                "audit": it["audit"],
                "prompt": f"a photo of a {mfr} {model} {airframe.lower()} flying or parked outdoors",
            }
            if idx < n_val:
                val_rows.append(row)
            else:
                train_rows.append(row)
            if it["source"] == "wikimedia" and len(audit_tiles) < 64:
                audit_tiles.append((img_dir / it["file"], f"{airframe[:4]}:{model[:16]}"))

    # Add NOT_AN_AIRCRAFT negative class (DCSkyCam real sky negatives)
    bg_cid = len(classes_meta)
    classes_meta.append({
        "id": bg_cid,
        "airframe": NOT_AN_AIRCRAFT,
        "manufacturer": NOT_AN_AIRCRAFT,
        "model": NOT_AN_AIRCRAFT,
        "wingspan_m": 0.0,
        "count": len(neg_samples),
    })
    rng.shuffle(neg_samples)
    neg_samples = neg_samples[: min(len(neg_samples), 2400)]
    n_val_neg = max(20, int(round(len(neg_samples) * 0.12)))
    for idx, it in enumerate(neg_samples):
        row = {
            "file": it["file"],
            "cid": bg_cid,
            "aid": AIRFRAME_TO_IDX[NOT_AN_AIRCRAFT],
            "mid": mfr_to_idx[NOT_AN_AIRCRAFT],
            "source": it["source"],
            "audit": False,
            "prompt": "",
        }
        if idx < n_val_neg:
            val_rows.append(row)
        else:
            train_rows.append(row)

    # Write pipe-delimited Android taxonomy file + manifest.json
    txt_lines = [
        f"{c['airframe']}|{c['manufacturer']}|{c['model']}|{c['wingspan_m']:.2f}"
        for c in classes_meta
    ]
    (ds_dir / "aircraft_classes_v4.txt").write_text("\n".join(txt_lines) + "\n", encoding="utf-8")
    (ds_dir / "aircraft_types_v4.txt").write_text("\n".join(AIRFRAME_TYPES) + "\n", encoding="utf-8")
    (ds_dir / "aircraft_manufacturers_v4.txt").write_text("\n".join(manufacturers) + "\n", encoding="utf-8")

    manifest = {
        "schema": "kokoho_aircraft_v4",
        "classes": classes_meta,
        "airframe_types": AIRFRAME_TYPES,
        "manufacturers": manufacturers,
        "bg_class_id": bg_cid,
        "train": train_rows,
        "val": val_rows,
        "summary": {
            "num_classes": len(classes_meta),
            "train_count": len(train_rows),
            "val_count": len(val_rows),
            "by_source": dict(Counter(r["source"] for r in train_rows + val_rows)),
        },
    }
    (ds_dir / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")

    contact_sheet = work / "audit_air_v4_contact_sheet.jpg"
    if audit_tiles:
        make_contact_sheet(audit_tiles, contact_sheet)

    tar_path = work / "aircraft_v4_ds.tar.gz"
    with tarfile.open(tar_path, "w:gz") as tf:
        tf.add(ds_dir, arcname="aircraft_v4_ds")

    print(
        f"[AIR-S1] Complete in {time.time()-t0:.1f}s: classes={len(classes_meta)} "
        f"train={len(train_rows)} val={len(val_rows)} tar={tar_path.stat().st_size/1e6:.1f} MB",
        flush=True,
    )
    if not args.skip_hf_upload:
        hf_artifacts.upload_file(tar_path, "datasets/cv4_aircraft/aircraft_v4_ds.tar.gz", "cv4 aircraft stage1 dataset")
        if contact_sheet.is_file():
            hf_artifacts.upload_file(contact_sheet, "datasets/cv4_aircraft/audit_air_v4_contact_sheet.jpg", "cv4 aircraft wikimedia audit sheet")


if __name__ == "__main__":
    main()
