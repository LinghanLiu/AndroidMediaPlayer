import sys, json, time, uuid, pathlib, urllib.request, urllib.error, http.cookiejar, subprocess, io, hashlib, statistics, threading
from PIL import Image
if sys.argv[1:]!=['--execute-approved-c16']: raise SystemExit('dry-run; no device activity')
base='http://127.0.0.1:8083'
fixtures=pathlib.Path(r'D:\Unity\Project\AndroidMediaPlayer-v1-http-c16\handoff\synthetic-crossfade')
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
def run_pair(label,a,b,natural=False):
    stop_own()
    send('play',entryId=a['entryId']); old_s=wait_play(a['entryId'],a['kind'])
    time.sleep(.23)
    old=rgba()
    check_old=direction(old[2],True)
    assert check_old,'Initial synthetic reference should be clearly red.'
    samples=[];errors=[];done=threading.Event()
    worker=threading.Thread(target=capture_window,args=(samples,done,errors),daemon=True)
    worker.start()
    change_time=time.monotonic();playing_time=None;probes=[]
    try:
        if not natural:send('play',entryId=b['entryId'])
        else:
            rem=max(0,old_s['durationMs']-old_s['positionMs'])
            assert rem<10000,'Existing dwell too long for isolated natural probe'
        deadline=time.monotonic()+(12 if natural else 6)
        while time.monotonic()<deadline:
            s=state(); require_own(s,testids | {None})
            if s.get('status')=='playing' and s.get('entryId')==b['entryId']:
                if playing_time is None: playing_time=time.monotonic()
                if len(probes)<4:
                    ps,pk,_=preview(); probes.append((round(time.monotonic()-playing_time,3),ps,pk))
                if time.monotonic()-playing_time>1.34: break
            time.sleep(.06)
    finally:
        done.set();worker.join(4)
    assert playing_time is not None,'Expected incoming item never actually began playback'
    s=state();state_confirm(s,b)
    new=rgba()
    assert direction(new[2],False),'Incoming current output not blue.'
    medians=[];blends=[]
    for start,end,m in samples:
        mid=(start+end)/2
        alpha=fit_alpha(m,old[2],new[2])
        row={'start_rel_play':round(start-playing_time,3),'end_rel_play':round(end-playing_time,3),
             'approx_rel_play':round(mid-playing_time,3),'RGB':m,'old_alpha_pair':[round(v,3) for v in alpha]}
        medians.append(row)
        if .095<alpha[0]<.905 and .095<alpha[1]<.905 and abs(alpha[0]-alpha[1])<.25:blends.append(row)
    ok=bool(blends)
    result={'case':label,'natural':natural,'red':old[2],'blue':new[2],'sample_count':len(samples),
            'first_incoming_observed_after_trigger_s':round(playing_time-change_time,3),
            'temporal_blended':len(blends),'capture_errors':errors,'preview_samples':probes,'samples':medians}
    print('TEMPORAL '+json.dumps(result,separators=(',',':')),flush=True)
    if not ok: print('NO TEMPORAL RGB MIX demonstrated for '+label,flush=True)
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
    tasks=[('red-image','image','red-image.png'),('blue-image','image','blue-image.png'),
           ('red-video','video','red-hevc.mp4'),('blue-video','video','blue-hevc.mp4')]
    own={};adds=[]
    for label,kind,f in tasks:
        data=(fixtures/f).read_bytes()
        _,b,_=req('POST','media/uploads',201,data,{'Content-Type':'application/octet-stream','X-Filename':f'c16-probe-{prefix}-{f}'})
        mid=b.get('id');assert isinstance(mid,str) and len(mid)==36
        materials.append(mid)
        eid='c16-'+uuid.uuid4().hex
        testids.add(eid);adds.append({'entryId':eid,'mediaId':mid})
        own[label]={'entryId':eid,'kind':kind}
    h,q,_=get('playlist');assert h['ETag']==oldqtag and ordered(q)==oldq,'Original queue changed; no overwrite'
    h,new,_=req('PUT','playlist',200,{'items':oldq+adds},{'If-Match':h['ETag']})
    app_tag=h['ETag'];assert ordered(new)==oldq+adds
    appended=True
    for s,t in [('red-image','blue-image'),('red-image','blue-video'),('red-video','blue-image'),('red-video','blue-video')]:
        ok=run_pair(s+'->'+t,own[s],own[t]);trial.append(ok)
    run_rapid_and_stop(own['red-image'],own['blue-image'],own['blue-video'])
    if old_settings['repeatMode'] in ('list','custom') and old_settings['imageDurationMs']<=8500:
        ok=run_pair('natural red-image->blue-image',own['red-image'],own['blue-image'],True);trial.append(ok)
    else:print('Natural overlap not attempted because original settings do not allow safe short synthetic list advancement.',flush=True)
    _,after_settings,_=get('player-settings');assert old_settings==after_settings,'Original playback settings changed'
    print('Temporal blend verified cases='+str(sum(trial))+'/'+str(len(trial))+' (Android screencap; not HDMI, FPS or audio crossfade).',flush=True)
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
