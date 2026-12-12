#!/usr/bin/env python3
"""
Single-source canonical vehicle taxonomy & aspect-preserving letterbox for Kokoho VMMR v3.
Matches Android `CaptureCvOnnxRunners.runVehicleMmr` 1:1.
"""

from __future__ import annotations

import re

LETTERBOX_SIZE = 240
LETTERBOX_PAD_RGB = (124, 116, 104)  # ImageNet mean * 255 -> matches Android Track A 1:1
NOT_A_VEHICLE = "NOT_A_VEHICLE"

BODY_TYPES = [
    "Sedan", "SUV", "Pickup", "Van", "Hatchback", "Coupe", "Wagon", "APC", NOT_A_VEHICLE,
]
BODY_TO_IDX = {b: i for i, b in enumerate(BODY_TYPES)}

DEFAULT_DIMS = {
    "Sedan": (4.85, 1.86, 1.46),
    "SUV": (4.95, 1.98, 1.80),
    "Pickup": (5.88, 2.03, 1.92),
    "Van": (5.55, 2.06, 2.25),
    "Hatchback": (4.35, 1.80, 1.47),
    "Coupe": (4.65, 1.88, 1.37),
    "Wagon": (4.78, 1.84, 1.50),
    "APC": (6.10, 2.44, 2.55),
    NOT_A_VEHICLE: (0.00, 0.00, 0.00),
}

US_TARGET_MAKES = {
    "Ford", "Chevrolet", "Dodge", "Ram", "GMC", "Jeep", "Chrysler",
    "Toyota", "Honda", "Nissan", "Subaru", "Hyundai", "Kia", "Mazda",
    "Volkswagen", "BMW", "Mercedes-Benz", "Audi", "Lexus", "Acura",
    "Volvo", "Buick", "Cadillac", "Lincoln", "Tesla", "Mitsubishi",
    "Infiniti", "Land Rover", "Porsche", "Mini", "Lenco", "AM General",
}

MAKE_ALIASES = {
    "chevy": "Chevrolet", "chevrolet": "Chevrolet", "ford": "Ford", "dodge": "Dodge",
    "ram": "Ram", "gmc": "GMC", "jeep": "Jeep", "chrysler": "Chrysler", "toyota": "Toyota",
    "honda": "Honda", "nissan": "Nissan", "subaru": "Subaru", "hyundai": "Hyundai", "kia": "Kia",
    "mazda": "Mazda", "vw": "Volkswagen", "volkswagen": "Volkswagen", "bmw": "BMW",
    "mercedes": "Mercedes-Benz", "mercedes benz": "Mercedes-Benz", "mercedes-benz": "Mercedes-Benz",
    "mercedes_benz": "Mercedes-Benz", "audi": "Audi", "lexus": "Lexus", "acura": "Acura",
    "volvo": "Volvo", "buick": "Buick", "cadillac": "Cadillac", "lincoln": "Lincoln",
    "tesla": "Tesla", "mitsubishi": "Mitsubishi", "infiniti": "Infiniti",
    "land rover": "Land Rover", "land_rover": "Land Rover", "porsche": "Porsche", "mini": "Mini",
    "lenco": "Lenco", "am general": "AM General", "am": "AM General", "hummer": "AM General",
    "scion": "Toyota", "pontiac": "Chevrolet", "saturn": "Chevrolet", "mercury": "Ford",
}

DOMAIN_FLEET_MODELS = {
    ("Ford", "Explorer"), ("Ford", "F-150"), ("Ford", "F-250 Super Duty"), ("Ford", "Expedition"),
    ("Ford", "Transit"), ("Ford", "Transit Connect"), ("Ford", "Crown Victoria"), ("Ford", "Taurus"),
    ("Ford", "Escape"), ("Ford", "Ranger"), ("Ford", "Bronco"), ("Ford", "Edge"), ("Ford", "Fusion"),
    ("Ford", "E-Series"), ("Chevrolet", "Tahoe"), ("Chevrolet", "Suburban"), ("Chevrolet", "Silverado"),
    ("Chevrolet", "Impala"), ("Chevrolet", "Malibu"), ("Chevrolet", "Equinox"), ("Chevrolet", "Traverse"),
    ("Chevrolet", "Colorado"), ("Chevrolet", "Express"), ("Dodge", "Charger"), ("Dodge", "Durango"),
    ("Dodge", "Challenger"), ("Dodge", "Grand Caravan"), ("Ram", "1500"), ("Ram", "2500"),
    ("Ram", "ProMaster"), ("GMC", "Yukon"), ("GMC", "Sierra"), ("GMC", "Savana"), ("GMC", "Acadia"),
    ("Jeep", "Grand Cherokee"), ("Jeep", "Wrangler"), ("Jeep", "Cherokee"), ("Toyota", "Tacoma"),
    ("Toyota", "4Runner"), ("Toyota", "RAV4"), ("Toyota", "Camry"), ("Toyota", "Corolla"),
    ("Toyota", "Tundra"), ("Toyota", "Highlander"), ("Toyota", "Sienna"), ("Honda", "CR-V"),
    ("Honda", "Civic"), ("Honda", "Accord"), ("Honda", "Pilot"), ("Honda", "Odyssey"),
    ("Nissan", "Rogue"), ("Nissan", "Altima"), ("Nissan", "Pathfinder"), ("Nissan", "Frontier"),
    ("Nissan", "Sentra"), ("Subaru", "Outback"), ("Subaru", "Forester"), ("Subaru", "Crosstrek"),
    ("Hyundai", "Tucson"), ("Hyundai", "Santa Fe"), ("Hyundai", "Elantra"), ("Hyundai", "Sonata"),
    ("Kia", "Sorento"), ("Kia", "Sportage"), ("Kia", "Telluride"), ("Kia", "Optima/K5"),
    ("Tesla", "Model Y"), ("Tesla", "Model 3"), ("Lenco", "BearCat"), ("AM General", "Humvee/Hummer"),
}


def canonical_make(raw: str) -> str:
    s = re.sub(r"[^a-zA-Z0-9\s\-_]", "", (raw or "").strip()).lower().replace("_", " ")
    s = re.sub(r"\s+", " ", s).strip()
    if s in MAKE_ALIASES:
        return MAKE_ALIASES[s]
    toks = s.split()
    if len(toks) >= 2 and f"{toks[0]} {toks[1]}" in MAKE_ALIASES:
        return MAKE_ALIASES[f"{toks[0]} {toks[1]}"]
    if toks and toks[0] in MAKE_ALIASES:
        return MAKE_ALIASES[toks[0]]
    return raw.strip().title()


def infer_body_type(text: str, make: str = "", model: str = "") -> str:
    if make == NOT_A_VEHICLE:
        return NOT_A_VEHICLE
    low = f"{make} {model} {text}".lower()
    if any(k in low for k in ("bearcat", "apc", "armored", "humvee", "tactical", "mrap")):
        return "APC"
    if any(k in low for k in (
        "pickup", "f-150", "f150", "f-250", "f250", "f-350", "f350", "f-450",
        "silverado", "sierra", "tacoma", "tundra", "ram 1500", "ram 2500", "ram 3500",
        "colorado", "canyon", "ranger", "frontier", "titan", "ridgeline", "gladiator",
        "crew cab", "regular cab", "quad cab", "super duty", "c-k1500", "c10", "s10",
    )):
        return "Pickup"
    if any(k in low for k in (
        "transit", "promaster", "express", "savana", "sprinter", "e-series", "econoline",
        "e150", "e250", "e-150", "e-250", "minivan", "caravan", "odyssey", "sienna",
        "pacifica", "metris", "nv200", "astro", "safari", "van",
    )) and make != "Mercedes-Benz":
        return "Van"
    if make == "Mercedes-Benz" and any(k in low for k in ("sprinter", "metris", "van")):
        return "Van"
    if any(k in low for k in (
        "suv", "crossover", "explorer", "interceptor utility", "tahoe", "suburban",
        "yukon", "durango", "expedition", "escape", "edge", "bronco", "equinox",
        "traverse", "blazer", "grand cherokee", "wrangler", "cherokee", "4runner",
        "rav4", "highlander", "sequoia", "cr-v", "crv", "pilot", "passport",
        "rogue", "pathfinder", "armada", "murano", "forester", "outback",
        "crosstrek", "tucson", "santa fe", "palisade", "sorento", "sportage",
        "telluride", "escalade", "navigator", "acadia", "terrain", "enclave",
        "model y", "model x", "rx", "gx", "lx", "mdx", "rdx", "q5", "q7",
        "x3", "x5", "gle", "gls", "xc90", "xc60",
    )):
        return "SUV"
    if any(k in low for k in ("wagon", "estate", "avant", "touring", "sportwagen", "allroad")):
        return "Wagon"
    if any(k in low for k in ("hatchback", "5-door", "golf", "gti", "focus hatch", "prius", "fit", "veloster", "leaf")):
        return "Hatchback"
    if any(k in low for k in (
        "coupe", "convertible", "cabriolet", "roadster", "mustang", "camaro",
        "challenger", "corvette", "911", "cayman", "miata", "brz", "86", "370z", "gtr",
    )):
        return "Coupe"
    return "Sedan"


def normalize_model_name(make: str, raw_model: str) -> str:
    s = (raw_model or "").strip().replace("_", " ")
    if s.lower().startswith(make.lower()):
        s = s[len(make):].strip(" -_/")
    if make == "Mercedes-Benz" and s.lower().startswith("mercedes"):
        s = re.sub(r"^mercedes[\-\s]*(benz)?", "", s, flags=re.I).strip(" -_/")
    s = re.sub(r"\s+", " ", s).strip()
    low = s.lower()

    if make == "Ford" and re.search(r"\b(e[\-\s]?(150|250|350|450)|econoline|e[\-\s]?series|club\s*wagon)\b", low):
        return "E-Series"
    if make == "Mercedes-Benz" and re.search(r"\b(e[\-\s]?350|e[\-\s]?class)\b", low):
        return "E-Class"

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
        (r"\b(tahoe)\b", "Tahoe"),
        (r"\b(suburban)\b", "Suburban"),
        (r"\b(silverado|c[\-\s]?k\s?1500)\b", "Silverado"),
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
    cleaned = re.sub(
        r"\b(sedan|suv|coupe|wagon|hatchback|convertible|cabrio|cabriolet|roadster|"
        r"4-door|2-door|5-door|crew cab|double cab|regular cab|extended cab|"
        r"sportback|touring|avant|estate|ev|hybrid|phev|awd|4wd|2wd|rwd|fwd)\b",
        "", s, flags=re.I,
    )
    cleaned = re.sub(r"\b(19|20)\d{2}\b", "", cleaned)
    cleaned = re.sub(r"\s+", " ", cleaned).strip(" -_/")
    toks = (cleaned or s).split()
    return " ".join(toks[:2]) if len(toks) > 2 else (cleaned or s)


def year_bucket(y_from: int, y_to: int, make: str = "", model: str = "") -> tuple[str, float]:
    if y_from <= 0 and y_to <= 0:
        return ("2008-2014", 2011.0) if (make == "Ford" and model == "E-Series") else ("2012-2017", 2014.0)
    if y_from <= 0:
        y_from = y_to
    if y_to <= 0:
        y_to = y_from
    mid = 0.5 * (y_from + y_to)
    if make == "Ford" and model == "E-Series":
        if mid <= 2007.5:
            return ("1995-2007", min(max(mid, 1995.0), 2007.0))
        return ("2008-2014", min(max(mid, 2008.0), 2014.0))
    if mid < 2005:
        return ("1995-2004", min(max(mid, 1995.0), 2004.0))
    if mid < 2012:
        return ("2005-2011", mid)
    if mid < 2018:
        return ("2012-2017", mid)
    if mid < 2022:
        return ("2018-2021", mid)
    return ("2022-2026", min(max(mid, 2022.0), 2026.0))


def letterbox_240(img):
    from PIL import Image
    w, h = img.size
    scale = min(LETTERBOX_SIZE / max(w, 1), LETTERBOX_SIZE / max(h, 1))
    nw, nh = max(1, int(round(w * scale))), max(1, int(round(h * scale)))
    canvas = Image.new("RGB", (LETTERBOX_SIZE, LETTERBOX_SIZE), LETTERBOX_PAD_RGB)
    canvas.paste(img.resize((nw, nh), Image.BILINEAR), ((LETTERBOX_SIZE - nw) // 2, (LETTERBOX_SIZE - nh) // 2))
    return canvas
