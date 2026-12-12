#!/usr/bin/env python3
"""
Clean permissive-license image harvester using the official Wikimedia Commons MediaWiki API.

Strict license hygiene:
  - Inspects `extmetadata.LicenseShortName` on every single file.
  - Accepts ONLY Public Domain (`PD`, `PD-USGov`, `Public domain`), `CC0`, `CC BY`, and `CC BY-SA`.
  - Rejects any `NC` (Non-Commercial), `ND` (No-Derivatives), fair-use, or unlabeled copyright image.
  - Deduplicates via 64-bit perceptual difference hash (dHash) and downloads pre-scaled 800px thumbnails
    to respect Wikimedia bandwidth guidelines while staying super fast.
"""

from __future__ import annotations

import hashlib
import io
import json
import time
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path
from typing import Iterable

import numpy as np
from PIL import Image

API_URL = "https://commons.wikimedia.org/w/api.php"
USER_AGENT = "KokohoOpenCVHarvester/4.0 (https://kokoho.tucsoncommunity.online; Apache-2.0 FOSS research)"

ALLOWED_LICENSE_TOKENS = (
    "public domain",
    "pd-usgov",
    "pd-",
    "cc0",
    "cc by",
    "cc-by",
)
DISALLOWED_LICENSE_TOKENS = (
    "nc",
    "nd",
    "fair use",
    "copyright",
    "all rights reserved",
    "non-free",
)


def is_permissive_license(lic_name: str) -> bool:
    low = (lic_name or "").strip().lower()
    if not low:
        return False
    if any(bad in low for bad in DISALLOWED_LICENSE_TOKENS):
        return False
    return any(ok in low for ok in ALLOWED_LICENSE_TOKENS)


def dhash64(img: Image.Image) -> int:
    g = img.convert("L").resize((9, 8), Image.Resampling.BILINEAR)
    arr = np.asarray(g, dtype=np.int16)
    diff = arr[:, 1:] > arr[:, :-1]
    bits = 0
    for b in diff.flatten():
        bits = (bits << 1) | int(b)
    return bits


def _urlopen_with_backoff(url: str, timeout: int = 25, max_retries: int = 4) -> bytes:
    """Polite Wikimedia HTTP GET honoring Retry-After on HTTP 429/503."""
    last_exc: Exception | None = None
    for attempt in range(max_retries + 1):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return r.read()
        except urllib.error.HTTPError as e:
            last_exc = e
            if e.code in (429, 502, 503, 504) and attempt < max_retries:
                ra = e.headers.get("Retry-After")
                try:
                    wait_s = min(60.0, max(2.0, float(ra))) if ra else (3.0 * (2 ** attempt))
                except Exception:
                    wait_s = 3.0 * (2 ** attempt)
                if attempt == 0:
                    print(f"[HARVEST] HTTP {e.code} throttle, backing off {wait_s:.1f}s...", flush=True)
                time.sleep(wait_s)
                continue
            raise
        except Exception as e:
            last_exc = e
            if attempt < max_retries:
                time.sleep(2.0 * (attempt + 1))
                continue
            raise
    raise last_exc or RuntimeError("urlopen failed")


def _api_get(params: dict) -> dict:
    q = urllib.parse.urlencode(params)
    raw = _urlopen_with_backoff(f"{API_URL}?{q}", timeout=25, max_retries=4)
    return json.loads(raw.decode("utf-8"))


def query_commons_candidates(
    category: str | None = None,
    search_query: str | None = None,
    limit: int = 80,
) -> list[dict]:
    """Fetches candidate image metadata + 800px thumb URLs from Wikimedia Commons."""
    out: list[dict] = []
    seen_titles: set[str] = set()

    def _collect(gen_params: dict, max_items: int) -> None:
        cont: dict = {}
        while len(out) < max_items:
            params = {
                "action": "query",
                "format": "json",
                "prop": "imageinfo",
                "iiprop": "url|mime|size|extmetadata",
                "iiurlwidth": "640",
                **gen_params,
                **cont,
            }
            try:
                data = _api_get(params)
            except Exception as e:
                print(f"[HARVEST] API query error ({category or search_query}): {e}", flush=True)
                break
            pages = (data.get("query") or {}).get("pages") or {}
            for p in pages.values():
                title = p.get("title") or ""
                if title in seen_titles:
                    continue
                seen_titles.add(title)
                infos = p.get("imageinfo") or []
                if not infos:
                    continue
                info = infos[0]
                mime = (info.get("mime") or "").lower()
                if mime not in ("image/jpeg", "image/png", "image/webp"):
                    continue
                if int(info.get("width") or 0) < 220 or int(info.get("height") or 0) < 160:
                    continue
                meta = info.get("extmetadata") or {}
                lic = ((meta.get("LicenseShortName") or {}).get("value") or "").strip()
                if not is_permissive_license(lic):
                    continue
                turl = info.get("thumburl") or info.get("url")
                if not turl:
                    continue
                out.append({
                    "title": title,
                    "url": turl,
                    "license": lic,
                    "width": int(info.get("width") or 0),
                    "height": int(info.get("height") or 0),
                })
                if len(out) >= max_items:
                    break
            if "continue" not in data:
                break
            cont = data["continue"]
            time.sleep(0.15)

    if category:
        cat_title = category if category.startswith("Category:") else f"Category:{category}"
        _collect({
            "generator": "categorymembers",
            "gcmtitle": cat_title,
            "gcmtype": "file",
            "gcmlimit": "50",
        }, limit)

    if len(out) < limit and search_query:
        _collect({
            "generator": "search",
            "gsrnamespace": "6",
            "gsrsearch": f"{search_query} filetype:bitmap",
            "gsrlimit": "50",
        }, limit)

    return out[:limit]


def _download_one(cand: dict, dst_dir: Path, prefix: str) -> tuple[Path | None, int, dict]:
    try:
        time.sleep(0.20)
        raw = _urlopen_with_backoff(cand["url"], timeout=20, max_retries=4)
        img = Image.open(io.BytesIO(raw)).convert("RGB")
        w, h = img.size
        if min(w, h) < 160 or max(w, h) / max(1, min(w, h)) > 3.6:
            return None, 0, cand
        dh = dhash64(img)
        hid = hashlib.sha1(cand["title"].encode("utf-8")).hexdigest()[:12]
        out_p = dst_dir / f"{prefix}_{hid}.jpg"
        img.save(out_p, format="JPEG", quality=90)
        return out_p, dh, cand
    except Exception:
        return None, 0, cand


def harvest_spec_list(
    specs: Iterable[dict],
    out_dir: Path,
    max_workers: int = 2,
) -> list[dict]:
    """
    Harvests a list of class specs:
      {"slug": "lenco_bearcat", "category": "Lenco BearCat", "search": "Lenco BearCat armored", "target": 60, ...}
    Returns saved image records with license provenance.
    """
    out_dir.mkdir(parents=True, exist_ok=True)
    seen_hashes: set[int] = set()
    saved_records: list[dict] = []

    for spec in specs:
        slug = spec["slug"]
        target = int(spec.get("target", 50))
        cands = query_commons_candidates(
            category=spec.get("category"),
            search_query=spec.get("search"),
            limit=int(target * 1.8),
        )
        cls_dir = out_dir / slug
        cls_dir.mkdir(parents=True, exist_ok=True)
        got = 0
        with ThreadPoolExecutor(max_workers=max_workers) as ex:
            futs = [ex.submit(_download_one, c, cls_dir, slug) for c in cands]
            for fut in as_completed(futs):
                p, dh, c = fut.result()
                if p is None or dh in seen_hashes:
                    if p is not None and p.exists():
                        p.unlink(missing_ok=True)
                    continue
                seen_hashes.add(dh)
                got += 1
                saved_records.append({
                    **{k: v for k, v in spec.items() if k not in ("category", "search", "target")},
                    "file": str(p.relative_to(out_dir)).replace("\\", "/"),
                    "license": c["license"],
                    "source_title": c["title"],
                })
                if got >= target:
                    break
        print(f"[HARVEST] {slug}: saved={got}/{target} (from {len(cands)} permissive cands)", flush=True)
    return saved_records
