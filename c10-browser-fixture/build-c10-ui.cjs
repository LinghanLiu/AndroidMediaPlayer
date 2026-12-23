'use strict';
const assert=require('node:assert/strict');
const fs=require('node:fs');
const path=require('node:path');
const [base,dest]=process.argv.slice(2);
const read=(name)=>fs.readFileSync(path.join(base,name),'utf8');
const write=(name,v)=>fs.writeFileSync(path.join(dest,name),v,{flag:'wx'});
for(const name of ['index.html','playlist.html','library.html']){
 let s=read(name);
 const left=s.indexOf('      <div class="settings-main">');
 const right=s.indexOf('      <div id="settingsJumps" hidden></div>',left);
 assert.ok(left>=0&&right>left);
 const old=s.slice(left,right);
 const transport=old.match(/<div id="transport" class="btn-row">([\s\S]+?)<\/div>/)?.[1].trim();
 const blank=old.match(/<button id="blank"[^<]+<\/button>/)?.[0];
 const refresh=old.match(/<button id="reloadControl"[^<]+<\/button>/)?.[0];
 assert.ok(transport&&blank&&refresh);
 s=s.slice(0,left)+`      <div class="now-row">
        <h3 id="now">等待设备回报</h3>
        <span id="status" class="badge">未取得状态</span><span id="blankNote" class="muted"></span>
      </div>
      <div class="timeline one-line-timeline">
        <span id="elapsed" class="time-value">–</span>
        <label class="sr" for="seek">播放进度</label><input id="seek" type="range" min="0" max="0" value="0" disabled>
        <span id="duration" class="time-value">–</span>
      </div>
      <div id="transport" class="btn-row playback-tools" role="group" aria-label="播放操作">
        ${transport}${blank}${refresh}
      </div>
      <div class="control-strip" role="group" aria-label="音量与循环设置">
        <div class="volume-inline">
          <label for="volume">音量</label>
          <input id="volume" type="range" min="0" max="100" value="0" disabled>
          <output id="volumeText" for="volume">–</output>
        </div>
        <div class="control-option">
          <label for="controlMode">循环</label><select id="controlMode" disabled></select>
        </div>
        <div class="control-option">
          <label for="imageDuration">图片停留</label>
          <input id="imageDuration" type="number" min="0.25" max="600" step="0.001" inputmode="decimal" placeholder="5" aria-describedby="durationHint" disabled><span aria-hidden="true">秒</span>
          <span id="durationHint" class="sr">全局图片停留时间，单位秒，范围 0.25 到 600 秒。</span>
        </div>
      </div>
`+s.slice(right);
 s=s.replace('>应用播放设置</button>','>应用设置</button>');
 write(name,s);
}
let css=read('control.css');
css=css.split('\n').filter(line=>!/^\s*(?:\.settings-main|\.settings-values|\.duration-setting|#transportCard|#durationHint)\b/.test(line)).join('\n');
css+=`
/* C10: one linear panel; visual order matches the focus order. */
.now-row{display:flex;align-items:center;flex-wrap:wrap;gap:4px 8px}
.now-row h3{font-size:1rem;margin:0;min-width:0;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;flex:1 1 10rem}
.now-row #blankNote:empty{display:none}
.one-line-timeline{display:grid;grid-template-columns:auto minmax(0,1fr) auto;align-items:center;gap:8px;margin-top:4px}
.one-line-timeline input{min-width:0;margin-block:0}
.time-value{color:var(--muted);font-variant-numeric:tabular-nums;min-width:2.5em;text-align:center}
#settingsCard .playback-tools{margin-top:4px;gap:4px}
.control-strip{display:flex;flex-wrap:wrap;align-items:center;column-gap:12px;row-gap:4px;margin-top:8px}
.volume-inline{display:grid;grid-template-columns:auto minmax(0,1fr) auto;gap:8px;align-items:center;min-width:0;flex:1 1 100%}
.volume-inline input{min-width:0;margin-block:0}
.volume-inline output{min-width:3em;text-align:right}
.control-option{display:flex;align-items:center;gap:5px;min-width:0;flex:1 1 auto}
.control-option label,.control-option span[aria-hidden]{white-space:nowrap}
.control-option select{flex:1 1 auto;padding-inline:6px}
.control-option input#imageDuration{width:4.8rem;padding-inline:4px}
#settingsCard .control-strip+.btn-row,#settingsCard #settingsJumps+.btn-row{margin-top:8px}
@media(max-width:490px){
  .control-strip{column-gap:8px}
  .control-option{font-size:.9rem}
  .control-option input#imageDuration{width:4.5rem}
}
`;
write('control.css',css);
write('control.js',read('control.js'));
assert.deepEqual(fs.readFileSync(path.join(base,'control.js')),fs.readFileSync(path.join(dest,'control.js')));
assert.deepEqual(fs.readFileSync(path.join(dest,'playlist.html')),fs.readFileSync(path.join(dest,'library.html')));
