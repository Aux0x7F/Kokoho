#!/usr/bin/env python3
"""
Apache-2.0 SigLIP-2 automated data-hygiene teacher & contact-sheet auditor for Kokoho CV4.

Scores harvested Wikimedia / web candidates on Colab GPU using `google/siglip2-base-patch16-224`
against positive class prompts vs distractor prompts (interior dashboard, wheel closeup, text/logo,
diagram, toy model, building-only), rejecting poisoned samples before Stage 2 training.
"""

from __future__ import annotations

import math
from pathlib import Path
from typing import Sequence

import numpy as np
import torch
from PIL import Image, ImageDraw

MODEL_ID = "google/siglip2-base-patch16-224"

GROUND_DISTRACTORS = [
    "a photo of a car interior dashboard steering wheel seats",
    "a close-up photo of a logo emblem badge or text sign",
    "a schematic diagram blueprint drawing or illustration",
    "a small diecast toy model car on a table",
    "a photo of a building street or person without a vehicle",
]

AIR_DISTRACTORS = [
    "a photo of an airplane cockpit interior instrument panel",
    "a close-up photo of a logo emblem patch or text sign",
    "a schematic diagram blueprint drawing or map",
    "a small plastic scale model airplane on a desk",
    "a photo of an empty sky cloud bird or building without an aircraft",
]


def make_contact_sheet(
    items: Sequence[tuple[Path, str]],
    out_path: Path,
    grid: int = 8,
    tile: int = 160,
) -> None:
    """Renders a 64-tile (8x8) visual audit contact sheet for Gate 3 inspection."""
    out_path.parent.mkdir(parents=True, exist_ok=True)
    canvas = Image.new("RGB", (grid * tile, grid * tile), (16, 20, 28))
    draw = ImageDraw.Draw(canvas)
    for idx, (img_p, caption) in enumerate(items[: grid * grid]):
        r, c = divmod(idx, grid)
        try:
            im = Image.open(img_p).convert("RGB")
            im.thumbnail((tile, tile), Image.Resampling.BILINEAR)
            ox = c * tile + (tile - im.width) // 2
            oy = r * tile + (tile - im.height) // 2
            canvas.paste(im, (ox, oy))
        except Exception:
            pass
        draw.rectangle([c * tile, r * tile, (c + 1) * tile - 1, r * tile + 16], fill=(10, 14, 22))
        draw.text((c * tile + 3, r * tile + 2), caption[:24], fill=(240, 244, 248))
    canvas.save(out_path, format="JPEG", quality=88)


class Siglip2Auditor:
    """Batched GPU SigLIP-2 hygiene filter (Apache-2.0)."""

    def __init__(self, device: str | None = None):
        from transformers import AutoModel, AutoProcessor

        self.device = device or ("cuda" if torch.cuda.is_available() else "cpu")
        self.dtype = torch.bfloat16 if self.device == "cuda" else torch.float32
        self.processor = AutoProcessor.from_pretrained(MODEL_ID)
        self.model = AutoModel.from_pretrained(MODEL_ID, dtype=self.dtype).to(self.device).eval()

    @staticmethod
    def _unwrap_features(out) -> torch.Tensor:
        if isinstance(out, torch.Tensor):
            return out
        if hasattr(out, "pooler_output") and out.pooler_output is not None:
            return out.pooler_output
        if hasattr(out, "last_hidden_state") and out.last_hidden_state is not None:
            return out.last_hidden_state.mean(dim=1)
        return out[0]

    @torch.inference_mode()
    def _encode_texts(self, texts: list[str]) -> torch.Tensor:
        inp = self.processor(text=texts, padding="max_length", max_length=64, truncation=True, return_tensors="pt").to(self.device)
        feats = self._unwrap_features(self.model.get_text_features(**inp))
        return torch.nn.functional.normalize(feats.float(), p=2, dim=-1)

    @torch.inference_mode()
    def _encode_images(self, pil_imgs: list[Image.Image]) -> torch.Tensor:
        inp = self.processor(images=pil_imgs, return_tensors="pt").to(self.device)
        feats = self._unwrap_features(self.model.get_image_features(**inp))
        return torch.nn.functional.normalize(feats.float(), p=2, dim=-1)

    def filter_records(
        self,
        records: list[dict],
        img_root: Path,
        prompt_fn,
        distractors: list[str],
        min_margin: float = 0.015,
        batch_size: int = 64,
    ) -> tuple[list[dict], list[dict]]:
        """
        Keeps only records whose best positive prompt similarity exceeds the strongest distractor
        by at least `min_margin`. Returns `(kept, rejected)`.
        """
        if not records:
            return [], []
        dist_feats = self._encode_texts(distractors)  # [D_neg, dim]

        # Group by unique prompt text to avoid redundant text encoding
        prompt_cache: dict[str, torch.Tensor] = {}
        unique_prompts = sorted({prompt_fn(r) for r in records})
        for i in range(0, len(unique_prompts), 64):
            chunk = unique_prompts[i:i + 64]
            embs = self._encode_texts(chunk)
            for p, e in zip(chunk, embs):
                prompt_cache[p] = e

        kept: list[dict] = []
        rejected: list[dict] = []
        for i in range(0, len(records), batch_size):
            batch = records[i:i + batch_size]
            imgs: list[Image.Image] = []
            valid_rows: list[dict] = []
            for r in batch:
                fp = img_root / r["file"]
                try:
                    imgs.append(Image.open(fp).convert("RGB"))
                    valid_rows.append(r)
                except Exception:
                    rejected.append({**r, "reject_reason": "corrupt_image"})
            if not imgs:
                continue
            img_feats = self._encode_images(imgs)  # [B, dim]
            neg_scores = (img_feats @ dist_feats.T).max(dim=1).values.cpu().numpy()
            pos_mat = torch.stack([prompt_cache[prompt_fn(r)] for r in valid_rows], dim=0)
            pos_scores = (img_feats * pos_mat).sum(dim=1).cpu().numpy()
            for r, ps, ns in zip(valid_rows, pos_scores, neg_scores):
                margin = float(ps - ns)
                if margin >= min_margin:
                    kept.append({**r, "siglip_margin": round(margin, 4)})
                else:
                    rejected.append({**r, "siglip_margin": round(margin, 4), "reject_reason": "distractor_or_mismatch"})
        print(f"[SIGLIP2-AUDIT] kept={len(kept)} rejected={len(rejected)} (pass_rate={100.0*len(kept)/max(1,len(records)):.1f}%)", flush=True)
        return kept, rejected
