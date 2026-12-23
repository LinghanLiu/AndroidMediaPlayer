'use strict';
const assert=require('node:assert/strict');
const fs=require('node:fs');
const path=require('node:path');
const crypto=require('node:crypto');
const [base,dst]=process.argv.slice(2);
const patch=(s,a,b)=>{assert.equal(s.split(a).length,2,a);return s.replace(a,b);};
let js=fs.readFileSync(path.join(base,'control.js'),'utf8');
assert.equal(crypto.createHash('sha256').update(js).digest('hex'),'bcbeb62a85dbdcf3d5243a858d19ad449146c3b2ec4fddb767b6688980a5bb70');
js=patch(js,"  let uploadResults=[],activeUpload=null;","  let uploadResults=[],activeUpload=null,activeResize=null;");
js=patch(js,"    if (activeUpload) activeUpload.abort();","    if (activeUpload) activeUpload.abort();\n    activeResize?.abort();");
const helpers=String.raw`  // Only the device's exact dimensions rejection can request this fallback.
  // Bounds are applied to original encoded bytes and parsed source dimensions
  // before giving the file to a decoder.
  const resizeLimits={bytes:25*1024*1024,header:1024*1024,sourceSide:16384,
    sourcePixels:48000000,outputSide:2048,outputPixels:2097152,outputBytes:12*1024*1024};
  function canRetryDimensions(error) {
    return error instanceof HttpError&&error.status===422&&error.code==='image_dimensions_exceeded';
  }
  function imageHeader(bytes,size,name) {
    const view=new DataView(bytes.buffer,bytes.byteOffset,bytes.byteLength);
    if (/\.png$/i.test(name)&&bytes.length>=33&&[137,80,78,71,13,10,26,10].every((b,i)=>bytes[i]===b)) {
      if(view.getUint32(8)!==13||view.getUint32(12)!==0x49484452) return null;
      const width=view.getUint32(16),height=view.getUint32(20);
      // APNG control precedes the first IDAT; refuse if we cannot establish
      // the first data chunk within the bounded header.
      for(let off=33,count=0;off+8<=bytes.length&&count<4096;count++){
        const n=view.getUint32(off),type=view.getUint32(off+4);
        if(n>size-off-12||type===0x6163544c||type===0x49454e44) return null;
        if(type===0x49444154) return {width,height,mime:'image/png'};
        off+=12+n;
      }
      return null;
    }
    if(!/\.jpe?g$/i.test(name)||bytes.length<4||bytes[0]!==255||bytes[1]!==216) return null;
    for(let off=2,count=0;off+4<=bytes.length&&count<4096;count++){
      if(bytes[off++]!==255) return null;
      while(off<bytes.length&&bytes[off]===255) off++;
      if(off+2>=bytes.length) return null;
      const marker=bytes[off++];
      if(marker===0xda||marker===0xd9) return null;
      const n=view.getUint16(off);
      if(n<2||off+n>bytes.length) return null;
      if([0xc0,0xc1,0xc2].includes(marker)){
        if(n<8||bytes[off+2]!==8) return null;
        return {width:view.getUint16(off+5),height:view.getUint16(off+3),mime:'image/jpeg'};
      }
      off+=n;
    }
    return null;
  }
  function boundedDimensions(width,height) {
    return width>0&&height>0&&Math.max(width,height)<=resizeLimits.sourceSide&&width*height<=resizeLimits.sourcePixels;
  }
  async function fitOversizeImage(file,epoch) {
    if(file.size<=0||file.size>resizeLimits.bytes||!/\.(?:png|jpe?g)$/i.test(file.name)) return null;
    const controller=new AbortController();
    activeResize=controller;
    const {signal}=controller;
    let previewUrl=null,image=null,canvas=null,stopDecode=null;
    const current=()=>!signal.aborted&&epoch===model.epoch&&model.signedIn===true;
    try{
      const prefix=new Uint8Array(await file.slice(0,resizeLimits.header).arrayBuffer());
      if(!current()) return null;
      const header=imageHeader(prefix,file.size,file.name);
      if(!header||!boundedDimensions(header.width,header.height)) return null;
      previewUrl=URL.createObjectURL(file);
      image=new Image();
      // Standard browser image decode handles JPEG EXIF orientation. Export
      // the oriented pixels; no original EXIF is copied into the new blob.
      await new Promise((resolve,reject)=>{
        stopDecode=()=>reject(new Error('cancelled'));
        signal.addEventListener('abort',stopDecode,{once:true});
        image.src=previewUrl;
        image.decode().then(resolve,reject);
      });
      if(!current()) return null;
      const width=image.naturalWidth,height=image.naturalHeight;
      const pairMatches=(width===header.width&&height===header.height)||(width===header.height&&height===header.width);
      if(!pairMatches||!boundedDimensions(width,height)) return null;
      const scale=Math.min(1,resizeLimits.outputSide/Math.max(width,height),Math.sqrt(resizeLimits.outputPixels/(width*height)));
      if(scale>=1) return null;
      const targetWidth=Math.max(1,Math.floor(width*scale)),targetHeight=Math.max(1,Math.floor(height*scale));
      canvas=document.createElement('canvas');canvas.width=targetWidth;canvas.height=targetHeight;
      const ctx=canvas.getContext('2d',{alpha:header.mime==='image/png'});
      if(!ctx) return null;
      ctx.imageSmoothingEnabled=true;ctx.imageSmoothingQuality='high';ctx.drawImage(image,0,0,targetWidth,targetHeight);
      const blob=await new Promise(resolve=>canvas.toBlob(resolve,header.mime,0.92));
      if(!current()||!blob||blob.type!==header.mime||blob.size<=0||blob.size>resizeLimits.outputBytes) return null;
      return {blob,width:targetWidth,height:targetHeight};
    }catch{return null;}
    finally{
      if(stopDecode) signal.removeEventListener('abort',stopDecode);
      if(image) image.removeAttribute('src');
      if(previewUrl) URL.revokeObjectURL(previewUrl);
      if(canvas) {canvas.width=1;canvas.height=1;}
      if(activeResize===controller) activeResize=null;
    }
  }
`;
js=patch(js,"  function sendUpload(file,bar,epoch) {",helpers+"  function sendUpload(file,bar,epoch,displayName=file.name) {");
js=patch(js,"xhr.setRequestHeader('X-Filename',encodeURIComponent(file.name));","xhr.setRequestHeader('X-Filename',encodeURIComponent(displayName));");
js=patch(js,"        let detail;\n        try{detail=JSON.parse(xhr.responseText)?.error?.message;}catch{/* non-JSON response */}\n        settle(reject,new HttpError(xhr.status,typeof detail==='string'?detail.slice(0,200):'HTTP '+xhr.status));",
`        let detail,code;
        try{const payload=JSON.parse(xhr.responseText)?.error;detail=payload?.message;code=payload?.code;}catch{/* non-JSON response */}
        const error=new HttpError(xhr.status,typeof detail==='string'?detail.slice(0,200):'HTTP '+xhr.status);
        error.code=typeof code==='string'?code:'';
        settle(reject,error);`);
const prior=String.raw`        try{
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
        }`;
const after=String.raw`        let issue=null,scaled=null,attempted=false;
        try{await sendUpload(file,bar,epoch);}
        catch(error){issue=error;}
        if(epoch!==model.epoch || issue?.status===401) return;
        if(canRetryDimensions(issue)){
          result.message='检查等比缩小…';renderUploadResults();
          scaled=await fitOversizeImage(file,epoch);
          if(epoch!==model.epoch) return;
          if(scaled){
            attempted=true;bar.removeAttribute('value');
            result.message='已缩小，正在上传…';renderUploadResults();
            try{await sendUpload(scaled.blob,bar,epoch,file.name);issue=null;}
            catch(error){issue=error;}
            if(epoch!==model.epoch || issue?.status===401) return;
          }
        }
        if(!issue){
          succeeded++;result.phase='ok';
          result.message=attempted?'已等比缩小至 '+scaled.width+'×'+scaled.height+'，已入库':'已入库';
        }else if(issue instanceof HttpError && issue.status>0){
          failed++;result.phase='failed';result.message=(attempted?'缩小后仍失败：':'失败：')+issue.message;
        }else{
          unknown++;result.phase='failed';result.message='未确认，请核对素材库';
        }`;
js=patch(js,prior,after);
fs.writeFileSync(path.join(dst,'control.js'),js,{flag:'wx'});
