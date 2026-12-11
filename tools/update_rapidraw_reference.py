#!/usr/bin/env python3
"""Refresh the frozen RapidRAW snapshot from an upstream checkout.

    git clone https://github.com/CyberTimon/RapidRAW /tmp/RapidRAW
    python3 tools/update_rapidraw_reference.py /tmp/RapidRAW v1.7.3

Copies the same source folders as before, byte for byte, and records the
commit and one SHA-256 per file. The port scripts read only this snapshot.
"""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess

ROOT = Path(__file__).resolve().parents[1]
REF = ROOT / "third_party/rapidraw-1.7-reference"
FOLDERS = [
    "src-tauri/src/adjustments", "src-tauri/src/decode", "src-tauri/src/effects",
    "src-tauri/src/masks", "src-tauri/src/render", "src-tauri/src/shaders",
    "src-tauri/src/video/engine", "src/components/adjustments", "src/components/panel",
    "src/components/ui", "src/utils", "src/types",
]
FILES = ["LICENSE", "README.md", "package.json", "src-tauri/Cargo.toml", "src-tauri/Cargo.lock"]
SUFFIXES = {".rs", ".wgsl", ".ts", ".tsx", ".json"}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("checkout", type=Path)
    parser.add_argument("revision")
    args = parser.parse_args()

    def git(*command):
        return subprocess.check_output(["git", "-C", str(args.checkout), *command])

    commit = git("rev-parse", args.revision + "^{commit}").decode().strip()
    names = git("ls-tree", "-r", "--name-only", commit, "--", *FILES, *FOLDERS).decode().splitlines()
    names = [n for n in names if n in FILES or Path(n).suffix in SUFFIXES]
    for old in ["src", "src-tauri"]:
        shutil.rmtree(REF / old, ignore_errors=True)
    hashes = {}
    for name in sorted(names):
        data = git("show", f"{commit}:{name}")
        path = REF / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
        hashes[name] = hashlib.sha256(data).hexdigest()
    manifest = dict(
        repository="https://github.com/CyberTimon/RapidRAW",
        version=args.revision.removeprefix("v"),
        commit=commit,
        purpose="Unmodified pinned processing and UI reference; only non-AI processing is linked, through explicit adapters",
        sha256=hashes)
    (REF / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"Copied {len(hashes)} files from {manifest['version']} at {commit}")


if __name__ == "__main__":
    main()
