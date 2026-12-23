'use strict';
const assert=require('node:assert/strict');
const fs=require('node:fs');
const path=require('node:path');
const os=require('node:os');
const http=require('node:http');
const {spawn}=require('node:child_process');
const root=path.resolve(__dirname,'../handoff/c08-web-compact');
const edge=path.join(process.env['ProgramFiles(x86)'],'Microsoft','Edge','Application','msedge.exe');
const media=[{id:'a',name:'Fixture still '+('LONG-'.repeat(40))+'.png',size:123,mediaKind:'image'}, {id:'b',name:'Fixture video.mp4',size:456,mediaKind:'video'}];
let playlist=[{entryId:'video',mediaId:'b',name:media[1].name,mediaKind:'video'}],revision=1;
let lastAction=null;
const maps={'/':'index.html','/playlist':'playlist.html','/library':'playlist.html','/assets/control.css':'control.css','/assets/control.js':'control.js'};
const harness=String.raw`
(async()=>{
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
      const q=box('controlQueue'),s=box('settingsCard'),p=box('previewTile');
      check(p.top>=s.bottom&&Math.abs(s.left-p.left)<2,'preview must be below settings');
      const narrow=innerWidth<=760;
      if(narrow)check(Math.abs(q.left-s.left)<2&&s.top>=q.bottom,'narrow stacking failed');
      else {
      check(q.right<s.left&&Math.abs(q.top-s.top)<2,'desktop two-column layout failed');
      const empty=document.querySelector('.preview-placeholder').getBoundingClientRect();
      check(p.top<=730&&Math.min(innerHeight,empty.bottom)-empty.top>=32,'desktop preview empty state must be visibly on first screen');
      check(box('transportCard').right<box('controlMode').right,'settings groups failed');
      document.body.setAttribute('data-preview-visible',Math.round(Math.min(innerHeight,empty.bottom)-empty.top)+'px, viewport '+innerHeight+'px');
    }
      check(document.documentElement.scrollWidth<=innerWidth,'viewport overflows');
      document.querySelector('#controlItems .track-title').click();
      await until(()=>/已接收|执行完成/.test($('controlMessage').textContent),'play command not received');
      document.body.setAttribute('data-fixture',[narrow?'narrow':'desktop',innerWidth,'queue='+Math.round(q.left)+','+Math.round(q.top),'settings='+Math.round(s.left)+','+Math.round(s.top),'preview='+Math.round(p.left)+','+Math.round(p.top)].join('|'));
    } else {
      await until(()=>!$('playlist').hidden&&document.querySelectorAll('#mediaItems .media-row').length===2&&document.querySelectorAll('#listItems .editor-row').length===1,'merged page unavailable');
      const m=box('mediaLibrary'),q=box('playlistEditor');
      const narrow=innerWidth<=760;
      check(narrow?Math.abs(m.left-q.left)<2&&q.top>=m.bottom:m.right<q.left,'merged layout wrong');
      check(document.documentElement.scrollWidth<=innerWidth,'merged viewport overflows');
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
      let bytes=fs.readFileSync(path.join(root,page));
      if(ext==='.html')bytes=bytes.toString().replace('</head>','<script defer src="/fixture.js"></script></head>');
      res.writeHead(200,{'Content-Type':type+'; charset=utf-8'});return res.end(bytes);
    }
    if(pathname==='/fixture.js'){res.writeHead(200,{'Content-Type':'text/javascript; charset=utf-8'});return res.end(harness);}
    const parts=[];for await(const p of req)parts.push(p);const body=Buffer.concat(parts);
    if(pathname==='/api/v1/session'){
      const {username,password}=JSON.parse(body);
      if(username!=='fixture-user'||password!=='fixture-only-pass')return json(res,401,{});
      return json(res,200,{authenticated:true},{'Set-Cookie':'test_session=allowed; Path=/; HttpOnly; SameSite=Strict'});
    }
    if(req.headers.cookie!=='test_session=allowed')return json(res,401,{});
    const etag='"fixture-'+revision+'"';
    switch(pathname){
      case '/api/v1/state':return json(res,200,{status:'stopped',stateSeq:1,playlistRevision:revision,volume:60,blank:false,repeatMode:'list'});
      case '/api/v1/media':return json(res,200,{items:media});
      case '/api/v1/storage':return json(res,200,{availableBytes:1024,totalBytes:2048,mediaUsedBytes:240,mediaQuotaBytes:960});
      case '/api/v1/player-settings':return json(res,200,{repeatMode:'list',customNext:{},imageDurationMs:5000},{ETag:'"settings-1"'});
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
    assert.doesNotMatch(marker[1],/^FAIL:/);
    console.log(marker[1],result.out.match(/data-preview-visible="([^"]+)/)?.[1] || '');
  } finally{
    // This temporary per-run profile is isolated and verified above.
    try{fs.rmSync(profile,{recursive:true,force:true});}catch{}
  }
}
(async()=>{
 try{
  await new Promise(r=>server.listen(0,'127.0.0.1',r));
  const base='http://127.0.0.1:'+server.address().port;
  await run(base+'/',1320);
  assert.deepEqual(lastAction,{action:'play',entryId:'video'});
  await run(base+'/',540);
  await run(base+'/playlist',1320);assert.equal(playlist.length,2);
  playlist=playlist.slice(0,1);revision++;
  await run(base+'/library',540);assert.equal(playlist.length,2);
  console.log('PASS Windows installed headless Edge; fresh test profiles; same-origin HTTP mock only.');
 }finally{server.close();}
})().catch(e=>{console.error(e.message);process.exitCode=1;});
