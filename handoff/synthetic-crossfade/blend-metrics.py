
from PIL import Image
from pathlib import Path
import statistics,sys,json
def colors(f):
 with Image.open(f) as im:
  im=im.convert('RGB');w,h=im.size
  c=im.crop((round(.37*w),round(.39*h),round(.63*w),round(.61*h))).resize((30,30))
  return [int(statistics.median(px[i] for px in c.getdata())) for i in range(3)]
if len(sys.argv)!=4: raise SystemExit('Measure C16 synthetic only: python blend-metrics.py red-screen.png transition-screen.png blue-screen.png')
r,m,b=[colors(Path(f)) for f in sys.argv[1:]]
assert r[0]>r[2]+95 and b[2]>b[0]+95, 'begin/end reference not red then blue'
alphar=(m[0]-b[0])/(r[0]-b[0]);alphab=(b[2]-m[2])/(b[2]-r[2])
assert .10<alphar<.90 and .10<alphab<.90 and abs(alphar-alphab)<.24, f'not a two-source blend: median {m} alpha={alphar:.3f}/{alphab:.3f}'
print(json.dumps({'referenceRed':r,'during':m,'referenceBlue':b,'estimatedOutgoingAlpha':[round(alphar,3),round(alphab,3)],'method':'Android composited picture; not HDMI or native decoder FPS'}))
