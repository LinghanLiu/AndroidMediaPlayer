const fs=require('node:fs');
const p=require('node:path');
const dir=__dirname;
const jpg=fs.readFileSync(p.join(dir,'raw-jpeg.jpg'));
// Little-endian TIFF APP1 with standard EXIF orientation 6 (90 degrees CW).
const t=Buffer.from('45786966000049492a0008000000010012010300010000000600000000000000','hex');
const n=Buffer.alloc(4);n[0]=0xff;n[1]=0xe1;n.writeUInt16BE(t.length+2,2);
fs.writeFileSync(p.join(dir,'Rotated.jpg'),Buffer.concat([jpg.subarray(0,2),n,t,jpg.subarray(2)]));
