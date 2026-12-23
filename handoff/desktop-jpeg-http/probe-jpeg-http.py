
from pathlib import Path
from urllib.request import build_opener,ProxyHandler,HTTPCookieProcessor,Request
from urllib.error import HTTPError
import http.cookiejar,json,socket,subprocess,sys,hashlib
out=Path(__file__).parent
fixtures=out.parent/'synthetic-jpeg'
assets=Path(sys.argv[3])
with socket.socket() as s:
    s.bind(('127.0.0.1',0));port=s.getsockname()[1]
base=f'http://127.0.0.1:{port}'
jar=http.cookiejar.CookieJar()
op=build_opener(ProxyHandler({}),HTTPCookieProcessor(jar))
store=out/'fixture-store-grammar'
proc=subprocess.Popen([sys.argv[1],'-Djava.awt.headless=true','-cp',sys.argv[2],'amp.http.C15HttpFixture',
    str(store),str(port),str(assets)],stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
def req(verb,rel,code,b=None,headers=None):
    h={'Origin':base,**(headers or {})}
    if isinstance(b,dict): b=json.dumps(b).encode();h['Content-Type']='application/json'
    try:r=op.open(Request(base+rel,b,h,method=verb),timeout=12)
    except HTTPError as er:r=er
    with r:
        data=r.read();assert r.code==code,(rel,r.code,code,data[:150])
        return json.loads(data) if data else None,r.headers.get('ETag')
def upload(source,status,gold=None,tail=0):
    incoming=(fixtures/source).read_bytes()
    out,_=req('POST','/api/v1/media/uploads',status,incoming,{'X-Filename':source,'Content-Type':'application/octet-stream'})
    if status==415:
        assert out['error']['code']=='invalid_image'
        print(f'PASS rejected {source} as 415, no image published.')
        return 0
    canonical=(fixtures/gold).read_bytes() if gold else incoming if tail==0 else incoming[:-tail]
    assert len(incoming)-tail==len(canonical)
    assert out['size']==len(canonical) and out['mediaKind']=='image' and set(out)=={'id','name','size','mediaKind'}
    p=store/'media'/('m-'+out['id'])    
    actual=(p/'payload').read_bytes()
    assert actual==canonical and actual.endswith(b'\xff\xd9')
    actual_digest=hashlib.sha256(actual).digest()
    record=(p/'record').read_bytes()
    # The managed record is a framed payload + digest; it contains the canonical bytes' published hex SHA.
    assert actual_digest.hex().encode() in record[:-32]
    print(f'PASS {source}: wire={len(incoming)} persisted={len(actual)} strip={tail} unchanged canonical pixels/metadata/digest.')
    return len(actual)
try:
    assert proc.stdout.readline().strip()==b'READY','Local server did not start'
    app='/api/v1'
    req('GET',app+'/state',401)
    media,_=req('GET',app+'/media',401)
    word=''.join(map(chr,(97,100,109,105,110)))
    req('POST',app+'/session',200,{'username':word,'password':word})
    old_list=req('GET',app+'/playlist',200)
    old_set=req('GET',app+'/player-settings',200)
    media_init,_=req('GET',app+'/media',200)
    vol,_=req('GET',app+'/storage',200)
    total=upload('01-baseline.jpg',201)
    total+=upload('02-baseline-tail-24.jpg',201,'01-baseline.jpg',24)
    total+=upload('03-baseline-max-tail.jpg',201,'01-baseline.jpg',4096)
    total+=upload('04-progressive.jpg',201)
    total+=upload('05-progressive-tail.jpg',201,'04-progressive.jpg',24)
    for n in ('06-too-much-tail.jpg','07-missing-eoi.jpg','08-fake-eoi-no-real.jpg','10-two-small-jpegs.jpg','11-mpf-index.jpg','12-truncated-marker.jpg','14-bad-tail-extra-soi.jpg','16-frame-count-mismatch.jpg','17-scan-count-mismatch.jpg'):
        upload(n,415)
    total+=upload('09-real-eoi-after-marker-like-data.jpg',201,tail=24)
    if (fixtures/'13-restart.jpg').is_file():total+=upload('13-restart.jpg',201)
    total+=upload('15-gray-tail.jpg',201,tail=24)
    media,_=req('GET',app+'/media',200)
    vol_final,_=req('GET',app+'/storage',200)
    accepted=8 if (fixtures/'13-restart.jpg').is_file() else 7
    assert len(media['items'])-len(media_init['items'])==accepted
    assert vol_final['mediaUsedBytes']-vol['mediaUsedBytes']==total
    assert req('GET',app+'/playlist',200)==old_list
    assert req('GET',app+'/player-settings',200)==old_set
    req('DELETE',app+'/session',204)
    req('GET',app+'/state',401)
    print(f'PASS authenticated real HTTP endpoint, +{accepted} assets with canonical total {total} B; playlist/settings unchanged; own session revoked.')
finally:
    proc.stdin.write(b'x');proc.stdin.flush()
    trailing,_=proc.communicate(timeout=6)
    print(trailing.decode('utf-8',errors='replace').strip())
assert f'decodes: {accepted}'.encode() in trailing
