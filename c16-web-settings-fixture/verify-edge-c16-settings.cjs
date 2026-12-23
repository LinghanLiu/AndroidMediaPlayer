'use strict';
const assert=require('node:assert/strict');
const fs=require('node:fs');
const path=require('node:path');
const os=require('node:os');
const http=require('node:http');
const {spawn}=require('node:child_process');
const root=path.resolve(__dirname,'../../AndroidMediaPlayer-v1-http-c15/app/src/main/assets');
const patchRoot=path.resolve(__dirname,'../handoff/c16-web-settings');
const edge=path.join(process.env['ProgramFiles(x86)'],'Microsoft','Edge','Application','msedge.exe');
const media=[{id:'a',name:'Fixture still '+('LONG-'.repeat(40))+'.png',size:123,mediaKind:'image'}, {id:'b',name:'Fixture video.mp4',size:456,mediaKind:'video'}];
let playlist=[{entryId:'video',mediaId:'b',name:media[1].name,mediaKind:'video'}],revision=1;
let lastAction=null, settingsRevision=1;
let playerSettings={repeatMode:'returnFirst',customNext:{video:'video'},imageDurationMs:5000};
const settingsSaves=[];let failStorage=false;
const maps={'/':'index.html','/playlist':'playlist.html','/library':'playlist.html','/assets/control.css':'control.css','/assets/control.js':'control.js'};
const harness=String.raw`
(async()=>{
  if(new URLSearchParams(location.search).has('keyboard'))return;
  const $=id=>document.getElementById(id);
  const box=id=>$(id).getBoundingClientRect();
  const fail=m=>{throw Error(m);};
  const check=(value,m)=>{if(!value)fail(m);};
  async function until(fn,label){for(let n=0;n<100;n++){if(fn())return;await new Promise(r=>setTimeout(r,25));}fail(label);}
  try{
    await until(()=>!$('auth').querySelector('button').disabled,'login UI unavailable');
    check($('control').hidden&&$('playlist').hidden,'private UI exposed');
    $('username').value='fixture-user';$('password').value='fixture-only-pass';
    $('auth').querySelector('button').click();
    if(location.pathname==='/'){
      await until(()=>!$('control').hidden&&document.querySelectorAll('#controlItems li.track').length>=1,'control queue unavailable');
      check(!$('previewEnabled').checked,'preview should default off');
      const save=$('saveControlOrder'),edit=$('editControlPlaylist');
      check(save.disabled&&save.getAttribute('aria-label')==='保存顺序'&&save.title==='保存顺序','save state/accessibility missing');
      check(save.querySelector('svg[aria-hidden=true]'),'missing save SVG');
      check(edit.getAttribute('href')==='/playlist'&&edit.getAttribute('aria-label')==='编辑播放列表'&&edit.title==='编辑播放列表','edit link accessibility missing');
      check(edit.querySelector('svg[aria-hidden=true]'),'missing edit SVG');
      check(document.getElementById('navPlaylist').textContent.trim()==='播放列表','navigation heading not simplified');
      await until(()=>$('controlMode').value==='returnFirst','old mode ID not loaded');
      const options=Object.fromEntries(Array.from($('controlMode').options,o=>[o.value,o.textContent]));
      check(options.list==='列表循环'&&options.single==='单曲循环'&&options.returnFirst==='返回待机'&&options.custom==='自定义跳转'&&options.onDemand==='点播模式','display mode names mismatch');
      $('controlMode').value='onDemand';$('controlMode').dispatchEvent(new Event('change',{bubbles:true}));$('saveSettings').click();
      await until(()=>/已应用/.test($('settingsMessage').textContent),'onDemand save did not succeed');
      $('reloadSettings').click();
      await until(()=>$('controlMode').value==='onDemand'&&!$('controlMode').disabled,'onDemand reread failed');
      const display=$('displayMode');
      check(display.options[0].value==='source'&&display.options[0].textContent==='资源比例'&&display.options[1].value==='window'&&display.options[1].textContent==='窗口比例','display labels or wire mismatch');
      const target=innerWidth<=760?'source':'window';
      check(display.value===(target==='source'?'window':'source'),'legacy default or loaded window wrong');
      display.value=target;display.dispatchEvent(new Event('change',{bubbles:true}));$('saveSettings').click();
      await until(()=>/已应用/.test($('settingsMessage').textContent),'display save missing');
      $('reloadSettings').click();
      await until(()=>!display.disabled&&display.value===target,'display reload missing');
      const labels=['volume','controlMode','imageDuration','displayMode'].map(id=>document.querySelector('label[for="'+id+'"]').getBoundingClientRect());
      const fields=['volume','controlMode','imageDuration','displayMode'].map(box);
      const aligned=(boxes)=>boxes.every(x=>Math.abs(x.left-boxes[0].left)<1&&Math.abs(x.width-boxes[0].width)<1);
      check(aligned(labels)&&aligned(fields),'playback fields or labels not aligned');
      check(fields.every((value,i)=>i===0||value.top>=fields[i-1].bottom),'playback fields overlap');
      check(Math.abs(box('saveSettings').left-fields[0].left)<1,'save does not align with fields');
      $('controlMode').value='custom';$('controlMode').dispatchEvent(new Event('change',{bubbles:true}));
      const jump=$('settingsJumps').querySelector('select');
      check(jump&&Math.abs(jump.getBoundingClientRect().left-fields[0].left)<1,'custom jump not aligned');
      $('controlMode').value='onDemand';$('controlMode').dispatchEvent(new Event('change',{bubbles:true}));
      document.body.setAttribute('data-setting-geometry','labels='+Math.round(labels[0].left)+','+Math.round(labels[0].width)+' fields='+Math.round(fields[0].left)+','+Math.round(fields[0].width));
      const q=box('controlQueue'),s=box('settingsCard'),p=box('previewTile');
      const left=box('elapsed'),seek=box('seek'),end=box('duration');
      check(left.right<=seek.left&&seek.right<=end.left,'time values must bracket the slider');
      check(Math.abs((left.top+left.bottom)-(seek.top+seek.bottom))<3&&Math.abs((end.top+end.bottom)-(seek.top+seek.bottom))<3,'timeline not vertically aligned');
      check($('transport').contains($('blank'))&&$('transport').contains($('reloadControl')),'playback tools not unified');
      const strip=document.querySelector('.control-strip');
      for(const id of ['volume','controlMode','imageDuration']) {
        check(strip.contains($(id))&&box(id).width>0,'missing compact feature '+id);
      }
      check(!$('saveSettings').hidden&&!$('reloadSettings').hidden,'settings actions hidden');
      check(p.top>=s.bottom&&Math.abs(s.left-p.left)<2,'preview must be below settings');
      const narrow=innerWidth<=760;
      if(narrow)check(Math.abs(q.left-s.left)<2&&s.top>=q.bottom,'narrow stacking failed');
      else {
      check(q.right<s.left&&Math.abs(q.top-s.top)<2,'desktop two-column layout failed');
      const empty=document.querySelector('.preview-placeholder').getBoundingClientRect();
      check(p.top<=730&&Math.min(innerHeight,empty.bottom)-empty.top>=32,'desktop preview empty state must be visibly on first screen');
      check(!document.querySelector('.settings-main,.settings-values'),'split settings pane present');
      document.body.setAttribute('data-preview-visible',Math.round(Math.min(innerHeight,empty.bottom)-empty.top)+'px, viewport '+innerHeight+'px');
    }
      check(document.documentElement.scrollWidth<=innerWidth,'viewport overflows');
      document.querySelector('#controlItems .track-title').click();
      await until(()=>/已提交|已执行/.test($('controlMessage').textContent),'play command not received');
      if (!narrow) {
        const rows=document.querySelectorAll('#controlItems li.track');
        check(rows.length===2,'need two rows to verify order');
        const transfer=new DataTransfer();
        rows[0].dispatchEvent(new DragEvent('dragstart',{bubbles:true,dataTransfer:transfer}));
        rows[1].dispatchEvent(new DragEvent('drop',{bubbles:true,cancelable:true,dataTransfer:transfer}));
        check(!save.disabled,'save icon must enable for order draft');
        save.click();check(save.disabled&&save.getAttribute('aria-busy')==='true'&&/保存中/.test(document.getElementById('controlDirty').textContent),'save must show busy and disable');
        await until(()=>document.getElementById('controlOrderMessage').textContent.includes('已保存'),'save order feedback missing');
      }
      document.body.setAttribute('data-fixture',[narrow?'narrow':'desktop',innerWidth,'queue='+Math.round(q.left)+','+Math.round(q.top),'settings='+Math.round(s.left)+','+Math.round(s.top),'preview='+Math.round(p.left)+','+Math.round(p.top)].join('|'));
    } else {
      await until(()=>!$('playlist').hidden&&document.querySelectorAll('#mediaItems .media-row').length===2&&document.querySelectorAll('#listItems .editor-row').length===1,'merged page unavailable');
      check(document.querySelector('#playlist h1').textContent==='播放列表','merged page heading mismatch');
      const summary=$('storageSummary');
      check(!summary.closest('details')&&summary.getBoundingClientRect().height>0,'storage still collapsed');
      check(summary.textContent.includes('盒子总容量')&&summary.textContent.includes('盒子可用')&&summary.textContent.includes('应用素材用量／配额'),'capacity labels missing');
      $('reloadMedia').click();
      check(summary.getAttribute('aria-busy')==='true'&&/正在读取容量/.test($('storageMessage').textContent),'storage busy state missing');
      if(location.pathname==='/library'){
        await until(()=>summary.getAttribute('aria-busy')==='false'&&/未能读取容量/.test($('storageMessage').textContent),'failure state missing');
        check($('storageAvailable').textContent==='–','failed capacity is not unknown');
      }else{
        await until(()=>summary.getAttribute('aria-busy')==='false'&&$('storageAvailable').textContent.includes('KiB'),'capacity success missing');
        check($('storageTotal').textContent.includes('KiB')&&$('storageUsed').textContent.includes('B')&&$('storageQuota').textContent.includes('B'),'storage values missing');
      }
      const m=box('mediaLibrary'),q=box('playlistEditor');
      const narrow=innerWidth<=760;
      check(narrow?Math.abs(m.left-q.left)<2&&q.top>=m.bottom:m.right<q.left,'merged layout wrong');
      check(document.documentElement.scrollWidth<=innerWidth,'merged viewport overflows');
      const del=document.querySelector('#mediaItems button.danger');
      check(del.getAttribute('aria-label').includes('永久删除')&&del.textContent.includes('删除'),'danger label missing');
      let confirmed=false;
      window.confirm=message=>{confirmed=message.includes('永久删除')&&message.includes('不可恢复');return false;};
      del.click();check(confirmed,'delete confirmation missing');
      const upload=$('upload');check(upload.querySelector('svg[aria-hidden=true]')&&upload.getAttribute('aria-label')==='上传入库','upload label/icon missing');
      const checkbox=document.querySelector('#mediaItems input[type=checkbox]');
      check(checkbox.closest('label').querySelector('strong').scrollWidth>checkbox.closest('label').querySelector('strong').clientWidth,'long filename was not clipped');
      checkbox.click();
      check(document.querySelectorAll('#listItems .editor-row').length===1,'checking auto-added');
      $('addSelected').click();
      check(document.querySelectorAll('#listItems .editor-row').length===2,'explicit add did not create draft');
      $('save').click();
      await until(()=>/已保存/.test($('listMessage').textContent),'draft save was not accepted');
      document.body.setAttribute('data-fixture',['merged',location.pathname,innerWidth,'media='+Math.round(m.left)+','+Math.round(m.top),'queue='+Math.round(q.left)+','+Math.round(q.top)].join('|'));
    }
  }catch(e){document.body.setAttribute('data-fixture','FAIL:'+e.message);}
})();
`;
const json=(res,status,body,headers={})=>{res.writeHead(status,{'Content-Type':'application/json; charset=utf-8',...headers});res.end(JSON.stringify(body));};
const server=http.createServer(async(req,res)=>{
  try{
    const pathname=new URL(req.url,'http://127.0.0.1').pathname;
    const page=maps[pathname];
    if(page) {
      const ext=path.extname(page);
      const type=ext==='.html'?'text/html':ext==='.css'?'text/css':'text/javascript';
      let bytes=fs.readFileSync(path.join(pathname==='/assets/control.css'?patchRoot:root,page));
      if(ext==='.html')bytes=bytes.toString().replace('</head>','<script defer src="/fixture.js"></script></head>');
      res.writeHead(200,{'Content-Type':type+'; charset=utf-8'});return res.end(bytes);
    }
    if(pathname==='/fixture.js'){res.writeHead(200,{'Content-Type':'text/javascript; charset=utf-8'});return res.end(harness);}
    const parts=[];for await(const p of req)parts.push(p);const body=Buffer.concat(parts);
    if(pathname==='/api/v1/session'){
      if(req.method==='DELETE'){res.writeHead(204,{'Set-Cookie':'test_session=; Max-Age=0; Path=/; HttpOnly; SameSite=Strict'});return res.end();}
      const {username,password}=JSON.parse(body);
      if(username!=='fixture-user'||password!=='fixture-only-pass')return json(res,401,{});
      return json(res,200,{authenticated:true},{'Set-Cookie':'test_session=allowed; Path=/; HttpOnly; SameSite=Strict'});
    }
    if(req.headers.cookie!=='test_session=allowed')return json(res,401,{});
    const etag='"fixture-'+revision+'"';
    switch(pathname){
      case '/api/v1/state':return json(res,200,{status:'stopped',stateSeq:1,playlistRevision:revision,volume:60,blank:false,repeatMode:'list'});
      case '/api/v1/media':return json(res,200,{items:media});
      case '/api/v1/storage':return failStorage?json(res,503,{}):json(res,200,{availableBytes:1024,totalBytes:2048,mediaUsedBytes:240,mediaQuotaBytes:960});
      case '/api/v1/player-settings': {
        const tag='"settings-'+settingsRevision+'"';
        if(req.method==='GET')return json(res,200,playerSettings,{ETag:tag});
        if(req.headers['if-match']!==tag)return json(res,412,{});
        playerSettings=JSON.parse(body);settingsRevision++;
        settingsSaves.push(JSON.parse(body));
        return json(res,200,playerSettings,{ETag:'"settings-'+settingsRevision+'"'});
      }
      case '/api/v1/playlist':
        if(req.method==='GET')return json(res,200,{items:playlist},{ETag:etag});
        if(req.headers['if-match']!==etag)return json(res,412,{});
        playlist=JSON.parse(body).items;revision++;
        return json(res,200,{items:playlist},{ETag:'"fixture-'+revision+'"'});
      case '/api/v1/playback':
        lastAction=JSON.parse(body);return json(res,202,{accepted:true});
      default:return json(res,404,{});
    }
  }catch(e){console.error(e.message);json(res,500,{});}
});
async function run(url,width){
  const base=path.resolve(os.tmpdir());
  const profile=fs.mkdtempSync(path.join(base,'amp-c08-edge-'));
  assert.equal(path.dirname(path.resolve(profile)),base);
  const args=['--headless=new','--dump-dom','--virtual-time-budget=4500','--no-first-run','--no-default-browser-check','--disable-background-networking','--disable-component-update','--disable-sync','--disable-extensions','--disable-features=MediaRouter,msEdgeSidebarV2','--window-size='+width+',930','--user-data-dir='+profile,url];
  try{
    const result=await new Promise((resolve,reject)=>{
      const child=spawn(edge,args,{windowsHide:true,stdio:['ignore','pipe','pipe']});
      let out='',err='';
      child.stdout.setEncoding('utf8').on('data',chunk=>out+=chunk);
      child.stderr.setEncoding('utf8').on('data',chunk=>err+=chunk);
      const timeout=setTimeout(()=>{child.kill();reject(new Error('headless Edge timed out'));},20000);
      child.once('error',e=>{clearTimeout(timeout);reject(e);});
      child.once('close',code=>{clearTimeout(timeout);resolve({code,out,err});});
    });
    assert.equal(result.code,0,result.err);
    const marker=result.out.match(/data-fixture="([^"]+)"/);
    assert.ok(marker,'no test marker in DOM '+result.err.slice(0,240));
    if(/^FAIL:/.test(marker[1]))throw Error(marker[1]+' / save after: '+result.out.match(/<button id="saveControlOrder"[^>]+>/)?.[0]+' / '+result.out.match(/<p id="controlOrderMessage"[^>]+>[^<]*/)?.[0]+' / server '+JSON.stringify(playlist));
    console.log(marker[1],result.out.match(/data-setting-geometry="([^"]+)/)?.[1] || '',result.out.match(/data-preview-visible="([^"]+)/)?.[1] || '');
  } finally{
    // This temporary per-run profile is isolated and verified above.
    try{fs.rmSync(profile,{recursive:true,force:true});}catch{}
  }
}
async function runKeyboard(url) {
  const base=path.resolve(os.tmpdir());
  const profile=fs.mkdtempSync(path.join(base,'amp-c09-edge-'));
  assert.equal(path.dirname(path.resolve(profile)),base);
  const args=['--headless=new','--remote-debugging-port=0','--no-first-run','--no-default-browser-check','--disable-background-networking','--disable-component-update','--disable-sync','--disable-extensions','--user-data-dir='+profile,'about:blank'];
  const child=spawn(edge,args,{windowsHide:true,stdio:['ignore','ignore','ignore']});
  let socket;
  const sleep=(ms=30)=>new Promise(r=>setTimeout(r,ms));
  async function wait(fn,label,steps=120){
    for(let i=0;i<steps;i++){try{const result=await fn();if(result)return result;}catch{}await sleep();}
    throw Error(label);
  }
  try {
    const port=await wait(()=>fs.readFileSync(path.join(profile,'DevToolsActivePort'),'utf8').trim().split(/\r?\n/)[0],'profile CDP not started');
    const tabs=await (await fetch('http://127.0.0.1:'+port+'/json/list')).json();
    socket=new WebSocket(tabs.find(tab=>tab.type==='page').webSocketDebuggerUrl);
    await new Promise((resolve,reject)=>{socket.addEventListener('open',resolve,{once:true});socket.addEventListener('error',reject,{once:true});});
    const pending=new Map();let id=0;
    socket.addEventListener('message',e=>{
      const value=JSON.parse(e.data);
      if(value.id&&pending.has(value.id)){
        const [resolve,reject]=pending.get(value.id);pending.delete(value.id);
        value.error?reject(new Error(value.error.message)):resolve(value.result);
      }
    });
    const cdp=(method,params={})=>new Promise((resolve,reject)=>{
      const num=++id;pending.set(num,[resolve,reject]);socket.send(JSON.stringify({id:num,method,params}));
    });
    const dom=async expression=>(await cdp('Runtime.evaluate',{expression,returnByValue:true})).result.value;
    async function key(key,code,virtual) {
      await cdp('Input.dispatchKeyEvent',{type:'keyDown',key,code,text:key==='Enter'?'\r':undefined,windowsVirtualKeyCode:virtual,nativeVirtualKeyCode:virtual});
      await cdp('Input.dispatchKeyEvent',{type:'keyUp',key,code,windowsVirtualKeyCode:virtual,nativeVirtualKeyCode:virtual});
    }
    async function tabTo(selector){
      for(let i=0;i<55;i++){
        if(await dom('document.activeElement?.matches('+JSON.stringify(selector)+')'))return;
        await key('Tab','Tab',9);await sleep(10);
      }
      throw Error('Tab navigation failed: '+selector);
    }
    await cdp('Emulation.setDeviceMetricsOverride',{width:390,height:844,deviceScaleFactor:1,mobile:false});
    await cdp('Page.navigate',{url:url+'?keyboard=1'});
    await wait(()=>dom("document.readyState==='complete'&&!document.getElementById('auth').querySelector('button').disabled"),'keyboard login unavailable');
    await tabTo('#username');await cdp('Input.insertText',{text:'fixture-user'});
    await tabTo('#password');await cdp('Input.insertText',{text:'fixture-only-pass'});
    await tabTo('#auth button');await key('Enter','Enter',13);
    try { await wait(()=>dom("document.getElementById('auth').hidden&&!!document.querySelector('#controlItems .track-title')"),'keyboard login did not unlock'); }
    catch(e){ throw Error(e.message+': '+JSON.stringify(await dom("({auth:document.getElementById('auth').hidden,text:document.getElementById('authMessage').textContent,focus:document.activeElement?.tagName,width:innerWidth})"))); }
    await tabTo('#controlItems .track-title');
    assert.equal(await dom("document.activeElement.matches(':focus-visible')&&getComputedStyle(document.activeElement).outlineStyle!=='none'"),true);
    const ax=await cdp('Accessibility.getFullAXTree');
    const names=ax.nodes.filter(n=>n.role?.value==='button').map(n=>n.name?.value||'');
    assert.ok(names.some(n=>n==='上一项'));
    assert.ok(names.some(n=>n==='下一项'));
    assert.ok(names.some(n=>n==='暂停'));
    assert.ok(names.some(n=>n==='关闭屏幕'||n==='启用黑屏'));
    assert.ok(names.some(n=>n==='退出登录'));
    assert.ok(names.some(n=>n.startsWith('播放 Fixture video')));
    const narrowed=await dom('({width:innerWidth,max:document.documentElement.scrollWidth})');
    assert.equal(narrowed.width,390);assert.ok(narrowed.max<=narrowed.width);
    await key('Enter','Enter',13);
    await wait(()=>lastAction?.action==='play','keyboard activation did not send play');
    assert.equal(await dom("document.activeElement.matches('#controlItems .track-title')"),true);
    await tabTo('#blank');await key('Enter','Enter',13);
    await wait(()=>lastAction?.action==='blank','keyboard activation did not send blank');
    await tabTo('#volume');
    await tabTo('#controlMode');await key('Home','Home',36);
    await tabTo('#imageDuration');
    await tabTo('#displayMode');await key('End','End',35);
    await tabTo('#saveSettings');await key('Enter','Enter',13);
    await wait(()=>playerSettings.repeatMode==='list'&&playerSettings.displayMode==='window','keyboard settings save did not persist');
    const align=await dom("(()=>{const nodes=['volume','controlMode','imageDuration','displayMode'].map(id=>document.getElementById(id).getBoundingClientRect());return nodes.every(x=>Math.abs(x.left-nodes[0].left)<1&&Math.abs(x.width-nodes[0].width)<1)})()");
    assert.equal(align,true);
    await tabTo('#logout');await key('Enter','Enter',13);
    await wait(()=>dom("!document.getElementById('auth').hidden&&document.getElementById('control').hidden"),'keyboard logout did not lock');
    console.log('keyboard|390|Tab login→play→blank→settings save→logout; focus retained; real AX button names; no overflow');
  } finally {
    socket?.close();
    child.kill();
    await new Promise(resolve=>{if(child.exitCode!==null)resolve();else child.once('close',resolve);});
    try{fs.rmSync(profile,{recursive:true,force:true});}catch{}
  }
}
(async()=>{
 try{
  await new Promise(r=>server.listen(0,'127.0.0.1',r));
  const base='http://127.0.0.1:'+server.address().port;
  const initial=playlist[0];playlist=[initial,{entryId:'still',mediaId:'a',name:media[0].name,mediaKind:'image'}];
  await run(base+'/',1320);
  assert.equal(playlist[0].entryId,'still');
  assert.deepEqual(settingsSaves[0],{repeatMode:'onDemand',customNext:{video:'video'},imageDurationMs:5000});
  assert.deepEqual(settingsSaves[1],{repeatMode:'onDemand',customNext:{video:'video'},imageDurationMs:5000,displayMode:'window'});
  playlist=[initial];revision++;playerSettings.repeatMode='returnFirst';settingsRevision++;
  assert.deepEqual(lastAction,{action:'play',entryId:'video'});
  await run(base+'/',540);
  assert.deepEqual(settingsSaves[2],{repeatMode:'onDemand',customNext:{video:'video'},imageDurationMs:5000,displayMode:'window'});
  assert.deepEqual(settingsSaves[3],{repeatMode:'onDemand',customNext:{video:'video'},imageDurationMs:5000,displayMode:'source'});
  playlist=[initial,{entryId:'still',mediaId:'a',name:media[0].name,mediaKind:'image'}];revision++;playerSettings.repeatMode='returnFirst';playerSettings.displayMode='source';settingsRevision++;
  await run(base+'/',980);
  playlist=[initial];revision++;
  await run(base+'/playlist',1320);assert.equal(playlist.length,2);
  playlist=playlist.slice(0,1);revision++;
  failStorage=true;await run(base+'/library',540);failStorage=false;assert.equal(playlist.length,2);
  playerSettings.repeatMode='onDemand';playerSettings.displayMode='source';settingsRevision++;
  await runKeyboard(base+'/');
  console.log('PASS C16 aligned playback settings; fresh test profiles; same-origin HTTP mock only.');
 }finally{server.close();}
})().catch(e=>{console.error(e.message);process.exitCode=1;});
