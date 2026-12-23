"""Generate only synthetic, local JPG/PNG fixtures; no media or device access."""
import json
from pathlib import Path
from PIL import Image, ImageDraw, ImageOps
OUT=Path(__file__).resolve().parent
W,H=960,540
COLORS=((220,32,38),(17,200,57),(28,60,225),(244,211,23))
NAMES=["red", "green", "blue", "yellow"]
def draw(backgrounds, transparent):
    im=Image.new("RGBA",(W,H)); d=ImageDraw.Draw(im)
    panels=((0,0,W//2-1,H//2-1),(W//2,0,W-1,H//2-1),
            (0,H//2,W//2-1,H-1),(W//2,H//2,W-1,H-1))
    for box,color in zip(panels,backgrounds): d.rectangle(box,fill=tuple(color)+(255,))
    d.rectangle((W//2-70,H//2-45,W//2+70,H//2+45),fill=(0,0,0,0) if transparent else (255,255,255,255))
    d.rectangle((W//2-8,25,W//2+8,75),fill=(255,255,255,255))
    return im
png=draw(COLORS,True)
p=OUT/"01-opaque-quadrants-transparent-center.png"
png.save(p)
(OUT/"04-truncated-should-reject.png").write_bytes(p.read_bytes()[:-36])
altered=draw(tuple(reversed(COLORS)),True)
altered.save(OUT/"03-same-raster-reversed-colors.png")
jpeg=draw(COLORS,False).convert("RGB")
for exif in (3,6,8):
    exif_data=Image.Exif(); exif_data[274]=exif
    jpeg.save(OUT/f"02-oriented-exif-{exif}.jpg",quality=96,subsampling=0,exif=exif_data)
with Image.open(OUT/"02-oriented-exif-6.jpg") as encoded:
    expected=ImageOps.exif_transpose(encoded)
    assert encoded.size==(960,540) and encoded.getexif()[274]==6 and expected.size==(540,960)
    sample=[expected.getpixel(xy) for xy in ((110,220),(430,220),(110,740),(430,740))]
    for obs,want in zip(sample,(COLORS[2],COLORS[0],COLORS[3],COLORS[1])):
        assert max(abs(a-b) for a,b in zip(obs,want))<=8
png_sample=(png.getpixel((W//2,H//2)),png.getpixel((200,100)))
assert png_sample[0][3]==0 and png_sample[1][3]==255
expect={
  "fixture":"synthetic only", "target":"1920x1080 output, usually 640x360 preview",
  "rgba_png":{"quadrants_TL_TR_BL_BR":NAMES,"center":"transparent -> black output"},
  "jpeg_exif_6":{"encoded":[960,540],"display":[540,960],"fit_preview_x_bounds":[219,421],
                "quadrants_TL_TR_BL_BR":["blue","red","yellow","green"],"outside_fit":"black"},
  "png_reversed":{"quadrants_TL_TR_BL_BR":list(reversed(NAMES))},
  "hevc":"reuse independently generated 120-frame numbered source, check real device decoder instead of assuming hardware"
}
(OUT/"expected.json").write_text(json.dumps(expect,indent=2),encoding="utf-8")
print("Synthetic still fixtures generated; offline alpha and all four EXIF-6 color positions verified.")