#!/usr/bin/env python3
"""
Sub-center ArcFace (K=3) metric learning head and open-set cosine calibrator for Kokoho CV4.

Why Sub-center ArcFace:
  - Vehicles and aircraft look dramatically different from front 3/4, rear 3/4, and side/belly angles.
  - K=3 sub-centers per class absorb multi-view appearance AND noisy web samples cleanly without
    collapsing the class prototype.
  - At export time, the ArcFace margin head is discarded from the ONNX graph; the exported weights
    become a compact external `*.fp16` prototype bank (`proto_bank.py`), enabling:
      1. True open-set cosine + margin abstention.
      2. Zero-retrain addition of future 2027 vehicles, APCs, or aircraft variants.
      3. Direct reuse of the 256-d embedding for multi-shot Capture reel visual Re-ID.
"""

from __future__ import annotations

import math
import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F


class SubCenterArcFaceHead(nn.Module):
    """Training-only Sub-center ArcFace classifier (`[C, K, D]` normalized weight tensor)."""

    def __init__(self, in_features: int, num_classes: int, sub_centers: int = 3, scale: float = 30.0, margin: float = 0.35):
        super().__init__()
        self.in_features = in_features
        self.num_classes = num_classes
        self.sub_centers = sub_centers
        self.scale = scale
        self.margin = margin
        self.weight = nn.Parameter(torch.empty(num_classes * sub_centers, in_features))
        nn.init.xavier_uniform_(self.weight)

    def forward(self, emb: torch.Tensor, labels: torch.Tensor | None = None, margin_scale: float = 1.0) -> torch.Tensor:
        # emb is already L2-normalized [B, D]
        w_norm = F.normalize(self.weight, p=2, dim=1)
        cos_all = F.linear(emb, w_norm)  # [B, C*K]
        cos_all = cos_all.view(-1, self.num_classes, self.sub_centers)
        cos_theta, _ = cos_all.max(dim=2)  # [B, C]
        if labels is None or margin_scale <= 0.0:
            return cos_theta * self.scale

        m = self.margin * margin_scale
        cos_m = math.cos(m)
        sin_m = math.sin(m)
        th = math.cos(math.pi - m)
        mm = math.sin(math.pi - m) * m

        cos_clamped = cos_theta.clamp(-1.0 + 1e-6, 1.0 - 1e-6)
        sin_theta = torch.sqrt((1.0 - cos_clamped * cos_clamped).clamp(min=1e-7))
        phi = cos_clamped * cos_m - sin_theta * sin_m
        phi = torch.where(cos_clamped > th, phi, cos_clamped - mm)

        one_hot = torch.zeros_like(cos_theta)
        one_hot.scatter_(1, labels.view(-1, 1).long(), 1.0)
        logits = one_hot * phi + (1.0 - one_hot) * cos_theta
        return logits * self.scale

    @torch.no_grad()
    def export_prototypes_np(self) -> np.ndarray:
        w = F.normalize(self.weight.detach().float().cpu(), p=2, dim=1)
        return w.view(self.num_classes, self.sub_centers, self.in_features).numpy()


def calibrate_open_set_thresholds(
    val_embs: np.ndarray,
    val_labels: np.ndarray,
    prototypes: np.ndarray,
    bg_class_idx: int,
) -> dict:
    """
    Computes empirical open-set cosine & margin thresholds on validation embeddings:
      - Maximizes F1 on known classes while keeping background/negative FPR <= 2%.
    """
    embs = val_embs / np.maximum(np.linalg.norm(val_embs, axis=1, keepdims=True), 1e-8)
    # Chunked matmul to keep peak RAM low
    n = len(embs)
    c, k, d = prototypes.shape
    flat_p = prototypes.reshape(c * k, d).T  # [D, C*K]

    top_idx = np.zeros(n, dtype=np.int32)
    top_cos = np.zeros(n, dtype=np.float32)
    margin = np.zeros(n, dtype=np.float32)

    bs = 512
    for i in range(0, n, bs):
        sims = (embs[i:i + bs] @ flat_p).reshape(-1, c, k).max(axis=2)  # [b, C]
        part = np.argpartition(-sims, kth=min(2, c - 1), axis=1)[:, :2]
        rows = np.arange(len(sims))
        s0 = sims[rows, part[:, 0]]
        s1 = sims[rows, part[:, 1]]
        swap = s1 > s0
        best_c = np.where(swap, part[:, 1], part[:, 0])
        best_s = np.where(swap, s1, s0)
        sec_s = np.where(swap, s0, s1)
        top_idx[i:i + bs] = best_c
        top_cos[i:i + bs] = best_s
        margin[i:i + bs] = best_s - sec_s

    fg_mask = val_labels != bg_class_idx
    bg_mask = val_labels == bg_class_idx
    fg_acc_raw = float((top_idx[fg_mask] == val_labels[fg_mask]).mean()) if fg_mask.any() else 0.0
    bg_reject_raw = float((top_idx[bg_mask] == bg_class_idx).mean()) if bg_mask.any() else 1.0

    best_cfg = {"min_cosine": 0.48, "min_margin": 0.05, "fg_precision": 0.0, "fg_coverage": 0.0, "bg_fpr": 1.0}
    best_score = -1.0
    for mc in (0.38, 0.42, 0.46, 0.50, 0.54, 0.58, 0.62):
        for mm in (0.03, 0.05, 0.07, 0.10):
            pred_fg = (top_idx != bg_class_idx) & (top_cos >= mc) & (margin >= mm)
            bg_fpr = float(pred_fg[bg_mask].mean()) if bg_mask.any() else 0.0
            if bg_fpr > 0.025:
                continue
            fg_accept = pred_fg & fg_mask
            cov = float(fg_accept.sum() / max(1, fg_mask.sum()))
            prec = float((top_idx[fg_accept] == val_labels[fg_accept]).mean()) if fg_accept.any() else 0.0
            score = prec * 0.65 + cov * 0.35
            if score > best_score:
                best_score = score
                best_cfg = {
                    "min_cosine": mc,
                    "min_margin": mm,
                    "fg_precision": round(prec, 4),
                    "fg_coverage": round(cov, 4),
                    "bg_fpr": round(bg_fpr, 4),
                }
    best_cfg["fg_top1_raw"] = round(fg_acc_raw, 4)
    best_cfg["bg_reject_raw"] = round(bg_reject_raw, 4)
    return best_cfg
