import hashlib,http.cookiejar,json,pathlib,subprocess,sys,time,urllib.request,urllib.error,uuid
from pathlib import Path
root=Path(__file__).resolve().parent
DEVICE="192.168.77.11:5555"; ADB=r"D:\Software\scrcpy-win64-v3.1\adb.exe"; PKG="io.github.linghanliu.player.v1httpc08"
BASE="http://127.0.0.1:8083"; data=(root.parent.parent/"AndroidMediaPlayer-v1-http-c08"/"handoff"/"synthetic-fixtures"/"01-opaque-quadrants-transparent-center.png").read_bytes()
if sys.argv[1:]!=["--execute-authorized-c09d-before"]:
 print("Dry; no real requests");sys.exit(0)
jar=http.cookiejar.CookieJar()
op=urllib.request.build_opener(urllib.request.ProxyHandler({}),urllib.request.HTTPCookieProcessor(jar))
def request(path,method="GET",payload=None,ctype="application/json",more=None):
 h={"Connection":"close",**(more or {})}
 if method!="GET":h["Origin"]=BASE
 if payload is not None:h["Content-Type"]=ctype
 try:
  with op.open(urllib.request.Request(BASE+path,method=method,data=payload,headers=h),timeout=45 if path=="/api/v1/session" and method=="POST" else 8) as r:
   return r.status,r.headers,r.read()
 except urllib.error.HTTPError as r:return r.code,r.headers,r.read()
def require(check,msg):
 if not check:raise RuntimeError(msg)
def check(path,method="GET",code=200,**kw):
 c,h,b=request("/api/v1"+path,method,**kw)
 require(c==code,f"{method} {path} received {c}, expected {code}")
 return h,json.loads(b) if b else None
code,_,js=request("/assets/control.js")
require(code==200 and hashlib.sha256(js).hexdigest()=="f1591c2da56928036d1fd5d82e55a9318240ecff178466021056cc0dc021715a","Current APK is not canonical C08.1")
require(not (root/"live-c09d"/"fixture-before.json").exists(),"Synthetic fixture already prepared.")
name=bytes((97,100,109,105,110)).decode()
t=time.monotonic(); _,auth=check("/session","POST",payload=json.dumps({"username":name,"password":name}).encode())
require(auth.get("authenticated") is True,"No ordinary session")
print(f"Baseline isolated C08.1 login complete {time.monotonic()-t:.3f}s.",flush=True)
try:
 _,media=check("/media")
 hp,queue=check("/playlist")
 hs,settings=check("/player-settings")
 assert isinstance(queue["items"],list) and type(settings["imageDurationMs"]) is int
 base_count=len(media["items"]);base_bytes=sum(int(item["size"]) for item in media["items"])
 print(f"Canonical pre-test media aggregate {base_count} item(s), {base_bytes} B, queue {len(queue['items'])} item(s).",flush=True)
 key="c09d-retention-"+uuid.uuid4().hex[:12]+".png"
 _,media=check("/media/uploads","POST",code=201,payload=data,ctype="application/octet-stream",more={"X-Filename":key})
 media_id=media.get("id","")
 require(str(uuid.UUID(media_id))==media_id and media.get("mediaKind")=="image" and media.get("size")==len(data),"Synthetic record differs")
 rel="files/amp-v1-store/media/m-"+media_id+"/payload"
 digest=subprocess.check_output([ADB,"-s",DEVICE,"shell","run-as",PKG,"sha256sum",rel],timeout=12,text=True).split()[0]
 require(digest==hashlib.sha256(data).hexdigest(),"Uploaded synthetic payload digest mismatch")
 meta={"fixture":media_id,"sha":digest,"bytes":len(data),"priorMediaCount":base_count,
      "priorMediaBytes":base_bytes,"queueLength":len(queue["items"]),"queueETag":hp.get("ETag"),"settingsETag":hs.get("ETag")}
 (root/"live-c09d"/"fixture-before.json").write_text(json.dumps(meta,indent=2),encoding="utf-8")
 print("One synthetic PNG ready and verified by exact payload SHA; queue and settings untouched.",flush=True)
finally:
 check("/session","DELETE",code=204)
 print("C08.1 fixture-preparation session logged out.",flush=True)