from pathlib import Path
from PIL import Image, ImageDraw
import subprocess, json, hashlib
root=Path(__file__).parent
ff=r'D:\Software\ffmpeg\ffmpeg.exe'
fp=r'D:\Software\ffmpeg\ffprobe.exe'
def image(name,w,h):
  f=root/name
  im=Image.new('RGB',(w,h),(32,48,160))
  d=ImageDraw.Draw(im)
  bands=((230,30,30),(35,215,55),(233,192,32),(190,55,215))
  d.rectangle((0,0,w-1,h//10),fill=bands[0])
  d.rectangle((0,h-h//10,w-1,h-1),fill=bands[1])
  d.rectangle((0,h//10,w//10,h-h//10-1),fill=bands[2])
  d.rectangle((w-w//10,h//10,w-1,h-h//10-1),fill=bands[3])
  r=h//4;cx=w//2;cy=h//2
  d.ellipse((cx-r,cy-r,cx+r,cy+r),fill=(250,250,250))
  d.rectangle((w//4,h//3,w//4+w//24,h//3+h//11),fill=(0,230,230))
  im.save(f)
  return f
def run(*args):
  subprocess.run([ff,'-v','error','-threads','1','-y',*map(str,args)],check=True)
def video(stem,f,sar):
  p=root/(stem+'.mp4')
  run('-loop','1','-framerate','30','-i',f,'-t','8','-vf','setsar='+sar,'-an','-c:v','libx264','-pix_fmt','yuv420p','-preset','fast','-threads','2',p)
  return p
wide=image('01-source-superwide-1200x400.png',1200,400)
vwide=video('02-wide-avc',image('02-wide-input.png',960,400),'1/1')
v169=video('03-16x9-avc',image('03-16x9-input.png',960,540),'1/1')
sar_input=image('04-anamorphic-input.png',640,480)
# Correct the drawn shape for coded 2:1 pixels so displayed circle is round.
with Image.open(sar_input) as im:
  d=ImageDraw.Draw(im)
  d.rectangle((199,119,441,361),fill=(32,48,160))
  d.ellipse((260,120,380,360),fill=(250,250,250))
  im.save(sar_input)
ana=video('04-anamorphic-2x1-sar-avc',sar_input,'2/1')
rot=root/'05-portrait-rotate90-avc.mp4'
run('-display_rotation:v:0','90','-i',vwide,'-map','0:v:0','-c','copy',rot)
rot_ana=root/'06-portrait-rotate90-anamorphic-avc.mp4'
run('-display_rotation:v:0','90','-i',ana,'-map','0:v:0','-c','copy',rot_ana)
hevc=root/'07-wide-hevc.mp4'
run('-loop','1','-framerate','30','-i',root/'02-wide-input.png','-t','8','-an','-c:v','libx265','-pix_fmt','yuv420p','-preset','fast','-x265-params','log-level=error:pools=2:frame-threads=1',hevc)
result=[]
for path in (wide,vwide,v169,ana,rot,rot_ana,hevc):
  row={'file':path.name,'bytes':path.stat().st_size,'sha256':hashlib.sha256(path.read_bytes()).hexdigest()}
  if path.suffix=='.mp4':
    row['streams']=json.loads(subprocess.check_output([fp,'-v','error','-select_streams','v:0','-show_entries','stream=codec_name,width,height,sample_aspect_ratio,display_aspect_ratio,duration:stream_side_data=side_data_type,rotation','-of','json',str(path)]))['streams']
  result.append(row)
(root/'fixtures-evidence.json').write_text(json.dumps(result,indent=2),encoding='utf8')
print(json.dumps(result))