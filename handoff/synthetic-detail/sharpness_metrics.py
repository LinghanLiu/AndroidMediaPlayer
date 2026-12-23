
from pathlib import Path
from PIL import Image
import statistics as st, sys,json,itertools
PAIRS=[(140,255,2),(320,435,3),(500,615,4),(680,795,8)]
def rgb(f):
 with Image.open(f) as im:
  assert im.size==(1920,1080),'Need native-resolution 1920x1080 screenshot, not a downsized record or preview'
  return im.convert('RGB')
def channels(im):
 return tuple(round(st.median(v[i] for v in im.crop((1460,380,1498,430)).getdata()),3) for i in range(3))
def bars(img,y0,y1,n):
 W=[]; B=[]
 for y in range(y0,y1,6):
  for x in range(150,960):
   p=img.getpixel((x,y))
   (W if (x-128)//n%2 else B).append(sum(p)/3)
 return st.median(W)-st.median(B)
def check(older,mid,newer):
 old,shot,new=map(rgb,(older,mid,newer))
 a,b,c=map(channels,(old,shot,new))
 denom1=a[0]-c[0];denom2=c[2]-a[2]
 assert denom1>75 and denom2>75,'Flat reference not old red and new blue'
 ar=(b[0]-c[0])/denom1;ab=(c[2]-b[2])/denom2
 assert .15<ar<.90 and .15<ab<.90 and abs(ar-ab)<.18,'Not provably during crossfade'
 t=(ar+ab)*.5
 data=[]
 for m,n,s in PAIRS:
  o=bars(old,m,n,s);q=bars(shot,m,n,s);flat=bars(new,m,n,s)
  assert o>125 and abs(flat)<12,'Chart resolution or incoming uniform reference unexpected'
  data.append(dict(line_px=s,old=round(o,2),mid=round(q,2),new=round(flat,2),relative_contrast=round(q/(t*o),3)))
 success=all(x['relative_contrast']>=.83 for x in data[:3])
 return success,dict(resolution='1920x1080',alpha_estimate=round(t,3),channels=[a,b,c],bands=data)
if __name__=='__main__':
 passed,result=check(*sys.argv[1:])
 print(json.dumps(result))
 sys.exit(0 if passed else 2)
