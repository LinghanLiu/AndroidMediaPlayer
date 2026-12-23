
const assert=require('node:assert/strict'), fs=require('node:fs'), path=require('node:path');
const http=require('node:http'), os=require('node:os'), {spawn}=require('node:child_process');
const {setTimeout:delay}=require('node:timers/promises');
const root=__dirname, base='D:/Unity/Project/AndroidMediaPlayer-v1-http-c204/app/src/main/assets';
const profile=fs.mkdtempSync(path.join(os.tmpdir(),'amp-c21-edge-'));
let version=4, settings={repeatMode:'custom',customNext:{first:'second'},imageDurationMs:3500,displayMode:'window'}, puts=[];
const etag=()=>'"settings-'+version+'"';
const staticFiles={'/':'index.html','/playlist':'playlist.html','/library':'library.html','/assets/control.js':'control.js','/assets/control.css':'control.css'};
const server=http.createServer(async(req,res)=>{
 const json=(v,status=200,headers={})=>res.writeHead(status,{'Content-Type':'application/json',...headers}).end(JSON.stringify(v));
 if(staticFiles[req.url]){
   const filename=staticFiles[req.url], mime=filename.endsWith('.js')?'text/javascript':filename.endsWith('.css')?'text/css':'text/html';
   return res.writeHead(200,{'Content-Type':mime+'; charset=utf-8'}).end(fs.readFileSync(path.join(filename.endsWith('.css')?base:root,filename)));
 }
 const p=req.url;
 if(p==='/api/v1/state')return json({status:'idle',volume:25,positionMs:0,durationMs:0,stateSeq:1,playlistRevision:4,repeatMode:'custom'});
 if(p==='/api/v1/playlist')return json({items:[]},200,{ETag:'"list-4"'});
 if(p==='/api/v1/storage')return json({availableBytes:30,totalBytes:50,mediaUsedBytes:2,mediaQuotaBytes:20});
 if(p==='/api/v1/media')return json({items:[]});
 if(p==='/api/v1/player-settings'){
   if(req.method==='GET')return json(settings,200,{ETag:etag()});
   let data=''; for await(const chunk of req)data+=chunk;
   const b=JSON.parse(data), match=req.headers['if-match'];
   puts.push({match,b});
   if(match!==etag())return json({error:{code:'conflict',message:'stale'}},412);
   settings={...settings,...b};version++;
   return json(settings,200,{ETag:etag()});
 }
 return json({},404);
});
const until=async (f,label)=>{for(let i=0;i<100;i++){const x=await f();if(x)return x;await delay(80);} throw Error('timeout '+label);};
(async()=>{
 let browser,ws;
 try {
   await new Promise(r=>server.listen(0,'127.0.0.1',r));
   browser=spawn('C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe',[
      '--headless=new','--no-first-run','--disable-background-networking','--disable-component-update',
      '--remote-debugging-port=0','--user-data-dir='+profile,'about:blank'
   ],{windowsHide:true,stdio:'ignore'});
   const debug=path.join(profile,'DevToolsActivePort');
   const port=await until(()=>fs.existsSync(debug)&&fs.readFileSync(debug,'utf8').split(/\s/)[0],'debug endpoint');
   const targets=await (await fetch('http://127.0.0.1:'+port+'/json/list')).json();
   ws=new WebSocket(targets.find(t=>t.type==='page').webSocketDebuggerUrl);
   await new Promise((r,j)=>{ws.addEventListener('open',r,{once:true});ws.addEventListener('error',j,{once:true});});
   let count=0;const pending=new Map();
   ws.onmessage=e=>{const m=JSON.parse(e.data); if(m.id&&pending.has(m.id)){pending.get(m.id)(m);pending.delete(m.id);}};
   const send=(method,params={})=>{const id=++count;return new Promise((r,j)=>{pending.set(id,m=>m.error?j(m.error):r(m.result));ws.send(JSON.stringify({id,method,params}));});};
   const ev=async expression=>{const t=await send('Runtime.evaluate',{expression,returnByValue:true});if(t.exceptionDetails)throw Error(t.exceptionDetails.text);return t.result.value;};
   const nav=async(route)=>{await send('Page.navigate',{url:'http://127.0.0.1:'+server.address().port+route});await until(()=>ev("document.readyState==='complete'&&location.pathname==="+JSON.stringify(route)),'navigation');};
   const ready=()=>until(()=>ev("document.querySelector('#transitionDuration')?.disabled===false"),'ready');
   const val=()=>ev("document.querySelector('#transitionDuration').value");
   const select=async(id,value)=>ev("(()=>{let x=document.getElementById("+JSON.stringify(id)+"); if(x.disabled)throw Error('disabled '+x.id); x.value="+JSON.stringify(value)+"; x.dispatchEvent(new Event('change',{bubbles:true}));})()");
   const save=async()=>{const n=puts.length;await ev("document.querySelector('#saveSettings').click()");await until(()=>puts.length===n+1,'PUT');await ready();};
   await nav('/');await ready();assert.equal(await val(),'1000');
   assert.deepEqual(await ev("Array.from(document.querySelector('#transitionDuration').options,o=>[o.value,o.text])"),[['0','\u65e0\u6548\u679c'],['400','\u5feb\u901f'],['1000','\u6162\u901f']]);
   await select('displayMode','source');await save();assert.equal('transitionDurationMs' in puts.at(-1).b,false);
   for(const mode of [0,400,1000,0]){
     await select('transitionDuration',String(mode));await save();
     assert.equal(puts.at(-1).b.transitionDurationMs,mode);
     assert.equal(puts.at(-1).match,'"settings-'+(version-1)+'"');
     assert.equal(settings.displayMode,'source');assert.equal(settings.imageDurationMs,3500);
     assert.equal(settings.repeatMode,'custom');assert.deepEqual(settings.customNext,{first:'second'});
     assert.equal(await val(),String(mode));
   }
   await nav('/playlist'); await nav('/'); await ready();assert.equal(await val(),'0');
   await select('imageDuration','6');await save();assert.equal(settings.imageDurationMs,6000);assert.equal(settings.transitionDurationMs,0);
   version++;settings.displayMode='window';
   await select('transitionDuration','400');await save();
   assert.equal(settings.transitionDurationMs,0);assert.equal(settings.displayMode,'window');
   assert.equal(await ev("document.querySelector('#saveSettings').disabled"),true);
   await nav('/library');await nav('/');await ready();assert.equal(await val(),'0');
   assert.equal(await ev("document.querySelector('#displayMode').value"),'window');
   console.log('PASS real headless Edge + local HTTP fixture: labels/default, legacy omission, 0/400/1000, exact If-Match, preserve repeat/custom/image/ratio, refresh, 412 non-overwrite. PUT requests='+puts.length);
 }finally{
   if(ws)ws.close(); if(browser)browser.kill(); server.closeAllConnections();server.close();
 }
})().catch(e=>{console.error(e);process.exitCode=1;});

