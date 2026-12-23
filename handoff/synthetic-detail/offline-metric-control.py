
from pathlib import Path
from PIL import Image
from sharpness_metrics import check
import json
o=Path(__file__).parent
f=o/'old-bars-1080.png';b=o/'new-blue-1080.png'
old=Image.open(f).convert('RGB');blue=Image.open(b).convert('RGB')
a=o/'offline-native-mix.png';z=o/'offline-c16-like-mix.png'
Image.blend(old,blue,.45).save(a)
low=old.resize((640,360),Image.Resampling.BILINEAR).resize((1920,1080),Image.Resampling.BILINEAR)
Image.blend(low,blue,.45).save(z)
same,exact=check(f,a,b);lost,soft=check(f,z,b)
assert same and not lost
print('Controlled offline comparison (not Android screenshot): '+json.dumps({'native_pixel_model':exact,'640_resample_model':soft}))
