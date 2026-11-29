#!/usr/bin/env python3
"""Rebuild Noema's small horizontal UI faces from LXGW WenKai 1.521."""

import argparse
import hashlib
import io
from pathlib import Path

import fontTools
from fontTools import subset
from fontTools.ttLib import TTFont

TOOL_VERSION = "4.68.0"
INPUT_HASHES = {
    "Regular": "b64b7add297672bf04c54ce229678ddf09b4f9671cb1ece1f24c868f4226edd0",
    "Medium": "1b74667333612eb05b7a1a70a9b324458251cd81e9a1d6c1bfd22da871734b9c",
}
BASE_RANGES = [(0x20, 0x7E), (0xA0, 0x17F), (0x2000, 0x206F), (0x3000, 0x303F), (0xFF01, 0xFF65)]
SOURCE_SETS = ("main", "full", "play", "office", "noOffice")
FALLBACK_GLYPH = 0x9F98
FAMILY = "Noema UI Text"


def gb2312_level_one():
    points = set()
    for lead in range(0xB0, 0xD8):
        for trail in range(0xA1, 0xFF):
            try:
                points.add(ord(bytes((lead, trail)).decode("gb2312")))
            except UnicodeDecodeError:
                continue
    if len(points) != 3755:
        raise ValueError("The codec did not produce all 3,755 GB2312 level-one Han characters")
    return points


def ui_points(root):
    points = set()
    for module in root.iterdir():
        for source_set in SOURCE_SETS:
            directory = module / "src" / source_set
            for pattern in ("*.kt", "*.xml"):
                for path in directory.rglob(pattern):
                    points.update(
                        ord(char) for char in path.read_text(encoding="utf-8")
                        if ord(char) > 0x7F and char.isprintable()
                    )
    return points


def lock_text(points):
    ordered = sorted(points)
    return "".join(
        " ".join(f"{point:04X}" for point in ordered[start : start + 16]) + "\n"
        for start in range(0, len(ordered), 16)
    )


def rename_face(font, weight):
    name = font["name"]
    for name_id in (1, 2, 3, 4, 5, 6, 16, 17, 21, 22, 25):
        name.removeNames(nameID=name_id)
    members = {
        1: FAMILY if weight == "Regular" else f"{FAMILY} {weight}",
        2: "Regular",
        3: f"NoemaUIText-{weight}:1.521-NoemaSubset1",
        4: f"{FAMILY} {weight}",
        5: "Version 1.521; Noema UI Subset 1",
        6: f"NoemaUIText-{weight}",
        16: FAMILY,
        17: weight,
    }
    for name_id, value in members.items():
        name.setName(value, name_id, 3, 1, 0x409)
        name.setName(value, name_id, 1, 0, 0)


def build_face(path, weight, wanted, required_han):
    original = path.read_bytes()
    source_hash = hashlib.sha256(original).hexdigest()
    if source_hash != INPUT_HASHES[weight]:
        raise ValueError(f"{weight} input does not match LXGW WenKai 1.521 (SHA-256 {source_hash})")
    with TTFont(io.BytesIO(original), recalcTimestamp=False) as font:
        cmap = set(font.getBestCmap())
        if required_han - cmap or FALLBACK_GLYPH not in cmap or FALLBACK_GLYPH in wanted:
            raise ValueError(f"{weight} has an unexpected source or fallback character map")

        options = subset.Options()
        options.name_IDs = ["*"]
        options.name_languages = ["*"]
        subsetter = subset.Subsetter(options)
        subsetter.populate(unicodes=wanted)
        subsetter.subset(font)
        rename_face(font, weight)

        output_cmap = set(font.getBestCmap())
        if (wanted & cmap) - output_cmap or FALLBACK_GLYPH in output_cmap:
            raise ValueError(f"{weight} lost a requested glyph or retained the rare fallback glyph")
        buffer = io.BytesIO()
        font.save(buffer)
        data = buffer.getvalue()
        print(f"{weight}: {len(output_cmap)} code points, {len(data)} bytes, SHA-256 {hashlib.sha256(data).hexdigest()}")
        return data


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--regular", type=Path, required=True, help="Original LXGWWenKai-Regular.ttf")
    parser.add_argument("--medium", type=Path, required=True, help="Original LXGWWenKai-Medium.ttf")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--refresh-codepoints", action="store_true", help="Record current production UI characters")
    mode.add_argument("--verify", action="store_true", help="Regenerate in memory and verify shipped bytes")
    arguments = parser.parse_args()

    if fontTools.__version__ != TOOL_VERSION:
        parser.error(f"Use fontTools=={TOOL_VERSION} (found {fontTools.__version__})")
    print(f"fontTools {fontTools.__version__}")
    root = Path(__file__).resolve().parents[2]
    lock = Path(__file__).with_name("wenkai-codepoints.txt")
    han = gb2312_level_one()
    required = han | ui_points(root)
    for start, end in BASE_RANGES:
        required.update(range(start, end + 1))
    if arguments.refresh_codepoints:
        wanted = required
    else:
        wanted = {int(point, 16) for point in lock.read_text(encoding="ascii").split()}
        missing = required - wanted
        if missing:
            parser.error("Code point list is missing current UI characters. Review --refresh-codepoints.")

    font_dir = root / "design-system" / "src" / "main" / "res" / "font"
    result = [(weight, build_face(path, weight, wanted, han))
              for weight, path in (("Regular", arguments.regular), ("Medium", arguments.medium))]
    if arguments.refresh_codepoints:
        lock.write_text(lock_text(wanted), encoding="ascii", newline="\n")
    print(f"{len(wanted)} requested code points, SHA-256 {hashlib.sha256(lock_text(wanted).encode('ascii')).hexdigest()}")
    for weight, data in result:
        path = font_dir / f"wenkai_{weight.lower()}.ttf"
        if arguments.verify:
            if path.read_bytes() != data:
                raise ValueError(f"{path.name} does not match the reproducible font subset")
        else:
            path.write_bytes(data)


if __name__ == "__main__":
    main()
