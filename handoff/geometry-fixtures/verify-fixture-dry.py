from PIL import Image
import sys
from pathlib import Path
r=Path(sys.argv[1])
im=Image.open(r/'01-source-superwide-1200x400.png').convert('RGB')
for mode in ('source','window'):
 o=Image.new('RGB',(640,360))
 if mode=='source':o.paste(im.resize((640,213)),(0,73))
 else:o=im.resize((640,360))
 o.save(r/('fixture-dry-'+mode+'.jpg'),quality=65)