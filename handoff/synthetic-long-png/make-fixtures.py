
from pathlib import Path
from PIL import Image,ImageDraw
import json,hashlib
r=Path(__file__).parent
original=r/'01-superlong-2790x14834.png'
small=r/'03-reduced-1500x7975.png'
bad=r/'02-truncated-valid-dimensions.png'
overflow=r/'04-area-only-5000x4000.png'
bad_over=r/'05-overlong-corrupt-crc.png'
def make(path,width,height):
    im=Image.new('RGB',(width,height),(48,61,117))
    d=ImageDraw.Draw(im)
    for index,y in enumerate(range(0,height,48)):
        d.rectangle((0,y,width-1,min(height-1,y+23)), fill=(19+(index*13)%191,58+(index*11)%180,72+(index*17)%164))
    d.rectangle((0,0,width-1,11),fill=(255,80,93))
    d.rectangle((0,height-12,width-1,height-1),fill=(114,255,143))
    im.save(path)
    with Image.open(path) as check: assert check.size==(width,height);check.verify()
for p,w,h in [(original,2790,14834),(small,1500,7975),(overflow,5000,4000)]:make(p,w,h)
bad.write_bytes(small.read_bytes()[:36])
b=bytearray(original.read_bytes())
b[29]^=0x01 # IHDR CRC, after a structurally plausible positive dimensions header.
bad_over.write_bytes(b)
print(json.dumps({p.name:{'bytes':p.stat().st_size,'SHA256':hashlib.sha256(p.read_bytes()).hexdigest()} for p in (original,small,bad,bad_over,overflow)},indent=2))
