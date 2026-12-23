'use strict';
const assert=require('node:assert/strict');
const fs=require('node:fs');
const path=require('node:path');
const crypto=require('node:crypto');
const [base,dst]=process.argv.slice(2);
const read=(file)=>fs.readFileSync(path.join(base,file),'utf8');
const write=(file,s)=>fs.writeFileSync(path.join(dst,file),s,{flag:'wx'});
const sha=(s)=>crypto.createHash('sha256').update(s).digest('hex');
const patch=(s,a,b)=>{assert.equal(s.split(a).length,2,a);return s.replace(a,b);};
for(const name of ['index.html','playlist.html','library.html']){
 let s=read(name);
 s=patch(s,'      </div>\n      <div id="settingsJumps" hidden></div>',`        <div class="control-option display-option">
          <label for="displayMode">显示比例</label>
          <select id="displayMode" aria-describedby="displayModeHint" disabled>
            <option value="source">资源比例</option><option value="window">窗口比例</option>
          </select>
          <span id="displayModeHint" class="sr">资源比例保留素材原有比例，可能留边；窗口比例铺满窗口，可能拉伸。</span>
        </div>
      </div>
      <div id="settingsJumps" hidden></div>`);
 const start=s.indexOf('      <details class="storage-box">');
 const end=s.indexOf('</details>',start);
 assert.ok(start>=0&&end>start);
 s=s.slice(0,start)+`      <div id="storageSummary" class="storage-inline" aria-label="设备容量" role="group" aria-busy="false">
        <dl>
          <div><dt>盒子总容量</dt><dd id="storageTotal">–</dd></div>
          <div><dt>盒子可用</dt><dd id="storageAvailable">–</dd></div>
          <div><dt>应用素材用量／配额</dt><dd><span id="storageUsed">–</span> / <span id="storageQuota">–</span></dd></div>
        </dl>
        <p id="storageMessage" class="feedback" role="status" aria-live="polite"></p>
      </div>`+s.slice(end+'</details>'.length);
 write(name,s);
}
let js=read('control.js');
assert.equal(sha(js),'65c0ba5d2d1456bca15becb78c2f25947db12398edcd2c366336c6bf199c8454');
js=patch(js,"  const labels =", "  const displayModes={source:'资源比例',window:'窗口比例'};\n  const labels =");
js=patch(js,"    $('previewEnabled').checked=false; resetPreview(); clearStorage();", "    $('previewEnabled').checked=false; resetPreview(); clearStorage();\n    $('storageSummary').setAttribute('aria-busy','false');");
const oldStorage=`  async function storage() {
    try {
      const {value}=await request('/storage');
      if (!value) throw new Error('storage');
      const fields={storageAvailable:'availableBytes',storageTotal:'totalBytes',storageUsed:'mediaUsedBytes',storageQuota:'mediaQuotaBytes'};
      for (const [id,key] of Object.entries(fields)) $(id).textContent=bytes(value[key]);
      notice('storageMessage','');
    } catch (error) { clearStorage(); fail('storageMessage',error,'未能读取存储信息'); }
  }`;
const newStorage=`  async function storage() {
    const epoch=model.epoch;
    if (model.signedIn!==true || model.storageRequestEpoch===epoch) return;
    model.storageRequestEpoch=epoch;
    $('storageSummary').setAttribute('aria-busy','true');
    notice('storageMessage','正在读取容量…');
    try {
      const {value}=await request('/storage');
      const fields={storageAvailable:'availableBytes',storageTotal:'totalBytes',storageUsed:'mediaUsedBytes',storageQuota:'mediaQuotaBytes'};
      if (!value || !Object.values(fields).every(key=>Number.isFinite(value[key])&&value[key]>=0)) throw new Error('storage');
      for (const [id,key] of Object.entries(fields)) $(id).textContent=bytes(value[key]);
      notice('storageMessage','');
    } catch (error) {
      if(epoch===model.epoch){clearStorage();fail('storageMessage',error,'未能读取容量');}
    } finally {
      if(model.storageRequestEpoch===epoch){
        model.storageRequestEpoch=null;
        if(epoch===model.epoch) $('storageSummary').setAttribute('aria-busy','false');
      }
    }
  }`;
js=patch(js,oldStorage,newStorage);
js=patch(js,"    if (validImageDuration(value.imageDurationMs)) result.imageDurationMs=value.imageDurationMs;","    if (validImageDuration(value.imageDurationMs)) result.imageDurationMs=value.imageDurationMs;\n    if (own(displayModes,value.displayMode)) result.displayMode=value.displayMode;");
js=patch(js,"    $('controlMode').disabled=locked;","    $('controlMode').disabled=locked;\n    $('displayMode').value=setting?.displayMode || 'source';\n    $('displayMode').disabled=locked;");
js=patch(js,"  $('imageDuration').onchange=()=>{",`  $('displayMode').onchange=()=>{
    const selected=$('displayMode').value;
    if (!model.settings || $('displayMode').disabled || !own(displayModes,selected)) return;
    model.settings.displayMode=selected;
    model.settingsDirty=true;renderSettings();
    if (!model.settingsConflict) notice('settingsMessage','未应用的播放设置。');
  };
  $('imageDuration').onchange=()=>{`);
write('control.js',js);
let css=read('control.css');
css=css.split('\n').filter(line=>!/^\s*\.(?:storage|storage-box)\b/.test(line)).join('\n');
css+=`
/* C12: always-visible storage, no extra card or disclosure. */
.storage-inline{margin-block:8px 4px;color:var(--muted);font-size:.82rem}
.storage-inline dl{display:flex;align-items:baseline;flex-wrap:wrap;gap:3px 12px;margin:0}
.storage-inline dl div{display:flex;gap:4px;white-space:nowrap;align-items:baseline}
.storage-inline dd{margin:0;color:var(--text);font-variant-numeric:tabular-nums}
.storage-inline .feedback:not(:empty){margin-top:4px}
.control-strip>.display-option{flex:1 1 10rem}
`;
write('control.css',css);
assert.deepEqual(fs.readFileSync(path.join(dst,'library.html')),fs.readFileSync(path.join(dst,'playlist.html')));
