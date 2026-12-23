#!/usr/bin/env python3
"""Create a two-second deterministic marker timeline, not reference media."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import sys

FPS = 60
FRAME_COUNT = 120
SAMPLE_RATE = 48000
SYNC_FRAMES = (30, 90)
# Marked rectangles and reading point in their centers after 10:1 reduction.
BIT_POINTS = [(14+9*i, 20) for i in range(7)]
MOVE_POINTS = [(15+12*i, 45) for i in range(8)]
FLASH_POINT = (170, 20)
COLOR_POINT = (140, 20)
BLACK_POINT = (8, 86)
DEFAULT_FONT = "/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf"
TITLE = "AMP synthetic sync fixture v1"


def execute(args):
    print("+", " ".join(map(str, args)), flush=True)
    subprocess.run(list(map(str, args)), check=True)


def colored_box(point, color, enable=None):
    x, y = (c*10 for c in point)
    box = f"drawbox=x={x-32}:y={y-35}:w=64:h=70:color={color}:t=fill"
    return box + (f":enable='{enable}'" if enable else "")


def generator_filter(font):
    filters = [
        *(colored_box(p, "white", f"gte(mod(n,{2 << i}),{1 << i})") for i,p in enumerate(BIT_POINTS)),
        *(colored_box(p, "yellow", f"eq(mod(n,8),{i})") for i,p in enumerate(MOVE_POINTS)),
        colored_box(FLASH_POINT, "white", "+".join(f"eq(n,{frame})" for frame in SYNC_FRAMES)),
        colored_box(COLOR_POINT, "red"),
        "drawbox=x=0:y=570:w=1920:h=10:color=0x2571b3:t=fill",
        # Path is a fixed, local font fixture name, never FFmpeg filter syntax from caller input.
        f"drawtext=fontfile={font}:text='FRAME %{{n}} / 119':fontsize=120:fontcolor=white:x=110:y=615",
        f"drawtext=fontfile={font}:text='60 FPS     48 kHz     SYNTHETIC TEST':fontsize=52:fontcolor=0x52b7ff:x=110:y=790",
    ]
    return ",".join(filters)


def make(directory):
    if directory.exists() and any(directory.iterdir()):
        raise SystemExit("Output must be new or empty; nothing was overwritten.")
    for tool in ("ffmpeg", "ffprobe"):
        if not shutil.which(tool):
            raise SystemExit(f"{tool} not found; install FFmpeg with libx264, AAC and drawtext.")
    encoders = subprocess.check_output(["ffmpeg", "-hide_banner", "-encoders"],text=True)
    filters = subprocess.check_output(["ffmpeg", "-hide_banner", "-filters"],text=True)
    if "libx264 " not in encoders or "aac " not in encoders or "drawtext " not in filters:
        raise SystemExit("FFmpeg requires libx264, AAC encoder and drawtext for the mandatory fixture.")
    font = Path(os.environ.get("AMP_FIXTURE_FONT",DEFAULT_FONT))
    if not font.is_file():
        raise SystemExit("Set AMP_FIXTURE_FONT to a local monospace .ttf file.")
    directory.mkdir(parents=True,exist_ok=True)
    local_font=directory / ".fixture-font.ttf"
    shutil.copyfile(font,local_font)
    os.chdir(directory)
    av=[ "ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-n",
        "-filter_threads", "1", "-filter_complex_threads", "1",
        "-f", "lavfi", "-i", f"color=c=black:s=1920x1080:r={FPS}:d=2"]
    start_samples = [f*SAMPLE_RATE//FPS for f in SYNC_FRAMES]
    tone="+".join(f"between(n,{s},{s+4799})" for s in start_samples)
    audio=f"aevalsrc='if({tone},0.65*sin(2*PI*1000*n/{SAMPLE_RATE}),0)':s={SAMPLE_RATE}:d=2"
    common=av+["-f","lavfi","-i",audio,
        "-map","0:v:0","-map","1:a:0","-vf",generator_filter(local_font.name),
        "-t","2","-pix_fmt","yuv420p","-threads:v","2","-threads:a","1",
        "-color_range","tv","-colorspace","bt709","-color_primaries","bt709","-color_trc","bt709",
        "-c:a","aac","-b:a","128k","-ar",str(SAMPLE_RATE),"-ac","1",
        "-movflags","+faststart","-metadata","title="+TITLE,
        "-metadata","comment=120 frames; markers on frames 30 and 90; 1000 Hz at samples 24000 and 72000"]
    try:
        execute(common+["-c:v","libx264","-profile:v","high","-level","4.2",
                        "-preset","veryfast","-crf","18","-g","60","-bf","0","sync-h264.mp4"])
        if "libx265 " in encoders:
            execute(common+["-c:v","libx265","-profile:v","main","-tag:v","hvc1",
              "-preset","fast","-crf","20","-x265-params","pools=2:frame-threads=1:log-level=error:keyint=60:bframes=0",
              "sync-hevc-main8.mp4"])
        else:
            print("SKIP: libx265 missing; no HEVC fixture was generated.",file=sys.stderr)
        for suffix in ("mov","mkv","ts"):
            cmd=["ffmpeg","-nostdin","-hide_banner","-loglevel","error","-n","-i","sync-h264.mp4",
                 "-map","0:v:0","-map","0:a:0","-c","copy"]
            if suffix=="ts":
                cmd+=["-f","mpegts","-bsf:v","h264_mp4toannexb"]
            execute(cmd+["sync-h264."+suffix])
    finally:
        local_font.unlink(missing_ok=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output",type=Path)
    make(parser.parse_args().output.resolve())
