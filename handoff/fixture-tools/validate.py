#!/usr/bin/env python3
"""Decode the fixtures and verify frame ID, motion, color/black and A/V timing."""
import argparse
from array import array
import hashlib
import json
import math
from pathlib import Path
import statistics
import subprocess
import sys
from generate import BIT_POINTS, MOVE_POINTS, FLASH_POINT, COLOR_POINT, BLACK_POINT, FPS, FRAME_COUNT, SAMPLE_RATE, SYNC_FRAMES

WIDTH,HEIGHT = 192,108


def run(args):
    return subprocess.check_output(list(map(str,args)))


def probe(file,*args):
    return json.loads(run(["ffprobe","-v","error",*args,"-of","json",file]))


def decoded_frames(file,stream):
    result=probe(file,"-select_streams",stream,"-show_frames",
        "-show_entries","frame=best_effort_timestamp_time,nb_samples")
    return result["frames"]


def ts(frame):
    return float(frame["best_effort_timestamp_time"])


def require(test, detail):
    if not test:
        raise ValueError(detail)


def sample(frame,point):
    x,y=point
    off=3*(WIDTH*y+x)
    return tuple(frame[off:off+3])


def is_white(pixel):
    return min(pixel)>190


def is_dark(pixel):
    return max(pixel)<35


def verify_video(file):
    rgb=run(["ffmpeg","-nostdin","-v","error","-filter_threads","1","-threads","2","-i",file,"-map","0:v:0",
             "-vf",f"scale={WIDTH}:{HEIGHT}:flags=neighbor,format=rgb24",
             "-threads:v","1","-fps_mode","passthrough","-f","rawvideo","-"])
    # The decoded original is 1080p; read only reduced RGB (~7.5 MB) for assertions.
    rawframe=WIDTH*HEIGHT*3
    require(len(rgb)==FRAME_COUNT*rawframe,f"decoded frame bytes {len(rgb)}, expected {FRAME_COUNT*rawframe}")
    flashes=[]
    for n in range(FRAME_COUNT):
        frame=memoryview(rgb)[n*rawframe:(n+1)*rawframe]
        bits=[sample(frame,p) for p in BIT_POINTS]
        require(all(is_white(p) or is_dark(p) for p in bits),f"unreadable marker at frame {n}")
        marker_id=sum(is_white(p)<<i for i,p in enumerate(bits))
        require(marker_id==n,f"frame {n}: marker ID {marker_id}")
        moving=[i for i,p in enumerate(MOVE_POINTS) if (lambda rgb:min(rgb[:2])>160 and rgb[2]<90)(sample(frame,p))]
        require(moving==[n%8],f"frame {n}: moving marker was {moving}")
        require(is_dark(sample(frame,BLACK_POINT)),f"frame {n}: black reference not black")
        r,g,b=sample(frame,COLOR_POINT)
        require(r>160 and max(g,b)<90,f"frame {n}: red reference not red")
        if is_white(sample(frame,FLASH_POINT)):
            flashes.append(n)
    require(flashes==list(SYNC_FRAMES),f"flash frames {flashes}")
    frames=decoded_frames(file,"v:0")
    require(len(frames)==FRAME_COUNT,"ffprobe video timestamp count")
    v=[ts(x) for x in frames]
    errors=[abs((pts-v[0])-i/FPS) for i,pts in enumerate(v)]
    require(max(errors)<=0.0011,f"unexpected video timing: max error {max(errors)*1000:.3f}ms")
    return v,flashes,max(errors)


def verify_audio(file):
    pcm=run(["ffmpeg","-nostdin","-v","error","-threads","1","-i",file,"-map","0:a:0","-ac","1","-ar",str(SAMPLE_RATE),"-f","s16le","-"])
    pcm_samples=array("h");pcm_samples.frombytes(pcm)
    if sys.byteorder!="little":pcm_samples.byteswap()
    require(95000<=len(pcm_samples)<=100000,f"unexpected audio sample count {len(pcm_samples)}")
    size=SAMPLE_RATE//1000
    rms=[math.sqrt(sum(x*x for x in pcm_samples[i:i+size])/size) for i in range(0,len(pcm_samples)-size+1,size)]
    starts=[i for i,r in enumerate(rms) if r>2500 and (i==0 or rms[i-1]<=2500)]
    require(len(starts)==2,f"audio markers at unexpected windows {starts}")
    audio_frames=decoded_frames(file,"a:0")
    require(abs(sum(int(x.get("nb_samples",0)) for x in audio_frames)-len(pcm_samples))<=1024,
            "audio timestamps and decoded audio count disagree")
    audio_start=ts(audio_frames[0])
    for start in starts:
        segment=pcm_samples[(start+15)*size:(start+85)*size]
        upwards=sum(a<0<=b for a,b in zip(segment,segment[1:]))
        require(68<=upwards<=72,f"tone is not near 1000Hz; {upwards} crossings over 70ms")
    return audio_start,[audio_start+i/1000 for i in starts],len(pcm_samples)


def verify_file(file):
    p=probe(file,"-show_format","-show_streams")
    video=[s for s in p["streams"] if s["codec_type"]=="video"]
    audio=[s for s in p["streams"] if s["codec_type"]=="audio"]
    require(len(video)==len(audio)==1,"expected exactly one video and one audio track")
    v,a=video[0],audio[0]
    expected="hevc" if "hevc" in file.name else "h264"
    require((v["codec_name"],v["width"],v["height"],v["pix_fmt"])==(expected,1920,1080,"yuv420p"),"video format mismatch")
    require(expected!="hevc" or v["profile"]=="Main","HEVC is not Main 8-bit")
    require(v["r_frame_rate"]=="60/1",f"r_frame_rate {v['r_frame_rate']}")
    require((a["codec_name"],a["sample_rate"],a["channels"])==("aac","48000",1),"audio format mismatch")
    pts,flashes,video_grid_max_error=verify_video(file)
    audio_start,audio_onsets,decoded_samples=verify_audio(file)
    offsets=[round((tone-pts[frame])*1000,3) for tone,frame in zip(audio_onsets,flashes)]
    require(all(abs(value)<=8 for value in offsets),f"A/V marker alignment out of ±8 ms: {offsets}")
    digest=hashlib.sha256(file.read_bytes()).hexdigest()
    return {"file":file.name,"bytes":file.stat().st_size,"sha256":digest,
        "container":p["format"]["format_name"],"duration_s":p["format"].get("duration"),
        "metadata":p["format"].get("tags",{}),
        "video":{k:v.get(k) for k in ["codec_name","profile","codec_tag_string","width","height","pix_fmt","r_frame_rate","avg_frame_rate","time_base","start_time","color_space","color_range"]},
        "audio":{k:a.get(k) for k in ["codec_name","profile","sample_rate","channels","time_base","start_time"]},
        "decoded_frame_count":len(pts),"decoded_audio_samples":decoded_samples,
        "video_first_decoded_pts_s":pts[0],"audio_first_decoded_pts_s":audio_start,
        "video_frame_grid_error_max_ms":round(video_grid_max_error*1000,4),
        "flash_frames":flashes,"flash_pts_s":[pts[n] for n in flashes],
        "tone_onsets_s":audio_onsets,"audio_minus_video_ms":offsets}


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory",type=Path)
    parser.add_argument("--report",type=Path,help="write JSON baseline")
    args=parser.parse_args()
    files=[args.directory/("sync-h264."+ext) for ext in ("mp4","mov","mkv","ts")]
    hevc=args.directory/"sync-hevc-main8.mp4"
    if hevc.is_file():
        files.append(hevc)
    else:
        print("SKIP HEVC: sync-hevc-main8.mp4 absent.",file=sys.stderr)
    baseline=[]
    for file in files:
        result=verify_file(file)
        baseline.append(result)
        print(f"PASS {file.name}: 120 frames, 2 sync marks, A/V {result['audio_minus_video_ms']} ms, SHA256 {result['sha256']}", flush=True)
    if args.report:
        report={"fixture_version":1,"ffmpeg":run(["ffmpeg","-version"]).decode().splitlines()[0],
            "ffprobe":run(["ffprobe","-version"]).decode().splitlines()[0],
            "scope":"Offline decoded content and packet timestamps; not device playback or HDMI sync.",
            "files":baseline}
        args.report.write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n")


if __name__=="__main__":
    main()
