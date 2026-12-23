
from pathlib import Path
from PIL import Image,ImageDraw
import subprocess,json,hashlib
r=Path(__file__).parent
w,h=1920,1080
old=(228,42,35)
new=(24,55,226)
outgoing=Image.new('RGB',(w,h),old)
inc=Image.new('RGB',(w,h),new)
draw=ImageDraw.Draw(outgoing)
for top,bottom,lw in [(120,270,2),(300,450,3),(480,630,4),(660,810,8)]:
 for x in range(128,1008,lw):
  c=255 if ((x-128)//lw)%2 else 0
  draw.rectangle((x,top,min(1007,x+lw-1),bottom),fill=(c,c,c))
f=r/'old-bars-1080.png';g=r/'new-blue-1080.png'
outgoing.save(f);inc.save(g)
def make_video(f,name):
 p=r/name
 ff=r'D:\Software\ffmpeg\ffmpeg.exe'
 # Luma line chart is encoded at high quality; report the actual decoded baseline separately.
 subprocess.run([ff,'-v','error','-y','-loop','1','-framerate','30','-i',str(f),'-t','9','-c:v','libx265','-pix_fmt','yuv420p','-preset','fast','-x265-params','log-level=error:pools=2:frame-threads=1:keyint=30:crf=16','-an',str(p)],check=True)
 return p
files=[f,g,make_video(f,'old-bars-1080-hevc.mp4'),make_video(g,'new-blue-1080-hevc.mp4')]
print(json.dumps({p.name:{'bytes':p.stat().st_size,'sha256':hashlib.sha256(p.read_bytes()).hexdigest()} for p in files},indent=2))
