"""Actual Edge and shipped control assets; only device HTTP replies are simulated."""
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
    for(let i=0;i<110;i++) { if (test()) return; await new Promise(r=>setTimeout(r,35)); }
    throw new Error(why);
  };
  const login=(user,pw)=>{q('username').value=user;q('password').value=pw;q('auth').requestSubmit();};
  try {
    await until(()=>q('authMessage').textContent.length>0,'initial anonymous state');
    login('browser-lab','first-error');
    await until(()=>q('authMessage').textContent.includes('此连接无法登录'),'403 must not look like invalid credentials');
    check(q('username').value==='browser-lab' && q('password').value==='','access failure must preserve username but clear password');
    login('browser-lab','wrong-password');
    await until(()=>q('authMessage').textContent.includes('用户名或密码不正确'),'401 invalid credentials message');
    check(q('username').value==='browser-lab' && q('password').value==='','invalid credentials must preserve username but clear password');
    login('browser-lab','browser-lab-password');
    await until(()=>!q('control').hidden,'ordinary login did not open control');
    await new Promise(r=>setTimeout(r,1700));
    document.dispatchEvent(new PointerEvent('pointerdown',{bubbles:true}));
    const activityButton = document.createElement('button');
    activityButton.id='activityFixture';
    activityButton.type='button';
    activityButton.textContent='Fixture activity';
    activityButton.style.cssText='position:fixed;left:20px;bottom:20px';
    activityButton.onclick=()=>{document.body.dataset.fixtureClicks=String(1+Number(document.body.dataset.fixtureClicks||0));};
    document.body.append(activityButton);
    document.body.dataset.idleSessionTest='ready';
    await until(()=>document.body.dataset.fixtureClicks==='2','trusted pointer clicks were not delivered');
    await new Promise(r=>setTimeout(r,500));
    q('logout').click();
    await until(()=>!q('auth').hidden&&q('control').hidden,'sign-out did not hide controls');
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
        if route == "/api/v1/state":
            self.value(200,{"status":"paused","entryId":None,"positionMs":0,"durationMs":0,"volume":70,"stateSeq":1,"playlistRevision":1,"repeatMode":"list"}); return
        self.value(200,{"items":[]},{"ETag":'"fixture"'})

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

    def do_POST(self): self.api()
    def do_DELETE(self): self.api()

@contextmanager
def isolated_profile():
    root=Path(gettempdir()).resolve()
    profile=Path(mkdtemp(prefix="amp-edge-idle-session-",dir=root)).resolve()
    if profile.parent != root or not profile.name.startswith("amp-edge-idle-session-"):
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
            result=subprocess.run(["node",str(Path(__file__).with_name("SessionIdleEdge.cjs")),
                str(Path(profile)/"DevToolsActivePort"),url],capture_output=True,timeout=40,creationflags=subprocess.CREATE_NO_WINDOW)
        finally:
            server.shutdown()
            try: edge.wait(timeout=5)
            except subprocess.TimeoutExpired: edge.terminate(); edge.wait(timeout=3)
        if result.returncode:
            raise AssertionError((result.stderr or result.stdout).decode(errors="replace"))
        assert EVENTS.count(("POST","/api/v1/session",False)) == 3, EVENTS
        assert EVENTS.count(("POST","/api/v1/session/activity",True)) == 1, EVENTS
        assert not any(path=="/api/v1/session/activity" and not authorized for _,path,authorized in EVENTS), EVENTS
        assert EVENTS.count(("DELETE","/api/v1/session",True)) == 1, EVENTS
        print("Edge passed: 403 distinct from invalid login; username kept and password cleared; two trusted clicks renew once; synthetic input and polling do not renew.")

if __name__ == "__main__":
    main()

