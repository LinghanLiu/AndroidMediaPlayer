
from pathlib import Path
import subprocess, time, json, hashlib, re
r=Path(r'D:\Unity\Project\AndroidMediaPlayer-v2.3')
out=r/'test-results/local/device-rga-gles-upload'; out.mkdir(parents=True,exist_ok=True)
adb=[r'D:\Software\scrcpy-win64-v3.1\adb.exe','-s','192.168.77.11:5555']
p='io.github.linghanliu.mppprobe'; official='io.github.linghanliu.player'
def raw(*args,t=15,check=True):
 return subprocess.run(adb+list(args),stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=t,check=check).stdout
def sh(s,t=15):return raw('shell',s,t=t).decode(errors='replace').strip()
def top():return sh('dumpsys activity activities | grep -m1 topResumedActivity || true')
def grid():return hashlib.sha256(raw('exec-out','run-as',official,'cat','files/fusion/display-0-1920x1080.json')).hexdigest()
def package():return sh('dumpsys package '+official+' | grep -m1 versionName')
def apksha():return sh('sha256sum $(pm path '+official+" | head -1 | sed 's/package://')").split()[0]
assert sh('getprop ro.product.model')=='X98K' and sh('getprop ro.board.platform')=='rk3528'
assert official+'/' in top(),top()
print('ORIGINAL',top(),package(),flush=True)
v0=package();g0=grid(); a0=apksha()
apk=r/'tools/mpp_rga_upload/android/app/build/outputs/apk/debug/app-debug.apk'
assert hashlib.sha256(apk.read_bytes()).hexdigest()=='bd58ce0fd0b1c9c14de077dbca1585fba4eaaf95d1bced521b3498db595b8e99'
try:
 print(raw('install','-r',str(apk),t=60).decode(),flush=True)
 for phase in (4,2,4,2,4,2):
  ix=sum(1 for _ in out.glob('run-*-summary.json'))+1
  prefix=out/f'run-{ix:02d}-phase-{phase}'
  sh('am force-stop '+p)
  print('START',ix,phase,sh(f'am start -W -n {p}/.ProbeActivity --ei phase {phase}').splitlines()[-1],flush=True)
  assert p+'/' in top(),top()
  pid=sh('pidof -s '+p)
  time.sleep(0.7)
  sh('input keyevent 66')
  until=time.monotonic()+67
  last=''
  while time.monotonic()<until:
   time.sleep(1.7)
   last=sh('logcat -d --pid='+pid+' -s MPP23:I AndroidRuntime:E')
   match=re.search(r'MPP23\s*:\s*(\{"status":.*\})',last)
   if match or 'FATAL EXCEPTION' in last or 'Probe stopped' in last or not sh('pidof -s '+p+' || true'): break
  prefix.with_name(prefix.name+'-probe.log').write_text(last,encoding='utf8')
  if not match:
   print(last[-3500:],flush=True); break
  rr=json.loads(match[1]); upload=re.search(r'GPU_UPLOAD (.*)',last)
  rr['gpu_upload_log']=upload[1] if upload else None
  prefix.with_name(prefix.name+'-summary.json').write_text(json.dumps(rr,indent=2),encoding='utf8')
  print('RESULT',ix,phase,json.dumps(rr),flush=True)
  if rr['status']!='completed' or (phase==4 and not upload):
   print('\n'.join(last.splitlines()[-15:]),flush=True); break
finally:
 sh('am force-stop '+p)
 print('RESTORE',sh('am start -W -n '+official+'/.PlayerActivity'),flush=True)
 restored={'foreground':top(),'production_apk_unchanged':apksha()==a0 and package()==v0,'production_grid_unchanged':grid()==g0}
 (out/'restore.json').write_text(json.dumps(restored,indent=2),encoding='utf8')
 print('RESTORED',json.dumps(restored),flush=True)

