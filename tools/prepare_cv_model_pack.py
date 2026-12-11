#!/usr/bin/env python3
"""
Kokoho Capture CV Pack Orchestrator (runs `train_vehicle_mmr.py` headlessly on Google Colab A100/L4
via WSL2 `google-colab-cli`, downloads the SHA-256 verified ONNX pack to `C:/projects/Kokoho/cv-pack/`,
and verifies all SHA-256 checksums locally).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import subprocess
from pathlib import Path


PACK_FILES = [
    "manifest.json",
    "plate_detector.onnx",
    "plate_ocr.onnx",
    "plate_ocr_config.json",
    "vehicle_mmr_int8.onnx",
    "vehicle_classes.txt",
]


def run(cmd: list[str], check: bool = True) -> subprocess.CompletedProcess:
    print("+", " ".join(cmd), flush=True)
    return subprocess.run(cmd, check=check)


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--gpu", default="A100", help="Colab GPU type: T4, L4, or A100")
    ap.add_argument("--epochs", type=int, default=10)
    ap.add_argument("--batch-size", type=int, default=128)
    ap.add_argument("--out-dir", type=Path, default=Path(r"C:\projects\Kokoho\cv-pack"))
    ap.add_argument("--session", default="kokoho-cv-train")
    args = ap.parse_args()

    args.out_dir.mkdir(parents=True, exist_ok=True)
    train_script_wsl = "/mnt/c/projects/Kokoho/tools/train_vehicle_mmr.py"
    out_dir_wsl = "/mnt/c/projects/Kokoho/cv-pack"

    download_cmds = "\n".join(
        f'colab download -s {args.session} "/content/kokoho_cv_pack/{name}" "{out_dir_wsl}/{name}"'
        for name in PACK_FILES
    )

    bash_script = f"""
set -euo pipefail
export PATH="$HOME/.local/bin:$PATH"
colab stop -s {args.session} >/dev/null 2>&1 || true
trap 'colab stop -s {args.session} >/dev/null 2>&1 || true' EXIT
colab run --gpu {args.gpu} --keep -s {args.session} --timeout 0 {train_script_wsl} -- --out-dir /content/kokoho_cv_pack --epochs {args.epochs} --batch-size {args.batch_size}
mkdir -p "{out_dir_wsl}"
{download_cmds}
echo "COLAB_CV_PACK_DOWNLOADED_OK"
"""
    run(["wsl", "-d", "Ubuntu", "--", "bash", "-lc", bash_script])

    manifest_path = args.out_dir / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    for key, spec in manifest["models"].items():
        fp = args.out_dir / spec["file"]
        assert fp.is_file(), f"Missing {fp}"
        actual = sha256_file(fp)
        assert actual == spec["sha256"], f"SHA-256 mismatch on {fp}: {actual} != {spec['sha256']}"
        print(f"VERIFIED {key}: {fp.name} ({fp.stat().st_size/1e6:.2f} MB) sha256={actual[:12]}...", flush=True)
    print("ALL CV PACK CHECKSUMS VERIFIED!", flush=True)


if __name__ == "__main__":
    main()
