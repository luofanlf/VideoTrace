#!/usr/bin/env python3
"""Prepare this experiment's frozen 30-second corpus from the pinned original SRT."""
import argparse
import hashlib
import html
import json
from pathlib import Path
import re
import subprocess

SRT_SHA = "9131b3bf1489b5be88ec73b0a135352282b996d59a288ef985f00d9a60be6836"
OUTPUT_HASHES = {
    "chapters.json": "ab2b7edec901ce90b239fc06e9959714820d9e1a84a6124074e34bac7e4383ad",
    "cues-zh-CN.json": "ebf7de8c21ab81ebd91b8a71b9b0d500ba422381b3264b3ac5efe81d0f3d8c88",
    "rows-zh-CN.json": "ed2ae3ee53cb2598765d434093d04067052bfefbc4d0defebded86e39292adb8",
}
STAMP = r"(\d+:\d+:\d+,\d+)"
HEADER = re.compile(r"^\s*(\d+)\n" + STAMP + " --> " + STAMP + "\n", re.MULTILINE)


def seconds(stamp):
    hours, minutes, sec = stamp.split(":")
    return int(hours) * 3600 + int(minutes) * 60 + float(sec.replace(",", "."))


def checked(data, expected, label):
    digest = hashlib.sha256(data).hexdigest()
    if digest != expected:
        raise ValueError(f"{label}: unexpected SHA-256 {digest}; expected {expected}")
    return data


def json_bytes(data, indent):
    return json.dumps(data, ensure_ascii=False, indent=indent).encode("utf-8")


def prepare(srt, chapters, uconv):
    # The published caption export has numbered cue headers without blank-line separators.
    parts = HEADER.split(checked(srt, SRT_SHA, "SRT").decode("utf-8-sig"))[1:]
    cues = [
        dict(id=int(i), startSeconds=seconds(start), endSeconds=seconds(end),
             text=" ".join(html.unescape(body.strip()).splitlines()))
        for i, start, end, body in zip(parts[::4], parts[1::4], parts[2::4], parts[3::4])
    ]
    simplified = subprocess.run([uconv, "-f", "UTF-8", "-t", "UTF-8", "-x", "Traditional-Simplified"],
                                input=json_bytes(cues, 1), stdout=subprocess.PIPE, check=True).stdout
    cues = json.loads(simplified)
    rows = []
    for start in range(0, 1968, 30):
        group = [c for c in cues if start <= c["startSeconds"] < start + 30]
        if group:
            rows.append(dict(seq=len(rows), startSeconds=start, endSeconds=min(start + 30, 1968),
                             text=" ".join(c["text"] for c in group), cueIds=[c["id"] for c in group]))
    return {"cues-zh-CN.json": simplified, "rows-zh-CN.json": json_bytes(rows, 2),
            "chapters.json": json_bytes(json.loads(chapters), 2)}


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--srt", type=Path, required=True)
    cli.add_argument("--chapters", type=Path, required=True)
    cli.add_argument("--out-dir", type=Path, required=True)
    cli.add_argument("--uconv", default="uconv", help="ICU uconv executable (default: uconv on PATH)")
    args = cli.parse_args()
    try:
        files = prepare(args.srt.read_bytes(), args.chapters.read_bytes(), args.uconv)
        for name, data in files.items():
            checked(data, OUTPUT_HASHES[name], name)
        args.out_dir.mkdir(parents=True, exist_ok=True)
        for name, data in files.items():
            (args.out_dir / name).write_bytes(data)
        print(json.dumps(OUTPUT_HASHES, indent=2))
    except (OSError, ValueError, subprocess.CalledProcessError) as exc:
        cli.exit(1, f"{exc}\n")


if __name__ == "__main__":
    main()
