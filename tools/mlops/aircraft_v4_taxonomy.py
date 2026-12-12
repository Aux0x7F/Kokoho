#!/usr/bin/env python3
"""
Single-source canonical aircraft taxonomy for Kokoho CV4 (`aircraft_v4`).

Emits `aircraft_classes_v4.txt` in pipe-delimited format consumed by Android `CaptureCvAnalyzer`:
  airframe_type|manufacturer|model|wingspan_m

Matches live Capture HUD format:
  `<Aircraft type> · <Model> · <distance> ft`
  e.g. `Helicopter · AS350 · 420 ft`, `Military Jet · A-10`, `UAV / Drone · MQ-9`.
"""

from __future__ import annotations

import re

AIRCRAFT_INPUT_SIZE = 240
NOT_AN_AIRCRAFT = "NOT_AN_AIRCRAFT"

AIRFRAME_TYPES = [
    "Helicopter",
    "Military Jet",
    "Military Transport",
    "Airliner",
    "Prop / GA",
    "Business Jet",
    "UAV / Drone",
    "Tiltrotor",
    NOT_AN_AIRCRAFT,
]
AIRFRAME_TO_IDX = {t: i for i, t in enumerate(AIRFRAME_TYPES)}

# Canonical (airframe_type, manufacturer, model, wingspan_m) mapping for DCSkyCam + MADD + Wikimedia codes
CODE_MAP: dict[str, tuple[str, str, str, float]] = {
    # Helicopters (DHS AMO / USCG / LE / Military / Civilian)
    "AS350": ("Helicopter", "Airbus", "AS350 / H125", 10.7),
    "H125": ("Helicopter", "Airbus", "AS350 / H125", 10.7),
    "EC35": ("Helicopter", "Airbus", "H135 / EC135", 10.2),
    "EC135": ("Helicopter", "Airbus", "H135 / EC135", 10.2),
    "EC45": ("Helicopter", "Airbus", "H145 / EC145", 11.0),
    "EC145": ("Helicopter", "Airbus", "H145 / EC145", 11.0),
    "UH72": ("Helicopter", "Airbus", "UH-72 Lakota", 11.0),
    "UH1N": ("Helicopter", "Bell", "UH-1 Huey", 14.6),
    "B412": ("Helicopter", "Bell", "Bell 412", 14.0),
    "B407": ("Helicopter", "Bell", "Bell 407", 10.7),
    "B429": ("Helicopter", "Bell", "Bell 429", 11.0),
    "B505": ("Helicopter", "Bell", "Bell 505", 11.3),
    "B206": ("Helicopter", "Bell", "Bell 206", 10.2),
    "H60": ("Helicopter", "Sikorsky", "UH-60 Black Hawk", 16.4),
    "UH60": ("Helicopter", "Sikorsky", "UH-60 Black Hawk", 16.4),
    "S76": ("Helicopter", "Sikorsky", "S-76", 13.4),
    "VH3D": ("Helicopter", "Sikorsky", "VH-3D Sea King", 18.9),
    "VH92": ("Helicopter", "Sikorsky", "VH-92 Patriot", 17.2),
    "CH53": ("Helicopter", "Sikorsky", "CH-53 Stallion", 24.1),
    "MH65": ("Helicopter", "Airbus", "MH-65 Dolphin", 11.9),
    "AW139": ("Helicopter", "Leonardo", "AW139", 13.8),
    "AH64": ("Helicopter", "Boeing", "AH-64 Apache", 14.6),
    "CH47": ("Helicopter", "Boeing", "CH-47 Chinook", 18.3),
    "AH6": ("Helicopter", "MD Helicopters", "MD 500 / AH-6", 8.3),
    "MD52": ("Helicopter", "MD Helicopters", "MD 520N", 8.3),
    "MD500": ("Helicopter", "MD Helicopters", "MD 500 / AH-6", 8.3),
    "R44": ("Helicopter", "Robinson", "R44", 10.1),
    "NH90": ("Helicopter", "NHIndustries", "NH90", 16.3),
    "MI8": ("Helicopter", "Mil", "Mi-8", 21.3),
    "MI24": ("Helicopter", "Mil", "Mi-24 Hind", 17.3),
    "MI26": ("Helicopter", "Mil", "Mi-26", 32.0),
    "MI28": ("Helicopter", "Mil", "Mi-28", 17.2),
    "KA27": ("Helicopter", "Kamov", "Ka-27", 15.9),
    "KA52": ("Helicopter", "Kamov", "Ka-52", 14.5),
    "Z10": ("Helicopter", "CAIC", "Z-10", 13.0),
    "Z19": ("Helicopter", "Harbin", "Z-19", 11.9),
    "Z21": ("Helicopter", "Harbin", "Z-21", 16.0),
    "WZ10": ("Helicopter", "CAIC", "Z-10", 13.0),
    # Tiltrotors
    "V22": ("Tiltrotor", "Bell Boeing", "V-22 Osprey", 25.8),
    "V280": ("Tiltrotor", "Bell", "V-280 Valor", 24.9),
    # UAV / Drones
    "MQ9": ("UAV / Drone", "General Atomics", "MQ-9 Reaper", 20.0),
    "RQ4": ("UAV / Drone", "Northrop Grumman", "RQ-4 Global Hawk", 39.9),
    "TB2": ("UAV / Drone", "Baykar", "Bayraktar TB2", 12.0),
    "AKINCI": ("UAV / Drone", "Baykar", "Akinci", 20.0),
    "KIZILELMA": ("UAV / Drone", "Baykar", "Kizilelma", 10.0),
    "MQ20": ("UAV / Drone", "General Atomics", "MQ-20 Avenger", 20.1),
    "MQ25": ("UAV / Drone", "Boeing", "MQ-25 Stingray", 22.9),
    "MQ28": ("UAV / Drone", "Boeing", "MQ-28 Ghost Bat", 7.3),
    "MQ35": ("UAV / Drone", "V-BAT", "MQ-35", 3.0),
    "XQ58": ("UAV / Drone", "Kratos", "XQ-58 Valkyrie", 8.2),
    "TB001": ("UAV / Drone", "Tengden", "TB-001", 20.0),
    "WZ7": ("UAV / Drone", "Guizhou", "WZ-7", 24.9),
    "WZ9": ("UAV / Drone", "Guizhou", "WZ-9", 25.0),
    # Military Transports / Patrol / Tankers / Recon
    "C130": ("Military Transport", "Lockheed Martin", "C-130 Hercules", 40.4),
    "C17": ("Military Transport", "Boeing", "C-17 Globemaster", 51.8),
    "C5": ("Military Transport", "Lockheed", "C-5 Galaxy", 67.9),
    "KC135": ("Military Transport", "Boeing", "KC-135 Stratotanker", 39.9),
    "P3": ("Military Transport", "Lockheed", "P-3 Orion", 30.4),
    "E2": ("Military Transport", "Northrop Grumman", "E-2 Hawkeye", 24.6),
    "E7": ("Military Transport", "Boeing", "E-7 Wedgetail", 35.8),
    "A400M": ("Military Transport", "Airbus", "A400M Atlas", 42.4),
    "C390": ("Military Transport", "Embraer", "C-390", 35.1),
    "C2": ("Military Transport", "Kawasaki", "C-2", 44.4),
    "C1": ("Military Transport", "Kawasaki", "C-1", 30.6),
    "IL76": ("Military Transport", "Ilyushin", "Il-76", 50.5),
    "Y20": ("Military Transport", "Xian", "Y-20", 45.0),
    "AN124": ("Military Transport", "Antonov", "An-124", 73.3),
    "AN22": ("Military Transport", "Antonov", "An-22", 64.4),
    "AN225": ("Military Transport", "Antonov", "An-225", 88.4),
    "AN72": ("Military Transport", "Antonov", "An-72", 31.9),
    "BE200": ("Military Transport", "Beriev", "Be-200", 32.8),
    "CL415": ("Military Transport", "De Havilland", "CL-415", 28.6),
    "AG600": ("Military Transport", "AVIC", "AG600", 38.8),
    "US2": ("Military Transport", "ShinMaywa", "US-2", 33.2),
    "KJ600": ("Military Transport", "Xian", "KJ-600", 24.0),
    # Military Jets / Fighters / Bombers / Attack
    "A10": ("Military Jet", "Fairchild Republic", "A-10 Warthog", 17.5),
    "F16": ("Military Jet", "General Dynamics", "F-16 Fighting Falcon", 10.0),
    "F35": ("Military Jet", "Lockheed Martin", "F-35 Lightning II", 10.7),
    "F15": ("Military Jet", "McDonnell Douglas", "F-15 Eagle", 13.1),
    "F18": ("Military Jet", "Boeing", "F/A-18 Hornet", 13.6),
    "F22": ("Military Jet", "Lockheed Martin", "F-22 Raptor", 13.6),
    "F14": ("Military Jet", "Grumman", "F-14 Tomcat", 19.5),
    "F4": ("Military Jet", "McDonnell Douglas", "F-4 Phantom", 11.7),
    "F117": ("Military Jet", "Lockheed", "F-117 Nighthawk", 13.2),
    "AV8B": ("Military Jet", "McDonnell Douglas", "AV-8B Harrier", 9.3),
    "B1": ("Military Jet", "Rockwell", "B-1 Lancer", 41.8),
    "B2": ("Military Jet", "Northrop Grumman", "B-2 Spirit", 52.4),
    "B21": ("Military Jet", "Northrop Grumman", "B-21 Raider", 40.0),
    "B52": ("Military Jet", "Boeing", "B-52 Stratofortress", 56.4),
    "U2": ("Military Jet", "Lockheed", "U-2 Dragon Lady", 31.4),
    "SR71": ("Military Jet", "Lockheed", "SR-71 Blackbird", 16.9),
    "EF2000": ("Military Jet", "Eurofighter", "Typhoon", 10.95),
    "RAFALE": ("Military Jet", "Dassault", "Rafale", 10.9),
    "JAS39": ("Military Jet", "Saab", "Gripen", 8.4),
    "TORNADO": ("Military Jet", "Panavia", "Tornado", 13.9),
    "MIRAGE2000": ("Military Jet", "Dassault", "Mirage 2000", 9.1),
    "EMB314": ("Prop / GA", "Embraer", "A-29 Super Tucano", 11.1),
    # Commercial Airliners
    "A320": ("Airliner", "Airbus", "A320", 35.8),
    "A330": ("Airliner", "Airbus", "A330", 60.3),
    "A340": ("Airliner", "Airbus", "A340", 63.5),
    "A350": ("Airliner", "Airbus", "A350", 64.8),
    "A380": ("Airliner", "Airbus", "A380", 79.8),
    "737": ("Airliner", "Boeing", "Boeing 737", 35.8),
    "B737": ("Airliner", "Boeing", "Boeing 737", 35.8),
    "747": ("Airliner", "Boeing", "Boeing 747", 68.4),
    "B747": ("Airliner", "Boeing", "Boeing 747", 68.4),
    "757": ("Airliner", "Boeing", "Boeing 757", 38.1),
    "B757": ("Airliner", "Boeing", "Boeing 757", 38.1),
    "767": ("Airliner", "Boeing", "Boeing 767", 47.6),
    "B767": ("Airliner", "Boeing", "Boeing 767", 47.6),
    "777": ("Airliner", "Boeing", "Boeing 777", 64.8),
    "B777": ("Airliner", "Boeing", "Boeing 777", 64.8),
    "787": ("Airliner", "Boeing", "Boeing 787", 60.1),
    "B787": ("Airliner", "Boeing", "Boeing 787", 60.1),
    "E175": ("Airliner", "Embraer", "E175", 28.7),
    "CRJ700": ("Airliner", "Bombardier", "CRJ-700 / 900", 23.2),
    "DASH8": ("Airliner", "De Havilland", "Dash 8", 28.4),
    # Prop / GA & DHS AMO Fixed-Wing + Business Jets
    "C172": ("Prop / GA", "Cessna", "Cessna 172", 11.0),
    "C182": ("Prop / GA", "Cessna", "Cessna 182", 11.0),
    "C206": ("Prop / GA", "Cessna", "Cessna 206", 11.0),
    "C208": ("Prop / GA", "Cessna", "Cessna 208 Caravan", 15.9),
    "KINGAIR350": ("Prop / GA", "Beechcraft", "King Air 350", 17.7),
    "PC12": ("Prop / GA", "Pilatus", "PC-12", 16.3),
    "CIT560": ("Business Jet", "Cessna", "Citation", 16.0),
    "GULFSTREAM": ("Business Jet", "Gulfstream", "Gulfstream", 28.5),
}


def resolve_aircraft_code(raw_code: str) -> tuple[str, str, str, float]:
    norm = re.sub(r"[^A-Za-z0-9]", "", (raw_code or "").upper())
    if norm in CODE_MAP:
        return CODE_MAP[norm]
    # Foreign/remaining MADD fighters/bombers default cleanly to Military Jet
    if any(norm.startswith(p) for p in ("SU", "MIG", "TU", "J", "JF", "JH", "KF", "FCK", "T50", "X", "YF", "H6", "KAAN", "TEJAS", "VULCAN", "F2")):
        return ("Military Jet", "Military", raw_code.strip(), 14.0)
    return ("Aircraft" if False else "Military Jet", "Unknown", raw_code.strip() or "Aircraft", 18.0)


# Wikimedia Commons harvest specs for US GA, DHS AMO, LE helicopters, and regional airliners
WIKIMEDIA_AIR_SPECS = [
    {"slug": "as350_h125", "code": "AS350", "category": "Eurocopter AS350", "search": "Airbus H125 AS350 helicopter flight", "target": 65},
    {"slug": "bell_407", "code": "B407", "category": "Bell 407", "search": "Bell 407 helicopter flight", "target": 60},
    {"slug": "bell_429", "code": "B429", "category": "Bell 429", "search": "Bell 429 helicopter flight", "target": 55},
    {"slug": "bell_505", "code": "B505", "category": "Bell 505", "search": "Bell 505 helicopter", "target": 45},
    {"slug": "md_500", "code": "MD500", "category": "MD Helicopters MD 500", "search": "MD 500 helicopter police flight", "target": 60},
    {"slug": "ec135_h135", "code": "EC135", "category": "Eurocopter EC135", "search": "EC135 H135 helicopter flight", "target": 55},
    {"slug": "ec145_h145", "code": "EC145", "category": "Eurocopter EC145", "search": "EC145 H145 UH-72 helicopter", "target": 55},
    {"slug": "robinson_r44", "code": "R44", "category": "Robinson R44", "search": "Robinson R44 helicopter flight", "target": 55},
    {"slug": "cessna_172", "code": "C172", "category": "Cessna 172", "search": "Cessna 172 Skyhawk flight", "target": 60},
    {"slug": "cessna_182", "code": "C182", "category": "Cessna 182", "search": "Cessna 182 Skylane flight", "target": 55},
    {"slug": "cessna_206", "code": "C206", "category": "Cessna 206", "search": "Cessna 206 Stationair flight", "target": 55},
    {"slug": "cessna_208", "code": "C208", "category": "Cessna 208", "search": "Cessna 208 Caravan flight", "target": 65},
    {"slug": "king_air_350", "code": "KINGAIR350", "category": "Beechcraft King Air 350", "search": "Beechcraft King Air 350 flight", "target": 65},
    {"slug": "pilatus_pc12", "code": "PC12", "category": "Pilatus PC-12", "search": "Pilatus PC-12 aircraft flight", "target": 65},
    {"slug": "dash_8", "code": "DASH8", "category": "De Havilland Canada DHC-8", "search": "De Havilland Dash 8 CBP aircraft", "target": 60},
    {"slug": "embraer_e175", "code": "E175", "category": "Embraer 175", "search": "Embraer E175 airliner flight", "target": 55},
    {"slug": "crj_700", "code": "CRJ700", "category": "Bombardier CRJ700", "search": "Bombardier CRJ700 CRJ900 flight", "target": 55},
    {"slug": "citation_jet", "code": "CIT560", "category": "Cessna Citation", "search": "Cessna Citation business jet flight", "target": 55},
    {"slug": "gulfstream", "code": "GULFSTREAM", "category": "Gulfstream Aerospace aircraft", "search": "Gulfstream business jet flight", "target": 55},
    {"slug": "cbp_p3_orion", "code": "P3", "category": "Lockheed P-3 Orion", "search": "Lockheed P-3 Orion CBP flight", "target": 55},
    {"slug": "cbp_mq9", "code": "MQ9", "category": "General Atomics MQ-9 Reaper", "search": "MQ-9 Reaper CBP Predator B", "target": 55},
]
