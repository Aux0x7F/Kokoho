#!/usr/bin/env python3
"""
Extended Ground Vehicle + Military/Tactical APC Taxonomy for Kokoho CV4 (`ground_vmmr_v4`).

Expands `vmmr_taxonomy.py` to support:
  - ALL civilian makes & models (uncapped, including Mazda CX-5/CX-50/CX-30, Rivian, Genesis, Lucid, etc.)
  - US tactical & law-enforcement APCs/MRAPs/military vehicles (BearCat, MaxxPro, M-ATV, JLTV, HMMWV, Stryker, Bradley, M113, LAV-25, FMTV, HEMTT)
  - Global military armor from `leibnitz-lab/military_vehicles` (MIT)
"""

from __future__ import annotations

import re
from vmmr_taxonomy import (
    DEFAULT_DIMS as V3_DIMS,
    LETTERBOX_PAD_RGB,
    LETTERBOX_SIZE,
    MAKE_ALIASES as V3_ALIASES,
    NOT_A_VEHICLE,
    infer_body_type as v3_infer_body,
    letterbox_240,
    normalize_model_name as v3_norm_model,
    year_bucket,
)

BODY_TYPES_V4 = [
    "Sedan", "SUV", "Pickup", "Van", "Hatchback", "Coupe", "Wagon",
    "APC", "MRAP", "Military Truck", "IFV", "Tank", NOT_A_VEHICLE,
]
BODY_TO_IDX_V4 = {b: i for i, b in enumerate(BODY_TYPES_V4)}

DEFAULT_DIMS_V4 = {
    **V3_DIMS,
    "APC": (6.20, 2.48, 2.55),
    "MRAP": (6.50, 2.55, 2.95),
    "Military Truck": (7.40, 2.45, 2.85),
    "IFV": (6.70, 3.15, 2.55),
    "Tank": (7.90, 3.65, 2.45),
}

MAKE_ALIASES_V4 = {
    **V3_ALIASES,
    "oshkosh": "Oshkosh",
    "navistar": "Navistar",
    "general dynamics": "General Dynamics",
    "bae": "BAE Systems",
    "bae systems": "BAE Systems",
    "rivian": "Rivian",
    "genesis": "Genesis",
    "lucid": "Lucid",
    "polestar": "Polestar",
    "fiat": "Fiat",
    "alfa romeo": "Alfa Romeo",
    "jaguar": "Jaguar",
    "suzuki": "Suzuki",
    "isuzu": "Isuzu",
    "saab": "Saab",
    "oldsmobile": "Chevrolet",
    "plymouth": "Dodge",
    "smart": "Smart",
    "military": "Military",
}


def canonical_make_v4(raw: str) -> str:
    s = re.sub(r"[^a-zA-Z0-9\s\-_]", "", (raw or "").strip()).lower().replace("_", " ")
    s = re.sub(r"\s+", " ", s).strip()
    if s in MAKE_ALIASES_V4:
        return MAKE_ALIASES_V4[s]
    toks = s.split()
    if len(toks) >= 2 and f"{toks[0]} {toks[1]}" in MAKE_ALIASES_V4:
        return MAKE_ALIASES_V4[f"{toks[0]} {toks[1]}"]
    if toks and toks[0] in MAKE_ALIASES_V4:
        return MAKE_ALIASES_V4[toks[0]]
    return raw.strip().title()


def normalize_model_v4(make: str, raw_model: str) -> str:
    base = v3_norm_model(make, raw_model)
    low = base.lower()
    if make == "Mazda":
        if re.search(r"\bcx[\-\s]?50\b", low):
            return "CX-50"
        if re.search(r"\bcx[\-\s]?30\b", low):
            return "CX-30"
        if re.search(r"\bcx[\-\s]?90\b", low):
            return "CX-90"
        if re.search(r"\bcx[\-\s]?9\b", low):
            return "CX-9"
        if re.search(r"\bcx[\-\s]?5\b", low):
            return "CX-5"
        if re.search(r"\bcx[\-\s]?3\b", low):
            return "CX-3"
        if re.search(r"\bmazda\s*3\b|^3$", low):
            return "Mazda3"
        if re.search(r"\bmazda\s*6\b|^6$", low):
            return "Mazda6"
    return base


def infer_body_v4(text: str, make: str = "", model: str = "") -> str:
    if make == NOT_A_VEHICLE:
        return NOT_A_VEHICLE
    low = f"{make} {model} {text}".lower()
    if any(k in low for k in ("abrams", "t-62", "t-64", "t-72", "t-80", "t-90", "t-14", "tank")):
        return "Tank"
    if any(k in low for k in ("bradley", "bmp-", "bmd", "ifv", "lav-25")):
        return "IFV"
    if any(k in low for k in ("mrap", "maxxpro", "m-atv", "cougar", "caiman")):
        return "MRAP"
    if any(k in low for k in ("bearcat", "stryker", "m113", "btr-", "mt_lb", "mt-lb", "brdm", "apc", "armored")):
        return "APC"
    if any(k in low for k in ("hmmwv", "humvee", "jltv", "fmtv", "lmtv", "hemtt", "pantsir", "msta", "iskander", "bm-30", "tos-1", "military truck")):
        return "Military Truck"
    if any(k in low for k in ("cx-5", "cx-50", "cx-30", "cx-9", "cx-90", "r1s", "ioniq 5", "ev6", "ascent", "hr-v")):
        return "SUV"
    if any(k in low for k in ("r1t", "cybertruck", "maverick")):
        return "Pickup"
    return v3_infer_body(text, make, model)


# Fine-grained mapping for `leibnitz-lab/military_vehicles` (MIT)
LEIBNITZ_FINE_MAP: dict[str, tuple[str, str, str]] = {
    "BTR-60": ("Military", "BTR-60 APC", "APC"),
    "BTR-70": ("Military", "BTR-70 APC", "APC"),
    "BTR-80": ("Military", "BTR-80 APC", "APC"),
    "BMP-1": ("Military", "BMP-1 IFV", "IFV"),
    "BMP-2": ("Military", "BMP-2 IFV", "IFV"),
    "BMP-T15": ("Military", "T-15 Armata IFV", "IFV"),
    "BMD": ("Military", "BMD Airborne IFV", "IFV"),
    "BRDM": ("Military", "BRDM Scout Car", "APC"),
    "MT_LB": ("Military", "MT-LB Tracked APC", "APC"),
    "T-62": ("Military", "T-62 Tank", "Tank"),
    "T-64": ("Military", "T-64 Tank", "Tank"),
    "T-72": ("Military", "T-72 Tank", "Tank"),
    "T-80": ("Military", "T-80 Tank", "Tank"),
    "T-90": ("Military", "T-90 Tank", "Tank"),
    "T-14": ("Military", "T-14 Armata Tank", "Tank"),
    "Pantsir-S1": ("Military", "Pantsir-S1 Air Defense", "Military Truck"),
    "2S19_MSTA": ("Military", "2S19 Msta Artillery", "Tank"),
}

# Wikimedia Commons (PD-USGov / CC0 / CC-BY) specs for US APCs/MRAPs/Military + 2018-2026 Modern Vehicles
WIKIMEDIA_GROUND_SPECS = [
    # US Tactical, Law-Enforcement APCs & Military Vehicles
    {"slug": "lenco_bearcat", "make": "Lenco", "model": "BearCat", "year": "2010-2026", "y_mid": 2020.0, "body": "APC", "category": "Lenco BearCat", "search": "Lenco BearCat armored police SWAT", "target": 85},
    {"slug": "oshkosh_matv", "make": "Oshkosh", "model": "M-ATV MRAP", "year": "2010-2026", "y_mid": 2018.0, "body": "MRAP", "category": "Oshkosh M-ATV", "search": "Oshkosh M-ATV MRAP vehicle", "target": 80},
    {"slug": "navistar_maxxpro", "make": "Navistar", "model": "MaxxPro MRAP", "year": "2008-2026", "y_mid": 2016.0, "body": "MRAP", "category": "International MaxxPro", "search": "MaxxPro MRAP armored vehicle", "target": 80},
    {"slug": "cougar_mrap", "make": "General Dynamics", "model": "Cougar MRAP", "year": "2006-2024", "y_mid": 2015.0, "body": "MRAP", "category": "Cougar (vehicle)", "search": "Cougar MRAP armored vehicle", "target": 70},
    {"slug": "oshkosh_jltv", "make": "Oshkosh", "model": "JLTV", "year": "2018-2026", "y_mid": 2022.0, "body": "Military Truck", "category": "Oshkosh L-ATV", "search": "Oshkosh JLTV military vehicle", "target": 85},
    {"slug": "am_general_hmmwv", "make": "AM General", "model": "HMMWV / Humvee", "year": "1995-2026", "y_mid": 2014.0, "body": "Military Truck", "category": "HMMWV", "search": "HMMWV Humvee US military vehicle", "target": 90},
    {"slug": "m1126_stryker", "make": "General Dynamics", "model": "M1126 Stryker", "year": "2005-2026", "y_mid": 2018.0, "body": "APC", "category": "Stryker", "search": "M1126 Stryker APC vehicle", "target": 85},
    {"slug": "m2_bradley", "make": "BAE Systems", "model": "M2 Bradley", "year": "1995-2026", "y_mid": 2015.0, "body": "IFV", "category": "M2 Bradley", "search": "M2 Bradley Fighting Vehicle", "target": 80},
    {"slug": "m113_apc", "make": "BAE Systems", "model": "M113 APC", "year": "1995-2024", "y_mid": 2010.0, "body": "APC", "category": "M113", "search": "M113 armored personnel carrier", "target": 75},
    {"slug": "lav_25", "make": "General Dynamics", "model": "LAV-25", "year": "1995-2026", "y_mid": 2015.0, "body": "IFV", "category": "LAV-25", "search": "LAV-25 USMC armored vehicle", "target": 70},
    {"slug": "m1_abrams", "make": "General Dynamics", "model": "M1 Abrams", "year": "1995-2026", "y_mid": 2018.0, "body": "Tank", "category": "M1 Abrams tanks", "search": "M1 Abrams main battle tank", "target": 80},
    {"slug": "oshkosh_fmtv", "make": "Oshkosh", "model": "FMTV / LMTV", "year": "2000-2026", "y_mid": 2016.0, "body": "Military Truck", "category": "Family of Medium Tactical Vehicles", "search": "Oshkosh FMTV LMTV military truck", "target": 70},
    {"slug": "oshkosh_hemtt", "make": "Oshkosh", "model": "HEMTT", "year": "2000-2026", "y_mid": 2016.0, "body": "Military Truck", "category": "HEMTT", "search": "Oshkosh HEMTT military truck", "target": 65},
    # Modern 2013-2026 North American vehicles & LE fleet gap-fillers
    {"slug": "mazda_cx5_g1", "make": "Mazda", "model": "CX-5", "year": "2012-2017", "y_mid": 2015.0, "body": "SUV", "category": "Mazda CX-5 (KE)", "search": "Mazda CX-5 2013 2014 2015 2016", "target": 90},
    {"slug": "mazda_cx5_g2", "make": "Mazda", "model": "CX-5", "year": "2018-2026", "y_mid": 2021.0, "body": "SUV", "category": "Mazda CX-5 (KF)", "search": "Mazda CX-5 2018 2020 2022 2024", "target": 90},
    {"slug": "mazda_cx50", "make": "Mazda", "model": "CX-50", "year": "2022-2026", "y_mid": 2024.0, "body": "SUV", "category": "Mazda CX-50", "search": "Mazda CX-50 SUV", "target": 60},
    {"slug": "mazda_cx30", "make": "Mazda", "model": "CX-30", "year": "2020-2026", "y_mid": 2022.0, "body": "SUV", "category": "Mazda CX-30", "search": "Mazda CX-30", "target": 65},
    {"slug": "mazda3_g4", "make": "Mazda", "model": "Mazda3", "year": "2019-2026", "y_mid": 2022.0, "body": "Hatchback", "category": "Mazda3 (BP)", "search": "Mazda3 2019 2021 2023", "target": 65},
    {"slug": "ford_explorer_g6", "make": "Ford", "model": "Explorer", "year": "2020-2026", "y_mid": 2022.0, "body": "SUV", "category": "Ford Explorer (sixth generation)", "search": "Ford Police Interceptor Utility 2020 2022 Explorer", "target": 85},
    {"slug": "ford_transit_mod", "make": "Ford", "model": "Transit", "year": "2015-2026", "y_mid": 2020.0, "body": "Van", "category": "Ford Transit (fourth generation)", "search": "Ford Transit van US CBP police", "target": 80},
    {"slug": "ford_bronco_g6", "make": "Ford", "model": "Bronco", "year": "2021-2026", "y_mid": 2023.0, "body": "SUV", "category": "Ford Bronco (sixth generation)", "search": "Ford Bronco 2021 2022 2023", "target": 65},
    {"slug": "chevy_tahoe_g5", "make": "Chevrolet", "model": "Tahoe", "year": "2021-2026", "y_mid": 2023.0, "body": "SUV", "category": "Chevrolet Tahoe (fifth generation)", "search": "Chevrolet Tahoe 2021 2022 2023 police CBP", "target": 85},
    {"slug": "chevy_suburban_g12", "make": "Chevrolet", "model": "Suburban", "year": "2021-2026", "y_mid": 2023.0, "body": "SUV", "category": "Chevrolet Suburban (twelfth generation)", "search": "Chevrolet Suburban 2021 2022 2023", "target": 75},
    {"slug": "dodge_durango_mod", "make": "Dodge", "model": "Durango", "year": "2018-2026", "y_mid": 2022.0, "body": "SUV", "category": "Dodge Durango (third generation)", "search": "Dodge Durango Pursuit police 2020 2022", "target": 75},
    {"slug": "ram_promaster", "make": "Ram", "model": "ProMaster", "year": "2014-2026", "y_mid": 2020.0, "body": "Van", "category": "Ram ProMaster", "search": "Ram ProMaster van", "target": 65},
    {"slug": "subaru_crosstrek", "make": "Subaru", "model": "Crosstrek", "year": "2018-2026", "y_mid": 2021.0, "body": "SUV", "category": "Subaru XV (GT)", "search": "Subaru Crosstrek 2018 2021 2024", "target": 70},
    {"slug": "toyota_rav4_g5", "make": "Toyota", "model": "RAV4", "year": "2019-2026", "y_mid": 2022.0, "body": "SUV", "category": "Toyota RAV4 (XA50)", "search": "Toyota RAV4 2019 2021 2023", "target": 75},
    {"slug": "tesla_model_3", "make": "Tesla", "model": "Model 3", "year": "2018-2026", "y_mid": 2021.0, "body": "Sedan", "category": "Tesla Model 3", "search": "Tesla Model 3 exterior", "target": 75},
    {"slug": "tesla_model_y", "make": "Tesla", "model": "Model Y", "year": "2020-2026", "y_mid": 2022.0, "body": "SUV", "category": "Tesla Model Y", "search": "Tesla Model Y exterior", "target": 75},
    {"slug": "tesla_cybertruck", "make": "Tesla", "model": "Cybertruck", "year": "2023-2026", "y_mid": 2024.0, "body": "Pickup", "category": "Tesla Cybertruck", "search": "Tesla Cybertruck", "target": 60},
    {"slug": "rivian_r1s", "make": "Rivian", "model": "R1S", "year": "2022-2026", "y_mid": 2024.0, "body": "SUV", "category": "Rivian R1S", "search": "Rivian R1S SUV", "target": 55},
    {"slug": "rivian_r1t", "make": "Rivian", "model": "R1T", "year": "2022-2026", "y_mid": 2023.0, "body": "Pickup", "category": "Rivian R1T", "search": "Rivian R1T pickup", "target": 55},
    {"slug": "kia_telluride", "make": "Kia", "model": "Telluride", "year": "2020-2026", "y_mid": 2022.0, "body": "SUV", "category": "Kia Telluride", "search": "Kia Telluride SUV", "target": 65},
    {"slug": "hyundai_ioniq5", "make": "Hyundai", "model": "Ioniq 5", "year": "2022-2026", "y_mid": 2023.0, "body": "SUV", "category": "Hyundai Ioniq 5", "search": "Hyundai Ioniq 5", "target": 65},
]
