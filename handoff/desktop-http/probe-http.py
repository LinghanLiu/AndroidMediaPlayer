
from pathlib import Path
from PIL import Image
from urllib.request import build_opener,ProxyHandler,HTTPCookieProcessor,Request
from urllib.error import HTTPError
import http.cookiejar,json,socket,subprocess,sys
out=Path(__file__).parent
fixtures=out.parent/'synthetic-long-png'
asset_dir=Path(sys.argv[3])
narrow=fixtures/'06-area-8192x2049.png'
Image.new('RGB',(8192,2049),(32,44,55)).save(narrow)
with Image.open(narrow) as im: assert im.size==(8192,2049);im.verify()
with socket.socket() as sock:
    sock.bind(('127.0.0.1',0))
    port=sock.getsockname()[1]
base=f'http://127.0.0.1:{port}'
jar=http.cookiejar.CookieJar()
op=build_opener(ProxyHandler({}),HTTPCookieProcessor(jar))
proc=subprocess.Popen([sys.argv[1],'-Djava.awt.headless=true','-cp',sys.argv[2],'amp.http.C14HttpFixture',
    str(out/'fixture-store'),str(port),str(asset_dir)],stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
def req(verb,rel,code,b=None,headers=None):
    h={'Origin':base,**(headers or {})}
    if isinstance(b,dict):
        b=json.dumps(b).encode()
        h['Content-Type']='application/json'
    try: r=op.open(Request(base+rel,b,h,method=verb),timeout=8)
    except HTTPError as er:r=er
    with r:
        data=r.read()
        assert r.code==code,(rel,r.code,code,data[:200])
        return json.loads(data) if data else None,r.headers.get('ETag')
def upload(name,status,filename=None):
    buf=(fixtures/name).read_bytes()
    data,_=req('POST','/api/v1/media/uploads',status,buf,{'X-Filename':filename or name,'Content-Type':'application/octet-stream'})
    if status==201:
        assert data['mediaKind']=='image' and data['size']==len(buf)
    return data
try:
    assert proc.stdout.readline().strip()==b'READY','Local server did not start'
    app='/api/v1'
    req('GET',app+'/state',401)
    cred=''.join(map(chr,(97,100,109,105,110)))
    req('POST',app+'/session',200,{'username':cred,'password':cred})
    prior,tag=req('GET',app+'/playlist',200)
    prior_set,tag_set=req('GET',app+'/player-settings',200)
    before,_=req('GET',app+'/media',200)
    vol,_=req('GET',app+'/storage',200)
    e=upload('01-superlong-2790x14834.png',422)['error']
    assert e['code']=='image_dimensions_exceeded' and '2790 × 14834' in e['message'] and '8192' in e['message'] and '16777216' in e['message'] and '均超限' in e['message']
    print('Valid 2790x14834 width/height+area oversized: 422 '+json.dumps(e,ensure_ascii=False))
    e=upload('02-truncated-valid-dimensions.png',415)['error']
    assert e['code']=='invalid_image' and '无法解码' in e['message']
    print('Under-limit truncated PNG: 415 '+json.dumps(e,ensure_ascii=False))
    item=upload('03-reduced-1500x7975.png',201)
    print('Valid reduced 1500x7975 PNG: 201 accepted by real desktop sampled decoder and store')
    e=upload('06-area-8192x2049.png',422)['error']
    assert e['code']=='image_dimensions_exceeded' and '8192 × 2049' in e['message'] and '总像素超限' in e['message'] and '均超限' not in e['message']
    print('Valid 8192x2049, one side allowed but area too big: 422 area-only text')
    e=upload('05-overlong-corrupt-crc.png',415)['error']
    assert e['code']=='invalid_image' and '无法解码' in e['message']
    print('Oversized header with failed IHDR checksum: 415 corrupt, not trustworthy dimensions')
    e=upload('02-truncated-valid-dimensions.png',415,'mismatch.jpg')['error']
    assert e['code']=='invalid_image'
    assert req('GET',app+'/playlist',200)==(prior,tag)
    assert req('GET',app+'/player-settings',200)==(prior_set,tag_set)
    media,_=req('GET',app+'/media',200); assert len(media['items'])==len(before['items'])+1
    used,_=req('GET',app+'/storage',200);assert used['mediaUsedBytes']==vol['mediaUsedBytes']+item['size']
    req('DELETE',app+'/media/'+item['id'],204)
    assert req('GET',app+'/media',200)[0]==before
    req('DELETE',app+'/session',204)
    req('GET',app+'/state',401)
    print('Playlist/settings ETag+values unchanged, one accepted-only media entry, correct capacity delta, test asset deleted, revoked session denied.')
finally:
    proc.stdin.write(b'x');proc.stdin.flush()
    trailing,_=proc.communicate(timeout=6)
    print(trailing.decode('utf-8',errors='replace').strip())
assert b'decodes: 1' in trailing, 'an oversized/corrupt file reached a decoder or accepted media not actually decoded'
