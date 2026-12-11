#!/usr/bin/env bash
set -euo pipefail
export PATH="$HOME/.local/bin:$PATH"

for s in kokoho-cv2-face kokoho-cv2-mmr; do
  colab stop -s "$s" >/dev/null 2>&1 || true
done
trap 'colab stop -s kokoho-cv2-face >/dev/null 2>&1 || true; colab stop -s kokoho-cv2-mmr >/dev/null 2>&1 || true' EXIT

mkdir -p /mnt/c/projects/Kokoho/cv-pack-v2 /mnt/c/projects/Kokoho/cv-holdout

run_with_gpu_fallback() {
  local sess="$1"
  shift
  for gpu in L4 A100 T4; do
    echo "[$sess] Trying Colab GPU=$gpu..."
    if colab run --gpu "$gpu" --keep -s "$sess" --timeout 0 "$@"; then
      return 0
    fi
    colab stop -s "$sess" >/dev/null 2>&1 || true
    sleep 3
  done
  return 1
}

echo "=== STAGE 2/3: YuNet + CASIA-WebFace Masked Periocular Dual-Embedder ==="
run_with_gpu_fallback kokoho-cv2-face /mnt/c/projects/Kokoho/tools/train_cv2_rangefinder_and_periocular.py -- --only face --out-dir /content/kokoho_cv2_face --face-epochs 12
colab download -s kokoho-cv2-face /content/kokoho_cv2_face/face_detector_yunet.onnx /mnt/c/projects/Kokoho/cv-pack-v2/face_detector_yunet.onnx
colab download -s kokoho-cv2-face /content/kokoho_cv2_face/face_periocular_int8.onnx /mnt/c/projects/Kokoho/cv-pack-v2/face_periocular_int8.onnx
colab download -s kokoho-cv2-face /content/kokoho_cv2_face/face_metrics.json /mnt/c/projects/Kokoho/cv-pack-v2/face_metrics.json
colab download -s kokoho-cv2-face /content/kokoho_cv2_face/holdout_faces.tar.gz /mnt/c/projects/Kokoho/cv-holdout/holdout_faces.tar.gz
tar -xzf /mnt/c/projects/Kokoho/cv-holdout/holdout_faces.tar.gz -C /mnt/c/projects/Kokoho/cv-holdout/
colab stop -s kokoho-cv2-face >/dev/null 2>&1 || true
echo "=== STAGE 2/3 DONE ==="

echo "=== STAGE 3/3: Year-Complete 1995-2026 + Domain-Fleet Vehicle MMR v2 ==="
run_with_gpu_fallback kokoho-cv2-mmr /mnt/c/projects/Kokoho/tools/train_cv2_vehicle_mmr.py -- --out-dir /content/kokoho_cv2_mmr --epochs 10 --batch-size 64
colab download -s kokoho-cv2-mmr /content/kokoho_cv2_mmr/vehicle_mmr_v2_int8.onnx /mnt/c/projects/Kokoho/cv-pack-v2/vehicle_mmr_v2_int8.onnx
colab download -s kokoho-cv2-mmr /content/kokoho_cv2_mmr/vehicle_classes.txt /mnt/c/projects/Kokoho/cv-pack-v2/vehicle_classes.txt
colab download -s kokoho-cv2-mmr /content/kokoho_cv2_mmr/vehicle_makes.txt /mnt/c/projects/Kokoho/cv-pack-v2/vehicle_makes.txt
colab download -s kokoho-cv2-mmr /content/kokoho_cv2_mmr/vehicle_body_types.txt /mnt/c/projects/Kokoho/cv-pack-v2/vehicle_body_types.txt
colab download -s kokoho-cv2-mmr /content/kokoho_cv2_mmr/mmr_v2_metrics.json /mnt/c/projects/Kokoho/cv-pack-v2/mmr_v2_metrics.json
colab download -s kokoho-cv2-mmr /content/kokoho_cv2_mmr/holdout_vehicles.tar.gz /mnt/c/projects/Kokoho/cv-holdout/holdout_vehicles.tar.gz
tar -xzf /mnt/c/projects/Kokoho/cv-holdout/holdout_vehicles.tar.gz -C /mnt/c/projects/Kokoho/cv-holdout/
colab stop -s kokoho-cv2-mmr >/dev/null 2>&1 || true
echo "=== STAGES 2 AND 3 COMPLETE AND DOWNLOADED ==="
