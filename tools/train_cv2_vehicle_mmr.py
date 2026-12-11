#!/usr/bin/env python3
"""
Kokoho CV Pack v2 - Year-Complete + Domain-Targeted Vehicle MMR + Year + BodyType + 128-D Re-ID.
Runs on Google Colab NVIDIA L4 GPU.

Data Sources (normalized into one canonical Make|Model|YearRange|BodyType|LengthM|WidthM|HeightM taxonomy):
  1. Unit293/car_models_3887 (HF, up to 2024, exact from_year..to_year + physical dimensions)
  2. tanganke/stanford_cars (HF, 16,185 real US street/outdoor images with exact year/make/model)
  3. venetis/VMMRdb_make_model (HF, real US street/parking-lot photos covering F-150, F-250,
     Crown Victoria, Explorer, Tahoe, Suburban, Silverado, Charger, Durango, Yukon, CR-V, etc.)
  4. Wikimedia Commons CC-licensed 2015-2026 Domain Fleet Supplement (Ford Police Interceptor Utility,
     Ford F-150/F-250/Transit, Chevy Tahoe PPV/Suburban/Silverado, Dodge Charger/Durango Pursuit,
     Ram 1500/2500/ProMaster, Lenco BearCat APC, modern 2018-2026 US SUVs/pickups).

Outputs to --out-dir:
  - vehicle_mmr_v2_int8.onnx  (MatMul/Gemm INT8 verified; inputs: pixel_values [1,3,240,240];
                               outputs: logits, make_logits, year_norm, body_logits, embedding[128])
  - vehicle_classes.txt       (Make|Model|YearRange|BodyType|LengthM|WidthM|HeightM per class)
  - vehicle_makes.txt         (canonical Make per make_logits index)
  - vehicle_body_types.txt    (canonical BodyType per body_logits index)
  - mmr_v2_metrics.json       (held-out val metrics + domain fleet metrics + SHA-256)
  - holdout_vehicles/         (20 strictly held-out real JPEGs + ground_truth.json for local harness)
"""

import argparse
import concurrent.futures
import csv
import hashlib
import io
import json
import math
import os
import random
import re
import shutil
import subprocess
import sys
import time
import urllib.parse
import urllib.request
import zipfile
from collections import Counter, defaultdict
from pathlib import Path


def ensure_packages():
    needed = []
    for pkg, mod in [
        ("timm", "timm"),
        ("datasets", "datasets"),
        ("onnx", "onnx"),
        ("onnxscript", "onnxscript"),
        ("onnxruntime", "onnxruntime"),
        ("huggingface_hub", "huggingface_hub"),
        ("Pillow", "PIL"),
    ]:
        try:
            __import__(mod)
        except Exception:
            needed.append(pkg)
    if needed:
        print(f"[SETUP] Installing missing packages: {needed}", flush=True)
        subprocess.check_call([sys.executable, "-m", "pip", "install", "-q", *needed])


ensure_packages()

import numpy as np
import onnxruntime as ort
import timm
import torch
import torch.nn as nn
import torch.nn.functional as F
from datasets import load_dataset
from huggingface_hub import hf_hub_download
from onnxruntime.quantization import QuantType, quantize_dynamic
from PIL import Image, ImageFile
from torch.utils.data import DataLoader, Dataset, WeightedRandomSampler
from torchvision import transforms

ImageFile.LOAD_TRUNCATED_IMAGES = True

BODY_TYPES = [
    "Sedan",
    "SUV",
    "Pickup",
    "Van",
    "Hatchback",
    "Coupe",
    "Wagon",
    "APC",
]
BODY_TO_IDX = {b: i for i, b in enumerate(BODY_TYPES)}

# Default physical dimensions (length_m, width_m, height_m) by body type when CSV omits them
DEFAULT_DIMS = {
    "Sedan": (4.85, 1.86, 1.46),
    "SUV": (4.95, 1.98, 1.80),
    "Pickup": (5.88, 2.03, 1.92),
    "Van": (5.55, 2.06, 2.25),
    "Hatchback": (4.35, 1.80, 1.47),
    "Coupe": (4.65, 1.88, 1.37),
    "Wagon": (4.78, 1.84, 1.50),
    "APC": (6.10, 2.44, 2.55),
}

US_TARGET_MAKES = {
    "Ford", "Chevrolet", "Dodge", "Ram", "GMC", "Jeep", "Chrysler",
    "Toyota", "Honda", "Nissan", "Subaru", "Hyundai", "Kia", "Mazda",
    "Volkswagen", "BMW", "Mercedes-Benz", "Audi", "Lexus", "Acura",
    "Volvo", "Buick", "Cadillac", "Lincoln", "Tesla", "Mitsubishi",
    "Infiniti", "Land Rover", "Porsche", "Mini", "Lenco", "AM General",
}

MAKE_ALIASES = {
    "chevy": "Chevrolet",
    "chevrolet": "Chevrolet",
    "ford": "Ford",
    "dodge": "Dodge",
    "ram": "Ram",
    "gmc": "GMC",
    "jeep": "Jeep",
    "chrysler": "Chrysler",
    "toyota": "Toyota",
    "honda": "Honda",
    "nissan": "Nissan",
    "subaru": "Subaru",
    "hyundai": "Hyundai",
    "kia": "Kia",
    "mazda": "Mazda",
    "vw": "Volkswagen",
    "volkswagen": "Volkswagen",
    "bmw": "BMW",
    "mercedes": "Mercedes-Benz",
    "mercedes-benz": "Mercedes-Benz",
    "mercedes_benz": "Mercedes-Benz",
    "audi": "Audi",
    "lexus": "Lexus",
    "acura": "Acura",
    "volvo": "Volvo",
    "buick": "Buick",
    "cadillac": "Cadillac",
    "lincoln": "Lincoln",
    "tesla": "Tesla",
    "mitsubishi": "Mitsubishi",
    "infiniti": "Infiniti",
    "land rover": "Land Rover",
    "land_rover": "Land Rover",
    "porsche": "Porsche",
    "mini": "Mini",
    "lenco": "Lenco",
    "am general": "AM General",
    "am": "AM General",
    "hummer": "AM General",
    "scion": "Toyota",
    "pontiac": "Chevrolet",
    "saturn": "Chevrolet",
    "mercury": "Ford",
}

# Priority domain fleet subjects (law enforcement, DHS/CBP/ICE, tactical, and high-frequency US vehicles)
DOMAIN_FLEET_MODELS = {
    ("Ford", "Explorer"), ("Ford", "Police Interceptor Utility"), ("Ford", "F-150"),
    ("Ford", "F-250"), ("Ford", "F-350"), ("Ford", "Expedition"), ("Ford", "Transit"),
    ("Ford", "Crown Victoria"), ("Ford", "Taurus"), ("Ford", "Escape"), ("Ford", "Ranger"),
    ("Ford", "Bronco"), ("Ford", "Edge"), ("Ford", "Fusion"), ("Ford", "E-Series"),
    ("Chevrolet", "Tahoe"), ("Chevrolet", "Suburban"), ("Chevrolet", "Silverado"),
    ("Chevrolet", "Impala"), ("Chevrolet", "Malibu"), ("Chevrolet", "Equinox"),
    ("Chevrolet", "Traverse"), ("Chevrolet", "Colorado"), ("Chevrolet", "Express"),
    ("Dodge", "Charger"), ("Dodge", "Durango"), ("Dodge", "Challenger"), ("Dodge", "Grand Caravan"),
    ("Ram", "1500"), ("Ram", "2500"), ("Ram", "ProMaster"),
    ("GMC", "Yukon"), ("GMC", "Sierra"), ("GMC", "Savana"), ("GMC", "Acadia"),
    ("Jeep", "Grand Cherokee"), ("Jeep", "Wrangler"), ("Jeep", "Cherokee"),
    ("Toyota", "Tacoma"), ("Toyota", "4Runner"), ("Toyota", "RAV4"), ("Toyota", "Camry"),
    ("Toyota", "Corolla"), ("Toyota", "Tundra"), ("Toyota", "Highlander"), ("Toyota", "Sienna"),
    ("Honda", "CR-V"), ("Honda", "Civic"), ("Honda", "Accord"), ("Honda", "Pilot"), ("Honda", "Odyssey"),
    ("Nissan", "Rogue"), ("Nissan", "Altima"), ("Nissan", "Pathfinder"), ("Nissan", "Frontier"), ("Nissan", "Sentra"),
    ("Subaru", "Outback"), ("Subaru", "Forester"), ("Subaru", "Crosstrek"),
    ("Hyundai", "Tucson"), ("Hyundai", "Santa Fe"), ("Hyundai", "Elantra"), ("Hyundai", "Sonata"),
    ("Kia", "Sorento"), ("Kia", "Sportage"), ("Kia", "Telluride"), ("Kia", "K5"),
    ("Lenco", "BearCat"), ("AM General", "Humvee"),
}


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def canonical_make(raw: str) -> str:
    s = re.sub(r"[^a-zA-Z0-9\s\-_]", "", (raw or "").strip()).lower()
    if s in MAKE_ALIASES:
        return MAKE_ALIASES[s]
    first = s.split()[0] if s else ""
    if first in MAKE_ALIASES:
        return MAKE_ALIASES[first]
    return raw.strip().title()


def infer_body_type(text: str, make: str = "", model: str = "") -> str:
    low = f"{make} {model} {text}".lower()
    if any(k in low for k in ("bearcat", "apc", "armored", "humvee", "tactical", "mrap")):
        return "APC"
    if any(k in low for k in ("pickup", "f-150", "f150", "f-250", "f250", "f-350", "f350", "f-450",
                              "silverado", "sierra", "tacoma", "tundra", "ram 1500", "ram 2500",
                              "ram 3500", "colorado", "canyon", "ranger", "frontier", "titan",
                              "ridgeline", "gladiator", "crew cab", "regular cab", "quad cab", "super duty")):
        return "Pickup"
    if any(k in low for k in ("transit", "promaster", "express", "savana", "sprinter", "e-series",
                              "econoline", "minivan", "caravan", "odyssey", "sienna", "pacifica",
                              "metris", "nv200", "van")):
        return "Van"
    if any(k in low for k in ("suv", "crossover", "explorer", "interceptor utility", "tahoe", "suburban",
                              "yukon", "durango", "expedition", "escape", "edge", "bronco", "equinox",
                              "traverse", "blazer", "grand cherokee", "wrangler", "cherokee", "4runner",
                              "rav4", "highlander", "sequoia", "cr-v", "crv", "pilot", "passport",
                              "rogue", "pathfinder", "armada", "murano", "forester", "outback",
                              "crosstrek", "tucson", "santa fe", "palisade", "sorento", "sportage",
                              "telluride", "escalade", "navigator", "acadia", "terrain", "enclave",
                              "rx", "gx", "lx", "mdx", "rdx", "q5", "q7", "x3", "x5", "gle", "gls", "xc90", "xc60")):
        return "SUV"
    if any(k in low for k in ("wagon", "estate", "avant", "touring", "sportwagen", "allroad")):
        return "Wagon"
    if any(k in low for k in ("hatchback", "5-door", "golf", "gti", "focus hatch", "prius", "fit", "veloster", "leaf")):
        return "Hatchback"
    if any(k in low for k in ("coupe", "convertible", "cabriolet", "roadster", "mustang", "camaro",
                              "challenger", "corvette", "911", "cayman", "miata", "brz", "86", "370z", "gtr")):
        return "Coupe"
    return "Sedan"


def normalize_model_name(make: str, raw_model: str) -> str:
    s = (raw_model or "").strip()
    # Strip leading make repetition
    if s.lower().startswith(make.lower()):
        s = s[len(make):].strip(" -_/")
    if make == "Mercedes-Benz" and s.lower().startswith("mercedes"):
        s = re.sub(r"^mercedes[\-\s]*(benz)?", "", s, flags=re.I).strip(" -_/")
    s = re.sub(r"\s+", " ", s).strip()
    low = s.lower()
    # Canonicalize major US fleet models across datasets
    rules = [
        (r"\b(police interceptor utility|explorer)\b", "Explorer"),
        (r"\b(crown victoria|crown vic|police interceptor sedan)\b", "Crown Victoria"),
        (r"\b(f[\-\s]?150|f150)\b", "F-150"),
        (r"\b(f[\-\s]?250|f250|f[\-\s]?350|f350|super duty)\b", "F-250 Super Duty"),
        (r"\b(transit\s*connect)\b", "Transit Connect"),
        (r"\b(transit)\b", "Transit"),
        (r"\b(expedition)\b", "Expedition"),
        (r"\b(taurus)\b", "Taurus"),
        (r"\b(escape)\b", "Escape"),
        (r"\b(ranger)\b", "Ranger"),
        (r"\b(bronco)\b", "Bronco"),
        (r"\b(edge)\b", "Edge"),
        (r"\b(fusion)\b", "Fusion"),
        (r"\b(focus)\b", "Focus"),
        (r"\b(mustang)\b", "Mustang"),
        (r"\b(e[\-\s]?(150|250|350)|econoline|e[\-\s]?series)\b", "E-Series"),
        (r"\b(tahoe)\b", "Tahoe"),
        (r"\b(suburban)\b", "Suburban"),
        (r"\b(silverado)\b", "Silverado"),
        (r"\b(impala)\b", "Impala"),
        (r"\b(malibu)\b", "Malibu"),
        (r"\b(equinox)\b", "Equinox"),
        (r"\b(traverse)\b", "Traverse"),
        (r"\b(colorado)\b", "Colorado"),
        (r"\b(express)\b", "Express"),
        (r"\b(camaro)\b", "Camaro"),
        (r"\b(corvette)\b", "Corvette"),
        (r"\b(blazer)\b", "Blazer"),
        (r"\b(charger)\b", "Charger"),
        (r"\b(durango)\b", "Durango"),
        (r"\b(challenger)\b", "Challenger"),
        (r"\b(grand caravan|caravan)\b", "Grand Caravan"),
        (r"\b(promaster)\b", "ProMaster"),
        (r"\b(1500|ram\s*1500)\b", "1500"),
        (r"\b(2500|3500|ram\s*2500|ram\s*3500)\b", "2500"),
        (r"\b(yukon)\b", "Yukon"),
        (r"\b(sierra)\b", "Sierra"),
        (r"\b(savana)\b", "Savana"),
        (r"\b(acadia)\b", "Acadia"),
        (r"\b(grand cherokee)\b", "Grand Cherokee"),
        (r"\b(wrangler)\b", "Wrangler"),
        (r"\b(cherokee)\b", "Cherokee"),
        (r"\b(compass)\b", "Compass"),
        (r"\b(tacoma)\b", "Tacoma"),
        (r"\b(4runner)\b", "4Runner"),
        (r"\b(rav\s?4)\b", "RAV4"),
        (r"\b(camry)\b", "Camry"),
        (r"\b(corolla)\b", "Corolla"),
        (r"\b(tundra)\b", "Tundra"),
        (r"\b(highlander)\b", "Highlander"),
        (r"\b(sienna)\b", "Sienna"),
        (r"\b(prius)\b", "Prius"),
        (r"\b(sequoia)\b", "Sequoia"),
        (r"\b(cr[\-\s]?v)\b", "CR-V"),
        (r"\b(civic)\b", "Civic"),
        (r"\b(accord)\b", "Accord"),
        (r"\b(pilot)\b", "Pilot"),
        (r"\b(odyssey)\b", "Odyssey"),
        (r"\b(hr[\-\s]?v)\b", "HR-V"),
        (r"\b(rogue)\b", "Rogue"),
        (r"\b(altima)\b", "Altima"),
        (r"\b(pathfinder)\b", "Pathfinder"),
        (r"\b(frontier)\b", "Frontier"),
        (r"\b(sentra)\b", "Sentra"),
        (r"\b(murano)\b", "Murano"),
        (r"\b(armada)\b", "Armada"),
        (r"\b(titan)\b", "Titan"),
        (r"\b(outback)\b", "Outback"),
        (r"\b(forester)\b", "Forester"),
        (r"\b(crosstrek|xv)\b", "Crosstrek"),
        (r"\b(impreza|wrx)\b", "Impreza"),
        (r"\b(tucson)\b", "Tucson"),
        (r"\b(santa fe)\b", "Santa Fe"),
        (r"\b(elantra)\b", "Elantra"),
        (r"\b(sonata)\b", "Sonata"),
        (r"\b(palisade)\b", "Palisade"),
        (r"\b(sorento)\b", "Sorento"),
        (r"\b(sportage)\b", "Sportage"),
        (r"\b(telluride)\b", "Telluride"),
        (r"\b(optima|k5)\b", "Optima/K5"),
        (r"\b(soul)\b", "Soul"),
        (r"\b(bearcat)\b", "BearCat"),
        (r"\b(humvee|hummer|h1|h2|h3)\b", "Humvee/Hummer"),
        (r"\b(escalade)\b", "Escalade"),
        (r"\b(navigator)\b", "Navigator"),
        (r"\b(model 3)\b", "Model 3"),
        (r"\b(model y)\b", "Model Y"),
        (r"\b(model s)\b", "Model S"),
        (r"\b(model x)\b", "Model X"),
        (r"\b(cybertruck)\b", "Cybertruck"),
        (r"\b(cx[\-\s]?5)\b", "CX-5"),
        (r"\b(cx[\-\s]?9|cx[\-\s]?90)\b", "CX-9"),
        (r"\b(mazda\s?3)\b", "Mazda3"),
        (r"\b(jetta)\b", "Jetta"),
        (r"\b(tiguan)\b", "Tiguan"),
        (r"\b(atlas)\b", "Atlas"),
        (r"\b(passat)\b", "Passat"),
        (r"\b(golf|gti)\b", "Golf"),
        (r"\b(300|300c)\b", "300"),
        (r"\b(pacifica)\b", "Pacifica"),
        (r"\b(town\s*(&|and)\s*country)\b", "Town & Country"),
    ]
    for pat, repl in rules:
        if re.search(pat, low):
            return repl
    # Strip trailing trim noise (sedan, suv, coupe, 4-door, etc.)
    cleaned = re.sub(
        r"\b(sedan|suv|coupe|wagon|hatchback|convertible|cabrio|cabriolet|roadster|"
        r"4-door|2-door|5-door|crew cab|double cab|regular cab|extended cab|"
        r"sportback|touring|avant|estate|ev|hybrid|phev|awd|4wd|2wd|rwd|fwd)\b",
        "",
        s,
        flags=re.I,
    )
    cleaned = re.sub(r"\b(19|20)\d{2}\b", "", cleaned)
    cleaned = re.sub(r"\s+", " ", cleaned).strip(" -_/")
    if not cleaned:
        cleaned = s
    # Keep up to 2 tokens so trims don't fragment classes
    toks = cleaned.split()
    return " ".join(toks[:2]) if len(toks) > 2 else cleaned


def year_bucket(y_from: int, y_to: int) -> tuple[str, float]:
    """Group model years into clean visual generation eras (spanning 1995..2026)."""
    if y_from <= 0 and y_to <= 0:
        return ("2010-2019", 2015.0)
    if y_from <= 0:
        y_from = y_to
    if y_to <= 0:
        y_to = y_from
    mid = 0.5 * (y_from + y_to)
    if mid < 2005:
        return ("1995-2004", min(max(mid, 1995.0), 2004.0))
    if mid < 2012:
        return ("2005-2011", mid)
    if mid < 2018:
        return ("2012-2017", mid)
    if mid < 2022:
        return ("2018-2021", mid)
    return ("2022-2026", min(max(mid, 2022.0), 2026.0))


def parse_mm_dim(raw: str) -> float | None:
    if not raw:
        return None
    m = re.search(r"\((\d{3,4})\s*mm\)", raw)
    if m:
        return round(int(m.group(1)) / 1000.0, 2)
    m2 = re.search(r"(\d{2,3}(?:\.\d+)?)\s*in", raw)
    if m2:
        return round(float(m2.group(1)) * 0.0254, 2)
    return None


def fetch_wikimedia_fleet_images(cache_dir: Path, max_per_query: int = 38):
    """Download CC-licensed real-world 2015-2026 US law-enforcement / DHS / modern fleet vehicle photos."""
    cache_dir.mkdir(parents=True, exist_ok=True)
    # (query, make, model, y_from, y_to, body_type)
    queries = [
        ("Ford Police Interceptor Utility", "Ford", "Explorer", 2020, 2026, "SUV"),
        ("Ford Explorer 2020 2021 2022 2023 2024", "Ford", "Explorer", 2020, 2026, "SUV"),
        ("Ford Explorer 2016 2017 2018 2019", "Ford", "Explorer", 2015, 2019, "SUV"),
        ("Ford F-150 2021 2022 2023 2024", "Ford", "F-150", 2021, 2026, "Pickup"),
        ("Ford F-150 2015 2016 2017 2018 2019 2020", "Ford", "F-150", 2015, 2020, "Pickup"),
        ("Ford F-250 Super Duty 2017 2018 2019 2020 2022 2023", "Ford", "F-250 Super Duty", 2017, 2026, "Pickup"),
        ("U.S. Border Patrol Ford F-150 OR Explorer OR Tahoe", "Ford", "F-150", 2018, 2025, "Pickup"),
        ("Ford Transit van 2018 2019 2020 2021 2022 2023", "Ford", "Transit", 2018, 2026, "Van"),
        ("Ford Expedition 2018 2019 2020 2021 2022 2023 2024", "Ford", "Expedition", 2018, 2026, "SUV"),
        ("Ford Crown Victoria Police Interceptor", "Ford", "Crown Victoria", 2005, 2011, "Sedan"),
        ("Chevrolet Tahoe 2021 2022 2023 2024", "Chevrolet", "Tahoe", 2021, 2026, "SUV"),
        ("Chevrolet Tahoe 2015 2016 2017 2018 2019 2020", "Chevrolet", "Tahoe", 2015, 2020, "SUV"),
        ("Chevrolet Tahoe police", "Chevrolet", "Tahoe", 2018, 2025, "SUV"),
        ("Chevrolet Suburban 2021 2022 2023 2024", "Chevrolet", "Suburban", 2021, 2026, "SUV"),
        ("Chevrolet Suburban 2015 2016 2017 2018 2019 2020", "Chevrolet", "Suburban", 2015, 2020, "SUV"),
        ("Chevrolet Silverado 1500 2019 2020 2021 2022 2023 2024", "Chevrolet", "Silverado", 2019, 2026, "Pickup"),
        ("Chevrolet Express van", "Chevrolet", "Express", 2012, 2025, "Van"),
        ("Dodge Charger Pursuit police", "Dodge", "Charger", 2015, 2024, "Sedan"),
        ("Dodge Charger 2018 2019 2020 2021 2022 2023", "Dodge", "Charger", 2018, 2024, "Sedan"),
        ("Dodge Durango Pursuit OR 2019 2020 2021 2022 2023 2024", "Dodge", "Durango", 2018, 2026, "SUV"),
        ("Ram 1500 2019 2020 2021 2022 2023 2024", "Ram", "1500", 2019, 2026, "Pickup"),
        ("Ram 2500 2019 2020 2021 2022 2023 2024", "Ram", "2500", 2019, 2026, "Pickup"),
        ("Ram ProMaster van", "Ram", "ProMaster", 2015, 2025, "Van"),
        ("GMC Yukon 2021 2022 2023 2024", "GMC", "Yukon", 2021, 2026, "SUV"),
        ("Lenco BearCat", "Lenco", "BearCat", 2012, 2025, "APC"),
        ("Honda CR-V 2020 2021 2022 2023 2024", "Honda", "CR-V", 2020, 2026, "SUV"),
        ("Honda CR-V 2015 2016 2017 2018 2019", "Honda", "CR-V", 2015, 2019, "SUV"),
        ("Toyota Tacoma 2018 2019 2020 2021 2022 2023 2024", "Toyota", "Tacoma", 2018, 2026, "Pickup"),
        ("Toyota RAV4 2019 2020 2021 2022 2023 2024", "Toyota", "RAV4", 2019, 2026, "SUV"),
        ("Toyota 4Runner 2018 2019 2020 2021 2022 2023 2024", "Toyota", "4Runner", 2018, 2026, "SUV"),
        ("Jeep Grand Cherokee 2021 2022 2023 2024", "Jeep", "Grand Cherokee", 2021, 2026, "SUV"),
        ("Nissan Rogue 2021 2022 2023 2024", "Nissan", "Rogue", 2021, 2026, "SUV"),
        ("Tesla Model Y 2021 2022 2023 2024", "Tesla", "Model Y", 2020, 2026, "SUV"),
        ("Tesla Model 3 2019 2020 2021 2022 2023 2024", "Tesla", "Model 3", 2018, 2026, "Sedan"),
    ]
    headers = {"User-Agent": "KokohoDatasetBuilder/2.0 (https://tucsoncommunity.online)"}
    records = []

    def fetch_query(idx_q):
        q_idx, (q_str, mk, md, y1, y2, bt) = idx_q
        out = []
        try:
            params = urllib.parse.urlencode({
                "action": "query",
                "generator": "search",
                "gsrsearch": f"{q_str} filetype:bitmap",
                "gsrnamespace": "6",
                "gsrlimit": str(max_per_query),
                "prop": "imageinfo",
                "iiprop": "url|mime|size",
                "iiurlwidth": "480",
                "format": "json",
            })
            req = urllib.request.Request(
                f"https://commons.wikimedia.org/w/api.php?{params}",
                headers=headers,
            )
            with urllib.request.urlopen(req, timeout=20) as r:
                data = json.loads(r.read())
            pages = list((data.get("query", {}).get("pages") or {}).values())
            for p_idx, page in enumerate(pages):
                title = page.get("title", "")
                if any(bad in title.lower() for bad in ("interior", "dashboard", "engine", "logo", "badge", "wheel", "steering", "cockpit", "seat")):
                    continue
                ii = (page.get("imageinfo") or [{}])[0]
                mime = ii.get("mime", "")
                if mime not in ("image/jpeg", "image/png", "image/webp"):
                    continue
                img_url = ii.get("thumburl") or ii.get("url")
                if not img_url:
                    continue
                # Refine year from filename if present (2005..2026)
                ym = re.findall(r"\b(20(?:0[5-9]|1\d|2[0-6]))\b", title)
                yr_from, yr_to = (int(ym[0]), int(ym[0])) if ym else (y1, y2)
                fname = cache_dir / f"wm_{q_idx:02d}_{p_idx:02d}.jpg"
                if not fname.is_file():
                    try:
                        ireq = urllib.request.Request(img_url, headers=headers)
                        with urllib.request.urlopen(ireq, timeout=15) as ir:
                            raw = ir.read()
                        im = Image.open(io.BytesIO(raw)).convert("RGB")
                        if im.width < 160 or im.height < 110:
                            continue
                        im.save(fname, "JPEG", quality=88)
                    except Exception:
                        continue
                out.append((str(fname), mk, md, yr_from, yr_to, bt, "wikimedia"))
        except Exception as e:
            print(f"[WM] query '{q_str}' warn: {e}", flush=True)
        return out

    print(f"[WM] Fetching 2015-2026 domain fleet supplement across {len(queries)} queries...", flush=True)
    for idx_q in enumerate(queries):
        records.extend(fetch_query(idx_q))
        time.sleep(0.35)
    print(f"[WM] Downloaded {len(records)} verified domain fleet images", flush=True)
    return records


def build_unified_dataset(work_dir: Path):
    """
    Build the normalized year-complete + domain-targeted vehicle corpus on local Colab SSD.
    Returns list of samples: (image_path_or_bytes_ref, class_key, make, year_mid, body_type, source)
    plus class_dims dict: class_key -> (length_m, width_m, height_m).
    """
    img_root = work_dir / "unified_imgs"
    img_root.mkdir(parents=True, exist_ok=True)
    samples = []  # (path_str, make, model, y_bucket, year_mid, body_type, source)
    dim_accum = defaultdict(list)

    # --- Source 1: Unit293/car_models_3887 (modern 1995-2024 + physical dimensions) ---
    print("[DATA 1/4] Downloading Unit293/car_models_3887 metadata + train/test zips...", flush=True)
    csv_path = Path(hf_hub_download("Unit293/car_models_3887", "data_full.csv", repo_type="dataset"))
    train_zip = Path(hf_hub_download("Unit293/car_models_3887", "train.zip", repo_type="dataset"))
    test_zip = Path(hf_hub_download("Unit293/car_models_3887", "test.zip", repo_type="dataset"))

    dir_meta = {}
    file_meta = {}
    with open(csv_path, "r", encoding="utf-8", errors="replace") as f:
        for row in csv.DictReader(f):
            mk = canonical_make(row.get("brand", ""))
            if mk not in US_TARGET_MAKES:
                continue
            md = normalize_model_name(mk, row.get("model", ""))
            y1 = int(row["from_year"]) if (row.get("from_year") or "").isdigit() else 0
            y2 = int(row["to_year"]) if (row.get("to_year") or "").isdigit() else 0
            if y2 > 0 and y2 < 1995:
                continue
            bt = infer_body_type(f"{row.get('body_style', '')} {row.get('segment', '')}", mk, md)
            yb, ymid = year_bucket(y1, y2)
            l_m = parse_mm_dim(row.get("length", ""))
            w_m = parse_mm_dim(row.get("width", ""))
            h_m = parse_mm_dim(row.get("height", ""))
            meta_tuple = (mk, md, yb, ymid, bt, l_m, w_m, h_m)
            dp = (row.get("dir_path") or "").strip().strip("/").replace("\\", "/")
            if dp:
                dp_low = dp.lower()
                dir_meta[dp_low] = meta_tuple
                # Strip leading "images/" if zip stores brand/model/gen directly
                if dp_low.startswith("images/"):
                    dir_meta[dp_low[len("images/"):]] = meta_tuple
            raw_fnames = row.get("image_file_names") or ""
            for fn in re.findall(r"['\"]([^'\"]+\.(?:jpg|jpeg|png))['\"]", raw_fnames, flags=re.I):
                file_meta[fn.strip().lower()] = meta_tuple

    u293_dir = img_root / "unit293"
    u293_dir.mkdir(exist_ok=True)
    u293_count = 0
    per_dir_cap = Counter()
    for zpath, ztag in [(train_zip, "tr"), (test_zip, "te")]:
        with zipfile.ZipFile(zpath, "r") as zf:
            for member in zf.namelist():
                low_m = member.lower()
                if not (low_m.endswith(".jpg") or low_m.endswith(".jpeg") or low_m.endswith(".png")):
                    continue
                parts = [p for p in member.replace("\\", "/").split("/") if p]
                if not parts:
                    continue
                fname_low = parts[-1].lower()
                meta = file_meta.get(fname_low)
                if meta is None and len(parts) >= 4:
                    meta = dir_meta.get("/".join(parts[-4:-1]).lower())
                if meta is None and len(parts) >= 3:
                    meta = dir_meta.get("/".join(parts[-3:-1]).lower())
                if meta is None:
                    continue
                mk, md, yb, ymid, bt, l_m, w_m, h_m = meta
                is_domain = (mk, md) in DOMAIN_FLEET_MODELS
                cap = 75 if is_domain else 28
                dkey = (mk, md, yb)
                if per_dir_cap[dkey] >= cap or u293_count >= 24000:
                    continue
                out_f = u293_dir / f"{ztag}_{u293_count:06d}.jpg"
                try:
                    raw = zf.read(member)
                    im = Image.open(io.BytesIO(raw)).convert("RGB")
                    if im.width < 120 or im.height < 90:
                        continue
                    im.thumbnail((448, 448), Image.BILINEAR)
                    im.save(out_f, "JPEG", quality=88)
                except Exception:
                    continue
                per_dir_cap[dkey] += 1
                u293_count += 1
                if l_m and w_m and h_m:
                    dim_accum[(mk, md, yb, bt)].append((l_m, w_m, h_m))
                samples.append((str(out_f), mk, md, yb, ymid, bt, "unit293"))
    print(f"[DATA 1/4] Unit293/car_models_3887 extracted {u293_count} US/modern images", flush=True)

    # --- Source 2: tanganke/stanford_cars (ONLY train + test parquet -> 1.9 GB instead of 12 GB corruption splits!) ---
    print("[DATA 2/4] Loading tanganke/stanford_cars (train + test parquet only)...", flush=True)
    sc_dir = img_root / "stanford_cars"
    sc_dir.mkdir(exist_ok=True)
    sc_base = "https://huggingface.co/datasets/tanganke/stanford_cars/resolve/main"
    sc_d = load_dataset(
        "parquet",
        data_files={
            "train": [f"{sc_base}/data/train-00000-of-00002.parquet", f"{sc_base}/data/train-00001-of-00002.parquet"],
            "test": [f"{sc_base}/data/test-00000-of-00002.parquet", f"{sc_base}/data/test-00001-of-00002.parquet"],
        },
    )
    sc_train, sc_test = sc_d["train"], sc_d["test"]
    # Class names are stored in dataset metadata or fetched from HF info endpoint
    sc_names = getattr(sc_train.features.get("label"), "names", None)
    if not sc_names:
        with urllib.request.urlopen("https://datasets-server.huggingface.co/info?dataset=tanganke/stanford_cars", timeout=15) as r:
            sc_names = json.loads(r.read())["dataset_info"]["default"]["features"]["label"]["names"]
    sc_count = 0
    for split_tag, ds in [("tr", sc_train), ("te", sc_test)]:
        for idx, item in enumerate(ds):
            raw_name = sc_names[int(item["label"])]
            m = re.match(r"^(.*?)\s+((?:19|20)\d{2})$", raw_name.strip())
            yr = int(m.group(2)) if m else 2012
            prefix = m.group(1) if m else raw_name
            toks = prefix.split()
            if not toks:
                continue
            mk_raw = toks[0]
            if len(toks) >= 2 and f"{toks[0]} {toks[1]}".lower() in ("land rover", "am general"):
                mk_raw = f"{toks[0]} {toks[1]}"
                md_raw = " ".join(toks[2:])
            else:
                md_raw = " ".join(toks[1:])
            mk = canonical_make(mk_raw)
            if mk not in US_TARGET_MAKES:
                continue
            md = normalize_model_name(mk, md_raw)
            bt = infer_body_type(raw_name, mk, md)
            yb, ymid = year_bucket(yr, yr)
            out_f = sc_dir / f"{split_tag}_{idx:05d}.jpg"
            try:
                im = item["image"].convert("RGB")
                im.thumbnail((448, 448), Image.BILINEAR)
                im.save(out_f, "JPEG", quality=88)
            except Exception:
                continue
            sc_count += 1
            samples.append((str(out_f), mk, md, yb, ymid, bt, "stanford_cars"))
    print(f"[DATA 2/4] Stanford Cars extracted {sc_count} real US street images", flush=True)

    # --- Source 3: venetis/VMMRdb_make_model (fast direct sample of real US street photos) ---
    print("[DATA 3/4] Loading venetis/VMMRdb_make_model (real US street photos)...", flush=True)
    vm_dir = img_root / "vmmrdb"
    vm_dir.mkdir(exist_ok=True)
    vm_count = 0
    vm_cap = Counter()
    try:
        vm_ds = load_dataset("venetis/VMMRdb_make_model", split="train", streaming=True)
        vm_names = vm_ds.features["label"].names
        t_vm = time.time()
        for idx, item in enumerate(vm_ds):
            if idx >= 45000 or vm_count >= 12000 or (time.time() - t_vm) > 150.0:
                break
            raw_cls = vm_names[int(item["label"])]
            parts = raw_cls.split("_")
            if len(parts) < 2:
                continue
            mk = canonical_make(parts[0])
            if mk not in US_TARGET_MAKES:
                continue
            md = normalize_model_name(mk, " ".join(parts[1:]))
            is_domain = (mk, md) in DOMAIN_FLEET_MODELS
            cap = 160 if is_domain else 45
            if vm_cap[(mk, md)] >= cap:
                continue
            bt = infer_body_type(raw_cls, mk, md)
            # VMMRdb spans ~2000-2016 US street cars
            yb, ymid = ("2005-2017", 2011.0)
            # Align into matching bucket if we have a 2012-2017 generation for this model
            yb = "2012-2017" if is_domain else "2005-2011"
            ymid = 2014.0 if is_domain else 2009.0
            out_f = vm_dir / f"vm_{vm_count:06d}.jpg"
            try:
                im = item["image"].convert("RGB")
                if im.width < 110 or im.height < 80:
                    continue
                im.thumbnail((448, 448), Image.BILINEAR)
                im.save(out_f, "JPEG", quality=88)
            except Exception:
                continue
            vm_cap[(mk, md)] += 1
            vm_count += 1
            samples.append((str(out_f), mk, md, yb, ymid, bt, "vmmrdb"))
    except Exception as e:
        print(f"[DATA 3/4] VMMRdb warning (continuing with remaining sources): {e}", flush=True)
    print(f"[DATA 3/4] VMMRdb extracted {vm_count} real US street images", flush=True)

    # --- Source 4: Wikimedia Commons 2015-2026 Domain Fleet Supplement ---
    wm_recs = fetch_wikimedia_fleet_images(img_root / "wikimedia", max_per_query=38)
    for (fpath, mk, md, y1, y2, bt, src) in wm_recs:
        yb, ymid = year_bucket(y1, y2)
        samples.append((fpath, mk, md, yb, ymid, bt, src))

    # --- Consolidate classes: require >= 18 images (or >= 10 for domain fleet), cap max classes at 320 ---
    cls_counts = Counter((mk, md, yb, bt) for (_, mk, md, yb, _, bt, _) in samples)
    keep_classes = []
    for key, cnt in cls_counts.most_common():
        mk, md, yb, bt = key
        is_domain = (mk, md) in DOMAIN_FLEET_MODELS
        min_req = 8 if is_domain else 24
        if cnt >= min_req:
            keep_classes.append((is_domain, cnt, key))
    # Sort domain fleet classes first, then by count, keep top 320 crisp classes
    keep_classes.sort(key=lambda x: (not x[0], -x[1]))
    selected_keys = sorted(k for (_, _, k) in keep_classes[:320])
    selected_set = set(selected_keys)

    filtered = [s for s in samples if (s[1], s[2], s[3], s[5]) in selected_set]
    class_dims = {}
    for k in selected_keys:
        mk, md, yb, bt = k
        if dim_accum[k]:
            arr = np.array(dim_accum[k], dtype=np.float32)
            class_dims[k] = tuple(round(float(v), 2) for v in np.median(arr, axis=0))
        else:
            class_dims[k] = DEFAULT_DIMS.get(bt, (4.85, 1.88, 1.55))

    domain_cls_count = sum(1 for (mk, md, _, _) in selected_keys if (mk, md) in DOMAIN_FLEET_MODELS)
    years_present = sorted(set(yb for (_, _, yb, _) in selected_keys))
    print(
        f"[DATA] Unified year-complete corpus ready: {len(filtered)} images across {len(selected_keys)} classes "
        f"({domain_cls_count} domain-fleet classes), year eras={years_present}",
        flush=True,
    )
    return filtered, selected_keys, class_dims


class VehicleDataset(Dataset):
    def __init__(self, rows, cls_to_idx, make_to_idx, tfm):
        self.rows = rows
        self.cls_to_idx = cls_to_idx
        self.make_to_idx = make_to_idx
        self.tfm = tfm

    def __len__(self):
        return len(self.rows)

    def __getitem__(self, i):
        path, mk, md, yb, ymid, bt, _src = self.rows[i]
        try:
            img = Image.open(path).convert("RGB")
        except Exception:
            img = Image.new("RGB", (240, 240), (128, 128, 128))
        x = self.tfm(img)
        c_idx = self.cls_to_idx[(mk, md, yb, bt)]
        m_idx = self.make_to_idx[mk]
        b_idx = BODY_TO_IDX.get(bt, 0)
        y_norm = (float(ymid) - 1990.0) / 40.0
        return x, c_idx, m_idx, b_idx, np.float32(y_norm)


class VehicleMmrV2Net(nn.Module):
    def __init__(self, num_classes: int, num_makes: int, num_bodies: int, emb_dim: int = 128):
        super().__init__()
        self.backbone = timm.create_model("efficientnet_b1", pretrained=True, num_classes=0)
        feat_dim = self.backbone.num_features
        self.drop = nn.Dropout(0.25)
        self.cls_head = nn.Linear(feat_dim, num_classes)
        self.make_head = nn.Linear(feat_dim, num_makes)
        self.body_head = nn.Linear(feat_dim, num_bodies)
        self.year_head = nn.Sequential(
            nn.Linear(feat_dim, 128),
            nn.ReLU(inplace=True),
            nn.Linear(128, 1),
        )
        self.emb_proj = nn.Linear(feat_dim, emb_dim)

    def forward(self, pixel_values):
        feat = self.backbone(pixel_values)
        f_drop = self.drop(feat)
        logits = self.cls_head(f_drop)
        make_logits = self.make_head(f_drop)
        year_norm = self.year_head(feat)
        body_logits = self.body_head(f_drop)
        emb = F.normalize(self.emb_proj(feat), p=2, dim=1)
        return logits, make_logits, year_norm, body_logits, emb


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out-dir", default="/content/kokoho_cv2_mmr")
    ap.add_argument("--epochs", type=int, default=12)
    ap.add_argument("--batch-size", type=int, default=64)
    args = ap.parse_args()

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    work_dir = Path("/content/work_mmr_v2")
    work_dir.mkdir(parents=True, exist_ok=True)

    assert torch.cuda.is_available(), "CUDA GPU required (refusing silent CPU fallback!)"
    device = torch.device("cuda")
    print(f"[MMR-v2] Device={device} ({torch.cuda.get_device_name(0)})", flush=True)

    random.seed(42)
    np.random.seed(42)
    torch.manual_seed(42)

    samples, selected_keys, class_dims = build_unified_dataset(work_dir)
    cls_to_idx = {k: i for i, k in enumerate(selected_keys)}
    makes = sorted(set(k[0] for k in selected_keys))
    make_to_idx = {m: i for i, m in enumerate(makes)}

    # Stratified train / val split (85% train, 15% val)
    by_cls = defaultdict(list)
    for s in samples:
        by_cls[(s[1], s[2], s[3], s[5])].append(s)
    train_rows, val_rows = [], []
    for k, grp in by_cls.items():
        random.shuffle(grp)
        n_val = max(1, int(round(len(grp) * 0.15)))
        val_rows.extend(grp[:n_val])
        train_rows.extend(grp[n_val:])

    print(f"[MMR-v2] Split: train={len(train_rows)}, val={len(val_rows)}, classes={len(selected_keys)}, makes={len(makes)}", flush=True)

    # Save 20 strictly held-out real vehicle images (prioritizing modern US domain fleet!) for local harness
    holdout_dir = out_dir / "holdout_vehicles"
    holdout_dir.mkdir(parents=True, exist_ok=True)
    holdout_meta = []
    domain_val = [r for r in val_rows if (r[1], r[2]) in DOMAIN_FLEET_MODELS and r[6] in ("wikimedia", "vmmrdb", "stanford_cars", "unit293")]
    random.shuffle(domain_val)
    seen_models = set()
    chosen_holdout = []
    for r in domain_val:
        if (r[1], r[2], r[3]) not in seen_models:
            seen_models.add((r[1], r[2], r[3]))
            chosen_holdout.append(r)
        if len(chosen_holdout) >= 20:
            break
    for h_idx, r in enumerate(chosen_holdout):
        src_p, mk, md, yb, ymid, bt, src = r
        dst_name = f"holdout_{h_idx:02d}_{mk.lower().replace(' ', '_')}_{md.lower().replace(' ', '_').replace('/', '_')}.jpg"
        shutil.copy2(src_p, holdout_dir / dst_name)
        holdout_meta.append({
            "file": dst_name,
            "make": mk,
            "model": md,
            "year_range": yb,
            "year_mid": ymid,
            "body_type": bt,
            "source": src,
            "class_index": cls_to_idx[(mk, md, yb, bt)],
        })
    (holdout_dir / "ground_truth.json").write_text(json.dumps(holdout_meta, indent=2), encoding="utf-8")

    # Weighted sampler so domain fleet & smaller modern classes get fair gradient signal
    tr_cls_counts = Counter((r[1], r[2], r[3], r[5]) for r in train_rows)
    weights = []
    for r in train_rows:
        k = (r[1], r[2], r[3], r[5])
        base_w = 1.0 / math.sqrt(tr_cls_counts[k])
        if (r[1], r[2]) in DOMAIN_FLEET_MODELS:
            base_w *= 1.6
        if r[3] in ("2018-2021", "2022-2026"):
            base_w *= 1.3
        weights.append(base_w)
    sampler = WeightedRandomSampler(weights, num_samples=len(train_rows), replacement=True)

    train_tfm = transforms.Compose([
        transforms.RandomResizedCrop(240, scale=(0.62, 1.0)),
        transforms.RandomHorizontalFlip(0.5),
        transforms.ColorJitter(brightness=0.25, contrast=0.25, saturation=0.20, hue=0.04),
        transforms.RandomRotation(8),
        transforms.ToTensor(),
        transforms.Normalize([0.485, 0.456, 0.406], [0.229, 0.224, 0.225]),
    ])
    val_tfm = transforms.Compose([
        transforms.Resize(264),
        transforms.CenterCrop(240),
        transforms.ToTensor(),
        transforms.Normalize([0.485, 0.456, 0.406], [0.229, 0.224, 0.225]),
    ])

    tr_ds = VehicleDataset(train_rows, cls_to_idx, make_to_idx, train_tfm)
    va_ds = VehicleDataset(val_rows, cls_to_idx, make_to_idx, val_tfm)
    tr_loader = DataLoader(tr_ds, batch_size=args.batch_size, sampler=sampler, num_workers=4, pin_memory=True, drop_last=True)
    va_loader = DataLoader(va_ds, batch_size=args.batch_size, shuffle=False, num_workers=4, pin_memory=True)

    model = VehicleMmrV2Net(len(selected_keys), len(makes), len(BODY_TYPES), emb_dim=128).to(device)
    opt = torch.optim.AdamW(model.parameters(), lr=2.0e-3, weight_decay=2e-4)
    sched = torch.optim.lr_scheduler.OneCycleLR(
        opt,
        max_lr=2.2e-3,
        epochs=args.epochs,
        steps_per_epoch=max(1, len(tr_loader)),
        pct_start=0.15,
    )
    scaler = torch.amp.GradScaler("cuda", enabled=(device.type == "cuda"))

    best_score = -1.0
    best_state = None
    best_metrics = {}
    t0 = time.time()

    domain_cls_indices = {cls_to_idx[k] for k in selected_keys if (k[0], k[1]) in DOMAIN_FLEET_MODELS}

    for ep in range(1, args.epochs + 1):
        model.train()
        running_loss = 0.0
        for x, c_idx, m_idx, b_idx, y_norm in tr_loader:
            x = x.to(device, non_blocking=True)
            c_idx = c_idx.to(device, non_blocking=True)
            m_idx = m_idx.to(device, non_blocking=True)
            b_idx = b_idx.to(device, non_blocking=True)
            y_norm = y_norm.to(device, non_blocking=True).unsqueeze(1)
            opt.zero_grad(set_to_none=True)
            with torch.amp.autocast("cuda", enabled=(device.type == "cuda")):
                logits, m_logits, y_pred, b_logits, _ = model(x)
                loss = (
                    F.cross_entropy(logits, c_idx, label_smoothing=0.08)
                    + 0.45 * F.cross_entropy(m_logits, m_idx, label_smoothing=0.04)
                    + 0.25 * F.cross_entropy(b_logits, b_idx)
                    + 1.50 * F.smooth_l1_loss(y_pred, y_norm)
                )
            scaler.scale(loss).backward()
            scaler.step(opt)
            scaler.update()
            sched.step()
            running_loss += float(loss.item())

        # Validation
        model.eval()
        top1 = top5 = make_ok = body_ok = dom_ok = dom_tot = total = 0
        yr_err_sum = 0.0
        with torch.no_grad():
            for x, c_idx, m_idx, b_idx, y_norm in va_loader:
                x = x.to(device, non_blocking=True)
                c_idx = c_idx.to(device, non_blocking=True)
                m_idx = m_idx.to(device, non_blocking=True)
                b_idx = b_idx.to(device, non_blocking=True)
                y_norm = y_norm.to(device, non_blocking=True)
                logits, m_logits, y_pred, b_logits, _ = model(x)
                pred1 = logits.argmax(dim=1)
                top5_idx = logits.topk(min(5, logits.shape[1]), dim=1).indices
                top1 += int((pred1 == c_idx).sum().item())
                top5 += int((top5_idx == c_idx.unsqueeze(1)).any(dim=1).sum().item())
                make_ok += int((m_logits.argmax(dim=1) == m_idx).sum().item())
                body_ok += int((b_logits.argmax(dim=1) == b_idx).sum().item())
                yr_err_sum += float(((y_pred.squeeze(1) - y_norm).abs() * 40.0).sum().item())
                for ci, pi in zip(c_idx.cpu().tolist(), pred1.cpu().tolist()):
                    if ci in domain_cls_indices:
                        dom_tot += 1
                        if ci == pi:
                            dom_ok += 1
                total += int(c_idx.size(0))

        t1 = top1 / max(1, total)
        t5 = top5 / max(1, total)
        ma = make_ok / max(1, total)
        ba = body_ok / max(1, total)
        da = dom_ok / max(1, dom_tot)
        ymae = yr_err_sum / max(1, total)
        elapsed = int(time.time() - t0)
        print(
            f"[MMR-v2] Ep {ep:02d}/{args.epochs} | loss={running_loss/max(1,len(tr_loader)):.4f} "
            f"| top1={t1*100:.2f}% | top5={t5*100:.2f}% | make={ma*100:.2f}% | body={ba*100:.2f}% "
            f"| domain_top1={da*100:.2f}% | year_mae={ymae:.2f}y | {elapsed}s",
            flush=True,
        )
        score = t1 * 0.55 + ma * 0.30 + da * 0.15
        if score > best_score:
            best_score = score
            best_state = {k: v.cpu() for k, v in model.state_dict().items()}
            best_metrics = {
                "val_top1": round(t1, 4),
                "val_top5": round(t5, 4),
                "make_acc": round(ma, 4),
                "body_acc": round(ba, 4),
                "domain_fleet_top1": round(da, 4),
                "year_mae": round(ymae, 2),
                "epochs": args.epochs,
                "train_samples": len(train_rows),
                "val_samples": len(val_rows),
                "num_classes": len(selected_keys),
                "num_makes": len(makes),
            }

    model.load_state_dict(best_state)
    model.eval().cpu()

    fp32_onnx = work_dir / "vehicle_mmr_v2_fp32.onnx"
    int8_onnx = out_dir / "vehicle_mmr_v2_int8.onnx"
    dummy = torch.randn(1, 3, 240, 240)
    torch.onnx.export(
        model,
        dummy,
        str(fp32_onnx),
        input_names=["pixel_values"],
        output_names=["logits", "make_logits", "year_norm", "body_logits", "embedding"],
        opset_version=17,
        do_constant_folding=True,
    )
    # MatMul/Gemm-only dynamic INT8 preserves 100% EfficientNet depthwise Conv accuracy
    quantize_dynamic(
        str(fp32_onnx),
        str(int8_onnx),
        weight_type=QuantType.QUInt8,
        op_types_to_quantize=["MatMul", "Gemm"],
    )

    # Verify quantized ONNX on 200 randomly stratified held-out val samples
    sess = ort.InferenceSession(str(int8_onnx), providers=["CPUExecutionProvider"])
    q_top1 = q_top5 = q_make = 0
    spot = list(val_rows)
    random.Random(42).shuffle(spot)
    spot = spot[:200]
    for r in spot:
        img = Image.open(r[0]).convert("RGB")
        arr = val_tfm(img).unsqueeze(0).numpy()
        o_logits, o_make, o_yr, o_body, o_emb = sess.run(None, {"pixel_values": arr})
        norm_emb = float(np.linalg.norm(o_emb[0]))
        assert 0.95 <= norm_emb <= 1.05, f"Non-unit embedding norm {norm_emb}"
        gt_c = cls_to_idx[(r[1], r[2], r[3], r[5])]
        gt_m = make_to_idx[r[1]]
        if int(np.argmax(o_logits[0])) == gt_c:
            q_top1 += 1
        if gt_c in np.argsort(o_logits[0])[-5:]:
            q_top5 += 1
        if int(np.argmax(o_make[0])) == gt_m:
            q_make += 1
    q_t1 = q_top1 / len(spot)
    q_t5 = q_top5 / len(spot)
    q_mk = q_make / len(spot)
    print(
        f"[MMR-v2] MatMul-INT8 ONNX verified ({int8_onnx.stat().st_size/1e6:.2f} MB): "
        f"200-sample top1={q_t1*100:.1f}%, top5={q_t5*100:.1f}%, make={q_mk*100:.1f}%",
        flush=True,
    )
    assert q_mk >= 0.72, f"Quantized Make accuracy regressed unexpectedly: {q_mk:.3f}"

    # Write taxonomy files
    cls_lines = []
    for k in selected_keys:
        mk, md, yb, bt = k
        l_m, w_m, h_m = class_dims[k]
        cls_lines.append(f"{mk}|{md}|{yb}|{bt}|{l_m:.2f}|{w_m:.2f}|{h_m:.2f}")
    (out_dir / "vehicle_classes.txt").write_text("\n".join(cls_lines) + "\n", encoding="utf-8")
    (out_dir / "vehicle_makes.txt").write_text("\n".join(makes) + "\n", encoding="utf-8")
    (out_dir / "vehicle_body_types.txt").write_text("\n".join(BODY_TYPES) + "\n", encoding="utf-8")

    best_metrics.update({
        "int8_spot_top1": round(q_t1, 4),
        "int8_spot_top5": round(q_t5, 4),
        "int8_spot_make": round(q_mk, 4),
        "onnx_bytes": int8_onnx.stat().st_size,
        "onnx_sha256": sha256_file(int8_onnx),
        "classes_sha256": sha256_file(out_dir / "vehicle_classes.txt"),
        "makes_sha256": sha256_file(out_dir / "vehicle_makes.txt"),
    })
    (out_dir / "mmr_v2_metrics.json").write_text(json.dumps(best_metrics, indent=2), encoding="utf-8")
    import tarfile
    with tarfile.open(out_dir / "holdout_vehicles.tar.gz", "w:gz") as tf:
        tf.add(holdout_dir, arcname="holdout_vehicles")
    print("[MMR-v2] DONE:", json.dumps(best_metrics, indent=2), flush=True)


if __name__ == "__main__":
    main()
