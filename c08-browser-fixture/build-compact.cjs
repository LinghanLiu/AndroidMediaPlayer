'use strict';
const assert=require('node:assert/strict');
const fs=require('node:fs');
const path=require('node:path');
const [src,dst]=process.argv.slice(2);
const replace=(text,a,b)=>{assert.ok(text.includes(a),a);return text.replace(a,b);};
for(const name of ['index.html','playlist.html','library.html']){
  let s=fs.readFileSync(path.join(src,name),'utf8');
  s=replace(s,'    <div id="transportCard">','      <div class="settings-main">\n    <div id="transportCard">');
  s=replace(s,'  </div>\n      <hr>\n      <div class="setting"><label for="volume">','  </div>\n      <div class="settings-values">\n      <div class="setting"><label for="volume">');
  s=replace(s,'      <hr>\n      <div class="setting"><label for="controlMode">','      <div class="setting mode-setting"><label for="controlMode">');
  s=replace(s,'      <div id="settingsJumps" hidden></div>','      </div></div>\n      <div id="settingsJumps" hidden></div>');
  s=replace(s,'      <img id="previewImage" alt="设备回传的最新预览" hidden>','      <img id="previewImage" alt="设备回传的最新预览" hidden>\n      <p class="preview-placeholder" aria-hidden="true">暂无画面</p>');
  fs.writeFileSync(path.join(dst,name),s);
}
const css=fs.readFileSync(path.join(src,'control.css'),'utf8');
fs.writeFileSync(path.join(dst,'control.css'),css+`
.settings-values{min-width:0;margin-top:12px;padding-top:12px;border-top:1px solid var(--line)}
.preview-placeholder{display:none}
#previewImage[hidden] + .preview-placeholder{display:grid;place-items:center;min-height:72px;margin-top:8px;border:1px dashed var(--line);border-radius:8px;color:var(--muted);background:#121a29}
@media(min-width:1040px){
  #control>.intro{margin-bottom:16px}
  #settingsCard{padding:16px}
  .settings-main{display:grid;grid-template-columns:minmax(0,1.04fr) minmax(0,1fr);gap:12px}
  #transportCard,.settings-values{min-width:0}
  #transportCard h2{margin-bottom:6px}
  #transportCard .timeline{margin-top:5px}
  #transportCard .btn-row,.settings-values .btn-row{gap:5px;margin-top:5px}
  #transportCard button,.settings-values button{padding-inline:8px}
  .settings-values{margin:0;padding:0 0 0 10px;border-top:0;border-left:1px solid var(--line)}
  .settings-values .mode-setting{display:grid;gap:3px;margin-top:6px}
  .duration-setting input#imageDuration{width:5.4rem;padding:5px}
  #durationHint{font-size:.82rem}
  #previewTile{padding:16px}
  #previewTile h2{margin-bottom:2px}
}
`);
fs.copyFileSync(path.join(src,'control.js'),path.join(dst,'control.js'),fs.constants.COPYFILE_EXCL);
assert.equal(fs.readFileSync(path.join(dst,'playlist.html'),'utf8'),fs.readFileSync(path.join(dst,'library.html'),'utf8'));
