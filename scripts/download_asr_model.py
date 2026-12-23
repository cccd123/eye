# -*- coding: utf-8 -*-
"""一次性把 faster-whisper small 下载到本地目录，避免运行时联网。"""
import os, sys, time, pathlib

os.environ.setdefault("HF_ENDPOINT", "https://hf-mirror.com")
os.environ.setdefault("HF_HUB_ENABLE_HF_TRANSFER", "0")

DEST = pathlib.Path(r"D:\MuseumGlasses\data\models\faster-whisper-small")
DEST.mkdir(parents=True, exist_ok=True)

print("endpoint =", os.environ["HF_ENDPOINT"], flush=True)
print("dest     =", DEST, flush=True)

from huggingface_hub import snapshot_download

t0 = time.time()
path = snapshot_download(
    repo_id="Systran/faster-whisper-small",
    local_dir=str(DEST),
    allow_patterns=["*.json", "*.txt", "*.bin", "*.model"],
    max_workers=4,
)
print("OK", path, f"{time.time()-t0:.1f}s", flush=True)
for p in sorted(DEST.rglob("*")):
    if p.is_file():
        print(f"  {p.name:32s} {p.stat().st_size/1048576:8.1f} MB", flush=True)