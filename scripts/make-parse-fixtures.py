#!/usr/bin/env python3
"""Generate two small deterministic inputs for the timeline parser."""
import argparse
import os
from pathlib import Path
import subprocess

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('directory', type=Path)
args = parser.parse_args()
args.directory.mkdir(parents=True, exist_ok=True)
ffmpeg = os.getenv('VT_FFMPEG', 'ffmpeg')
base = [ffmpeg, '-nostdin', '-hide_banner', '-loglevel', 'error', '-y']
video = ['-c:v', 'libx264', '-pix_fmt', 'yuv420p', '-threads', '1']
# Black to white and then back to black give two unambiguous scene boundaries.
subprocess.run(base + ['-f', 'lavfi', '-i', 'color=black:s=160x96:r=10:d=9,drawbox=color=white:t=fill:enable=between(t\\,3\\,5.99)',
                      '-f', 'lavfi', '-i', 'sine=frequency=440:duration=9', *video, '-c:a', 'aac',
                      str(args.directory / 'cuts-audio.mp4')], check=True)
subprocess.run(base + ['-f', 'lavfi', '-i', 'color=blue:s=160x96:r=10:d=3', *video, '-an',
                      str(args.directory / 'still-silent.mp4')], check=True)
(args.directory / 'invalid.txt').write_text('VideoTrace invalid media fixture\n', encoding='utf-8')
