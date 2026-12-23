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
 s=patch(s,'<label for="file">选择设备支持的文件</label><input type="file" id="file" aria-describedby="uploadHint" required>',
            '<label for="file">选择素材（可多选）</label><input type="file" id="file" multiple aria-describedby="uploadHint" required>');
 s=patch(s,'静态图片：JPG、JPEG、PNG。','可混选视频和 JPG、JPEG、PNG 图片。');
 s=patch(s,'      <progress id="uploadProgress" hidden max="100"></progress>','      <progress id="uploadProgress" hidden max="100" aria-label="当前文件上传进度"></progress>');
 s=patch(s,'      <p id="mediaMessage" class="feedback" role="status" aria-live="polite"></p>',
   '      <p id="mediaMessage" class="feedback" role="status" aria-live="polite"></p>\n      <ul id="uploadResults" class="upload-results" aria-label="本批上传结果" hidden></ul>');
 write(name,s);
}
let js=read('control.js');
assert.equal(sha(js),'6c65d5c0e6f86d63eb4d758e6331c5825bcba35d8e1f3a2e522f8ff251d03445');
js=patch(js,"  const selectedMedia=new Set();","  const selectedMedia=new Set();\n  let uploadResults=[],activeUpload=null;");
js=patch(js,"    $('file').value = '';","    $('file').value = '';\n    if (activeUpload) activeUpload.abort();\n    uploadResults=[];renderUploadResults();$('uploadProgress').hidden=true;");
js=patch(js,"      removeButton.disabled=model.deleting || model.signedIn!==true;","      removeButton.disabled=model.deleting || model.uploading || model.signedIn!==true;");
js=patch(js,"    $('upload').disabled=model.uploading || model.signedIn!==true;","    $('upload').disabled=model.uploading || model.signedIn!==true;\n    $('file').disabled=model.uploading || model.signedIn!==true;\n    $('reloadMedia').disabled=model.uploading || model.signedIn!==true;\n    $('uploadForm').setAttribute('aria-busy',String(!!model.uploading));");
js=patch(js,"    if (model.deleting || model.signedIn!==true || model.page!=='/playlist') return;","    if (model.deleting || model.uploading || model.signedIn!==true || model.page!=='/playlist') return;");
const start=js.indexOf("  $('uploadForm').addEventListener('submit', async (e) => {");
const stop=js.indexOf('  function normalized(value)',start);
assert.ok(start>=0&&stop>start);
js=js.slice(0,start)+`  function renderUploadResults() {
    const list=$('uploadResults');list.replaceChildren();
    list.hidden=!uploadResults.length;
    for(const item of uploadResults){
      const row=node('li'); row.className='upload-'+item.phase;
      const name=node('span',item.name);name.className='upload-result-name';name.title=item.name;
      const status=node('span',item.message);status.className='upload-result-status';
      row.append(name,status);list.append(row);
    }
  }
  function sendUpload(file,bar,epoch) {
    return new Promise((resolve,reject)=>{
      const xhr=new XMLHttpRequest();
      xhr.open('POST',api+'/media/uploads');
      xhr.setRequestHeader('Content-Type','application/octet-stream');
      xhr.setRequestHeader('X-Filename',encodeURIComponent(file.name));
      const settle=(fn,value)=>{if(activeUpload===xhr) activeUpload=null;fn(value);};
      xhr.upload.onprogress=event=>{if(epoch===model.epoch&&event.lengthComputable&&event.total) bar.value=100*event.loaded/event.total;};
      xhr.onerror=()=>settle(reject,new Error('network'));
      xhr.ontimeout=()=>settle(reject,new Error('timeout'));
      xhr.onabort=()=>settle(reject,new Error('aborted'));
      xhr.onload=()=>{
        if(epoch!==model.epoch) return settle(reject,new HttpError(0,'会话已变更。'));
        if(xhr.status===401) {
          if(activeUpload===xhr) activeUpload=null;
          lock('管理会话已过期，请重新登录。');
          return reject(new HttpError(401,'会话已过期。'));
        }
        if(xhr.status>=200&&xhr.status<300) return settle(resolve);
        let detail;
        try{detail=JSON.parse(xhr.responseText)?.error?.message;}catch{/* non-JSON response */}
        settle(reject,new HttpError(xhr.status,typeof detail==='string'?detail.slice(0,200):'HTTP '+xhr.status));
      };
      activeUpload=xhr;
      try{xhr.send(file);}catch(error){settle(reject,error);}
    });
  }
  $('uploadForm').addEventListener('submit',async(e)=>{
    e.preventDefault();
    if(model.uploading || model.signedIn!==true) return;
    const files=Array.from($('file').files || []);
    if(!files.length) return;
    model.uploading=true;
    const epoch=model.epoch;
    // Hold the selected File objects, but clear the input so a completed item
    // cannot be resent by clicking Submit again.
    $('file').value='';
    uploadResults=files.map(file=>({name:file.name,phase:'pending',message:'等待上传'}));
    const bar=$('uploadProgress');
    renderMedia();renderUploadResults();
    let succeeded=0,failed=0,unknown=0;
    try{
      for(const [index,file] of files.entries()){
        if(epoch!==model.epoch||model.signedIn!==true) return;
        bar.hidden=false;bar.removeAttribute('value');
        const result=uploadResults[index];
        result.phase='running';result.message='上传中';
        notice('mediaMessage','正在上传 '+(index+1)+' / '+files.length+'…');
        renderUploadResults();
        try{
          await sendUpload(file,bar,epoch);
          if(epoch!==model.epoch) return;
          succeeded++;result.phase='ok';result.message='已入库';
        }catch(error){
          if(epoch!==model.epoch || error.status===401) return;
          if(error instanceof HttpError && error.status>0){
            failed++;result.phase='failed';result.message='失败：'+error.message;
          }else{
            unknown++;result.phase='failed';result.message='未确认，请核对素材库';
          }
        }
        renderUploadResults();
      }
      bar.hidden=true;
      let refreshed=true;
      if(succeeded||unknown) [refreshed]=await Promise.all([media(),storage()]);
      if(epoch!==model.epoch) return;
      const summary=['已入库 '+succeeded+' 项'];
      if(failed) summary.push('失败 '+failed+' 项');
      if(unknown) summary.push('未确认 '+unknown+' 项');
      let message=summary.join('，')+'。';
      if(unknown) message+='请核对素材库后再重选。';
      if(!refreshed) message+='素材列表未刷新，请手动刷新。';
      notice('mediaMessage',message,!!(failed||unknown||!refreshed));
    }finally{
      model.uploading=false;bar.hidden=true;activeUpload=null;renderMedia();
    }
  });

`+js.slice(stop);
write('control.js',js);
const css=read('control.css');
write('control.css',css+`
/* C13: show each result without growing the rest of the combined editor. */
.upload-results{list-style:none;margin:6px 0 0;padding:0 2px 0 0;max-height:8.5rem;overflow:auto;font-size:.84rem}
.upload-results li{display:grid;grid-template-columns:minmax(0,1fr) minmax(0,1fr);align-items:start;gap:6px;padding:3px 0;border-bottom:1px solid var(--line)}
.upload-result-name{white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.upload-result-status{color:var(--muted);overflow-wrap:anywhere}
.upload-ok .upload-result-status{color:var(--cyan)}
.upload-failed .upload-result-status{color:var(--error)}
`);
assert.deepEqual(fs.readFileSync(path.join(dst,'library.html')),fs.readFileSync(path.join(dst,'playlist.html')));
