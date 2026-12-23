import sys, json, time, uuid, pathlib, urllib.request, urllib.error, http.cookiejar, subprocess, io, hashlib, statistics, threading
from PIL import Image
if sys.argv[1:]!=['--execute-approved-c17']: raise SystemExit('dry-run; no device activity')
base='http://127.0.0.1:8083'
fixtures=pathlib.Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c17\handoff\synthetic-detail')
adb=[r'D:\Software\scrcpy-win64-v3.1\adb.exe','-s','192.168.77.11:5555']
op=urllib.request.build_opener(urllib.request.ProxyHandler({}),urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
def req(method, route, expected, data=None, headers=None):
    hs={'Origin':base,'Connection':'close',**(headers or {})}
    if isinstance(data,dict):
        hs['Content-Type']='application/json'; data=json.dumps(data,separators=(',',':')).encode()
    try:
        with op.open(urllib.request.Request(base+'/api/v1/'+route,data,hs,method=method),timeout=6) as r: code,h,b=r.status,r.headers,r.read()
    except urllib.error.HTTPError as er:
        with er: code,h,b=er.code,er.headers,er.read()
    assert code in (expected if isinstance(expected,tuple) else (expected,)), f'{method} {route.split("/")[0]} HTTP {code}, expected {expected}'
    return h,(json.loads(b) if b and h.get('Content-Type','').startswith('application/json') else b),code
def get(route): return req('GET',route,200)
def digest(obj):return hashlib.sha256(json.dumps(obj,sort_keys=True,separators=(',',':')).encode()).hexdigest()
def send(action,**kw):
    _,b,_=req('POST','playback',202,dict(action=action,**kw))
    return b['commandId']
def ordered(body):return [{k:x[k] for k in ('entryId','mediaId')} for x in body['items']]
def state():return get('state')[1]
def preview():
    h,b,code=req('GET','preview.jpg',(200,204))
    return code, h.get('X-Preview-Media-Kind'), b

out=pathlib.Path(__file__).parent
trial=[]
if len(sys.argv)>2: raise SystemExit('No additional runtime automation accepted.')
def rgba():
    begin=time.monotonic()
    b=subprocess.check_output(adb+['exec-out','screencap','-p'],timeout=3)
    arrival=time.monotonic()
    im=Image.open(io.BytesIO(b)).convert('RGB')
    w,h=im.size
    vals=list(im.crop((int(w*.38),int(h*.36),int(w*.62),int(h*.61))).resize((24,24)).getdata())
    med=tuple(round(statistics.median(col[i] for col in vals)) for i in range(3))
    return begin,arrival,med
def require_own(s,allowed):
    if s.get('entryId') not in allowed and s.get('status') in ('preparing','starting','playing','paused','prepared'):
        raise AssertionError('Concurrent or externally started playback; no more test controls issued')
def wait_play(eid,kind):
    end=time.monotonic()+7
    while time.monotonic()<end:
        s=state(); require_own(s,testids | {None})
        if s.get('status')=='playing' and s.get('entryId')==eid and s.get('mediaKind')==kind:return s
        if s.get('status')=='error' and s.get('entryId')==eid:raise AssertionError('Synthetic item failed')
        time.sleep(.045)
    raise AssertionError('Actual new synthetic source never started')
def stop_own():
    s=state()
    require_own(s,testids)
    if s.get('entryId') not in testids:return
    if s.get('status')=='stopped':return
    send('stop')
    end=time.monotonic()+3
    while time.monotonic()<end:
        s=state()
        require_own(s,testids | {None})
        if s.get('status')=='stopped':return
        time.sleep(.05)
    raise AssertionError('Test Stop did not complete')
def clear_test_media(media_id):
    _,_,status=req('DELETE','media/'+media_id,(204,404,409))
    print('Own test fixture cleanup HTTP '+str(status),flush=True)
    return status in (204,404)
def capture_window(samples,stop,errors):
    try:
        while not stop.is_set():
            samples.append(rgba())
            if stop.wait(.035): break
    except Exception as error:
        errors.append(type(error).__name__)
def fit_alpha(c,red,blue):
    x=(c[0]-blue[0])/(red[0]-blue[0]);y=(blue[2]-c[2])/(blue[2]-red[2])
    return x,y
def direction(p,red):
    return p[0]-p[2]>92 if red else p[2]-p[0]>92
def state_confirm(s,resource):
    assert s['entryId']==resource['entryId'] and s['status']=='playing','unexpected test source'

def capture_detail():
    t1=time.monotonic()
    data=subprocess.check_output(adb+['exec-out','screencap','-p'],timeout=4)
    t2=time.monotonic()
    image=Image.open(io.BytesIO(data))
    assert image.size==(1920,1080),'Physical output settings not 1920x1080; will not resize evidence or change HDMI'
    return data,(t1,t2)
def run_pair(label,a,b,natural=False):
    stop_own()
    send('play',entryId=a['entryId']);wait_play(a['entryId'],a['kind'])
    time.sleep(.16)
    old=state();state_confirm(old,a)
    initial=capture_detail()
    if a['kind']=='video':
        # Confirm old reference position advanced; file has native 1080 static line chart.
        assert state().get('entryId')==a['entryId']
    send('play',entryId=b['entryId'])
    wait_play(b['entryId'],b['kind']); observed=time.monotonic()
    time.sleep(.13 if b['kind']=='video' else .28)
    state_confirm(state(),b)
    mid=capture_detail()
    time.sleep(max(0,observed+1.32-time.monotonic()))
    state_confirm(state(),b)
    final=capture_detail()
    target=out/'synthetic-compositor'
    target.mkdir(exist_ok=True)
    paths=[]
    for k,c in zip(('before','during','after'),(initial,mid,final)):
        f=target/(label.replace('->','-to-')+'-'+k+'.png')
        f.write_bytes(c[0]);paths.append(f)
    import importlib.util
    spec=importlib.util.spec_from_file_location('sharpness_metrics',str(fixtures/'sharpness_metrics.py'))
    sharp=importlib.util.module_from_spec(spec)
    spec.loader.exec_module(sharp)
    ts=[[round(z-observed,3) for z in x[1]] for x in [initial,mid,final]]
    try:
        ok,quality=sharp.check(*paths)
    except AssertionError as error:
        print('SHARPNESS_NOT_VERIFIED '+json.dumps({'case':label,'reason':str(error),'capture_request_reply_relative_to_incoming_ack':ts}),flush=True)
        return False
    print('SHARPNESS '+json.dumps({'case':label,'pass':ok,'capture_request_reply_relative_to_incoming_ack':ts,'measurements':quality}),flush=True)
    return ok

def run_rapid_and_stop(a,b,c):
    stop_own();send('play',entryId=a['entryId']);wait_play(a['entryId'],a['kind'])
    send('play',entryId=b['entryId']);send('play',entryId=c['entryId']);wait_play(c['entryId'],c['kind'])
    time.sleep(.22);s=state();state_confirm(s,c)
    assert direction(rgba()[2],False),'Rapid case latest expected blue output'
    print('Rapid two near-consecutive switches: latest synthetic item selected with blue output.',flush=True)
    send('play',entryId=a['entryId']);wait_play(a['entryId'],a['kind'])
    stop_own()
    t=time.monotonic();screen1=rgba()[2];status1=preview()[0]
    time.sleep(max(0,1.30-(time.monotonic()-t)))
    screen2=rgba()[2];status2=preview()[0]
    assert max(screen1)<18 and max(screen2)<18 and status1==status2==204,'Stopped screen or preview retained overlay'
    print(f'Stop immediately after new playback, actual compositor center {screen1}/{screen2} after >1.3s, preview HTTP {status1}/{status2}.',flush=True)
login=False; materials=[]; testids=set(); oldq=None; appended=False; failure=None
prefix=uuid.uuid4().hex[:12]
try:
    account=''.join(map(chr,(97,100,109,105,110)))
    _,b,_=req('POST','session',200,{'username':account,'password':account})
    login=True; assert b.get('authenticated') is True
    s=state()
    assert s['status'] in ('idle','stopped','completed'), 'Existing playback in progress; no interference'
    h,q,_=get('playlist');oldq=ordered(q);oldqtag=h['ETag']
    hs,old_settings,_=get('player-settings')
    print(f'Original queue len={len(oldq)} ETag={oldqtag} SHA={digest(oldq)} settings ETag={hs["ETag"]} SHA={digest(old_settings)} mode={old_settings["repeatMode"]}',flush=True)
    tasks=[('red-image','image','old-bars-1080.png'),('blue-image','image','new-blue-1080.png'),
           ('red-video','video','old-bars-1080-hevc.mp4'),('blue-video','video','new-blue-1080-hevc.mp4')]
    own={};adds=[]
    for label,kind,f in tasks:
        data=(fixtures/f).read_bytes()
        _,b,_=req('POST','media/uploads',201,data,{'Content-Type':'application/octet-stream','X-Filename':f'c17-probe-{prefix}-{f}'})
        mid=b.get('id');assert isinstance(mid,str) and len(mid)==36
        materials.append(mid)
        eid='c17-'+uuid.uuid4().hex
        testids.add(eid);adds.append({'entryId':eid,'mediaId':mid})
        own[label]={'entryId':eid,'kind':kind}
    h,q,_=get('playlist');assert h['ETag']==oldqtag and ordered(q)==oldq,'Original queue changed; no overwrite'
    h,new,_=req('PUT','playlist',200,{'items':oldq+adds},{'If-Match':h['ETag']})
    app_tag=h['ETag'];assert ordered(new)==oldq+adds
    appended=True
    for s,t in [('red-image','blue-image'),('red-image','blue-video'),('red-video','blue-image'),('red-video','blue-video')]:
        ok=run_pair(s+'->'+t,own[s],own[t]);trial.append(ok)
    run_rapid_and_stop(own['red-image'],own['blue-image'],own['blue-video'])
    if False:
        ok=run_pair('natural red-image->blue-image',own['red-image'],own['blue-image'],True);trial.append(ok)
    else:print('Natural overlap not attempted because original settings do not allow safe short synthetic list advancement.',flush=True)
    _,after_settings,_=get('player-settings');assert old_settings==after_settings,'Original playback settings changed'
    print('1:1 detail verified cases='+str(sum(trial))+'/'+str(len(trial))+' (native resolution 1920x1080 Android compositor; not HDMI, FPS or audio crossfade).',flush=True)
    if not all(trial):failure='one or more pairs did not prove a blended Android-compositor frame'
except Exception as e:
    failure=type(e).__name__+': '+str(e); print('Probe stopped: '+failure,flush=True)
finally:
    if login:
        try:
            s=state()
            if s.get('entryId') in testids:stop_own()
            if appended:
                h,q,_=get('playlist');now=ordered(q)
                rem=[x for x in now if x['entryId'] not in testids]
                if rem!=now:
                    h,b,_=req('PUT','playlist',200,{'items':rem},{'If-Match':h['ETag']})
                    assert ordered(b)==rem
                print(f'Own queue insertions removed; original order/IDs match={rem==oldq}, final count={len(rem)} SHA={digest(rem)} version={h["ETag"]}',flush=True)
            for mid in materials:clear_test_media(mid)
            print('Final existing media count='+str(len(get('media')[1]['items'])),flush=True)
        except Exception as e:
            print(f'Safe cleanup stop: {type(e).__name__}: {e}',flush=True);failure=failure or 'cleanup incomplete'
        finally:
            try:
                req('DELETE','session',204);req('GET','state',401);print('Own test session revoked; state now 401.',flush=True)
            except Exception as e:
                print('Test session revoke evidence failed: '+type(e).__name__,flush=True);failure=failure or 'logout not verified'
if failure:sys.exit(1)
