#!/usr/bin/env python3
"""
Binary FP16 Sub-center ArcFace prototype bank codec (`*.fp16`).

Exact binary layout shared 1:1 with Android `CapturePrototypeBank.kt`:
  - bytes 0..4   : ASCII magic b"KPR4"
  - bytes 4..8   : uint32 LE version = 1
  - bytes 8..12  : uint32 LE num_classes
  - bytes 12..16 : uint32 LE sub_centers (K, typically 3)
  - bytes 16..20 : uint32 LE dim (D, typically 256)
  - bytes 20..   : num_classes * sub_centers * dim IEEE-754 float16 LE values (L2-normalized per sub-center)
"""

from __future__ import annotations

import struct
from pathlib import Path

import numpy as np

MAGIC = b"KPR4"
VERSION = 1


def write_prototype_bank(path: Path, prototypes: np.ndarray) -> dict:
    """Writes `[num_classes, K, dim]` float32/float16 L2-normalized prototypes to `*.fp16`."""
    arr = np.asarray(prototypes, dtype=np.float32)
    if arr.ndim != 3:
        raise ValueError(f"Expected 3D prototypes [C, K, D], got {arr.shape}")
    c, k, d = arr.shape
    norms = np.linalg.norm(arr, axis=-1, keepdims=True)
    arr = arr / np.maximum(norms, 1e-8)
    arr16 = arr.astype("<f2")
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("wb") as f:
        f.write(MAGIC)
        f.write(struct.pack("<IIII", VERSION, c, k, d))
        f.write(arr16.tobytes())
    return {
        "path": str(path),
        "num_classes": int(c),
        "sub_centers": int(k),
        "dim": int(d),
        "bytes": int(path.stat().st_size),
    }


def read_prototype_bank(path: Path) -> np.ndarray:
    """Reads `*.fp16` back into float32 `[num_classes, K, dim]`."""
    raw = path.read_bytes()
    if len(raw) < 20 or raw[:4] != MAGIC:
        raise ValueError(f"Invalid prototype bank magic in {path}")
    ver, c, k, d = struct.unpack_from("<IIII", raw, 4)
    if ver != VERSION:
        raise ValueError(f"Unsupported prototype bank version {ver}")
    expected_bytes = 20 + c * k * d * 2
    if len(raw) != expected_bytes:
        raise ValueError(f"Prototype bank size mismatch: {len(raw)} != {expected_bytes}")
    arr16 = np.frombuffer(raw, dtype="<f2", offset=20).reshape(c, k, d)
    arr32 = arr16.astype(np.float32)
    norms = np.linalg.norm(arr32, axis=-1, keepdims=True)
    return arr32 / np.maximum(norms, 1e-8)


def match_embedding(prototypes: np.ndarray, embedding: np.ndarray, top_k: int = 3) -> dict:
    """Cosine match of a 1D L2-normalized embedding against `[C, K, D]` prototypes."""
    emb = np.asarray(embedding, dtype=np.float32).reshape(-1)
    emb = emb / max(float(np.linalg.norm(emb)), 1e-8)
    # [C, K] dot products -> max over K sub-centers per class -> [C]
    sims = np.tensordot(prototypes, emb, axes=([2], [0]))
    cls_scores = sims.max(axis=1)
    order = np.argsort(-cls_scores)
    top = [(int(i), float(cls_scores[i])) for i in order[:top_k]]
    best_idx, best_cos = top[0]
    sec_idx, sec_cos = top[1] if len(top) > 1 else (-1, -1.0)
    return {
        "top_idx": best_idx,
        "top_cos": best_cos,
        "second_idx": sec_idx,
        "second_cos": sec_cos,
        "margin": float(best_cos - sec_cos),
        "top": top,
    }
