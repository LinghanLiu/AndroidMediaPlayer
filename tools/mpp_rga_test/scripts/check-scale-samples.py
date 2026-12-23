import argparse,subprocess,re,json,math
from pathlib import Path
root=Path(__file__).resolve().parents[3]
parser=argparse.ArgumentParser(description='Host-only sparse NV12 reference check')
parser.add_argument('--ffmpeg',default='ffmpeg')
args=parser.parse_args()
p=root/'test-results/local/device-rga-scale/probe.log'
d=root/'test-results/local/device-rga-scale'
src=root/'app/src/main/res/raw/uhd60.mp4'
logs=p.read_text(encoding='utf-8-sig')
rows=[(int(n),int(pts),bytes.fromhex(y),bytes.fromhex(u),bytes.fromhex(v)) for n,pts,y,u,v in re.findall(r'RGA_SAMPLE frame=(\d+) pts=(\d+) y=([0-9a-f]+) u=([0-9a-f]+) v=([0-9a-f]+)',logs)]
assert [r[0] for r in rows]==[1,31,181,361,541,720],len(rows)
vf='select='+'+'.join('eq(n\\,'+str(n-1)+')' for n,*_ in rows)+',scale=1920:1080:flags=area,format=nv12'
ref=subprocess.check_output([args.ffmpeg,'-nostdin','-v','error','-threads','6','-i',str(src),'-an','-sn','-vf',vf,'-fps_mode','passthrough','-f','rawvideo','-'])
W=1920;H=1080;N=W*H*3//2
assert len(ref)==N*len(rows),(len(ref),N*len(rows))
def dist(a,b):
 e=sorted(abs(x-y) for x,y in zip(a,b))
 return {'mae':round(sum(e)/len(e),3),'p95':e[math.ceil(.95*len(e))-1],'max':max(e)}
seen=[]
for i,(num,pts,dy,du,dv) in enumerate(rows):
 b=ref[i*N:(i+1)*N]
 y=[];u=[];v=[];fy=[]
 for rr in range(8):
  for cc in range(12):
   xx=((2*cc+1)*W//24)&~1; yy=((2*rr+1)*H//16)&~1
   y.append(b[yy*W+xx]);fy.append(b[(H-1-yy)*W+xx])
   k=W*H+(yy//2)*W+xx;u.append(b[k]);v.append(b[k+1])
 seen.append({'frame':num,'pts_us':pts,'y':dist(dy,y),'u':dist(du,u),'v':dist(dv,v),'vertical_flip_y_mae':dist(dy,fy)['mae'],'y_range':max(dy)-min(dy)})
e={'frames':seen,'samples_per_channel_per_frame':96,'reference':'host FFmpeg area -> NV12 from same asset; device reads sparse pixels for diagnostics only'}
e['sample_pass']=all(f['y']['mae']<10 and f['u']['mae']<10 and f['v']['mae']<10 and f['y_range']>25 and f['y']['mae']<f['vertical_flip_y_mae'] for f in seen)
(d/'pixel-validation.json').write_text(json.dumps(e,indent=2),encoding='utf8')
print(json.dumps(e),flush=True)
