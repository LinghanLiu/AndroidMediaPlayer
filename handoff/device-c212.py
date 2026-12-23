import hashlib, http.cookiejar, json, pathlib, sys, time, urllib.error, urllib.request
if sys.argv[1:] not in (['--snapshot'],['--compare-and-restore']): raise SystemExit('No action')
phase=sys.argv[1]
base='http://127.0.0.1:8083'
file=pathlib.Path(__file__).with_name('resume-private-temp.json')
opener=urllib.request.build_opener(urllib.request.ProxyHandler({}),urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))

def request(method,route,expected,data=None):
    headers={'Origin':base,'Connection':'close'}
    if data is not None:
        headers['Content-Type']='application/json'
        data=json.dumps(data,separators=(',',':')).encode('utf-8')
    request=urllib.request.Request(base+'/api/v1/'+route,data,headers,method=method)
    try:
        with opener.open(request,timeout=10) as r:
            result=r.status,r.headers,r.read()
    except urllib.error.HTTPError as error:
        with error: result=error.code,error.headers,error.read()
    status,head,body=result
    if status!=expected: raise AssertionError(method+' '+route.split('?')[0]+': HTTP '+str(status))
    return head,json.loads(body) if body and head.get('Content-Type','').startswith('application/json') else None

def digest(data):
    return hashlib.sha256(json.dumps(data,sort_keys=True,separators=(',',':')).encode()).hexdigest()

def state():
    return request('GET','state',200)[1]
def command(action,**kwargs):
    command_id=request('POST','playback',202,dict(action=action,**kwargs))[1]['commandId']
    return command_id

def wait_for(condition,secs=5):
    until=time.monotonic()+secs
    while time.monotonic()<until:
        result=state()
        if condition(result):return result
        time.sleep(.10)
    return None

def inventory():
    _,media=request('GET','media',200)
    qheaders,queue=request('GET','playlist',200)
    sheaders,settings=request('GET','player-settings',200)
    _,storage=request('GET','storage',200)
    preserved={
        'media_count':len(media['items']),'media_digest':digest(sorted(media['items'],key=lambda x:x['id'])),
        'queue_count':len(queue['items']),'queue_digest':digest(queue['items']),'queue_tag':qheaders.get('ETag'),
        'settings_digest':digest(settings),'settings_tag':sheaders.get('ETag'),
        'media_bytes':storage['mediaUsedBytes'],'mode':settings.get('repeatMode')
    }
    return preserved,queue['items']

known=''.join(map(chr,(97,100,109,105,110)))
request('POST','session',200,{'username':known,'password':known})
known=None
try:
    saved,queue=inventory()
    before=state()
    if phase=='--snapshot':
        assert before['status'] in ('playing','paused','completed','idle','stopped'),'Unsafe playback transition; no install'
        if before['entryId'] is not None:
            assert any(x['entryId']==before['entryId'] for x in queue),'Selected item cannot be restored via unchanged queue'
        file.write_text(json.dumps({'inventory':saved,'playback':before}),encoding='utf-8')
        print('Preflight login/API successful; safe entry restore available. ',end='')
        print(json.dumps({'media':saved['media_count'],'queue':saved['queue_count'],'state':before['status'],'kind':before.get('mediaKind'),'durationMs':before['durationMs'],'positionMs':before['positionMs'],'repeatMode':saved['mode']}))
    else:
        snapshot=json.loads(file.read_text(encoding='utf-8'))
        assert snapshot['inventory']==saved,'Media, playlist or settings changed; no playback action'
        print('Content verified: '+str(saved['media_count'])+' media and '+str(saved['queue_count'])+' queue entries, identical bytes/queue order/settings/ETags.',flush=True)
        old=snapshot['playback']
        orig=old['entryId']
        print('Post-restart playback state='+before['status']+' original-selection='+str(before.get('entryId')==orig),flush=True)
        if orig is not None and (before['entryId']!=orig or before['status']!=old['status']):
            assert before['status'] in ('idle','stopped','completed'),'Unexpected active playback; do not interfere'
            rev=int(saved['queue_tag'].strip('"'))
            command('play',entryId=orig,playlistRevision=rev)
            selection=wait_for(lambda s:s.get('entryId')==orig and s.get('status') in ('playing','paused','completed'),8)
            assert selection is not None,'Could not verify old item reselected'
            print('Representative start command selected the correct item, state='+selection['status']+'; no image/audio capture.',flush=True)
            if old['status']=='completed':
                if selection.get('status')!='completed' and old.get('mediaKind')=='video' and selection.get('durationMs',0)>5000:
                    command('seek',positionMs=max(0,selection['durationMs']-1800))
                result=wait_for(lambda s:s.get('entryId')==orig and s['status']=='completed',8)
                if result is None: print('Original selection restored, but completion state was not verified.',flush=True)
                else: print('Original selection and completed state restored at '+str(result['positionMs'])+' ms.',flush=True)
            elif old['status'] in ('playing','paused'):
                if old['positionMs']>200:command('seek',positionMs=old['positionMs'])
                if old['status']=='paused':command('pause')
                result=wait_for(lambda s:s.get('entryId')==orig and s['status']==old['status'],6)
                assert result is not None,'Original playback phase could not be verified'
                print('Original playback phase restored: '+result['status']+' at '+str(result['positionMs'])+' ms (before '+str(old['positionMs'])+' ms).',flush=True)
            elif old['status']=='stopped':
                command('stop')
                assert wait_for(lambda s:s['status']=='stopped') is not None
                print('Stop restored.',flush=True)
        else:
            print('Original selected item/phase already matches; no playback action required.',flush=True)
        final_inv,_=inventory()
        assert final_inv==saved,'Inventory/queue/settings changed during test'
finally:
    request('DELETE','session',204)
