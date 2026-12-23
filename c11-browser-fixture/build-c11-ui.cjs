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
 assert.ok(s.includes('素材与播放列表'));
 s=s.replaceAll('素材与播放列表','播放列表');
 s=patch(s,'<button id="saveControlOrder" class="primary">保存顺序</button>','<button id="saveControlOrder" class="primary" type="button" data-icon="save" aria-label="保存顺序" title="保存顺序" disabled>保存顺序</button>');
 s=patch(s,'<a class="button" href="/playlist" data-route>管理素材与列表</a>','<a id="editControlPlaylist" class="button" href="/playlist" data-route data-icon="edit" aria-label="编辑播放列表" title="编辑播放列表">编辑播放列表</a>');
 s=patch(s,'<span id="controlDirty" class="badge">未读取</span>','<span id="controlDirty" class="badge" role="status" aria-live="polite">未读取</span>');
 write(name,s);
}
let js=read('control.js');
assert.equal(sha(js),'f49202589aefdab1dddd9934513584bd40e516e50214cb0df65381023368e88c');
js=patch(js,"  const modes = {list:'整表循环',single:'单条循环',returnFirst:'结束回到第一条',custom:'自定义跳转'};",
            "  const modes = {list:'列表循环',single:'单曲循环',returnFirst:'返回待机',custom:'自定义跳转',onDemand:'点播模式'};");
js=patch(js,"    upload:'M12 16V4m-5 5 5-5 5 5M4 16v4h16v-4'","    upload:'M12 16V4m-5 5 5-5 5 5M4 16v4h16v-4',\n    save:'M4 4h13l3 3v13H4zM8 4v6h8V4M8 20v-6h8v6',\n    edit:'M5 19l4-.8 10-10-3.2-3.2-10 10zM13.8 7.05l3.2 3.2M4 20h16'");
js=patch(js,"document.querySelectorAll('button[data-icon]')","document.querySelectorAll('[data-icon]')");
js=patch(js,"const title=isControl?'设备控制':'素材与播放列表';","const title=isControl?'设备控制':'播放列表';");
js=patch(js,"    $('saveControlOrder').disabled=locked || !model.dirty || model.conflict;","    $('saveControlOrder').disabled=locked || !model.dirty || model.conflict;\n    $('saveControlOrder').setAttribute('aria-busy',String(!!model.saving));");
write('control.js',js);
write('control.css',read('control.css'));
assert.deepEqual(fs.readFileSync(path.join(dst,'library.html')),fs.readFileSync(path.join(dst,'playlist.html')));
