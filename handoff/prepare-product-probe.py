from pathlib import Path
from PIL import Image,ImageDraw
p=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c18\handoff\live-c18')
s=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c17\handoff\synthetic-detail')
for name in ('old-bars-1080.png','old-bars-1080-hevc.mp4','sharpness_metrics.py'):
 (p/name).write_bytes((s/name).read_bytes())
blue=Image.open(s/'new-blue-1080.png').convert('RGB')
for y0,y1,n in [(140,255,2),(320,435,3),(500,615,4),(680,795,8)]:
 for x in range(1000,1400,n):
  ImageDraw.Draw(blue).rectangle((x,y0,x+n-1,y1),fill=(255,255,255) if ((x-1000)//n)%2 else (1,1,1))
blue.save(p/'blue-bars-1080.png')
wide=Image.new('RGB',(1920,800),(12,54,225)); wide.save(p/'wide-blue.png')
src=Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c17\handoff\live-c17\probe-c17-sharpness.py').read_text('utf-8')
src=src.replace("--execute-approved-c17","--execute-approved-c18")
src=src.replace(r"fixtures=pathlib.Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c17\handoff\synthetic-detail')","fixtures=pathlib.Path(__file__).parent")
src=src.replace("assert s['status'] in ('idle','stopped','completed'), 'Existing playback in progress; no interference'","assert s['status'] in ('idle','stopped','completed'), 'Existing playback in progress; no interference'")
src=src.replace("('blue-image','image','new-blue-1080.png')","('blue-image','image','blue-bars-1080.png')")
src=src.replace("('blue-video','video','new-blue-1080-hevc.mp4')","('wide-image','image','wide-blue.png')")
src=src.replace("c17-probe-","c18-probe-").replace("eid='c17-'","eid='c18-'")
start=src.index('    try:\n        ok,quality=sharp.check')
end=src.index('\n    print(\'SHARPNESS \'',start)
src=src[:start]+'''    try:
        if label=='red-image->blue-image':
            ok,quality=sharp.check(*paths)
        elif label=='blue-image->red-image':
            ims=[sharp.rgb(f) for f in paths]
            a,m,b=map(sharp.channels,ims)
            alpha=((m[2]-b[2])/(a[2]-b[2])+(b[0]-m[0])/(b[0]-a[0]))/2
            assert .17<alpha<.88,(a,m,b,alpha)
            values=[]
            for y0,y1,n in sharp.PAIRS:
                def contrast(im):
                    w=[];k=[]
                    for y in range(y0,y1,6):
                        for x in range(1008,1380):
                            (w if (x-1000)//n%2 else k).append(sum(im.getpixel((x,y)))/3)
                    return statistics.median(w)-statistics.median(k)
                q=[contrast(im) for im in ims]
                assert q[0]>120 and abs(q[2])<12,q
                values.append(round(q[1]/(alpha*q[0]),3))
            ok=all(.83<=x<=1.22 for x in values[:3]);quality={'alpha_estimate':round(alpha,3),'2_3_4_8px':values,'channels':[a,m,b]}
        elif label=='red-image->wide-image':
            old,m,new=[sharp.rgb(x) for x in paths]
            def top(im):return im.getpixel((1450,65))
            def center(im):return im.getpixel((1450,400))
            print('RATIO top-before-mid-after='+str([top(i) for i in (old,m,new)])+
                  ' center='+str([center(i) for i in (old,m,new)]),flush=True)
            assert max(top(new))<18 and center(new)[2]>140 and top(m)[0]>20 and top(m)[0]<top(old)[0], 'Expected black bars at end and actual old pixels fading in the aperture outside the new image.'
            return True
        else:
            ims=[sharp.rgb(f) for f in paths]
            a,m,b=map(sharp.channels,ims)
            assert ((m[0]-m[2])*(b[0]-b[2])>0 and abs(m[0]-m[2])>75), (a,m,b)
            print('VIDEO_DIRECTION '+json.dumps({'case':label,'unblended_new_color':m,'before':a,'after':b}),flush=True)
            return True
    except AssertionError as error:
        print('NOT_VERIFIED '+json.dumps({'case':label,'reason':str(error),'capture_request_reply_relative_to_incoming_ack':ts}),flush=True)
        return False
'''+src[end:]
src=src.replace("for s,t in [('red-image','blue-image'),('red-image','blue-video'),('red-video','blue-image'),('red-video','blue-video')]:","for s,t in [('red-image','blue-image'),('blue-image','red-image'),('red-image','wide-image'),('blue-image','red-video'),('red-video','blue-image')]:")
src=src.replace("own['red-image'],own['blue-image'],own['blue-video']","own['red-image'],own['wide-image'],own['blue-image']")
(p/'probe-c18.py').write_text(src,'utf-8')
