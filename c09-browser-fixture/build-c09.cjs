'use strict';
const assert=require('node:assert/strict');
const fs=require('node:fs');
const path=require('node:path');
const [base,race,dest]=process.argv.slice(2);
const read=(name)=>fs.readFileSync(path.join(base,name),'utf8');
const write=(name,s)=>fs.writeFileSync(path.join(dest,name),s,{flag:'wx'});
function replace(s,a,b){assert.equal(s.split(a).length,2,a);return s.replace(a,b);}
for(const name of ['index.html','playlist.html','library.html']){
 let s=read(name);
 s=replace(s,'<button id="logout" type="button" hidden>退出</button>','<button id="logout" type="button" data-icon="logout" hidden>退出登录</button>');
 const controls={previous:['previous','上一项'],pause:['pause','暂停'],resume:['play','继续播放'],stop:['stop','停止'],next:['next','下一项']};
 for(const [action,[icon,label]] of Object.entries(controls)) {
  const source=new RegExp('<button data-action="'+action+'">[^<]+<\\/button>');
  assert.match(s,source);
  s=s.replace(source,'<button data-action="'+action+'" data-icon="'+icon+'">'+label+'</button>');
 }
 s=replace(s,'<button id="reloadControl">刷新设备</button>','<button id="reloadControl" data-icon="refresh">刷新设备</button>');
 s=replace(s,'<button id="reloadMedia">刷新</button>','<button id="reloadMedia" data-icon="refresh">刷新素材</button>');
 s=replace(s,'<button id="reloadControlOrder">读取设备列表</button>','<button id="reloadControlOrder" data-icon="refresh">读取设备列表</button>');
 s=replace(s,'<button id="reloadPlaylist">重新读取设备列表</button>','<button id="reloadPlaylist" data-icon="refresh">重新读取设备列表</button>');
 s=replace(s,'<button id="reloadSettings">读取设备设置</button>','<button id="reloadSettings" data-icon="refresh">读取设备设置</button>');
 s=replace(s,'<p class="eyebrow">DEVICE REMOTE</p><h1>设备控制</h1><p>素材在设备上播放，本页仅发送指令。</p>','<h1>设备控制</h1>');
 s=replace(s,'<p class="eyebrow">MEDIA MANAGER</p><h1>素材与播放列表</h1><p>先上传到素材库，再勾选并加入列表；保存后更新设备播放顺序。</p>','<h1>素材与播放列表</h1>');
 s=replace(s,'拖动或用箭头排序。移除列表条目不会删除素材。','拖动或用箭头排序。移除条目不删除素材。');
 s=replace(s,'静态图片支持 JPG、JPEG 和 PNG。上传后仍需勾选并加入播放列表。','静态图片：JPG、JPEG、PNG。');
 s=replace(s,'范围 0.25–600 秒。','0.25–600 秒。');
 write(name,s);
}
const css=read('control.css');
write('control.css',css+`
/* C09: compact controls with consistent SVG and accessible hit targets. */
main{padding-block:24px 40px}
.bar-inner{min-height:56px}
#control>.intro,#playlist>.intro{margin-bottom:14px}
#control h1,#playlist h1{font-size:clamp(1.8rem,4.2vw,2.7rem)}
.icon-button{display:inline-flex;justify-content:center;align-items:center;width:44px;min-width:44px;min-height:44px;padding:5px;flex-shrink:0}
.icon-button[aria-pressed=true]{background:#315258;border-color:var(--cyan);color:var(--cyan)}
.svg-icon{display:block;flex:0 0 auto;width:20px;height:20px;pointer-events:none}
.track-title{display:flex;align-items:center;gap:6px}
.track-title span{white-space:nowrap;overflow:hidden;text-overflow:ellipsis;min-width:0}
.track-title[aria-current=true] .svg-icon{color:var(--cyan)}
.track .nudges .icon-button,.editor-actions .icon-button{min-width:44px;padding:5px}
.media-row .danger{color:var(--error);border-color:#755556}
#settingsCard .btn-row{gap:5px}
#settingsCard #controlMessage:not(:empty){margin-top:0;margin-bottom:5px}
@media(max-width:490px){
  #control h1,#playlist h1{font-size:1.85rem}
  .compact-items .track{grid-template-columns:21px minmax(0,1fr) auto;gap:4px}
  .track-title{padding-inline:6px;gap:4px}
  .track-title .svg-icon{width:17px;height:17px}
}
`);
let js=fs.readFileSync(race,'utf8');
assert.match(js,/loginPending:true|loginPending=false|loginPending: false/);
assert.match(js,/login \? 45000 : 10000/);
const iconHelpers=`  const iconPaths={
    play:'M8 5l12 7-12 7z',pause:'M9 5v14m6-14v14',
    stop:'M6 6h12v12H6z',previous:'M5 5v14m14-14l-10 7 10 7z',
    next:'M19 5v14M5 5l10 7-10 7z',
    display:'M3 5h18v12H3zM9 21h6m-3-4v4',
    blank:'M3 5h18v12H3zM9 21h6m-3-4v4M5 7l14 8',
    up:'M12 19V5m-6 6 6-6 6 6',down:'M12 5v14m-6-6 6 6 6-6',
    logout:'M10 17l5-5-5-5m5 5H3m9-8h7a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2h-7',
    refresh:'M20 8V4l-3 3m3 1a8 8 0 1 0 0 8'
  };
  function icon(name) {
    const svg=document.createElementNS('http://www.w3.org/2000/svg','svg');
    svg.setAttribute('class','svg-icon');svg.setAttribute('viewBox','0 0 24 24');
    svg.setAttribute('aria-hidden','true');svg.setAttribute('focusable','false');
    svg.setAttribute('fill','none');svg.setAttribute('stroke','currentColor');
    svg.setAttribute('stroke-width','1.8');svg.setAttribute('stroke-linecap','round');svg.setAttribute('stroke-linejoin','round');
    const path=document.createElementNS('http://www.w3.org/2000/svg','path');
    path.setAttribute('d',iconPaths[name]);svg.append(path);return svg;
  }
  function useIcon(button,name,label) {
    button.classList.add('icon-button');
    button.setAttribute('aria-label',label);button.title=label;
    if (button.dataset.renderedIcon!==name) {
      button.dataset.renderedIcon=name;button.replaceChildren(icon(name));
    }
  }
  for (const button of document.querySelectorAll('button[data-icon]')) useIcon(button,button.dataset.icon,button.textContent.trim());
`;
js=replace(js,'  function notice(id, value, error = false) {',iconHelpers+'  function notice(id, value, error = false) {');
js=replace(js,"    $('blank').textContent = s?.blank ? '取消黑屏' : '启用黑屏';","    useIcon($('blank'),s?.blank?'display':'blank',s?.blank?'取消黑屏':'启用黑屏');\n    $('blank').setAttribute('aria-pressed',String(!!s?.blank));");
js=replace(js,"$('transport').onclick = (e) => { if (e.target.dataset.action) void playback(e.target.dataset.action); };","$('transport').onclick = (e) => { const action=e.target.closest('button[data-action]')?.dataset.action;if(action) void playback(action); };");
js=replace(js,"      const removeButton=node('button','删除');","      const removeButton=node('button','删除');removeButton.className='danger';");
js=replace(js,"        button.title=caption;button.setAttribute('aria-label',name+'：'+caption);buttons.append(button);","        const accessible=name+'：'+caption;\n        if(caption==='上移'||caption==='下移') useIcon(button,caption==='上移'?'up':'down',accessible);\n        else {button.title=caption;button.setAttribute('aria-label',accessible);}\n        buttons.append(button);");
js=replace(js,"      const play=node('button',titleWithKind(name,item.mediaKind)); play.className='track-title'; play.title=name;",
"      const play=node('button');play.className='track-title';play.title=name;\n      play.setAttribute('aria-label','播放 '+name);\n      play.append(icon('play'),node('span',titleWithKind(name,item.mediaKind)));");
js=replace(js,"        const action=delta<0?'上移':'下移'; button.title=action;\n        button.setAttribute('aria-label',name+'：'+action);","        const action=delta<0?'上移':'下移';useIcon(button,delta<0?'up':'down',name+'：'+action);");
const messages=[['设备已接收指令，正在等待回报…','已提交，等待设备回报…'],['设备已报告指令执行完成。','已执行。'],['设备已接收指令，播放状态以设备回报为准。','已提交。'],['素材库已刷新。',''],['已读取设备列表。',''],['已保存到设备。','已保存。'],['素材已删除。','已删除。'],['已应用到播放器。','已应用。'],['已将 '+ "'+chosen.length+'" +' 项添加到草稿。保存后才会更新设备。','已选入草稿。'],['已上传入库。勾选此素材、加入播放列表并保存，才会更新设备。','已入库，未加入列表。']];
for(const [old,next] of messages) js=replace(js,old,next);
write('control.js',js);
