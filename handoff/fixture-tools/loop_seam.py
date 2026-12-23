#!/usr/bin/env python3
"""Generate/verify an independent 2s continuous-tone loop fixture."""
from argparse import ArgumentParser
from array import array
from fractions import Fraction
from pathlib import Path
import hashlib
import json
import math
import os
import shutil
import sys

from generate import (execute, generator_filter, DEFAULT_FONT, FPS, SAMPLE_RATE,
                      FLASH_POINT, SYNC_FRAMES, colored_box)
from validate import (probe, run, require, sample, is_white, WIDTH, HEIGHT)

FREQUENCY=440
LENGTH=2
EXPECTED=SAMPLE_RATE*LENGTH
DEFAULT_PATH=Path("run-1/loop-h264-440hz.mp4")


def make(file):
    font=Path(os.environ.get("AMP_FIXTURE_FONT",DEFAULT_FONT))
    # Use a temporary file name free of FFmpeg filter metacharacters.
    file.parent.mkdir(parents=True,exist_ok=True)
    fixed_font=file.parent/".loop-fixture-font.ttf"
    if not font.is_file() or file.exists() or fixed_font.exists():
        raise SystemExit("Check font exists and target/font temporary paths do not.")
    shutil.copyfile(font,fixed_font)
    os.chdir(file.parent)
    try:
        vf=generator_filter(fixed_font.name).replace(
            colored_box(FLASH_POINT,"white","+".join(f"eq(n,{n})" for n in SYNC_FRAMES))+",",""
        ).replace("SYNTHETIC TEST","LOOP 440 HZ")
        audio = f"aevalsrc='0.6*sin(2*PI*{FREQUENCY}*n/{SAMPLE_RATE})':s={SAMPLE_RATE}:d={LENGTH}"
        execute(["ffmpeg","-nostdin","-v","error","-n","-filter_threads","1",
             "-f","lavfi","-i",f"color=c=black:s=1920x1080:r={FPS}:d={LENGTH}",
             "-f","lavfi","-i",audio,"-map","0:v:0","-map","1:a:0",
             "-vf",vf,"-t",str(LENGTH),"-c:v","libx264","-profile:v","high","-level","4.2","-preset","veryfast",
             "-crf","18","-g","60","-bf","0","-pix_fmt","yuv420p","-threads:v","2",
             "-c:a","aac","-b:a","160k","-threads:a","1","-ar",str(SAMPLE_RATE),"-ac","1",
             "-movflags","+faststart","-metadata","title=AMP audio loop seam 440 Hz v1",file.name])
    finally:
        fixed_font.unlink(missing_ok=True)


def rms(values):
    return math.sqrt(sum(value*value for value in values)/len(values))


def phase_fit(x,y):
    size=len(x); ss=sum(a*a for a,b in x); cc=sum(b*b for a,b in x); sc=sum(a*b for a,b in x)
    sy=sum(a*z for (a,b),z in zip(x,y)); cy=sum(b*z for (a,b),z in zip(x,y))
    det=ss*cc-sc*sc
    sin_coeff=(sy*cc-cy*sc)/det
    cos_coeff=(cy*ss-sy*sc)/det
    return math.atan2(cos_coeff,sin_coeff),math.hypot(sin_coeff,cos_coeff)


def verify(file):
    streams=probe(file,"-show_streams")["streams"]
    audio=next(s for s in streams if s["codec_type"]=="audio")
    video=next(s for s in streams if s["codec_type"]=="video")
    require((audio["codec_name"],audio["sample_rate"],audio["channels"])==("aac","48000",1),"unexpected audio")
    require((video["codec_name"],video["width"],video["height"],video["r_frame_rate"])==("h264",1920,1080,"60/1"),"unexpected video")
    intended_samples = int(audio["duration_ts"])*Fraction(audio["time_base"])*SAMPLE_RATE
    require(intended_samples==EXPECTED,f"presentation duration samples {intended_samples}")
    raw=run(["ffmpeg","-nostdin","-v","error","-threads","1","-i",file,
             "-map","0:a:0","-f","s16le","-"])
    pcm=array("h");pcm.frombytes(raw)
    if sys.byteorder!="little":pcm.byteswap()
    require(EXPECTED<=len(pcm)<EXPECTED+1024,f"decoder length {len(pcm)}")
    normalized=[z/32768 for z in pcm[:EXPECTED]]
    tails=[z/32768 for z in pcm[EXPECTED:]]
    omega=2*math.pi*FREQUENCY/SAMPLE_RATE
    # 20ms per end, least-squares fitted to the source timeline.
    def waveform(part,start):
        return phase_fit([(math.sin(omega*(start+i)),math.cos(omega*(start+i))) for i in range(len(part))],part)
    start_phase,start_amplitude=waveform(normalized[:960],0)
    end_phase,end_amplitude=waveform(normalized[-960:],EXPECTED-960)
    phase_gap=abs(math.degrees(math.atan2(math.sin(start_phase-end_phase),math.cos(start_phase-end_phase))))
    edge=abs(normalized[0]-normalized[-1])
    ideal_edge=abs(0.6*math.sin(-omega))
    boundary_step_error=abs((normalized[0]-normalized[-1])-ideal_edge)
    stitched=normalized[-480:]+normalized[:480]
    boundary_peak=max(abs(b-a) for a,b in zip(stitched,stitched[1:]))
    min_seam_rms=min(rms(stitched[i:i+48]) for i in range(len(stitched)-47))
    require(phase_gap<=8,f"fitted phase mismatch {phase_gap:.2f} degrees, tolerance 8")
    require(boundary_step_error<=0.045,f"join delta deviates by {boundary_step_error:.4f} FS, tolerance 0.045")
    require(boundary_peak<=0.080,f"peak adjacent step {boundary_peak:.4f} FS, tolerance 0.080")
    require(min_seam_rms>=0.24,f"near-boundary 1ms window RMS {min_seam_rms:.4f} FS")
    require(min(start_amplitude,end_amplitude)>=0.50,f"tone amplitudes {start_amplitude},{end_amplitude}")
    pixels=run(["ffmpeg","-nostdin","-v","error","-threads","2","-filter_threads","1","-i",file,
                "-map","0:v","-vf",f"scale={WIDTH}:{HEIGHT}:flags=neighbor,format=rgb24",
                "-threads:v","1","-fps_mode","passthrough","-f","rawvideo","-"])
    unit=WIDTH*HEIGHT*3
    require(len(pixels)==120*unit,"120 video frames required")
    from generate import BIT_POINTS
    for n in range(120):
        frame=memoryview(pixels)[n*unit:(n+1)*unit]
        decoded=sum(is_white(sample(frame,p))<<i for i,p in enumerate(BIT_POINTS))
        require(decoded==n,f"frame {n}: marker {decoded}")
    return {"file":file.name,"sha256":hashlib.sha256(file.read_bytes()).hexdigest(),
        "presentation_samples":int(intended_samples),"raw_decoder_samples":len(pcm),
        "decoder_padding_samples_not_in_presentation":len(tails),
        "decoder_padding_rms":round(rms(tails),6) if tails else None,
        "frequency_hz":FREQUENCY,"sample_rate_hz":SAMPLE_RATE,"frame_ids_verified":list(range(120)),
        "natural_source_boundary_step_fs":round(ideal_edge,6),
        "decoded_trimmed_boundary_step_fs":round(edge,6),
        "boundary_step_error_fs":round(boundary_step_error,6),
        "max_decoded_adjacent_step_in_20ms_seam_fs":round(boundary_peak,6),
        "minimum_sliding_1ms_rms_around_seam_fs":round(min_seam_rms,6),
        "phase_mismatch_deg_20ms_least_squares":round(phase_gap,4),
        "tone_rms_start_20ms_fs":round(rms(normalized[:960]),6),
        "tone_rms_end_20ms_fs":round(rms(normalized[-960:]),6),
        "scope":"Presentation-trimmed source PCM, not a device/HDMI loop test."}


if __name__=="__main__":
    parser=ArgumentParser(description=__doc__)
    parser.add_argument("file",type=Path,nargs="?",default=DEFAULT_PATH)
    parser.add_argument("--generate",action="store_true")
    parser.add_argument("--report",type=Path)
    args=parser.parse_args()
    file=args.file.resolve()
    report=args.report.resolve() if args.report else None
    if args.generate:
        make(file)
    result=verify(file)
    if report:
        report.write_text(json.dumps(result,indent=2)+"\n")
    result.pop("frame_ids_verified")
    print("PASS",json.dumps(result))
