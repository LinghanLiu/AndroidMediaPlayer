import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { performance } from 'node:perf_hooks';
import { setTimeout as sleep } from 'node:timers/promises';

if (process.argv[2] !== '--execute-approved-c10') {
  console.log('Dry-run: no browser, HTTP or auth requests.');
  process.exit(0);
}
const root=fs.realpathSync(path.dirname(fileURLToPath(import.meta.url)));
const profile=fs.mkdtempSync(path.join(root,'edge-c10-disposable-'));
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
  do { const value=await fn(); if(value)return value; await sleep(35); } while(performance.now()<end);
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
  const reply=await command('Runtime.evaluate',{expression,returnByValue:true,userGesture:true});
  check(!reply.exceptionDetails,'Browser page action failed');
  return reply.result.value;
}
try {
  let meta=await fetch(base+'/assets/control.js',{signal:AbortSignal.timeout(3000),cache:'no-store'});
  check(meta.status===200 && createHash('sha256').update(Buffer.from(await meta.arrayBuffer())).digest('hex')===jsDigest,
    'C10 not live or exact frozen asset SHA differs; no browser login issued');
  console.log('Frozen JS SHA matches on real box.');
  const css=await fetch(base+'/assets/control.css',{signal:AbortSignal.timeout(3000),cache:'no-store'});
  check(css.status===200 && createHash('sha256').update(Buffer.from(await css.arrayBuffer())).digest('hex')==='4aa0cd39f383f5ff750f04e9270db1c618e306e05e618cb85281b266328208d8',
        'Live CSS does not match C10 single-panel; no browser login issued');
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
  const stats=[];
  for(let round=0;round<4;round++){
    const label=round===0?'cold first':'new session '+round;
    const startIndex=responses.length;
    const startSent=[...sent.values()].filter(r=>r.method==='POST' && r.path==='/api/v1/session').length;
    started=performance.now();
    const click=await inspect(`(()=>{const a=String.fromCharCode(97,100,109,105,110);const u=document.getElementById('username'),p=document.getElementById('password'),b=document.querySelector('#auth button[type=submit]');if(!b || b.disabled || !u || !p)return false;u.value=a;p.value=a;b.click();return true;})()`);
    check(click,'Normal form did not submit');
    const post=await until(()=>responses.slice(startIndex).find(r=>r.method==='POST' && r.path==='/api/v1/session'),48500,
      'Normal browser POST did not produce a response');
    check(post.status===200,label+' login HTTP '+post.status+'; no automatic retry');
    check([...sent.values()].filter(r=>r.method==='POST' && r.path==='/api/v1/session').length===startSent+1,'Unexpected duplicate login POST');
    const state=await until(()=>responses.slice(startIndex).find(r=>r.method==='GET' && r.path==='/api/v1/state' && r.status===200),
       6000,'Browser did not reach authenticated state');
    await until(()=>inspect("document.getElementById('auth').hidden&&!document.getElementById('logout').hidden&&!document.getElementById('control').hidden"),
       6000,'Signed-in control not available in the browser');
    const elapsed=Number(stamp());
    stats.push(elapsed);
    console.log(label+': browserPOST200 '+post.t+'s, authorized state200 '+state.t+'s, signed-in controls visible '+elapsed.toFixed(3)+'s.');
    if(round===0){
      console.log('Actual C10 single-panel viewport/layout '+JSON.stringify(await inspect("({width:innerWidth,height:innerHeight,controlTop:Math.round(document.getElementById('control').getBoundingClientRect().top)})")));
      const nav=await inspect("(()=>{const a=document.getElementById('navPlaylist');if(!a)return false;a.click();return true})()");
      check(nav,'Authenticated combined management navigation unavailable');
      await until(()=>inspect("location.pathname==='/playlist'&&!document.getElementById('playlist').hidden&&!document.getElementById('mediaLibrary').hidden"),
        8000,'Authenticated combined queue/catalog did not become visible');
      const m=await until(()=>responses.slice(startIndex).find(r=>r.method==='GET' && r.path==='/api/v1/media' && r.status===200),8000,'No protected media response');
      const q=await until(()=>responses.slice(startIndex).find(r=>r.method==='GET' && r.path==='/api/v1/playlist' && r.status===200),8000,'No protected playlist response');
      console.log('Visible C10 combined page, protected media/playlist '+m.status+'/'+q.status+'.');
    }
    const logoutIndex=responses.length;
    await inspect("document.getElementById('logout').click()");
    await until(()=>responses.slice(logoutIndex).some(r=>r.method==='DELETE' && r.path==='/api/v1/session' && r.status===204),5000,
      'Previous diagnostic browser session did not log out');
    await until(()=>inspect("!document.getElementById('auth').hidden&&document.getElementById('logout').hidden"),5000,
      'Previous session did not return to login UI');
    if(round===0){
      const returnHome=await inspect("(()=>{const a=document.getElementById('navControl');if(!a)return false;a.click();return true})()");
      check(returnHome && await until(()=>inspect("location.pathname==='/'&&!document.getElementById('auth').hidden"),6000,'Could not return to signed-out homepage'), 'Normal navigation blocked');
    }
    if(elapsed>3.0) {
      console.log('Stopping further sign-ins because this process may have fallen back to the slower original verification path.');
      break;
    }
  }
  console.log('Diagnostic sessions logged out; no browser user session touched.');
  check(stats.length===4 && stats.every(v=>v<1.0), 'Not all four independently issued browser sign-ins met <1s.');
  console.log('PASS four real browser logins from submit to authorized usable UI <1s.');
} catch (e) { console.error('C10 Edge check stopped: '+e.message); process.exitCode=1; }
finally {
  if (ws?.readyState===WebSocket.OPEN) {
    try { ws.send(JSON.stringify({id:++next,method:'Browser.close'})); await sleep(750); } catch {}
    ws.close();
  }
  if (proc && proc.exitCode===null && proc.signalCode===null) proc.kill();
  await sleep(600);
  const real=fs.realpathSync(profile);
  if(path.dirname(real)===root && path.basename(real).startsWith('edge-c10-disposable-')) {
    try {fs.rmSync(real,{recursive:true,force:false,maxRetries:5,retryDelay:200});}
    catch {console.error('Disposable browser profile still locked; no external or existing profile was removed.');}
  }
}