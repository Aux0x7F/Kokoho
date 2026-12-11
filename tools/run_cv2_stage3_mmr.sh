#!/usr/bin/env bash
set -euo pipefail
export PATH="$HOME/.local/bin:$PATH"

colab stop -s kokoho-cv2-mmr >/dev/null 2>&1 || true
trap 'colab stop -s kokoho-cv2-mmr >/dev/null 2>&1 || true' EXIT

mkdir -p /mnt/c/projects/Kokoho/cv-pack-v2 /mnt/c/projects/Kokoho/cv-holdout

echo "=== STAGE 3/3: Year-Complete 1995-2026 + Domain-Fleet Vehicle MMR v2 (320 classes, 18 epochs) ==="
STARTED=0
for gpu in A100 L4; do
  echo "[kokoho-cv2-mmr] Trying Colab GPU=$gpu..."
  if colab run --gpu "$gpu" --keep -s kokoho-cv2-mmr --timeout 0 /mnt/c/projects/Kokoho/tools/train_cv2_vehicle_mmr.py -- --out-dir /content/kokoho_cv2_mmr --epochs 18 --batch-size 64; then
    STARTED=1
    break
  fi
  colab stop -s kokoho-cv2-mmr >/dev/null 2>&1 || true
  sleep 3
done
[ "$STARTED" -eq 1 ] || exit 1

colab download -s kokoho-cv2-mmr /content/kokoho_cv2_mmr/vehicle_mmr_v2_int8.onnx /mnt/c/projects/Kokoho/cv-pack-v2/vehicle_mmr_v2_int8.onnx
colab download -s kokoho-cv2-mmr /content/kokoho_cv2_mmr/vehicle_classes.txt /mnt/c/projects/Kokoho/cv-pack-v2/vehicle_classes.txt
colab download -s kokoho-cv2-mmr /content/kokoho_cv2_mmr/vehicle_makes.txt /mnt/c/projects/Kokoho/cv-pack-v2/vehicle_makes.txt
colab download -s kokoho-cv2-mmr /content/kokoho_cv2_mmr/vehicle_body_types.txt /mnt/c/projects/Kokoho/cv-pack-v2/vehicle_body_types.txt
colab download -s kokoho-cv2-mmr /content/kokoho_cv2_mmr/mmr_v2_metrics.json /mnt/c/projects/Kokoho/cv-pack-v2/mmr_v2_metrics.json
colab download -s kokoho-cv2-mmr /content/kokoho_cv2_mmr/holdout_vehicles.tar.gz /mnt/c/projects/Kokoho/cv-holdout/holdout_vehicles.tar.gz
tar -xzf /mnt/c/projects/Kokoho/cv-holdout/holdout_vehicles.tar.gz -C /mnt/c/projects/Kokoho/cv-holdout/
colab stop -s kokoho-cv2-mmr >/dev/null 2>&1 || true
echo "=== STAGE 3/3 COMPLETE AND DOWNLOADED ==="
