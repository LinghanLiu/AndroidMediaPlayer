
"""Physical X98K A/B test. Run from V2 checkout with Android platform-tools or --adb."""
import argparse
import ctypes
import hashlib
import json
import math
import statistics
import struct
import subprocess
import time
from datetime import datetime, timezone
from pathlib import Path

APP = 'io.github.linghanliu.player.v21'
PRODUCTION = 'io.github.linghanliu.player'
ACTIVITY = 'io.github.linghanliu.player.PlayerActivity'
GRID = 'files/fusion/display-0-1920x1080.json'
CASES = {
    'A': ('IMAGE_READER', 4, False, False), 'B': ('IMAGE_READER', 4, False, False),
    'C': ('IMAGE_READER', 4, False, True), 'D': ('SURFACE_TEXTURE', 4, False, False),
    'E': ('SURFACE_TEXTURE', 0, False, False), 'F': ('SURFACE_TEXTURE', 2, False, False),
    'G': ('SURFACE_TEXTURE', 4, False, False),
    'H': ('IMAGE_READER', 0, False, True), 'I': ('IMAGE_READER', 2, False, True),
    'J': ('IMAGE_READER', 4, False, True), 'K': ('IMAGE_READER', 4, False, False),
    'L': ('IMAGE_READER', 0, False, True),
}

def summarize(data):
    p = sorted(data)
    if len(p) < 3:
        return {'frames': len(p)}
    gaps = [(b-a)/1e6 for a,b in zip(p,p[1:])]
    return {'frames':len(p),'fps':round((len(p)-1)*1e9/(p[-1]-p[0]),3),
            'duration_s':round((p[-1]-p[0])/1e9,3),
            'p95_ms':round(sorted(gaps)[math.ceil(.95*len(gaps))-1],3),
            'max_ms':round(max(gaps),3),'ge100ms':sum(g>=100 for g in gaps)}

def main():
    p=argparse.ArgumentParser()
    p.add_argument('--adb',default='adb');p.add_argument('--serial',required=True)
    p.add_argument('--output',type=Path,required=True)
    p.add_argument('--apk',type=Path,default=Path('app/build/outputs/apk/debug/app-debug.apk'))
    p.add_argument('--cases',default='ABCDEFGHI');p.add_argument('--seconds',type=int,default=20)
    p.add_argument('--prewarm',type=int,default=0)
    p.add_argument('--require-visible',action='store_true')
    p.add_argument('--checkpoints',default='',help='Comma-separated seconds since measurement start')
    args=p.parse_args()
    checkpoints=sorted({int(x) for x in args.checkpoints.split(',') if x})
    if any(x<=0 or x>args.seconds for x in checkpoints):p.error('checkpoints must be within measurement')
    if checkpoints and len(args.cases)!=1:p.error('use one case for a stability run')
    args.output.mkdir(parents=True,exist_ok=True)
    adb=[args.adb,'-s',args.serial]
    def raw(*tokens,inp=None,timeout=40):
        return subprocess.run(adb+list(tokens),input=inp,stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,check=True,timeout=timeout).stdout
    def shell(cmd):return raw('shell',cmd).decode('utf8','replace').strip()
    def fg():return shell('dumpsys activity activities | grep -m 1 topResumedActivity || true')
    def layer():
        return next((x for x in shell('dumpsys SurfaceFlinger --list').splitlines() if
                    x.startswith('SurfaceView['+APP+'/') and '](BLAST)' in x),None)
    def presented(name):
        return {int(r[1]) for l in shell("dumpsys -t 3 SurfaceFlinger --latency '"+name+"' 2>/dev/null || true").splitlines()
                if len(r:=l.split())==3 and r[1].isdigit() and 0<int(r[1])<2**63-1}
    def verify_screen():
        b=raw('exec-out','screencap',timeout=12);w,h,_=struct.unpack_from('<III',b)
        off=len(b)-w*h*4
        if off not in (12,16):return None
        sample=[b[off+4*(w*y+x):off+4*(w*y+x)+3]
                for y in range(h//4,3*h//4,36) for x in range(w//4,3*w//4,36)]
        return dict(colored=sum(max(x)-min(x)>40 for x in sample),
                    signature=hashlib.sha256(b''.join(sample)).hexdigest()[:12],size=[w,h])
    before=raw('exec-out','run-as',PRODUCTION,'cat',GRID)
    grid=json.loads(before); assert (grid['columns'],grid['rows'])==(8,6),'Benchmark requires 8x6 control mesh'
    display=shell('dumpsys display | grep -m 1 mActiveSfDisplayMode || true')
    print('DISPLAY',display,flush=True)
    assert '1920' in display and '1080' in display,display
    expected_hash=hashlib.sha256(before).hexdigest()
    print('INSTALL',raw('install','-r',str(args.apk)).decode().strip(),flush=True)
    results=[]
    active_case=False
    if checkpoints and hasattr(ctypes,'windll'):ctypes.windll.kernel32.SetThreadExecutionState(0x80000001)
    def checkpoint_file(name, data):
        t=args.output/(name+'.tmp');t.write_text(json.dumps(data,indent=2),encoding='utf8');t.replace(args.output/name)
    if checkpoints:checkpoint_file('state.json',{'status':'starting','utc':datetime.now(timezone.utc).isoformat()})
    try:
        shell('run-as '+APP+' mkdir -p files/fusion')
        raw('shell','-T',"run-as "+APP+" sh -c 'cat > "+GRID+"'",inp=before)
        assert raw('exec-out','run-as',APP,'cat',GRID)==before
        for i,kind in enumerate(args.cases):
            source,msaa,bypass,fence=CASES[kind]
            scale={'C':'MEDIACODEC_IMAGEREADER','D':'MEDIACODEC_SURFACE','E':'RGA'}.get(kind,'NONE')
            if kind=='B':bypass=True
            if kind in 'CE':source,msaa,bypass,fence='IMAGE_READER',4,False,False
            reuse=kind in 'JKL'
            shell('am force-stop '+APP)
            launch=shell(f'am start -W -n {APP}/{ACTIVITY} --ez benchmark true --ez performance true '
                         f'--es video_input {source} --es video_scale {scale} --ez test_unqualified_surface true --ei msaa {msaa} '
                         f'--ez mesh_bypass {str(bypass).lower()} --ez gpu_fence {str(fence).lower()} --ez texture_cache {str(reuse).lower()}')
            assert 'Status: ok' in launch,launch
            active_case=True
            pid=shell('pidof -s '+APP)
            time.sleep(5+args.prewarm)
            image1=verify_screen();time.sleep(.7);image2=verify_screen()
            visible=bool(image1 and image2 and min(image1['colored'],image2['colored'])>=25
                         and image1['signature']!=image2['signature'])
            if (checkpoints or args.require_visible) and not visible:raise RuntimeError('Stability run requires verified moving color output')
            name=layer();seq=set();loss=0;written=[];next_check=0;focus_at=time.monotonic()+5
            assert APP in fg(),'Benchmark not foreground'
            if name:
                cur=presented(name)
                host_start=time.monotonic();until=host_start+args.seconds;last_growth=host_start
                if cur:
                    start=max(cur);end=start+args.seconds*10**9
                    while time.monotonic()<until+3:
                        time.sleep(.48);new=presented(name)
                        if cur and new and not cur&new:loss+=1
                        before_count=len(seq)
                        seq.update(x for x in new if start<x<=end)
                        if new:cur=new
                        if len(seq)>before_count:last_growth=time.monotonic()
                        if checkpoints or args.require_visible:
                            now=time.monotonic()
                            if now-last_growth>12:raise RuntimeError('No new presentation timestamps for 12 seconds')
                            if now>=focus_at:
                                if APP not in fg():raise RuntimeError('Foreground changed; stability run stopped')
                                focus_at=now+8
                            if next_check<len(checkpoints) and max(new or {0})>=start+checkpoints[next_check]*10**9:
                                mark=checkpoints[next_check]
                                window={t for t in seq if t<=start+mark*10**9}
                                perf_rows=raw('exec-out','run-as',APP,'cat','files/player-performance.jsonl').splitlines()
                                last=next((json.loads(l) for l in reversed(perf_rows) if l.endswith(b'}')),{})
                                mark_fields={'seconds':mark,'present':summarize(window),'lost_windows':loss,
                                             'thermal_status':last.get('thermal_status'),
                                             'native_heap':last.get('native_heap_bytes'),
                                             'java_heap':last.get('java_heap_used_bytes'),
                                             'sync':last.get('sync'),
                                             'owned_images':last.get('owned_images_not_queue_depth')}
                                written.append(mark_fields)
                                checkpoint_file('state.json',{'status':'running','utc':datetime.now(timezone.utc).isoformat(),'checkpoints':written})
                                print('CHECKPOINT',json.dumps(mark_fields),flush=True)
                                next_check+=1
                            if now-host_start>args.seconds+2:break
                        if max(new or {0})>=end:break
            assert APP in fg(),'Benchmark interrupted'
            logs=shell(f'logcat -d --pid={pid} -s WarpGLView:I Downscale:I IJKMEDIA:I AndroidRuntime:E')
            native=[s for s in logs.splitlines() if 'MediaCodec, ' in s or 'wrap=' in s or 'FFmpeg       :' in s]
            ident=f'{i+1:02d}-{kind}'
            (args.output/(ident+'.log')).write_text(logs,encoding='utf8')
            perf=raw('exec-out','run-as',APP,'cat','files/player-performance.jsonl')
            (args.output/(ident+'.jsonl')).write_bytes(perf)
            rows=[]
            for line in perf.splitlines():
                try:rows.append(json.loads(line))
                except ValueError:pass
            rows=rows[-max(2,args.seconds-2):]
            def median(key):
                vals=[x[key] for x in rows if isinstance(x.get(key),(int,float))]
                return round(statistics.median(vals),3) if vals else 'unavailable'
            result={'case':kind,'input':source,'scale':scale,
                    'consumer':rows[-1].get('consumer_requested_size') if rows else None,
                    'buffer':{k:rows[-1].get(k) for k in ['image_size','hardware_buffer_width','hardware_buffer_height','hardware_buffer_format','crop','native_stride','gpu_input_size','scale_status','scaler']} if rows else {},'mesh_bypass':bypass,'requested_msaa':msaa,'texture_cache':reuse,
                    'actual_msaa':median('egl_samples'),'sync':rows[-1]['sync'] if rows else 'unavailable',
                    'source':rows[-1]['source_format'] if rows else 'unavailable',
                    'screen_visible':visible,'screen_samples':[image1,image2],
                    'surface_flinger':summarize(seq),'timestamp_windows_lost':loss,
                    'cache_hits':sum(x.get('texture_cache_hits',0) for x in rows),
                    'producer_fence_pending':sum(x.get('producer_fence_pending',0) for x in rows),
                    'latch_fps_median':median('frames_latched_per_sec'),
                    'finish_avg_ms_median':median('gl_finish_avg_ms'),
                    'import_avg_ms_median':median('image_import_avg_ms'),
                    'gl_submit_avg_ms_median':median('gl_cpu_submit_avg_ms'),
                    'process_cpu_pct_one_core_median':median('process_cpu_one_core_pct'),
                    'gpu_utilization':'unavailable', 'ijk_decode_fps_median':median('ijk_engine_decode_fps'),
                    'ijk_output_fps_median':median('ijk_engine_output_fps'),
                    'thermal_max':max([x['thermal_status'] for x in rows if isinstance(x.get('thermal_status'),int)] or [-1]),
                    'fence_fallbacks':sum(x.get('fence_fallbacks',0) for x in rows),
                    'ring_full_waits':sum(x.get('ring_full_waits',0) for x in rows),
                    'decoded_using_rockchip':any('c2.rk.hevc.decoder' in s for s in native),
                    'engine_wraps':sum('wrap=' in s for s in native)}
            if checkpoints:
                result['stability_checkpoints']=written
                if len(written)!=len(checkpoints):raise RuntimeError('timestamps did not reach the requested checkpoints')
            results.append(result)
            (args.output/'summary.json').write_text(json.dumps(dict(display=display,results=results),indent=2),encoding='utf8')
            print('RESULT',json.dumps(result),flush=True)
    except Exception as error:
        if checkpoints:checkpoint_file('failure.json',{'error':str(error),'utc':datetime.now(timezone.utc).isoformat()})
        raise
    finally:
        try:
            top=fg()
            if active_case and (not checkpoints or APP in top):
                shell('am force-stop '+APP)
                print('RESTORE',shell('am start -W -n '+PRODUCTION+'/'+ACTIVITY),flush=True)
            front=fg()
            print('FOREGROUND',front,flush=True)
            assert hashlib.sha256(raw('exec-out','run-as',PRODUCTION,'cat',GRID)).hexdigest()==expected_hash
            if checkpoints and results:checkpoint_file('finished.json',{'result':results[-1],
                'restored_production': PRODUCTION+'/' in front,'utc':datetime.now(timezone.utc).isoformat()})
        finally:
            if checkpoints and hasattr(ctypes,'windll'):ctypes.windll.kernel32.SetThreadExecutionState(0x80000000)

if __name__=='__main__':main()
