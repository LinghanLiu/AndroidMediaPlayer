from pathlib import Path
import subprocess,time,json,hashlib,struct,re,statistics,math
root=Path(r'D:\Unity\Project\AndroidMediaPlayer-v2.6')
out=root/'test-results/local/soak';out.mkdir(parents=True,exist_ok=True)
adb=[r'D:\Software\scrcpy-win64-v3.1\adb.exe','-s','192.168.77.11:5555']
prod='io.github.linghanliu.player';pkg=prod+'.v26';act=pkg+'/'+prod+'.PlayerActivity'
def run(*a,inp=None,t=25):
 return subprocess.run(adb+list(a),input=inp,stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=t,check=True).stdout
def sh(s,t=22):return run('shell',s,t=t).decode(errors='replace').strip()
def top():return sh('dumpsys activity activities | grep -m1 topResumedActivity || true')
def apksha():return sh('sha256sum $(pm path '+prod+" | head -1 | sed 's/package://')").split()[0]
grid='files/fusion/display-0-1920x1080.json'
def getgrid(p):return run('exec-out','run-as',p,'cat',grid)
def verify_screen():
 b=run('exec-out','screencap');w,h,_=struct.unpack_from('<III',b);off=len(b)-w*h*4
 assert off in (12,16)
 a=[b[off+4*(w*y+x):off+4*(w*y+x)+3]for y in range(h//4,h*3//4,36)for x in range(w//4,w*3//4,36)]
 q=json.loads(g);pts=q['points'];c=q['columns'];r=q['rows']
 edge=[pts[x] for x in range(c)]+[pts[y*(c+1)+c] for y in range(r)]+[pts[r*(c+1)+x] for x in range(c,0,-1)]+[pts[y*(c+1)] for y in range(r,0,-1)]
 samples=0; ramp=0
 for iy in range(21,h-21,5):
  cuts=[]
  for aa,bb in zip(edge,edge[1:]+edge[:1]):
   ax,ay,bx,by=(aa['x'],aa['y'],bb['x'],bb['y'])
   if min(ay,by)<=iy+.5<max(ay,by):cuts.append(ax+(bx-ax)*(iy+.5-ay)/(by-ay))
  if not cuts:continue
  x=min(cuts); j=int(x)
  if j<6 or j>=w-12:continue
  def brightness(px):return max(b[off+4*(iy*w+px):off+4*(iy*w+px)+3])
  dark=max(brightness(j-4),brightness(j-3))
  inner=statistics.median(brightness(k) for k in range(j+3,j+8))
  if dark>18 or inner<70:continue
  samples+=1
  if any(.12<(brightness(k)-dark)/(inner-dark)<.88 for k in range(j-1,j+2)):ramp+=1
 return [sum(max(z)-min(z)>40 for z in a),hashlib.sha256(b''.join(a)).hexdigest()[:12],{'edge_scanlines':samples,'partial_coverage':ramp}]
assert sh('getprop ro.product.model')=='X98K' and sh('getprop ro.board.platform')=='rk3528'
assert prod+'/' in top(),top()
display=sh('dumpsys display | grep -m1 mActiveSfDisplayMode || true')
assert 'width=1920, height=1080' in display and 'refreshRate=60.' in display,display
g=getgrid(prod); assert (json.loads(g)['columns'],json.loads(g)['rows'])==(8,6)
a=apksha()
clip=root/'app/src/main/res/raw/uhd60.mp4'
assert hashlib.sha256(clip.read_bytes()).hexdigest()=='b87bfaa0280482cf640194d22d3ca8bf57572953c42defcc593816e9ca584e26'
import concurrent.futures
def collect(layer, stop):
 cmd="i=0; while [ $i -lt 2200 ]; do echo @SAMPLE; dumpsys -t 2 SurfaceFlinger --latency '"+layer+"'; i=$((i+1)); sleep .19; done"
 child=subprocess.Popen(adb+['shell',cmd],stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,text=True,bufsize=1)
 mark=set(); segment=set(); lost=0; n=0
 try:
  for l in child.stdout:
   if l.strip()=='@SAMPLE':
    if segment:
     if mark and not mark&segment:lost+=1
     mark.update(segment); n+=1
    segment=set()
    if stop.is_set():break
   else:
    z=l.split()
    if len(z)==3 and z[1].isdigit() and 0<int(z[1])<2**63-1:segment.add(int(z[1]))
  mark.update(segment)
 finally:
  child.terminate()
  child.wait(timeout=4)
 return sorted(mark),lost,n
def stats(a):
 if len(a)<2:return {}
 middle=[x for x in a if a[0]+0.8e9<=x<=a[-1]-0.45e9]
 if len(middle)<2:return {}
 g=[(y-x)/1e6 for x,y in zip(middle,middle[1:])]
 return dict(fps=(len(middle)-1)*1e9/(middle[-1]-middle[0]),n=len(middle),span_sec=(middle[-1]-middle[0])/1e9,
  p95_ms=sorted(g)[math.ceil(.95*len(g))-1],max_ms=max(g),ge100ms=sum(x>=100 for x in g))
import threading
rows=[]
import sys
seconds=int(sys.argv[1]) if len(sys.argv)>1 else 120
reps=int(sys.argv[2]) if len(sys.argv)>2 else 3
assert 120<=seconds<=1800 and 1<=reps<=3
tests=[('NDK','NATIVE_IMAGE_READER_ANALYTIC_AA',0,False,True)]*reps
out=out/f'{seconds}s-{reps}runs'
out.mkdir(parents=True,exist_ok=True)
try:
 print('APK',run('install','-r',str(root/'app/build/outputs/apk/debug/app-debug.apk'),t=65).decode(),flush=True)
 sh('run-as '+pkg+' mkdir -p files/fusion')
 run('shell','-T',"run-as "+pkg+" sh -c 'cat > "+grid+"'",inp=g)
 assert g==getgrid(pkg)
 with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
  for i,(label,src,msaa,fence,cache) in enumerate(tests,1):
   sh('am force-stop '+pkg)
   launch=sh(f'am start -W -n {act} --ez benchmark true --ez performance true --ez test_unqualified_surface true --es video_input {src} --ei msaa {msaa} --ez gpu_fence {str(fence).lower()} --ez texture_cache {str(cache).lower()}')
   assert 'Status: ok' in launch,launch
   pid=sh('pidof -s '+pkg)
   time.sleep(4)
   log_before=sh('dumpsys meminfo '+pkg,t=25)
   layer=next((s for s in sh('dumpsys SurfaceFlinger --list').splitlines() if s.startswith('SurfaceView['+pkg+'/') and '](BLAST)' in s),'')
   pidlog=lambda:sh(f'logcat -d --pid={pid} -s PlayerPerformance:I AmpNativeReader:I WarpGLView:I Downscale:I CCodec:D AndroidRuntime:E',t=30)
   if not layer:
    log=pidlog();(out/f'{i:02d}-{label}.log').write_text(log,encoding='utf8');print('NO_GPU_LAYER',label,log[-2500:],flush=True)
    continue
   startup=pidlog()
   (out/f'{i:02d}-{label}.startup.log').write_text(startup,encoding='utf8')
   stop=threading.Event(); future=pool.submit(collect,layer,stop)
   try:time.sleep(seconds+3.0)
   finally:stop.set()
   stamps,lost,n=future.result(timeout=6)
   im1=verify_screen();time.sleep(.65);im2=verify_screen();log=pidlog()
   measurements=[]
   try:
    full=run('exec-out','run-as',pkg,'cat','files/player-performance.jsonl').decode(errors='replace')
    (out/f'{i:02d}-{label}.performance.jsonl').write_text(full,encoding='utf8')
    for record in full.splitlines():
     try:
      entry=json.loads(record)
      if stamps and stamps[0]+1.95e9<=entry.get('elapsed_ns',0)<=stamps[0]+.95e9+seconds*1e9:measurements.append(entry)
     except ValueError:pass
   except (OSError,subprocess.SubprocessError):pass
   raw_perf_aligned=bool(measurements)
   if not measurements:
    for line in log.splitlines():
     if re.search(r'PlayerPerformance\s*:\s*\{',line):
      try:measurements.append(json.loads(line[line.index('{'):]))
      except ValueError:pass
    if len(measurements)>5:measurements=measurements[2:-2]
   def med(key): 
    v=[x[key] for x in measurements if isinstance(x.get(key),(int,float))]
    return statistics.median(v) if v else None
   def total(key):return sum(x.get(key,0) for x in measurements if isinstance(x.get(key,0),(int,float)))
   visible=min(im1[0],im2[0])>25 and im1[1]!=im2[1]
   window=[v for v in stamps if v>=stamps[0]+950_000_000 and v<=stamps[0]+950_000_000+seconds*1_000_000_000] if stamps else []
   attempt=stats(window)
   (out/f'{i:02d}-{label}.timestamps.json').write_text(json.dumps(stamps),encoding='utf8')
   timed_span=(window[-1]-window[0])/1e9 if len(window)>1 else 0
   controls={'timed_span':timed_span,'target_span':seconds,'long_enough':timed_span>seconds-.5}

   row=dict(controls=controls,raw_perf_aligned=raw_perf_aligned,app_samples=len(measurements),case=label,run=i,request=src,actual_input=measurements[-1].get('input') if measurements else None,
    actual_sync=measurements[-1].get('sync') if measurements else None,
    rkhw='c2.rk.hevc.decoder' in log.lower(),timer_query='timer_query=true' in log,
    filter_active='filter_active=true' in log,edge_aa=True if 'edge_aa=shader_fringe' in (startup+log) else None,msaa_requested=msaa,msaa=med('egl_samples'),loss=lost,collector=n,screens=[im1,im2],visible=visible,present=attempt if visible and not lost and controls["long_enough"] else None,
    raw_present=attempt,dimensions=measurements[-1].get('gpu_input_size') if measurements else None,
    med={key:med(key) for key in ('ijk_engine_decode_fps','frames_latched_per_sec','egl_images_created_per_sec','gl_draws_per_sec','image_acquire_avg_ms',
      'image_import_avg_ms','image_import_p95_bucket_upper_ms','gl_finish_avg_ms','video_draw_cpu_avg_ms','release_fence_cpu_avg_ms',
      'process_cpu_one_core_pct','owned_images_not_queue_depth','thermal_status','gl_cpu_submit_p95_bucket_upper_ms','gl_cpu_submit_p99_bucket_upper_ms','image_import_p99_bucket_upper_ms','native_heap_bytes','java_heap_used_bytes')},
    total={key:total(key) for key in ('egl_images_created','release_fence_fds','input_failures','fence_fallbacks','texture_cache_hits','producer_fence_pending','video_draw_new_pts','video_draw_repeat_pts','source_pts_gap_frames')})
   rows.append(row)
   mem=sh('dumpsys meminfo '+pkg,t=25)
   composition=sh("dumpsys SurfaceFlinger | grep -A 15 -F 'Output Layer' | grep -A 15 -F '"+pkg+"' | head -n 45",t=25)
   (out/f'{i:02d}-{label}.composition.txt').write_text(composition,encoding='utf8')
   (out/f'{i:02d}-{label}.mem.txt').write_text(log_before+'\n--- after ---\n'+mem,encoding='utf8')
   (out/f'{i:02d}-{label}.log').write_text(log,encoding='utf8')
   (out/'summary.json').write_text(json.dumps({'rows':rows,'display':display},indent=2),encoding='utf8')
   print('RESULT',json.dumps(row),flush=True)
finally:
 sh('am force-stop '+pkg);sh(f'am start -W -n {prod}/.PlayerActivity')
 ss={'official_foreground':prod+'/' in top(),'apk_unchanged':a==apksha(),'grid_unchanged':g==getgrid(prod)}
 (out/'restore.json').write_text(json.dumps(ss),encoding='utf8');print('RESTORE',ss,flush=True)


