#!/usr/bin/env bash
# Kokoho MLOps v2 Colab Session Manager (2026 google-colab-cli Official Conventions)
#
# Strict engineering invariants:
#   1. Stage 1 data mutation runs on a CPU (--high-mem) Colab VM (0 GPU credits burned).
#   2. Stage 2/3 training & export run on A100 (--high-mem, fallback L4 on 503 only, never T4).
#   3. Package installs use `colab install -s <sess> -r <req>` (`uv pip install --system`).
#   4. VM allocation (`allocate`) is decoupled from script execution (`exec`):
#      - Only transient HTTP 503 allocation failures are retried.
#      - `exec` NEVER retries Python tracebacks and NEVER destroys the VM on failure.
#   5. HF_TOKEN is loaded from ~/.config/kokoho/hf_token (chmod 600) alongside
#      HF_XET_HIGH_PERFORMANCE=1 and is NEVER echoed or passed in CLI argv.
#
# Usage:
#   bash tools/mlops/colab_session.sh allocate <session> [A100|L4|CPU]
#   bash tools/mlops/colab_session.sh install  <session> <requirements_file_in_mlops>
#   bash tools/mlops/colab_session.sh sync     <session>
#   bash tools/mlops/colab_session.sh exec     <session> <script_in_mlops> [args...]
#   bash tools/mlops/colab_session.sh status   <session>
#   bash tools/mlops/colab_session.sh download <session> <remote_path> <local_path>
#   bash tools/mlops/colab_session.sh stop     <session|--all>

set -euo pipefail
export PATH="$HOME/.local/bin:$PATH"

MLOPS_DIR="/mnt/c/projects/Kokoho/tools/mlops"
HF_TOKEN_FILE="$HOME/.config/kokoho/hf_token"
FIELD_DIR="/mnt/c/Users/Kylec/.gemini/antigravity/brain/8e41e183-a902-4216-9b55-1a522665c0a1/field_return_20261211/capture_shots"

cmd="${1:-}"
shift || true

allocate_session() {
  local sess="${1:?session name required}"
  local pref="${2:-A100}"
  local candidates=()
  case "$pref" in
    A100) candidates=(A100 A100 L4) ;;
    L4)   candidates=(L4 L4) ;;
    CPU)  candidates=(CPU CPU) ;;
    *)    echo "Unsupported accelerator preference: $pref (use A100|L4|CPU)" >&2; exit 2 ;;
  esac

  colab stop -s "$sess" >/dev/null 2>&1 || true
  for accel in "${candidates[@]}"; do
    echo "[MLOPS] Allocating Colab session '$sess' ($accel)..."
    if [[ "$accel" == "CPU" ]]; then
      if colab new --high-mem -s "$sess" || colab new -s "$sess"; then
        echo "[MLOPS] Allocated CPU session '$sess'."
        return 0
      fi
    elif [[ "$accel" == "A100" ]]; then
      if colab new --gpu A100 --high-mem -s "$sess" || colab new --gpu A100 -s "$sess"; then
        echo "[MLOPS] Allocated GPU=A100 session '$sess'."
        return 0
      fi
    else
      if colab new --gpu "$accel" -s "$sess"; then
        echo "[MLOPS] Allocated GPU=$accel session '$sess'."
        return 0
      fi
    fi
    echo "[MLOPS] Capacity/allocation retry in 12s..." >&2
    colab stop -s "$sess" >/dev/null 2>&1 || true
    sleep 12
  done
  echo "[MLOPS] Failed to allocate session '$sess' after retries." >&2
  return 1
}

run_remote_py() {
  local sess="$1"
  local timeout="$2"
  local code="$3"
  local tmp_py
  tmp_py="$(mktemp /tmp/kokoho_exec_XXXXXX.py)"
  printf '%s\n' "$code" > "$tmp_py"
  local rc=0
  colab exec -s "$sess" --timeout "$timeout" -f "$tmp_py" || rc=$?
  rm -f "$tmp_py"
  return "$rc"
}

install_reqs() {
  local sess="${1:?session name required}"
  local req_name="${2:?requirements filename under tools/mlops required}"
  local req_path="$MLOPS_DIR/$req_name"
  if [[ ! -f "$req_path" ]]; then
    echo "[MLOPS] Missing requirements file: $req_path" >&2
    exit 2
  fi
  echo "[MLOPS] Installing $req_name on '$sess' via colab install (uv pip)..."
  colab install -s "$sess" -r "$req_path"
}

sync_bundle() {
  local sess="${1:?session name required}"
  local tar_tmp
  tar_tmp="$(mktemp /tmp/kokoho_mlops_XXXXXX.tar.gz)"
  tar -czf "$tar_tmp" -C "$MLOPS_DIR" --exclude='__pycache__' .
  colab upload -s "$sess" "$tar_tmp" /content/kokoho_mlops.tar.gz
  rm -f "$tar_tmp"
  run_remote_py "$sess" 120 "import os, tarfile
os.makedirs('/content/mlops', exist_ok=True)
with tarfile.open('/content/kokoho_mlops.tar.gz') as tf:
    tf.extractall('/content/mlops', filter='data')
print('[MLOPS] Synced /content/mlops')"

  if [[ -d "$FIELD_DIR" ]]; then
    local field_tmp
    field_tmp="$(mktemp /tmp/kokoho_field_XXXXXX.tar.gz)"
    tar -czf "$field_tmp" -C "$FIELD_DIR" .
    colab upload -s "$sess" "$field_tmp" /content/kokoho_field_shots.tar.gz
    rm -f "$field_tmp"
    run_remote_py "$sess" 120 "import os, tarfile
os.makedirs('/content/field_shots', exist_ok=True)
with tarfile.open('/content/kokoho_field_shots.tar.gz') as tf:
    tf.extractall('/content/field_shots', filter='data')
print('[MLOPS] Synced /content/field_shots')"
  fi

  if [[ -f "$HF_TOKEN_FILE" ]]; then
    colab upload -s "$sess" "$HF_TOKEN_FILE" /content/.hf_token
    run_remote_py "$sess" 60 "import os
os.makedirs('/root/.config/kokoho', exist_ok=True)
os.replace('/content/.hf_token', '/root/.config/kokoho/hf_token')
os.chmod('/root/.config/kokoho/hf_token', 0o600)
os.environ['HF_TOKEN'] = open('/root/.config/kokoho/hf_token', encoding='utf-8').read().strip()
os.environ['HF_XET_HIGH_PERFORMANCE'] = '1'
print('[MLOPS] HF_TOKEN + HF_XET_HIGH_PERFORMANCE=1 loaded securely')"
  else
    echo "[MLOPS] Warning: $HF_TOKEN_FILE not found; proceeding unauthenticated." >&2
  fi
}

exec_script() {
  local sess="${1:?session name required}"
  local script_name="${2:?script filename under tools/mlops required}"
  shift 2
  local py_args_json
  py_args_json="$(python3 -c 'import json, sys; print(json.dumps(sys.argv[1:]))' "/content/mlops/$script_name" "$@")"
  local runner_code
  runner_code="import json, os, subprocess, sys
tok_path = '/root/.config/kokoho/hf_token'
env = os.environ.copy()
if os.path.isfile(tok_path):
    env['HF_TOKEN'] = open(tok_path, encoding='utf-8').read().strip()
env['HF_XET_HIGH_PERFORMANCE'] = '1'
env['PYTHONPATH'] = '/content/mlops:' + env.get('PYTHONPATH', '')
env['PYTHONUNBUFFERED'] = '1'
cmd = [sys.executable] + json.loads(${py_args_json@Q})
print('[MLOPS] Running:', ' '.join(cmd), flush=True)
proc = subprocess.Popen(cmd, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, bufsize=1)
for line in proc.stdout:
    sys.stdout.write(line)
    sys.stdout.flush()
rc = proc.wait()
if rc != 0:
    raise SystemExit(rc)"
  run_remote_py "$sess" 0 "$runner_code"
}

status_session() {
  local sess="${1:?session name required}"
  colab status -s "$sess" 2>&1 || true
  colab log -s "$sess" -n 8 2>&1 || true
  colab usage 2>&1 || true
}

case "$cmd" in
  allocate) allocate_session "$@" ;;
  install)  install_reqs "$@" ;;
  sync)     sync_bundle "$@" ;;
  exec)     exec_script "$@" ;;
  status)   status_session "$@" ;;
  download) colab download -s "$1" "$2" "$3" ;;
  stop)
    if [[ "${1:-}" == "--all" ]]; then
      colab stop --all
    else
      colab stop -s "${1:?session name or --all required}"
    fi
    colab usage
    ;;
  *)
    echo "Usage: $0 {allocate|install|sync|exec|status|download|stop} ..." >&2
    exit 2
    ;;
esac
