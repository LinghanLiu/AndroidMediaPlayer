'use strict';
const fs=require('node:fs/promises');
(async()=>{
  const [portFile,url]=process.argv.slice(2);
  const sleep=ms=>new Promise(r=>setTimeout(r,ms));
  let port;
  for(let i=0;i<110&&!port;i++){
    try {port=(await fs.readFile(portFile,'utf8')).trim().split(/\s/)[0];}catch{}
    if(!port)await sleep(100);
  }
  if(!port) throw Error('Edge did not produce an isolated debugging port');
  let endpoint;
  for(let i=0;i<100&&!endpoint;i++){
    try{
      const tabs=await (await fetch('http://127.0.0.1:'+port+'/json/list')).json();
      endpoint=tabs.find(t=>t.url===url)?.webSocketDebuggerUrl;
    }catch{}
    if(!endpoint)await sleep(100);
  }
  if(!endpoint)throw Error('Isolated browser fixture tab was not found');
  const socket=new WebSocket(endpoint);
  await new Promise((resolve,reject)=>{socket.addEventListener('open',resolve,{once:true});socket.addEventListener('error',reject,{once:true});});
  let seq=0;
  const requests=new Map();
  socket.onmessage=({data})=>{
    const m=JSON.parse(data),cb=requests.get(m.id);
    if(cb){requests.delete(m.id);cb(m);}
  };
  const send=(method,params={})=>new Promise(resolve=>{
    const id=++seq;requests.set(id,resolve);socket.send(JSON.stringify({id,method,params}));
  });
  let val, clicked=false;
  try {
    for(let i=0;i<140;i++){
      const result=await send('Runtime.evaluate',{expression:"document.body && {...document.body.dataset}",returnByValue:true});
      val=result?.result?.result?.value;
      if(val?.idleSessionTest==='ready'&&!clicked){
        clicked=true;
        const pos=await send('Runtime.evaluate',{expression:"(()=>{const r=document.getElementById('activityFixture').getBoundingClientRect(); return {x:r.left+r.width/2,y:r.top+r.height/2};})()",returnByValue:true});
        const {x,y}=pos.result.result.value;
        for(let i=0;i<2;i++){
          await send('Input.dispatchMouseEvent',{type:'mousePressed',button:'left',clickCount:1,x,y});
          await send('Input.dispatchMouseEvent',{type:'mouseReleased',button:'left',clickCount:1,x,y});
        }
      }
      if(val?.idleSessionTest==='pass'||val?.idleSessionTest==='fail')break;
      await sleep(100);
    }
    if(val?.idleSessionTest!=='pass')throw Error(val?.idleSessionReason||'No browser idle-session check result');
    console.log('Isolated Edge DOM result: pass');
  } finally {
    socket.send(JSON.stringify({id:++seq,method:'Browser.close'})); 
    await sleep(400);
    socket.close();
  }
})().catch(err=>{console.error(err.message);process.exitCode=1;});

