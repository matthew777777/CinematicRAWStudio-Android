"""Shared helpers for the RapidRAW port scripts: exact extraction, path remapping, checked output."""
import json
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parents[1]
REFERENCE = ROOT / "third_party/rapidraw-1.7-reference"
REF = REFERENCE / "src-tauri/src"
OUT = ROOT / "app/src/main/rust/rapidraw-core/src/generated"
NOTICE = "// Generated from RapidRAW 1.7.3 {source}, AGPL-3.0-or-later. Do not edit.\n"

# Upstream module path -> module in the standalone Android crate.
PATHS = [
    ("crate::render::gpu::context::GpuContext", "crate::render::GpuContext"),
    ("crate::render::gpu::compute", "crate::rapid_compute"),
    ("crate::render::gpu::pipelines", "crate::renderer"),
    ("crate::render::gpu::processor", "crate::renderer"),
    ("crate::adjustments::lut_processing::Lut", "crate::render::Lut"),
    ("crate::adjustments::negative_conversion", "crate::negative_conversion"),
    ("crate::app::state::GpuImageEntry", "crate::render::GpuImageEntry"),
    ("crate::render::adjustment_utils", "crate::image_processing"),
    ("crate::render::options", "crate::image_processing"),
    ("crate::render::uniforms", "crate::image_processing"),
    ("crate::render::color_space", "crate::color_space"),
    ("crate::render::agx", "crate::agx"),
    ("crate::render::hdr", "crate::hdr"),
    ("crate::effects::light", "crate::rapid_light"),
    ("crate::effects::denoise", "crate::rapid_denoise"),
    ("crate::effects::pixelate", "crate::rapid_pixelate"),
    ("crate::masks::generation", "crate::mask_generation"),
    ("crate::masks::morphology", "crate::mask_raster::morphology"),
    ("crate::masks::shapes", "crate::mask_raster::shapes"),
    ("crate::masks::parametric", "crate::mask_raster::parametric"),
    ("crate::decode::", "crate::"),
]


def read(path):
    return (REF / path).read_text()


def remap(text):
    for upstream, local in PATHS:
        text = text.replace(upstream, local)
    text = re.sub(r"(crate::rapid_compute::\{\s*)self,", r"\1self as compute,", text)
    return re.sub(r'include_str!\("(?:\.\./)+shaders/', 'include_str!("shaders/', text)


def section(text, first, last=None):
    start = text.index(first)
    return text[start:text.index(last, start)] if last else text[start:]


def replace(text, old, new):
    """Replace exactly one occurrence, so an upstream change cannot be missed silently."""
    if text.count(old) != 1:
        raise SystemExit(f"Expected one match, found {text.count(old)}: {old[:90]!r}")
    return text.replace(old, new)


def drop(text, signature):
    """Remove one brace-balanced item (function or inherent method)."""
    if text.count(signature) != 1:
        raise SystemExit(f"Expected one item, found {text.count(signature)}: {signature!r}")
    start = text.rindex("\n", 0, text.index(signature)) + 1
    depth, index = 0, text.index("{", start)
    while True:
        depth += {"{": 1, "}": -1}.get(text[index], 0)
        index += 1
        if depth == 0:
            return text[:start] + text[index:].lstrip("\n")


def untested(text):
    return text.split("#[cfg(test)]\nmod ")[0]


def verify():
    subprocess.run(["python3", str(ROOT / "tools/verify_rapidraw_reference.py"),
                    "--reference", str(REFERENCE)], check=True)


def commit():
    return json.loads((REFERENCE / "manifest.json").read_text())["commit"]


def write(files, check):
    for name, text in files.items():
        path = OUT / name
        if check:
            if not path.exists() or path.read_text() != text:
                raise SystemExit(f"Generated source differs: {path}")
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text)
    print("Verified" if check else "Generated", len(files), "files from", commit()[:12])
