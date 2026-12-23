"""Actual Edge and shipped assets; device HTTP statuses are simulated in a loopback fixture."""
import json
import os
import shutil
import time
from contextlib import contextmanager
from pathlib import Path
import subprocess
from tempfile import gettempdir, mkdtemp
from threading import Thread
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ASSETS = Path(__file__).resolve().parents[1] / "app/src/main/assets"
BROWSER = Path(os.environ.get("ProgramFiles(x86)", r"C:\Program Files (x86)")) / "Microsoft/Edge/Application/msedge.exe"
TEST = r"""
(async () => {
  const q=id=>document.getElementById(id);
  const check=(v,why)=>{if(!v)throw new Error(why);};
  const until=async(test,why)=> {
    for(let i=0;i<120;i++) { if (test()) return; await new Promise(r=>setTimeout(r,35)); }
    throw new Error(why);
  };
  try{
    await until(()=>q('authMessage').textContent.length>0,'initial anonymous state');
    q('username').value='browser-lab';
    q('password').value='browser-lab-password';
    q('auth').requestSubmit();
    await until(()=>q('online').textContent==='管理在线，播放暂不可用','headless status must be clear');
    await until(()=>!q('controlMode').disabled&&q('controlItems').querySelector('button[data-row-action="play"]'),'real playlist and settings UI were not usable');
    const transport=q('transport');
    for(const button of transport.querySelectorAll('button')){
      if(button.id==='reloadControl')check(!button.disabled,'refresh must remain available');
      else check(button.disabled,'play button or blank was not disabled while headless: '+button.id);
    }
    check(q('controlItems').querySelector('button[data-row-action="play"]').disabled,'row play enabled headless');
    check(q('previewEnabled').disabled,'preview was usable without screen');
    q('controlMode').value='single';q('controlMode').dispatchEvent(new Event('change',{bubbles:true}));
    q('saveSettings').click();
    await until(()=>q('settingsMessage').textContent.length>0,'headless player settings not independently saved');
    await fetch('/api/v1/renderer-fixture',{method:'POST',credentials:'same-origin'});
    q('reloadControl').click();
    await until(()=>q('online').textContent==='设备在线'&&!q('controlItems').querySelector('button[data-row-action="play"]').disabled,
      'display attachment did not restore current controls');
    await fetch('/api/v1/renderer-fixture',{method:'DELETE',credentials:'same-origin'});
    q('reloadControl').click();
    await until(()=>q('online').textContent==='管理在线，播放暂不可用'&&q('controlItems').querySelector('button[data-row-action="play"]').disabled,
      'display detachment did not disable controls again');
    document.body.dataset.idleSessionTest='pass';
  } catch(e) {
    document.body.dataset.idleSessionTest='fail';
    document.body.dataset.idleSessionReason=e.message;
  }
})();
"""
EVENTS = []
class Handler(BaseHTTPRequestHandler):
    live = False
    renderer = False
    mode = "list"

    def log_message(self, *args):
        pass

    def send(self, status, body=b"", mime="application/json", headers=None):
        self.send_response(status)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(body)))
        for key, value in (headers or {}).items():
            self.send_header(key, value)
        self.end_headers()
        self.wfile.write(body)

    def value(self, status, value, headers=None):
        self.send(status, json.dumps(value).encode(), headers=headers)

    def page(self, asset):
        source = (ASSETS / asset).read_text(encoding="utf-8")
        self.send(200, source.replace("</body>",'<script defer src="/browser-test.js"></script></body>').encode(), "text/html; charset=utf-8")

    def api(self):
        route = self.path
        authenticated = type(self).live and self.headers.get("Cookie") == "lab-session=synthetic"
        EVENTS.append((self.command, route, authenticated))
        if route == "/api/v1/session":
            if self.command == "POST":
                identity = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                if identity.get("password")=="first-error":
                    self.value(403,{"error":{"code":"origin_denied"}}); return
                if identity != {"username":"browser-lab","password":"browser-lab-password"}:
                    self.value(401,{"error":{"code":"invalid_credentials"}}); return
                type(self).live=True
                self.value(200,{"authenticated":True},{"Set-Cookie":"lab-session=synthetic; Path=/api/v1; HttpOnly; SameSite=Strict"})
                return
            if self.command == "DELETE" and authenticated:
                type(self).live=False
                self.send(204,headers={"Set-Cookie":"lab-session=; Path=/api/v1; Max-Age=0"})
                return
        if not authenticated:
            self.value(401,{"error":{"message":"sign in"}}); return
        if route == "/api/v1/session/activity":
            if self.command == "POST": self.send(204); return
            self.send(405); return
        if route == "/api/v1/renderer-fixture":
            type(self).renderer=self.command=="POST"
            self.send(204); return
        if route == "/api/v1/state":
            field="idle" if type(self).renderer else "display_unavailable"
            self.value(200,{"status":field,"entryId":None,"positionMs":0,"durationMs":0,"volume":70,"stateSeq":1,"playlistRevision":1,"repeatMode":type(self).mode}); return
        if route == "/api/v1/player-settings":
            if self.command=="PUT":
                payload=json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                type(self).mode=payload["repeatMode"]
            self.value(200,{"repeatMode":type(self).mode,"customNext":{},"imageDurationMs":5000,"displayMode":"source","transitionDurationMs":1000},{"ETag":'"1"'}); return
        self.value(200,{"items":[{"entryId":"fixture-video","mediaId":"fixture-media","name":"Fixture video","mediaKind":"video"}]},{"ETag":'"1"'})

    def do_GET(self):
        if self.path in ("/","/playlist","/library"):
            self.page(self.path.removeprefix("/")+".html" if self.path != "/" else "index.html"); return
        if self.path == "/browser-test.js":
            self.send(200,TEST.encode(),"application/javascript; charset=utf-8"); return
        if self.path in ("/assets/control.js","/assets/control.css"):
            asset=(ASSETS/self.path.rsplit("/",1)[1])
            self.send(200,asset.read_bytes(),("application/javascript" if asset.suffix==".js" else "text/css")+"; charset=utf-8"); return
        if self.path.startswith("/api/v1/"):
            self.api(); return
        self.send(404)

    def do_PUT(self): self.api()
    def do_POST(self): self.api()
    def do_DELETE(self): self.api()

@contextmanager
def isolated_profile():
    root=Path(gettempdir()).resolve()
    profile=Path(mkdtemp(prefix="amp-edge-headless-web-",dir=root)).resolve()
    if profile.parent != root or not profile.name.startswith("amp-edge-headless-web-"):
        raise RuntimeError("Unexpected isolated profile")
    try:
        yield profile
    finally:
        for attempt in range(40):
            try:
                shutil.rmtree(profile)
                break
            except FileNotFoundError:
                if not profile.exists(): break
                if attempt == 39: raise
            except OSError:
                if attempt == 39: raise
            time.sleep(0.25)

def main():
    with ThreadingHTTPServer(("127.0.0.1",0),Handler) as server, isolated_profile() as profile:
        Thread(target=server.serve_forever,daemon=True).start()
        url=f"http://127.0.0.1:{server.server_port}/"
        edge=subprocess.Popen([str(BROWSER),"--headless=new","--disable-gpu","--disable-background-networking",
            "--no-first-run","--no-default-browser-check",f"--user-data-dir={profile}","--remote-debugging-port=0",
            url],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,creationflags=subprocess.CREATE_NO_WINDOW)
        try:
            result=subprocess.run(["node",str(Path(__file__).with_name("BootWebEdge.cjs")),
                str(Path(profile)/"DevToolsActivePort"),url],capture_output=True,timeout=40,creationflags=subprocess.CREATE_NO_WINDOW)
        finally:
            server.shutdown()
            try: edge.wait(timeout=5)
            except subprocess.TimeoutExpired: edge.terminate(); edge.wait(timeout=3)
        if result.returncode:
            raise AssertionError((result.stderr or result.stdout).decode(errors="replace"))
        assert EVENTS.count(("POST","/api/v1/session",False)) == 1, EVENTS
        assert EVENTS.count(("PUT","/api/v1/player-settings",True)) == 1, EVENTS
        assert not any(path=="/api/v1/playback" for _,path,_ in EVENTS), EVENTS
        print("Edge passed: headless shows management online, preserves settings writes, blocks transport/preview, and enables then disables controls as the display attaches and detaches.")

if __name__ == "__main__":
    main()
