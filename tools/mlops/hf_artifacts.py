#!/usr/bin/env python3
"""
Single-source private Hugging Face Hub artifact store helper for Kokoho MLOps v2.

Uses modern 2026 huggingface_hub standards:
  - Native Xet chunk-deduplicated transfers (`HF_XET_HIGH_PERFORMANCE=1`, replacing removed `hf_transfer`).
  - Non-blocking background checkpoint uploads (`run_as_future=True`) with clean `flush_futures()`.
  - Direct Xet dataset file downloads (`hf_hub_download(..., repo_type="dataset")`) so large zip/csv
    datasets are downloaded once to local SSD rather than range-streamed over HTTP.

Never logs or prints HF_TOKEN.
"""

from __future__ import annotations

import os
from concurrent.futures import Future
from pathlib import Path
from typing import Iterable, Optional

os.environ.setdefault("HF_XET_HIGH_PERFORMANCE", "1")

DEFAULT_REPO_ID = "Aux-0x7F/kokoho-cv3-artifacts"


def resolve_token() -> Optional[str]:
    tok = os.environ.get("HF_TOKEN", "").strip()
    if tok:
        return tok
    cfg = Path.home() / ".config" / "kokoho" / "hf_token"
    if cfg.is_file():
        tok = cfg.read_text(encoding="utf-8").strip()
        if tok:
            os.environ["HF_TOKEN"] = tok
            return tok
    return None


def get_api():
    from huggingface_hub import HfApi

    return HfApi(token=resolve_token())


def repo_id() -> str:
    return os.environ.get("KOKOHO_HF_ARTIFACTS_REPO", DEFAULT_REPO_ID).strip() or DEFAULT_REPO_ID


def ensure_repo_exists() -> str:
    rid = repo_id()
    get_api().create_repo(repo_id=rid, repo_type="model", private=True, exist_ok=True)
    return rid


def file_exists(path_in_repo: str) -> bool:
    try:
        return get_api().file_exists(repo_id=repo_id(), filename=path_in_repo, repo_type="model")
    except Exception:
        return False


def upload_file(local_path: Path | str, path_in_repo: str, commit_message: str = "") -> str:
    lp = Path(local_path)
    if not lp.is_file():
        raise FileNotFoundError(f"Cannot upload missing file: {lp}")
    rid = ensure_repo_exists()
    commit_url = get_api().upload_file(
        path_or_fileobj=str(lp),
        path_in_repo=path_in_repo,
        repo_id=rid,
        repo_type="model",
        commit_message=commit_message or f"Upload {path_in_repo}",
    )
    print(f"[HF] Uploaded {lp.name} -> {rid}/{path_in_repo} ({lp.stat().st_size / 1e6:.2f} MB)", flush=True)
    return str(commit_url)


def upload_file_async(local_path: Path | str, path_in_repo: str, commit_message: str = "") -> Future:
    """Non-blocking Xet upload (`run_as_future=True`) so GPU epochs never stall on checkpoint sync."""
    lp = Path(local_path)
    if not lp.is_file():
        raise FileNotFoundError(f"Cannot upload missing file: {lp}")
    rid = ensure_repo_exists()
    fut = get_api().upload_file(
        path_or_fileobj=str(lp),
        path_in_repo=path_in_repo,
        repo_id=rid,
        repo_type="model",
        commit_message=commit_message or f"Async sync {path_in_repo}",
        run_as_future=True,
    )
    print(f"[HF] Queued async upload {lp.name} -> {rid}/{path_in_repo} ({lp.stat().st_size / 1e6:.2f} MB)", flush=True)
    return fut


def flush_futures(futures: Iterable[Future]) -> None:
    pending = list(futures)
    if not pending:
        return
    print(f"[HF] Waiting for {len(pending)} async upload(s) to finish...", flush=True)
    for f in pending:
        f.result()
    print("[HF] All async uploads committed cleanly.", flush=True)


def upload_folder(
    local_dir: Path | str,
    path_in_repo: str,
    commit_message: str = "",
    allow_patterns: Optional[list[str]] = None,
    ignore_patterns: Optional[list[str]] = None,
) -> str:
    ld = Path(local_dir)
    if not ld.is_dir():
        raise FileNotFoundError(f"Cannot upload missing folder: {ld}")
    rid = ensure_repo_exists()
    commit_url = get_api().upload_folder(
        folder_path=str(ld),
        path_in_repo=path_in_repo,
        repo_id=rid,
        repo_type="model",
        commit_message=commit_message or f"Sync {path_in_repo}",
        allow_patterns=allow_patterns,
        ignore_patterns=ignore_patterns,
    )
    print(f"[HF] Synced folder {ld} -> {rid}/{path_in_repo}", flush=True)
    return str(commit_url)


def download_file(path_in_repo: str, local_dir: Path | str) -> Path:
    from huggingface_hub import hf_hub_download

    ld = Path(local_dir)
    ld.mkdir(parents=True, exist_ok=True)
    out = hf_hub_download(
        repo_id=repo_id(),
        filename=path_in_repo,
        repo_type="model",
        token=resolve_token(),
        local_dir=str(ld),
    )
    return Path(out)


def download_dataset_file(dataset_repo: str, filename: str, local_dir: Path | str) -> Path:
    """Download a single dataset archive/CSV once via Xet to local SSD (never HTTP range-stream zips)."""
    from huggingface_hub import hf_hub_download

    ld = Path(local_dir)
    ld.mkdir(parents=True, exist_ok=True)
    print(f"[HF-XET] Downloading {dataset_repo}/{filename}...", flush=True)
    out = hf_hub_download(
        repo_id=dataset_repo,
        filename=filename,
        repo_type="dataset",
        token=resolve_token(),
        local_dir=str(ld),
    )
    p = Path(out)
    print(f"[HF-XET] Ready: {p.name} ({p.stat().st_size / 1e6:.1f} MB)", flush=True)
    return p


def download_prefix(prefix: str, local_dir: Path | str) -> Path:
    from huggingface_hub import snapshot_download

    ld = Path(local_dir)
    ld.mkdir(parents=True, exist_ok=True)
    pat = prefix.rstrip("/") + "/**"
    out = snapshot_download(
        repo_id=repo_id(),
        repo_type="model",
        token=resolve_token(),
        local_dir=str(ld),
        allow_patterns=[pat],
    )
    return Path(out) / prefix.rstrip("/")
