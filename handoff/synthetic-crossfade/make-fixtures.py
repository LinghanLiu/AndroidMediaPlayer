
from pathlib import Path
from PIL import Image,ImageDraw
import subprocess,json,hashlib
r=Path(__file__).parent
ff=r'D:\Software\ffmpeg\ffmpeg.exe'
rgb={'red':(214,36,38),'blue':(28,43,228)}
def mk_png(name,size,color):
 im=Image.new('RGB',size,color)
 d=ImageDraw.Draw(im);d.line((0,0,im.width-1,0),fill='white',width=4)
 d.rectangle((20,20,88,54),fill=(248,245,207))
 f=r/name;im.save(f);return f
def mk_hevc(name,color):
 f=r/name
 v='color=c=0x%02X%02X%02X:s=1280x720:r=30'%color
 cmd=[ff,'-v','error','-y','-f','lavfi','-i',v,'-f','lavfi','-i','testsrc2=s=128x72:r=30','-filter_complex','[0:v][1:v]overlay=24:22','-t','9','-an','-c:v','libx265','-pix_fmt','yuv420p','-preset','fast','-x265-params','log-level=error:pools=2:frame-threads=1:keyint=30',str(f)]
 subprocess.run(cmd,check=True)
 return f
out=[mk_png('red-image.png',(1280,720),rgb['red']),mk_png('blue-image.png',(1280,720),rgb['blue']),
     mk_png('red-wide-image.png',(1200,400),rgb['red']),mk_hevc('red-hevc.mp4',rgb['red']),mk_hevc('blue-hevc.mp4',rgb['blue'])]
print(json.dumps({p.name:{'bytes':p.stat().st_size,'sha256':hashlib.sha256(p.read_bytes()).hexdigest()} for p in out},indent=2))
