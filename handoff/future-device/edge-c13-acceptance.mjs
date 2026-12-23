import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { performance } from 'node:perf_hooks';
import { setTimeout as sleep } from 'node:timers/promises';

if (process.argv[2] !== '--execute-approved-c13') {
  console.log('Dry-run: no browser, HTTP or auth requests.');
  process.exit(0);
}
const root=fs.realpathSync(path.dirname(fileURLToPath(import.meta.url)));
const profile=fs.mkdtempSync(path.join(root,'edge-c13-disposable-'));
const base='http://127.0.0.1:8083';
const jsDigest='bcbeb62a85dbdcf3d5243a858d19ad449146c3b2ec4fddb767b6688980a5bb70';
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
    'C13 not live or exact frozen asset SHA differs; no browser login issued');
  console.log('Frozen JS SHA matches on real box.');
  const css=await fetch(base+'/assets/control.css',{signal:AbortSignal.timeout(3000),cache:'no-store'});
  check(css.status===200 && createHash('sha256').update(Buffer.from(await css.arrayBuffer())).digest('hex')==='a019c8b2ca225c9d1952b91105b7872c94965db7796423233ff70cf5e4caebe7',
        'Live CSS does not match C13 single-panel; no browser login issued');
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
  for(let round=0;round<1;round++){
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
      console.log('Actual C13 single-panel viewport/layout '+JSON.stringify(await inspect("({width:innerWidth,height:innerHeight,controlTop:Math.round(document.getElementById('control').getBoundingClientRect().top)})")));
      const modes=await until(()=>inspect("(()=>{const s=document.getElementById('controlMode'),e=document.getElementById('editControlPlaylist'),q=document.getElementById('saveControlOrder');if(!s||![...s.options].some(x=>x.value==='onDemand'))return null;return {opts:[...s.options].map(o=>[o.value,[...o.text].map(c=>c.codePointAt(0).toString(16)).join('-')]),edit:[!!e?.querySelector('svg'),e?.getAttribute('href'),!!e?.getAttribute('aria-label')],save:[!!q?.querySelector('svg'),!!q?.getAttribute('aria-label')]};})()"),4000,'C13 mode menu labels did not populate');
      check(modes.edit.every(Boolean)&&modes.save.every(Boolean),'Expected icon labels missing');
      console.log('live menu options (labels unicode hex), edit/save controls='+JSON.stringify(modes));
      const display=await until(()=>inspect("(()=>{const s=document.getElementById('displayMode');if(!s||s.disabled)return null;return {value:s.value,opts:[...s.options].map(x=>x.value),mode:[...document.getElementById('controlMode').options].some(o=>o.value==='onDemand')};})()"),4500,'Display mode selector not populated');
      check(display.opts.join(',')==='source,window'&&display.mode,'Actual display or onDemand options invalid');
      console.log('Live display and onDemand controls '+JSON.stringify(display));
      const nav=await inspect("(()=>{const a=document.getElementById('navPlaylist');if(!a)return false;a.click();return true})()");
      check(nav,'Authenticated combined management navigation unavailable');
      await until(()=>inspect("location.pathname==='/playlist'&&!document.getElementById('playlist').hidden&&!document.getElementById('mediaLibrary').hidden"),
        8000,'Authenticated combined queue/catalog did not become visible');
      const m=await until(()=>responses.slice(startIndex).find(r=>r.method==='GET' && r.path==='/api/v1/media' && r.status===200),8000,'No protected media response');
      const q=await until(()=>responses.slice(startIndex).find(r=>r.method==='GET' && r.path==='/api/v1/playlist' && r.status===200),8000,'No protected playlist response');
      const space=await until(()=>inspect("(()=>{const a=document.getElementById('storageSummary'),d=['storageTotal','storageAvailable','storageUsed','storageQuota'].map(id=>document.getElementById(id)?.textContent.trim());if(!a||a.getAttribute('aria-busy')!=='false'||!d.every(x=>x&&/\\d/.test(x)))return null;return {group:a.getBoundingClientRect().height>1&&getComputedStyle(a).display!=='none',underDisclosure:!!a.closest('details'),d,rows:a.querySelectorAll('dt').length};})()"),4500,'Capacity values do not display');
      check(space.group&&!space.underDisclosure,'Capacity is hidden or folded');
      const ss=responses.slice(startIndex).find(r=>r.method==='GET'&&r.path==='/api/v1/storage'&&r.status===200);
      check(ss,'No authenticated storage sample');
      console.log('Capacity always visible (no disclosure), four numeric values in '+space.rows+' rows, protected HTTP '+ss.status+' '+JSON.stringify(space.d));
      console.log('Visible C13 combined page, protected media/playlist '+m.status+'/'+q.status+'.');
      // Select both generated samples through the same ordinary file input; never inspect other names.
      const fixtureRoot='D:/Unity/Project/AndroidMediaPlayer-v1-http-c12/handoff/geometry-fixtures';
      const stampId=path.basename(profile).slice(-6);
      const testNames=['c13-probe-'+stampId+'-wide.png','c13-probe-'+stampId+'-hevc.mp4'];
      const testPaths=testNames.map(n=>path.join(profile,n));
      const sourceNames=['01-source-superwide-1200x400.png','07-wide-hevc.mp4'];
      testPaths.forEach((f,i)=>fs.copyFileSync(path.join(fixtureRoot,sourceNames[i]),f));
      const pickedBytes=testPaths.reduce((n,f)=>n+fs.statSync(f).size,0);
      const asyncInspect=async(expression)=>{
        const r=await command('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true,userGesture:true});
        check(!r.exceptionDetails,'browser test command exception');
        return r.result.value;
      };
      const current=async()=>await asyncInspect('(async()=>{const [p,m,s]=await Promise.all([fetch("/api/v1/playlist"),fetch("/api/v1/media"),fetch("/api/v1/storage")]);return {codes:[p.status,m.status,s.status],etag:p.headers.get("ETag"),queue:await p.json(),media:await m.json(),storage:await s.json()};})()');
      const a=await current();
      check(a.codes.every(c=>c===200),'No authenticated baseline');
      const keepIds=new Set(a.media.items.map(x=>x.id));
      const oldQ=createHash('sha256').update(JSON.stringify(a.queue)).digest('hex');
      check(!a.media.items.some(x=>testNames.includes(x.name)),'Synthetic filename is not exclusive');
      let uploadAttempted=false;
      try{
        const dom=await command('DOM.getDocument',{depth:0});
        const found=await command('DOM.querySelector',{nodeId:dom.root.nodeId,selector:'#file[type=file][multiple]'});
        check(found.nodeId>0,'Multiple-selection HTML input unavailable');
        await command('DOM.setFileInputFiles',{files:testPaths,nodeId:found.nodeId});
        check(await inspect('document.getElementById("file").files.length')===2,'Both assets not selected together');
        const beforeRequest=responses.length;
        uploadAttempted=true;
        check(await inspect('(()=>{const b=document.getElementById("upload");if(!b||b.disabled)return false;b.click();return true;})()'),'Normal single upload action not available');
        const uploads=await until(()=>{const a=responses.slice(beforeRequest).filter(r=>r.method==='POST'&&r.path==='/api/v1/media/uploads');return a.length===2&&a;},20000,'Did not observe two legitimate existing upload requests');
        check(uploads.every(x=>x.status===201),'One or more ordinary requests did not create an item');
        const ui=await until(()=>inspect('(()=>{const r=document.getElementById("uploadResults"),b=document.getElementById("upload");return r&&!r.hidden&&r.children.length===2&&r.querySelectorAll(".upload-ok").length===2&&!b.disabled?{rows:r.children.length}:null;})()'),10000,'Per-file result rows not rendered');
        const b=await current();
        const added=b.media.items.filter(m=>testNames.includes(m.name) && !keepIds.has(m.id));
        const existingCount=b.media.items.filter(m=>keepIds.has(m.id)).length;
        const qdigest=createHash('sha256').update(JSON.stringify(b.queue)).digest('hex');
        check(added.length===2 && existingCount===a.media.items.length,'Upload/catalog delta mismatch or concurrent changes');
        check(qdigest===oldQ&&b.etag===a.etag,'Upload unexpectedly changed playlist');
        check(b.storage.mediaUsedBytes-a.storage.mediaUsedBytes===pickedBytes,'Storage delta differs from fixture byte sum');
        console.log('Actual Edge UI selected PNG plus HEVC together, submitted once, two regular HTTP 201; per-file result rows='+ui.rows+', used capacity +'+pickedBytes+' bytes, queue unchanged ('+a.queue.items.length+' existing entries).');
      } finally {
        if(uploadAttempted){
          const b=await current();
          const discard=b.media.items.filter(m=>testNames.includes(m.name) && !keepIds.has(m.id));
          for(const x of discard){
            const code=await asyncInspect('fetch("/api/v1/media/"+encodeURIComponent('+JSON.stringify(x.id)+'),{method:"DELETE"}).then(r=>r.status)');
            console.log('Own test asset cleanup HTTP '+code);
            check(code===204,'Synthetic asset not removed; no retries touching user data');
          }
          const c=await current();const qdigest=createHash('sha256').update(JSON.stringify(c.queue)).digest('hex');
          check(c.media.items.length===a.media.items.length&&c.storage.mediaUsedBytes===a.storage.mediaUsedBytes&&qdigest===oldQ&&c.etag===a.etag,'Final preservation mismatch (may reflect independent concurrent changes)');
          console.log('Final original catalogue count, capacity bytes and queue matched.');
        }
      }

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
  check(stats.length===1 && stats.every(v=>v<1.0), 'Not all four independently issued browser sign-ins met <1s.');
  console.log('PASS one real browser login from submit to authorized usable UI <1s.');
} catch (e) { console.error('C13 Edge check stopped: '+e.message); process.exitCode=1; }
finally {
  if (ws?.readyState===WebSocket.OPEN) {
    try { ws.send(JSON.stringify({id:++next,method:'Browser.close'})); await sleep(750); } catch {}
    ws.close();
  }
  if (proc && proc.exitCode===null && proc.signalCode===null) proc.kill();
  await sleep(600);
  const real=fs.realpathSync(profile);
  if(path.dirname(real)===root && path.basename(real).startsWith('edge-c13-disposable-')) {
    try {fs.rmSync(real,{recursive:true,force:false,maxRetries:5,retryDelay:200});}
    catch {console.error('Disposable browser profile still locked; no external or existing profile was removed.');}
  }
}