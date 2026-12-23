#!/usr/bin/env python3
"""Generate density-specific CinemaEngine logos from the nodpi source PNG."""

from pathlib import Path

from PIL import Image


ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "app/src/main/res/drawable-nodpi/logo.png"
RES = ROOT / "app/src/main/res"

DENSITIES = {
    "mdpi": 1.0,
    "hdpi": 1.5,
    "xhdpi": 2.0,
    "xxhdpi": 3.0,
    "xxxhdpi": 4.0,
}
VARIANTS = {
    "logo_header.png": 220,
    "logo_splash.png": 420,
}


def resize(source: Image.Image, width: int) -> Image.Image:
    height = round(source.height * width / source.width)
    # Premultiplication prevents dark transparent pixels bleeding into the logo edges.
    premultiplied = source.convert("RGBa")
    resized = premultiplied.resize(
        (width, height),
        Image.Resampling.LANCZOS,
        reducing_gap=3.0,
    )
    return resized.convert("RGBA")


source = Image.open(SOURCE).convert("RGBA")
for density, scale in DENSITIES.items():
    destination = RES / f"drawable-{density}"
    destination.mkdir(exist_ok=True)
    for filename, width_dp in VARIANTS.items():
        output = destination / filename
        resize(source, round(width_dp * scale)).save(output, optimize=True)
        print(output.relative_to(ROOT))
