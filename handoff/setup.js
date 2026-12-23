'use strict';
(() => {
  const $=id=>document.getElementById(id);
  const start=$('setupLogin'), rotate=$('setupPassword');
  const startButton=start.querySelector('button'), rotateButton=rotate.querySelector('button'), back=$('setupBack');
  const origin=location.origin;
  let busy=false, phase='start';
  function say(message,error=false) {
    $('setupStatus').textContent=message;
    $('setupStatus').classList.toggle('error',error);
  }
  // This page is never bundled into the LAN HTTP service. This browser-side
  // check is supplementary; the dedicated server enforces the real boundary.
  if (location.protocol!=='http:' || location.hostname!=='127.0.0.1' || !location.port) {
    say('请从本机工具打开专用首次设置地址。此页面不能在局域网上设置密码。',true);
    return;
  }
  function clearLogin() { $('factoryUsername').value=''; $('factoryPassword').value=''; }
  function clearNew() { $('newPassword').value=''; $('confirmPassword').value=''; }
  function show() {
    start.hidden=phase!=='start'; rotate.hidden=phase!=='rotate';
    startButton.disabled=busy || phase!=='start';
    rotateButton.disabled=busy || phase!=='rotate';
    back.disabled=busy || phase!=='rotate';
  }
  async function call(path,method,data) {
    if (location.origin!==origin) throw new Error('setup origin changed');
    const controller=new AbortController();
    const timer=setTimeout(()=>controller.abort(),10000);
    try {
      const response=await fetch(path,{
        method,credentials:'same-origin',mode:'same-origin',cache:'no-store',redirect:'error',
        headers:data===undefined?{}:{'Content-Type':'application/json'},
        body:data===undefined?undefined:JSON.stringify(data),
        signal:controller.signal
      });
      if (!response.ok) return {status:response.status};
      return {status:response.status,value:response.status===204?null:await response.json()};
    } finally { clearTimeout(timer); }
  }
  function enter(next,message,error=false) {
    phase=next; clearLogin(); clearNew();show();say(message,error);
    if (phase==='start') $('factoryUsername').focus();
    if (phase==='rotate') $('newPassword').focus();
  }
  start.addEventListener('submit',async event=>{
    event.preventDefault();
    if (busy || phase!=='start') return;
    let username=$('factoryUsername').value,password=$('factoryPassword').value;
    clearLogin();
    if (!username || !password) { say('请输入初始用户名和密码。',true);return; }
    busy=true;show();say('正在验证初始账号…');
    try {
      const pending=call('/setup/session','POST',{username,password});
      username='';password='';
      const result=await pending;
      if (result.status===200 && result.value?.authenticated===true) enter('rotate','初始账号已验证。请设置新密码（12–128 个字符）。');
      else if (result.status===429) say('尝试次数过多，请稍后再试。',true);
      else if (result.status===401) say('初始用户名或密码不正确。',true);
      else say('本机首次设置暂不可用，请从本机工具重新打开。',true);
    } catch { say('无法连接本机设置服务，请从本机工具重新打开。',true); }
    finally { busy=false;show(); }
  });
  rotate.addEventListener('submit',async event=>{
    event.preventDefault();
    if (busy || phase!=='rotate') return;
    let password=$('newPassword').value,confirm=$('confirmPassword').value;
    clearNew();
    if (password.length<12 || password.length>128) { say('新密码需为 12–128 个字符。',true);return; }
    if (password!==confirm) { say('两次输入的新密码不一致，请重新输入。',true);return; }
    busy=true;show();say('正在保存新密码…');
    try {
      const pending=call('/setup/password','PUT',{password});
      password='';confirm='';
      const result=await pending;
      if (result.status===200 && result.value?.setupComplete===true) {
        enter('complete','新密码已保存，首次设置已结束。请关闭本页，另行打开正常管理地址，使用新密码登录。');
      } else if (result.status===401) {
        enter('start','首次设置会话已结束，请重新登录初始账号。',true);
      } else if (result.status===400) {
        say('设备未接受新密码。请设置 12–128 个字符的新密码，并重新输入。',true);
      } else if (result.status===429) {
        say('尝试次数过多，请稍后再试。',true);
      } else {
        say('未能确认设置结果。请先打开正常管理地址，用新密码尝试登录。',true);
      }
    } catch { say('连接已断开，未能确认是否保存。请先打开正常管理地址，用新密码尝试登录。',true); }
    finally { busy=false;show(); }
  });
  back.addEventListener('click',async()=>{
    if (busy || phase!=='rotate') return;
    busy=true;show();clearNew();
    try { await call('/setup/session','DELETE'); }
    catch { /* Re-entering always requires fresh verification. */ }
    finally { busy=false;enter('start','请输入初始账号以继续。'); }
  });
  show();say('请输入初始用户名和密码。');
})();
