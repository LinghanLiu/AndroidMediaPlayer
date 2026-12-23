'use strict';
const assert=require('node:assert/strict');
const fs=require('node:fs');
const path=require('node:path');
const vm=require('node:vm');
const beforeDir=path.resolve(__dirname,'../../AndroidMediaPlayer-v1-http-c08/handoff/c08-web-compact');
const before=fs.readFileSync(path.join(beforeDir,'control.js'),'utf8');
const after=fs.readFileSync(path.resolve(__dirname,'../handoff/c09-web/control.js'),'utf8');
const html=fs.readFileSync(path.join(beforeDir,'index.html'),'utf8');
class Element {
  constructor(tag,id=''){this.id=id;this.tag=tag;this.children=[];this.attrs={};this.handlers={};this.dataset={};this.hidden=false;this.disabled=false;this.value='';this.textContent='';this.classList={toggle(){},remove(){},add(){}};}
  replaceChildren(...c){this.children=c;}
  append(...c){this.children.push(...c);}
  setAttribute(k,v){this.attrs[k]=v;}
  getAttribute(k){return this.attrs[k];}
  removeAttribute(k){delete this.attrs[k];}
  addEventListener(type,callback){this.handlers[type]=callback;}
  querySelector(){return this.children[0];}
  querySelectorAll(){return this.children;}
  focus(){}
  contains(){return false;}
}
function fixture(script,{startsSignedIn=false}={}) {
  let now=0,Id=0;
  const set=new Map(),intervals=[];
  let serverAuth=startsSignedIn,delayLogin=16848,loginType='ok',early=true;
  const events=[],flush=()=>new Promise(setImmediate);
  function schedule(cb,ms) {const id=++Id;set.set(id,{time:now+ms,cb});return id;}
  const cancel=id=>set.delete(id);
  async function until(time){
    for (;;) {
      const next=[...set].filter(([,x])=>x.time<=time).sort((a,b)=>a[1].time-b[1].time)[0];
      if(!next)break;
      now=next[1].time;cancel(next[0]);next[1].cb();await flush();
    }
    now=time;await flush();
  }
  const elems=Object.fromEntries([...html.matchAll(/<([a-z]+)[^>]*? id="([^"]+)"/g)].map(([,tag,id])=>[id,new Element(tag,id)]));
  elems.navControl.setAttribute('href','/');elems.navPlaylist.setAttribute('href','/playlist');
  elems.auth.append(new Element('button'));
  const doc={getElementById:id=>elems[id],createElement:tag=>new Element(tag),createElementNS:(_,tag)=>new Element(tag),querySelectorAll:()=>[],addEventListener(){},hidden:false};
  const reply=(status,value,etag)=>new Response(status===204?null:JSON.stringify(value),{status,headers:{'Content-Type':'application/json',...(etag?{ETag:etag}:{})}});
  const deviceState={status:'stopped',entryId:null,stateSeq:1,playlistRevision:1,volume:60};
  function delayed(signal,ms,supply){
    return new Promise((resolve,reject)=>{
      const t=schedule(()=>{signal.removeEventListener('abort',onAbort);try{resolve(supply());}catch(e){reject(e);}},ms);
      function onAbort(){cancel(t);reject(new DOMException('Aborted','AbortError'));}
      signal.addEventListener('abort',onAbort,{once:true});
    });
  }
  function fetch(url,opt){
    events.push(['request',opt.method,url,now,serverAuth]);
    assert.equal(opt.credentials,'same-origin');
    if(url.endsWith('/session')){
      if(opt.method==='DELETE'){serverAuth=false;return reply(204);}
      return delayed(opt.signal,delayLogin,()=>{
        if(loginType==='network'){events.push(['network',now]);throw new TypeError('mock refused connection');}
        const status={ok:200,wrong:401,busy:503}[loginType];
        if(status===200)serverAuth=true;
        events.push(['session',status,now]);
        return reply(status,status===200?{authenticated:true}:{});
      });
    }
    if(url.endsWith('/state')){
      const authenticatedAtRequest=serverAuth;
      const finish=()=>{const status=authenticatedAtRequest?200:401;events.push(['state',status,now]);return reply(status,authenticatedAtRequest?deviceState:{});};
      if(early){early=false;return delayed(opt.signal,200,finish);}
      return finish();
    }
    if(!serverAuth)return reply(401,{});
    if(url.endsWith('/playlist'))return reply(200,{items:[]},'"p1"');
    if(url.endsWith('/player-settings'))return reply(200,{repeatMode:'list',customNext:{},imageDurationMs:5000},'"s1"');
    throw Error(url);
  }
  vm.runInNewContext(script,{document:doc,window:{addEventListener(){},scrollTo(){}},location:{pathname:'/'},fetch,AbortController,
    setTimeout:schedule,clearTimeout:cancel,setInterval:(fn)=>intervals.push(fn),confirm:()=>true});
  const button=elems.auth.querySelector('button');
  async function login(){elems.username.value='fixture-user';elems.password.value='fixture-local';return elems.auth.handlers.submit({preventDefault(){}});}
  async function poll(){intervals[0]();await flush();}
  function signedIn(){return elems.auth.hidden&&!elems.logout.hidden&&!elems.control.hidden&&elems.publicShell.hidden;}
  return {e:elems,events,until,login,poll,signedIn,button, expire:()=>serverAuth=false,configure:(type,ms)=>{loginType=type;delayLogin=ms;}};
}
(async()=>{
 const broken=fixture(before);
 const legacy=broken.login();
 await broken.until(1100);await broken.poll();
 assert.deepEqual(broken.events.filter(e=>e[0]==='state'),[['state',401,200],['state',401,1100]]);
 await broken.until(16848);await legacy;
 assert.ok(broken.events.some(e=>e[0]==='session'&&e[1]===200&&e[2]===16848));
 assert.equal(broken.signedIn(),false);assert.equal(broken.e.auth.hidden,false);
 assert.match(broken.e.authMessage.textContent,/未收到有效的登录响应/);
 const ok=fixture(after);
 const fixed=ok.login();
 await ok.until(1100);await ok.poll();await ok.login();
 await ok.until(16000);await ok.poll();
 assert.deepEqual(ok.events.filter(e=>e[0]==='state'),[['state',401,200]]);
 assert.equal(ok.events.filter(e=>e[0]==='request'&&e[1]==='POST').length,1);
 assert.equal(ok.button.disabled,true);
 await ok.until(16848);await fixed;
 assert.equal(ok.signedIn(),true);
 assert.equal(ok.e.controlItems.children.length,1); // Empty placeholder; no row is required for login.
 assert.equal(ok.e.controlItems.children[0].className,undefined);
 assert.deepEqual(ok.events.filter(e=>e[0]==='state'),[['state',401,200],['state',200,16848]]);
 await ok.until(17948);await ok.poll();
 assert.ok(ok.events.some(e=>e[0]==='state'&&e[1]===200&&e[2]===17948));
 ok.expire();await ok.until(19048);await ok.poll();
 assert.equal(ok.signedIn(),false);
 assert.match(ok.e.authMessage.textContent,/会话已过期/);
 for(const [type,pattern] of [['wrong',/用户名或密码不正确/],['network',/无法连接管理服务/],['busy',/服务暂忙/]]) {
  const result=fixture(after);result.configure(type,16848);
  const failed=result.login();await result.until(1100);await result.poll();
  await result.until(16848);await failed;
  assert.equal(result.signedIn(),false);assert.equal(result.button.disabled,false);
  assert.match(result.e.authMessage.textContent,pattern);
  result.configure('ok',4);
  const retry=result.login();await result.until(16852);await retry;
  assert.equal(result.signedIn(),true);
  await result.e.logout.handlers.click();
  assert.equal(result.signedIn(),false);
  const sent=result.events.length;await result.poll();assert.equal(result.events.length,sent);
 }
 const existing=fixture(after,{startsSignedIn:true});
 await existing.until(200);assert.equal(existing.signedIn(),true);
 console.log('PASS C09 with C08.1 guard: C08 reproduces second anonymous /state 401 discarding POST 200 at 16.848s; C08.1 signs in, blocks duplicate and pending polls, resumes polling, retains real protected 401, rejects wrong/busy/network, retries, logout and existing cookie.');
})().catch(e=>{console.error(e);process.exitCode=1;});
