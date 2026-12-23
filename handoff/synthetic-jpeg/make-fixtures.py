
from pathlib import Path
from PIL import Image, ImageDraw
import hashlib, json
r=Path(__file__).parent
src=Image.new('RGB',(958,1278),(43,74,116))
d=ImageDraw.Draw(src)
for y in range(0,1278,9):
    d.rectangle((0,y,957,min(y+4,1277)),fill=((y*31)%255,(y*59)%255,(y*71)%255))
d.text((14,14),'SYNTHETIC - no user content',fill=(255,255,255))
base=r/'01-baseline.jpg'; src.save(base,quality=82,progressive=False)
progress=r/'04-progressive.jpg';src.save(progress,quality=82,progressive=True)
restart=r/'13-restart.jpg'; src.save(restart,quality=82,restart_marker_blocks=8)
s=base.read_bytes(); pro=progress.read_bytes()
assert s[:2]==pro[:2]==b'\xff\xd8' and s[-2:]==pro[-2:]==b'\xff\xd9'
assert b'\xff\xc0' in s and b'\xff\xc2' in pro
tail=b'opaque\x00abcdefghijklmnopq'
assert len(tail)==24 and b'\xff\xd8' not in tail
def write(name,content): (r/name).write_bytes(content)
def seg(marker,b):return b'\xff'+bytes([marker])+(len(b)+2).to_bytes(2,'big')+b
write('02-baseline-tail-24.jpg',s+tail)
write('03-baseline-max-tail.jpg',s+b'\x00'*4096)
write('05-progressive-tail.jpg',pro+tail)
write('06-too-much-tail.jpg',s+b'\x00'*4097)
write('07-missing-eoi.jpg',s[:-2])
write('08-fake-eoi-no-real.jpg',s[:2]+seg(0xfe,b'comment with fake \xff\xd9 eoi')+s[2:-2])
write('09-real-eoi-after-marker-like-data.jpg',s[:2]+seg(0xe1,b'synthetic \xff\xd9 and SOI \xff\xd8 inside segment')+s[2:]+tail)
write('10-two-small-jpegs.jpg',s+tail+b'\xff\xd8\xff\xd9')
write('11-mpf-index.jpg',s[:2]+seg(0xe2,b'MPF\x00MM\x00\x2a\x00\x00\x00\x00')+s[2:]+tail)
write('12-truncated-marker.jpg',s[:2]+b'\xff\xe1\xff\xff'+s[2:50]+b'\xff\xd9')
if not any(bytes([255,i]) in restart.read_bytes() for i in range(208,216)):
    restart.unlink() # This Pillow build may not support restart marker controls.
write('14-bad-tail-extra-soi.jpg',pro+b'padding\xff\xd8')
gray=r/'15-gray-tail.jpg'
src.convert('L').save(gray,quality=85)
gray.write_bytes(gray.read_bytes()+tail)
dummy=bytearray(s)
index=dummy.index(b'\xff\xc0',2)
dummy[index+9]=2
write('16-frame-count-mismatch.jpg',dummy)
dummy=bytearray(s)
index=dummy.index(b'\xff\xda',2)
dummy[index+4]=1
write('17-scan-count-mismatch.jpg',dummy)
metadata={p.name:{'bytes':p.stat().st_size,'sha256':hashlib.sha256(p.read_bytes()).hexdigest()} for p in sorted(r.glob('*.jpg'))}
print(json.dumps(metadata,indent=2))
