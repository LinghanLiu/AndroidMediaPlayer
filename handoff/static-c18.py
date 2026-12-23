from pathlib import Path
d=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c18')
p=d/'app/src/main/java/io/github/linghanliu/player'
fade=(p/'V1Crossfade.java').read_text(encoding='utf8')
still=(p/'V1StillSurface.java').read_text(encoding='utf8')
controller=(p/'PlaybackController.java').read_text(encoding='utf8')
a=(p/'AndroidStillImageDecoder.java').read_bytes()
base=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c171')/p.relative_to(d)
checks={
 'no outgoing frame capture, allocation, scaling or CPU copy': all(x not in fade for x in ('PixelCopy','createBitmap','copyPixels','createScaledBitmap')),
 'no crossfade on video entry path':'replace(id,false,() -> {' in controller,
 'only a ready posted still from the current Surface': 'f.bitmap!=bitmap' in still and 'getHolder().getSurface().isValid()' in still and 'geometryReady=true;visual=frame' in still,
 'both layers use identical posted bitmap/destination/black background': all(x in still for x in ('frame.draw(canvas,paint)','canvas.drawColor(Color.BLACK)','canvas.drawBitmap(bitmap,null,destination,paint)')) and 'f.draw(c,paint)' in fade,
 'old reference not manually recycled once shared with UI': 'if(stillBitmap!=null && !retained) stillBitmap.recycle();' in controller and 'plane.frame=null;' in fade,
 '1s after installed new frame ready and correct generation': all(x in fade for x in ('FADE_MS=1000L','p.playId!=playId','!p.imageOutputReady','event.type!=PlaybackController.EventType.PLAYING')),
 'keep current decoder policy':a==(base/'AndroidStillImageDecoder.java').read_bytes(),
 'keep current preview implementation':(p/'V1SurfacePreview.java').read_bytes()==(base/'V1SurfacePreview.java').read_bytes(),
}
for k,v in checks.items():
 print('PASS' if v else 'FAIL',k)
assert all(checks.values())
