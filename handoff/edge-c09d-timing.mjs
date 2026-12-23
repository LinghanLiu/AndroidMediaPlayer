import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawn,execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { performance } from 'node:perf_hooks';
import { setTimeout as sleep } from 'node:timers/promises';

if (process.argv[2] !== '--execute-approved-c09d') {
  console.log('Dry-run: no browser, HTTP or auth requests.');
  process.exit(0);
}
const root=fs.realpathSync(path.dirname(fileURLToPath(import.meta.url)));
const profile=fs.mkdtempSync(path.join(root,'edge-c09d-disposable-'));
const base='http://127.0.0.1:8083';
const jsDigest='f49202589aefdab1dddd9934513584bd40e516e50214cb0df65381023368e88c';
const edge='C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe';
let proc, ws;
let next=0;
const pending=new Map(), sent=new Map(), responses=[];
let started=0;
const stamp=()=>((performance.now()-started)/1000).toFixed(3);
function check(ok, message) { if(!ok) throw new Error(message); }
async function until(fn, ms, label) {
  const end=performance.now()+ms;
  do { const value=await fn(); if(value)return value; await sleep(125); } while(performance.now()<end);
  throw new Error(label);
}
function command(method,params={}) {
  const id=++next;
  return new Promise((ok,fail)=>{
    const timer=setTimeout(()=>{pending.delete(id);fail(new Error('Browser command timed out: '+method));},4000);
    pending.set(id,{ok,fail,timer,method});
    ws.send(JSON.stringify({id,method,params}));
  });
}
async function inspect(expression) {
  const reply=await command('Runtime.evaluate',{expression,returnByValue:true,userGesture:true,awaitPromise:true});
  check(!reply.exceptionDetails,'Browser page action failed');
  return reply.result.value;
}
try {
  let meta=await fetch(base+'/assets/control.js',{signal:AbortSignal.timeout(3000),cache:'no-store'});
  check(meta.status===200 && createHash('sha256').update(Buffer.from(await meta.arrayBuffer())).digest('hex')===jsDigest,
    'C09D not live or exact frozen asset SHA differs; no browser login issued');
  console.log('Frozen JS SHA matches on real box.');
  const probe=await fetch(base+'/api/v1/state',{signal:AbortSignal.timeout(3000),cache:'no-store'});
  check(probe.status===401,'Anonymous state unexpectedly not 401');
  proc=spawn(edge,[
    '--headless=new','--remote-debugging-address=127.0.0.1','--remote-debugging-port=0',
    '--disable-background-networking','--disable-component-update','--disable-sync',
    '--window-size=1294,720','--no-first-run','--no-default-browser-check','--no-proxy-server','--user-data-dir='+profile,base+'/'
  ],{windowsHide:true,stdio:'ignore'});
  let dev=null;
  await until(()=>{
    const ed=path.join(profile,'DevToolsActivePort');
    try { if(fs.existsSync(ed)) dev=fs.readFileSync(ed,'utf8').split(/\r?\n/).find(x=>/^\d+$/.test(x)); } catch (e) { if(e.code!=='EBUSY'&&e.code!=='EACCES')throw e; }
    return dev;
  },12000,'Fresh isolated Edge debugging port unavailable');
  const pages=await (await fetch('http://127.0.0.1:'+dev+'/json/list',{signal:AbortSignal.timeout(2500)})).json();
  const page=pages.find(x=>x.type==='page' && x.url.startsWith(base));
  check(page?.webSocketDebuggerUrl?.startsWith('ws://127.0.0.1:'),'Fresh isolated Edge page not available');
  ws=new WebSocket(page.webSocketDebuggerUrl);
  await new Promise((ok,fail)=>{
    const t=setTimeout(()=>fail(new Error('Browser debugger did not connect')),3250);
    ws.addEventListener('open',()=>{clearTimeout(t);ok()},{once:true});
    ws.addEventListener('error',()=>{clearTimeout(t);fail(new Error('Browser debugger connection failed'))},{once:true});
  });
  ws.addEventListener('message',event=>{
    const m=JSON.parse(event.data);
    if(m.id && pending.has(m.id)){
      const waiter=pending.get(m.id); pending.delete(m.id); clearTimeout(waiter.timer);
      if(m.error) waiter.fail(new Error('Browser rejected '+waiter.method)); else waiter.ok(m.result);
    }
    if(m.method==='Network.requestWillBeSent'){
      const {request,requestId}=m.params;
      if(request.url.startsWith(base+'/api/v1/')) sent.set(requestId,{method:request.method,path:new URL(request.url).pathname});
    }
    if(m.method==='Runtime.exceptionThrown'){ console.log('Browser uncaught error: '+(m.params.exceptionDetails?.text||'script error')); }
    if(m.method==='Network.responseReceived'){
      const {requestId,response}=m.params;
      const request=sent.get(requestId);
      if(request) responses.push({...request,id:requestId,status:response.status,t:started?stamp():null,mime:response.mimeType});
    }
  });
  await command('Network.enable');
  await command('Runtime.enable');
  await command('Page.enable');
  await until(()=>inspect("document.readyState==='complete'&&location.origin==='http://127.0.0.1:8083'&&!document.getElementById('auth')?.hidden&&!!document.querySelector('#auth button[type=submit]')"),10000,
    'Real management login UI did not load; no browser login issued');
  console.log('Isolated actual Edge login page is ready.');
  if(process.argv.includes('--page-only')) throw new Error('Page-only probe succeeded; intentionally not sending a login POST.');
  // Fill only the built-in fixture on this newly created profile. No credential or cookie is logged.
  started=performance.now();
  const click=await inspect(`(()=>{const a=String.fromCharCode(97,100,109,105,110);const u=document.getElementById('username'),p=document.getElementById('password'),b=document.querySelector('#auth button[type=submit]'); if(!b || b.disabled || !u || !p)return false; u.value=a;p.value=a;b.click();return true;})()`);
  check(click,'Page did not submit');
  const post=await until(()=>responses.find(r=>r.method==='POST' && r.path==='/api/v1/session'),48500,'No login response reached the actual Edge page within 48.5s');
  console.log('Edge form POST completed: HTTP '+post.status+' after '+post.t+' seconds; exactly one normal POST.');
  check([...sent.values()].filter(r=>r.method==='POST' && r.path==='/api/v1/session').length===1,'Unexpected repeated login request');
  check(post.status===200,'Login did not succeed; no retry was issued');
  try { const b=await command('Network.getResponseBody',{requestId:post.id}); console.log('Login JSON boolean='+ (JSON.parse(b.body).authenticated===true) +', MIME='+post.mime); } catch { console.log('Login response body evidence unavailable.'); }
  await until(()=>inspect("document.getElementById('auth').hidden&&!document.getElementById('logout').hidden&&!document.getElementById('control').hidden"),7000,
   'Success status did not produce an authenticated page').catch(async error=>{ console.log('DOM flags '+JSON.stringify(await inspect((()=>{const v=id=>{const e=document.getElementById(id);return !!e&&!e.hidden};return {path:location.pathname,login:v('auth'),logout:v('logout'),control:v('control'),management:v('playlist'),anon:v('publicShell'),message:document.getElementById('authMessage')?.textContent}})()))); console.log('Protected responses '+JSON.stringify(responses.filter(x=>x.path==='/api/v1/state'||x.path==='/api/v1/playlist').map(x=>[x.path,x.status]))); throw error; });
  const authenticated=await until(()=>responses.find(r=>r.method==='GET' && r.path==='/api/v1/state' && r.status===200),10000,
   'Protected state HTTP 200 not observed in browser');
  console.log('C09D real Windows Edge: signed-in UI visible; protected state HTTP '+authenticated.status+'; '+stamp()+' seconds.');
  const metrics=await inspect(`JSON.stringify({width:window.innerWidth,height:window.innerHeight,controlTop:Math.round(document.getElementById('control').getBoundingClientRect().top)})`);
  console.log('Control layout viewport '+metrics);
  const merged=await inspect("(()=>{const a=document.getElementById('navPlaylist');if(!a)return false;a.click();return true})()");
  check(merged,'Merged playlist/live catalog link not found');
  await until(()=>inspect("location.pathname==='/playlist'&&!document.getElementById('playlist').hidden&&!document.getElementById('mediaLibrary').hidden"),10000,
    'Merged playlist and library were not both visible after authenticated navigation');
  const management=await until(()=>responses.find(r=>r.method==='GET' && r.path==='/api/v1/media' && r.status===200),10000,
    'Merged media read HTTP200 not observed');
  const queue=await until(()=>responses.find(r=>r.method==='GET' && r.path==='/api/v1/playlist' && r.status===200),10000,
    'Merged list read HTTP200 not observed');
  const stateDuring=responses.filter(x=>x.path==='/api/v1/state'&&x.t!==null&&Number(x.t)<Number(post.t));
  console.log('During pending sign-in: '+stateDuring.length+' completed /state reads recorded; authenticated merged media and playlist returned '+management.status+'/'+queue.status+'.');
  console.log('Authenticated merged playlist/catalog rendered in same Edge session.');
  const proofPath=path.join(root,'live-c09d','fixture-before.json');
  if(fs.existsSync(proofPath)){
    const b=JSON.parse(fs.readFileSync(proofPath,'utf8'));
    check(/^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/.test(b.fixture),'Unexpected synthetic record id');
    const key=JSON.stringify(b.fixture);
    const retained=await inspect(`(async()=>{const req=async p=>{const r=await fetch('/api/v1/'+p,{cache:'no-store',credentials:'same-origin'});return {status:r.status,etag:r.headers.get('ETag'),body:await r.json()};}; const [m,q,s]=await Promise.all(['media','playlist','player-settings'].map(req));const x=m.body.items.find(y=>y.id===${key});return {mediaStatus:m.status,playlistStatus:q.status,settingsStatus:s.status,validFixture:!!x&&x.mediaKind==='image',bytes:x?.size||0,mediaCount:m.body.items.length,mediaBytes:m.body.items.reduce((a,y)=>a+y.size,0),queueLength:q.body.items.length,queueETag:q.etag,settingsETag:s.etag};})()`);
    check(retained?.mediaStatus===200 && retained.playlistStatus===200 && retained.settingsStatus===200 &&
       retained.validFixture && retained.bytes===b.bytes && retained.mediaCount===b.priorMediaCount+1 &&
       retained.mediaBytes===b.priorMediaBytes+b.bytes && retained.queueLength===b.queueLength &&
       retained.queueETag===b.queueETag && retained.settingsETag===b.settingsETag,'Prior aggregate, stable synthetic id or revision not retained');
    const rel='files/amp-v1-store/media/m-'+b.fixture+'/payload';
    const digest=execFileSync('D:\\Software\\scrcpy-win64-v3.1\\adb.exe',['-s','192.168.77.11:5555','shell','run-as','io.github.linghanliu.player.v1httpc08','sha256sum',rel],
       {encoding:'utf8',timeout:10000,windowsHide:true}).trim().split(/\s+/)[0];
    check(digest===b.sha,'Synthetic retention byte SHA changed; no cleanup attempted');
    console.log('Same real Edge session verified nonempty canonical retention: stable synthetic ID, bytes '+b.bytes+', matching payload SHA, original queue/settings revisions and other media aggregate.');
    const deleted=await inspect(`(async()=>{const r=await fetch('/api/v1/media/'+${key},{method:'DELETE',credentials:'same-origin'});if(r.status!==204)return false;const m=await (await fetch('/api/v1/media',{cache:'no-store',credentials:'same-origin'})).json();return m.items.length===${b.priorMediaCount} && m.items.reduce((a,y)=>a+y.size,0)===${b.priorMediaBytes} && !m.items.some(x=>x.id===${key});})()`);
    check(deleted,'Synthetic cleanup failed or other media aggregate changed');
    console.log('Removed only the one synthetic upload; original media aggregate restored.');
  }
  await inspect("document.getElementById('logout').click()");
  await until(()=>responses.some(r=>r.method==='DELETE' && r.path==='/api/v1/session' && r.status===204),10000,
   'Disposable browser session did not log out');
  await until(()=>inspect("!document.getElementById('auth').hidden&&document.getElementById('logout').hidden"),5000,
    'Logout response did not restore the anonymous UI');
  console.log('Dedicated browser logout HTTP 204, UI signed out; no user browser state touched.');
} catch (e) { console.error('C09D Edge check stopped: '+e.message); process.exitCode=1; }
finally {
  if (ws?.readyState===WebSocket.OPEN) {
    try { ws.send(JSON.stringify({id:++next,method:'Browser.close'})); await sleep(750); } catch {}
    ws.close();
  }
  if (proc && proc.exitCode===null && proc.signalCode===null) proc.kill();
  await sleep(600);
  const real=fs.realpathSync(profile);
  if(path.dirname(real)===root && path.basename(real).startsWith('edge-c09d-disposable-')) {
    try {fs.rmSync(real,{recursive:true,force:false,maxRetries:5,retryDelay:200});}
    catch {console.error('Disposable browser profile still locked; no external or existing profile was removed.');}
  }
}