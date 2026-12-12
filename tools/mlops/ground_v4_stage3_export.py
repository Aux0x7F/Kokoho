#!/usr/bin/env python3
"""
Kokoho MLOps v2 - Ground VMMR v4 Stage 3: PyTorch 2.9+ dynamo ONNX Export, ARM64 QInt8, FP16 Prototypes & Field Gate.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import time
from pathlib import Path

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F
from PIL import Image

import hf_artifacts
from ground_v4_taxonomy import LETTERBOX_SIZE, letterbox_240
from proto_bank import match_embedding, read_prototype_bank, write_prototype_bank

IMAGENET_MEAN = np.array([0.485, 0.456, 0.406], dtype=np.float32)[:, None, None]
IMAGENET_STD = np.array([0.229, 0.224, 0.225], dtype=np.float32)[:, None, None]


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


class GroundV4Net(nn.Module):
    """Single-source Apache-2.0 Ground VMMR + APC encoder matching Android 5-output Sub-center ArcFace contract."""

    def __init__(self, num_makes: int, num_bodies: int, backbone_name: str = "tf_efficientnetv2_s.in21k_ft_in1k", pretrained: bool = False):
        super().__init__()
        import timm
        self.backbone = timm.create_model(backbone_name, pretrained=pretrained, num_classes=0)
        feat_dim = self.backbone.num_features
        self.drop = nn.Dropout(0.25)
        self.embed_proj = nn.Sequential(
            nn.Linear(feat_dim, 256),
            nn.BatchNorm1d(256),
        )
        self.make_head = nn.Linear(feat_dim, num_makes)
        self.year_head = nn.Linear(feat_dim, 1)
        self.body_head = nn.Linear(feat_dim, num_bodies)
        self.bg_head = nn.Linear(feat_dim, 1)

    def forward(self, pixel_values: torch.Tensor):
        f = self.backbone(pixel_values)
        fd = self.drop(f)
        emb = F.normalize(self.embed_proj(f), p=2, dim=-1)
        mk_l = self.make_head(fd)
        yr_n = torch.sigmoid(self.year_head(fd))
        bd_l = self.body_head(fd)
        bg_l = self.bg_head(fd)
        return emb, mk_l, yr_n, bd_l, bg_l


def preprocess_letterbox(img: Image.Image) -> np.ndarray:
    lb = letterbox_240(img.convert("RGB"))
    arr = np.transpose(np.asarray(lb, dtype=np.float32) / 255.0, (2, 0, 1))
    return ((arr - IMAGENET_MEAN) / IMAGENET_STD)[None, ...]


def softmax_np(x: np.ndarray) -> np.ndarray:
    e = np.exp(x - np.max(x))
    return e / np.maximum(np.sum(e), 1e-9)


def export_ground_v4(net: GroundV4Net, prototypes: np.ndarray, out_dir: Path) -> tuple[Path, dict, dict]:
    import onnx
    import onnxruntime as ort
    from onnxruntime.quantization import QuantType, quantize_dynamic
    from onnxruntime.quantization.shape_inference import quant_pre_process

    out_dir.mkdir(parents=True, exist_ok=True)
    net = net.eval().cpu()
    dummy = torch.rand(1, 3, LETTERBOX_SIZE, LETTERBOX_SIZE, dtype=torch.float32)
    with torch.inference_mode():
        pt_outs = [t.numpy() for t in net(dummy)]

    fp32_raw = out_dir / "ground_vmmr_v4_fp32_raw.onnx"
    fp32_pre = out_dir / "ground_vmmr_v4_fp32.onnx"
    int8_path = out_dir / "ground_vmmr_v4_int8.onnx"
    proto_path = out_dir / "ground_prototypes_v4.fp16"

    print("[EXPORT] Exporting ground_vmmr_v4 via torch.onnx.export(dynamo=True, opset=18, optimize=True)...", flush=True)
    onnx_prog = torch.onnx.export(
        net,
        (dummy,),
        input_names=["pixel_values"],
        output_names=["embedding", "make_logits", "year_norm", "body_logits", "bg_logit"],
        opset_version=18,
        dynamo=True,
        optimize=True,
    )
    onnx_prog.save(str(fp32_raw), external_data=False)
    onnx.checker.check_model(str(fp32_raw))

    try:
        quant_pre_process(str(fp32_raw), str(fp32_pre), skip_symbolic_shape=False, skip_optimization=False)
    except Exception:
        quant_pre_process(str(fp32_raw), str(fp32_pre), skip_symbolic_shape=True, skip_optimization=False)
    onnx.checker.check_model(str(fp32_pre))

    quantize_dynamic(
        model_input=str(fp32_pre),
        model_output=str(int8_path),
        op_types_to_quantize=["MatMul", "Gemm"],
        per_channel=True,
        weight_type=QuantType.QInt8,
    )
    onnx.checker.check_model(str(int8_path))

    def bench_ort(p: Path) -> dict:
        sess = ort.InferenceSession(str(p), providers=["CPUExecutionProvider"])
        inp_name = sess.get_inputs()[0].name
        arr = dummy.numpy()
        for _ in range(3):
            sess.run(None, {inp_name: arr})
        times = []
        outs = None
        for _ in range(15):
            t0 = time.perf_counter()
            outs = sess.run(None, {inp_name: arr})
            times.append((time.perf_counter() - t0) * 1000.0)
        cos_sim = float(np.dot(pt_outs[0].reshape(-1), outs[0].reshape(-1)))
        return {
            "size_mb": round(p.stat().st_size / 1e6, 2),
            "median_ms": round(float(np.median(times)), 1),
            "p90_ms": round(float(np.percentile(times, 90)), 1),
            "emb_cosine_parity": round(cos_sim, 6),
        }

    b_fp32 = bench_ort(fp32_pre)
    b_int8 = bench_ort(int8_path)
    selected = "qint8"
    if b_int8["emb_cosine_parity"] < 0.995 or b_int8["median_ms"] > b_fp32["median_ms"] * 1.08:
        selected = "fp32_fallback"
        int8_path.write_bytes(fp32_pre.read_bytes())

    proto_meta = write_prototype_bank(proto_path, prototypes)
    rt = read_prototype_bank(proto_path)
    assert rt.shape == prototypes.shape, "Prototype round-trip mismatch"
    proto_meta["sha256"] = sha256_file(proto_path)

    bench = {
        "selected": selected,
        "fp32": b_fp32,
        "qint8": b_int8,
        "sha256": sha256_file(int8_path),
    }
    print(f"[EXPORT] ground_vmmr_v4 selected={selected} qint8={b_int8} protos={proto_meta}", flush=True)
    return int8_path, proto_meta, bench


def eval_field_shots(onnx_path: Path, proto_path: Path, manifest_json: Path, field_dir: Path) -> dict:
    import onnxruntime as ort
    if not field_dir.is_dir():
        return {}
    meta = json.loads(manifest_json.read_text(encoding="utf-8"))
    classes = meta["classes"]
    makes = meta["makes"]
    bodies = meta["body_types"]
    protos = read_prototype_bank(proto_path)
    sess = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])
    inp_name = sess.get_inputs()[0].name
    results = {}
    for p in sorted(field_dir.glob("cap-*.jpg")):
        x = preprocess_letterbox(Image.open(p))
        emb, mk_l, yr_n, bd_l, bg_l = sess.run(None, {inp_name: x})
        m = match_embedding(protos, emb[0], top_k=3)
        mp = softmax_np(mk_l[0])
        bp = softmax_np(bd_l[0])
        mi = int(np.argmax(mp))
        bi = int(np.argmax(bp))
        bg_prob = float(1.0 / (1.0 + np.exp(-float(bg_l[0][0]))))
        results[p.name] = {
            "top3": [
                {
                    "label": f"{classes[i]['make']} {classes[i]['model']} ({classes[i]['year']})",
                    "body": classes[i]["body"],
                    "cos": round(sc, 4),
                }
                for i, sc in m["top"]
            ],
            "margin": round(m["margin"], 4),
            "top_make": makes[mi],
            "top_make_prob": round(float(mp[mi]), 4),
            "top_body": bodies[bi],
            "top_body_prob": round(float(bp[bi]), 4),
            "bg_prob": round(bg_prob, 4),
            "year_est": round(1990.0 + float(yr_n[0][0]) * 40.0, 1),
        }
    return results


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--bundle-path", type=Path, required=True)
    ap.add_argument("--manifest-json", type=Path, required=True)
    ap.add_argument("--out-dir", type=Path, default=Path("/content/export_ground_v4"))
    ap.add_argument("--field-dir", type=Path, default=Path("/content/field_shots"))
    ap.add_argument("--upload-hf", action="store_true")
    args = ap.parse_args()

    ck = torch.load(str(args.bundle_path), map_location="cpu", weights_only=False)
    net = GroundV4Net(ck["num_makes"], ck["num_bodies"], backbone_name=ck.get("backbone", "tf_efficientnetv2_s.in21k_ft_in1k"), pretrained=False)
    net.load_state_dict(ck["net_state"], strict=True)
    onnx_p, proto_meta, bench = export_ground_v4(net, ck["prototypes"], args.out_dir)
    field_res = eval_field_shots(onnx_p, args.out_dir / "ground_prototypes_v4.fp16", args.manifest_json, args.field_dir)

    metrics = {
        "benchmark": bench,
        "prototypes": proto_meta,
        "calibration": ck.get("calibration", {}),
        "bg_class_id": ck.get("bg_class_id"),
        "field_shots": field_res,
    }
    mp = args.out_dir / "ground_v4_metrics.json"
    mp.write_text(json.dumps(metrics, indent=2), encoding="utf-8")
    print("[GND-S3] Field shots:", json.dumps(field_res, indent=2), flush=True)

    if args.upload_hf:
        hf_artifacts.upload_file(onnx_p, "exports/cv4/ground_vmmr_v4_int8.onnx", "cv4 ground onnx")
        hf_artifacts.upload_file(args.out_dir / "ground_prototypes_v4.fp16", "exports/cv4/ground_prototypes_v4.fp16", "cv4 ground prototypes")
        hf_artifacts.upload_file(mp, "exports/cv4/ground_v4_metrics.json", "cv4 ground metrics")
    print("[GND-S3] Complete.", flush=True)


if __name__ == "__main__":
    main()
