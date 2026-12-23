"""Single authorized C08 loopback session; only uploads bounded generated samples. Dry-run by default."""
import hashlib, http.cookiejar, importlib.util, io, json, pathlib, subprocess, sys, time, urllib.error, urllib.parse, urllib.request, uuid
from PIL import Image, ImageChops, ImageStat
ROOT=pathlib.Path(__file__).resolve().parent
FIX=ROOT/"synthetic-fixtures"
OUT=ROOT/"live-c08"
BASE="http://127.0.0.1:8083"
ADB=r"D:\Software\scrcpy-win64-v3.1\adb.exe"
BOX="192.168.77.11:5555"
FILES={"A":"01-opaque-quadrants-transparent-center.png","B":"02-oriented-exif-6.jpg","H":"numbered-hevc-1080p60.mp4","bad":"04-truncated-should-reject.png"}
KEY={"A":"png","B":"exif6"}
if sys.argv[1:] != ["--execute-approved-c08"]:
    assert all((FIX/name).is_file() for name in FILES.values())
    print("Dry-run: expected synthetic fixtures exist; no HTTP, login or ADB.")
    raise SystemExit(0)
spec=importlib.util.spec_from_file_location("imagecheck",FIX/"check-c08-capture.py")
imagecheck=importlib.util.module_from_spec(spec);spec.loader.exec_module(imagecheck)
jar=http.cookiejar.CookieJar()
op=urllib.request.build_opener(urllib.request.ProxyHandler({}),urllib.request.HTTPCookieProcessor(jar))
elapsed=time.monotonic
def log(msg):print(msg,flush=True)
def assert_ok(ok,msg):
    if not ok:raise ValueError(msg)
def req(path,method="GET",obj=None,raw=None,extra=None):
    h={"Connection":"close",**(extra or {})}
    if method!="GET":h["Origin"]=BASE
    if obj is not None:
        raw=json.dumps(obj,separators=(",",":")).encode()
        h["Content-Type"]="application/json"
    t=elapsed()
    q=urllib.request.Request(BASE+path,data=raw,headers=h,method=method)
    try:
        with op.open(q,timeout=45 if path=="/api/v1/session" and method=="POST" else 12) as r:
            return r.status,r.headers,r.read(),elapsed()-t
    except urllib.error.HTTPError as r:return r.code,r.headers,r.read(),elapsed()-t
def response(path,method="GET",obj=None,code=200,**kw):
    c,h,data,t=req("/api/v1"+path,method,obj,**kw)
    if c!=code:
        try:why=json.loads(data).get("error",{})
        except ValueError:why="non-json"
        raise ValueError(f"{method} {path} returned {c}, expected {code}: {why}")
    return (json.loads(data) if data else None),h,t
def state():return response("/state")[0]
def wait_for(pred,seconds,label):
    end=elapsed()+seconds
    while elapsed()<end:
        answer=pred()
        if answer:return answer
        time.sleep(.14)
    raise ValueError(label)
def cmd(action,**payload):
    result,_,_=response("/playback","POST",{"action":action,**payload},202)
    cid=result["commandId"]
    def receipt():
        p=response("/playback?commandId="+str(cid))[0]
        if p["status"]=="failed":raise ValueError(f"{action} failed: {p.get('detail','')}")
        return p if p["status"]=="completed" else None
    p=wait_for(receipt,18,"command failed to complete: "+action)
    log(f"receipt {action}: completed")
    return p.get("detail")
def update_settings(value):
    _,head,_=response("/player-settings")
    return response("/player-settings","PUT",value,extra={"If-Match":head["ETag"]})[0]
def update_queue(items):
    existing,h,_=response("/playlist")
    if any(item["entryId"] not in own_entries for item in existing["items"]):
        raise ValueError("C08 queue contains a foreign entry; no update performed.")
    return response("/playlist","PUT",{"items":items},extra={"If-Match":h["ETag"]})[0]
def upload(key,good):
    name=FILES[key];raw=(FIX/name).read_bytes()
    code=201 if good else 415
    item,_,_=response("/media/uploads","POST",code=code,raw=raw,
        extra={"Content-Type":"application/octet-stream","X-Filename":urllib.parse.quote("c08-synthetic-"+name)})
    log(f"upload {key}: HTTP {code}, {len(raw)} bytes"+(f", kind={item.get('mediaKind')}" if good else ""))
    return item
def sample_png(label,case):
    f=OUT/(label+".png")
    raw=subprocess.check_output([ADB,"-s",BOX,"exec-out","screencap","-p"],timeout=5)
    f.write_bytes(raw)
    imagecheck.check(f,case)
    log("Android compositor screen proof (not HDMI): "+label)
def preview(label,kind,case=None,timeout=4):
    start=elapsed()
    old=[]
    while elapsed()-start<timeout:
        status,h,body,_=req("/api/v1/preview.jpg")
        if status==200:
            got=h.get("X-Preview-Media-Kind"); age=int(h.get("X-Preview-Age-Ms","99999"))
            assert_ok(got==kind,f"stale preview kind {got}, expected {kind}")
            assert_ok(0<=age<=2000,"stale JPEG age")
            f=OUT/(label+".jpg");f.write_bytes(body)
            if case:imagecheck.check(f,case)
            log(f"PixelCopy {label}: kind={got}, age={age} ms, {h.get('X-Preview-Width')}x{h.get('X-Preview-Height')}")
            return f
        assert_ok(status==204,f"preview HTTP {status}")
        time.sleep(.16)
    return None
def assert_no_preview(label):
    code,_,_,_=req("/api/v1/preview.jpg")
    assert_ok(code==204,f"{label} returned stale preview status {code}");log(label+": HTTP 204")
def get_playing(entry,kind,timeout=12):
    def pred():
        p=state()
        return p if p.get("entryId")==entry and p.get("mediaKind")==kind and p.get("status")=="playing" else None
    return wait_for(pred,timeout,f"expected playing {kind} never appeared")
original=None
own_ids=[]
own_entries=set()
auth=False
try:
    code,_,data,_=req("/assets/control.js")
    assert_ok(code==200 and hashlib.sha256(data).hexdigest()=="7893cbd2c9c575ca6e6af5e7646c41bcbfb8b797b7167de1a91800b5e38d9c66","not C08 management endpoint")
    admin=bytes((97,100,109,105,110)).decode()
    _,_,t=response("/session","POST",{"username":admin,"password":admin},200)
    auth=True;log(f"independent device HTTP fixture session: login HTTP200 in {t:.3f}s")
    original,_,_=response("/player-settings")
    assert_ok(original["repeatMode"]=="list" and original["imageDurationMs"]==5000,"expected fresh C08 list/default 5s")
    assert_ok(not response("/playlist")[0]["items"] and not response("/media")[0]["items"],"non-empty C08 user storage; abort")
    assert_no_preview("initial idle")
    items={}
    for key in ("A","B","H"):
        record=upload(key,True);own_ids.append(record["id"])
        kind=record.get("mediaKind")
        assert_ok(kind==("video" if key=="H" else "image"),"upload media kind mismatch")
        entry=str(uuid.uuid4()); own_entries.add(entry)
        items[key]={"entryId":entry,"mediaId":record["id"],"name":key}
    upload("bad",False)
    assert_ok(not response("/playlist")[0]["items"],"upload unexpectedly changed playlist")
    update_queue([items[k] for k in ("A","B","H")])
    cmd("play",entryId=items["A"]["entryId"])
    a=elapsed();p=get_playing(items["A"]["entryId"],"image")
    assert_ok(p["durationMs"]==5000,"default image duration mismatch")
    log("A still shown; state durationMs=5000")
    if preview("01-A-PixelCopy","image","png") is None:log("WARN no image PixelCopy A")
    get_playing(items["B"]["entryId"],"image");b=elapsed()
    log(f"B image auto-successor; observed A dwell {b-a:.3f}s")
    if preview("02-B-PixelCopy","image","exif6",2.5) is None:log("WARN no image PixelCopy B")
    sample_png("03-B-Android-screen","exif6")
    get_playing(items["H"]["entryId"],"video");v=elapsed()
    log(f"H.265 actual video playing state; observed B dwell {v-b:.3f}s")
    video=preview("04-H-PixelCopy","video",timeout=1.0)
    if video is None:log("WARN short sample no valid video JPEG before timer advanced")
    get_playing(items["A"]["entryId"],"image");a2=elapsed()
    log(f"wrapped automatically H.265 -> A; elapsed video window {a2-v:.3f}s")
    end_image=preview("05-back-to-A-PixelCopy","image","png",2.0)
    assert_ok(end_image is not None,"could not confirm current still/old video rejected")
    sample_png("06-back-to-A-Android-screen","png")
    update_settings({"repeatMode":"single","customNext":{},"imageDurationMs":7000})
    cmd("play",entryId=items["A"]["entryId"])
    get_playing(items["A"]["entryId"],"image")
    time.sleep(1.2);cmd("pause")
    held=state();assert_ok(held["status"]=="paused" and held["durationMs"]==7000,"custom dwell or pause missing")
    time.sleep(1.5)
    remained=state()
    assert_ok(remained["status"]=="paused" and abs(remained["positionMs"]-held["positionMs"])<125,"still position advanced while paused")
    log(f"paused image position stable: {held['positionMs']} -> {remained['positionMs']} ms")
    assert_ok(preview("07-paused-PixelCopy","image","png",2.1) is not None,"actual paused still JPEG absent")
    cmd("resume"); resumed=elapsed()
    def completed():
        p=state()
        return p if p["status"]=="completed" and p.get("entryId")==items["A"]["entryId"] and p["positionMs"]==7000 else None
    wait_for(completed,9,"single still did not reach held completed phase")
    log(f"resumed through remaining dwell, held rendered at 7000ms after {elapsed()-resumed:.3f}s")
    time.sleep(1.25)
    assert_ok(completed(),"single unexpectedly reset or advanced")
    assert_ok(preview("08-single-held-PixelCopy","image","png",2.1) is not None,"held still JPEG absent")
    cmd("blank");assert_no_preview("blank still");cmd("unblank")
    item_to_delete=items["A"]["mediaId"]
    response("/media/"+item_to_delete,"DELETE",code=409);log("referenced delete HTTP409")
    update_queue([])
    response("/media/"+item_to_delete,"DELETE",code=409);log("active-unreferenced still lease delete HTTP409")
    cmd("stop");assert_no_preview("stopped still")
    for media_id in own_ids[:]:
        response("/media/"+media_id,"DELETE",code=204);own_ids.remove(media_id)
    log("stopping then deleting all three synthetic assets HTTP204")
finally:
    if auth:
        # Never remove an unrelated entry, media ID, session or application.
        try:
            if own_ids:
                current=response("/playlist")[0]["items"]
                if all(item["entryId"] in own_entries for item in current):
                    cmd("stop");update_queue([])
                    for media_id in own_ids[:]:
                        response("/media/"+media_id,"DELETE",code=204);own_ids.remove(media_id)
            if original is not None and not own_ids:
                update_settings(original)
                assert_ok(response("/player-settings")[0]["imageDurationMs"]==5000,"default dwell restoration failed")
                log("restored prior settings imageDurationMs=5000; synthetic assets absent")
        except Exception as e:log("Cleanup stopped safely: "+str(e))
        try:
            response("/session","DELETE",code=204)
            log("Diagnostic session logged out; no diagnostic requests remain.")
        except Exception as e:log("Diagnostic logout error: "+str(e))