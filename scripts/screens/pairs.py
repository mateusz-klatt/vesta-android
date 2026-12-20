"""Arrange before and after screenshots from the synthetic emulator side by side."""

import argparse
from pathlib import Path

from PIL import Image, ImageDraw


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("shots", type=Path, help="directory containing before and after screenshots (or shots/current)")
    parser.add_argument("output", type=Path, help="PNG path for the comparison")
    parser.add_argument("names", nargs="+", help="screenshot filenames without their PNG extension")
    args = parser.parse_args()
    shots_dir = args.shots / "current" if (args.shots / "current").is_dir() and not (args.shots / "before").is_dir() else args.shots

    width, height = 432, 960
    pair_width = width * 2 + 30
    montage = Image.new("RGB", (pair_width * len(args.names), height + 30), "white")
    labels = ImageDraw.Draw(montage)
    for index, name in enumerate(args.names):
        for column, version in enumerate(("before", "after")):
            left = index * pair_width + column * (width + 5)
            path = shots_dir / version / f"{name}.png"
            with Image.open(path) as screenshot:
                montage.paste(screenshot.convert("RGB").resize((width, height)), (left, 30))
            labels.text((left + 8, 8), f"{version}: {name}", fill="black")
    montage.save(args.output)


if __name__ == "__main__":
    main()
