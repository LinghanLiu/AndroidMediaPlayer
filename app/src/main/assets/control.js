'use strict';
(() => {
  const $ = (id) => document.getElementById(id);
  const api = '/api/v1';
  const modes = {list:'列表循环',single:'单曲循环',returnFirst:'返回待机',custom:'自定义跳转',onDemand:'点播模式'};
  const displayModes={source:'资源比例',window:'窗口比例'};
  const labels = {idle:'待机',loading:'加载中',preparing:'准备中',buffering:'缓冲中',ready:'就绪',playing:'播放中',paused:'已暂停',stopped:'已停止',ended:'播放结束',completed:'播放结束',error:'播放异常'};
  const own = (object,key) => Object.prototype.hasOwnProperty.call(object,key);
  const model = {page:'',signedIn:null,loginPending:false,epoch:0,state:null,controlItems:[],etag:null,draft:null,dirty:false,conflict:false,saving:false,loadingDraft:false,media:[],uploading:false,command:false,polling:false,scrub:false,adjust:false,drag:null};
  const selectedMedia=new Set();
  let uploadResults=[],activeUpload=null,activeResize=null;
  const kindLabel={image:'图片',video:'视频',audio:'音频'};
  const kindName=(id)=>own(kindLabel,id)?kindLabel[id]:'';
  const titleWithKind=(title,id)=>kindName(id)?'['+kindName(id)+'] '+title:title;
  const validImageDuration=(value)=>Number.isInteger(value)&&value>=250&&value<=600000;
  const policy = {credentials:'same-origin',mode:'same-origin',cache:'no-store',redirect:'error'};
  const node = (tag, value) => {
    const el = document.createElement(tag);
    if (value !== undefined) el.textContent = value;
    return el;
  };
  const iconPaths={
    play:'M8 5l12 7-12 7z',pause:'M9 5v14m6-14v14',
    stop:'M6 6h12v12H6z',previous:'M5 5v14m14-14l-10 7 10 7z',
    next:'M19 5v14M5 5l10 7-10 7z',
    display:'M3 5h18v12H3zM9 21h6m-3-4v4',
    blank:'M3 5h18v12H3zM9 21h6m-3-4v4M5 7l14 8',
    up:'M12 19V5m-6 6 6-6 6 6',down:'M12 5v14m-6-6 6 6 6-6',
    logout:'M10 17l5-5-5-5m5 5H3m9-8h7a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2h-7',
    refresh:'M20 8V4l-3 3m3 1a8 8 0 1 0 0 8',
    upload:'M12 16V4m-5 5 5-5 5 5M4 16v4h16v-4',
    save:'M4 4h13l3 3v13H4zM8 4v6h8V4M8 20v-6h8v6',
    edit:'M5 19l4-.8 10-10-3.2-3.2-10 10zM13.8 7.05l3.2 3.2M4 20h16'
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
  for (const button of document.querySelectorAll('[data-icon]')) useIcon(button,button.dataset.icon,button.textContent.trim());
  for (const button of document.querySelectorAll('button[data-with-icon]')) {
    const label=button.textContent.trim();
    button.setAttribute('aria-label',label);button.title=label;button.classList.add('icon-with-text');
    button.replaceChildren(icon(button.dataset.withIcon),node('span',label));
  }
  function notice(id, value, error = false) {
    $(id).textContent = value;
    $(id).classList.toggle('error', error);
  }
  const option = (value, label) => { const el = node('option', label); el.value = value; return el; };
  const modeOptions = (select) => select.replaceChildren(...Object.entries(modes).map(([id,label]) => option(id,label)));
  modeOptions($('controlMode'));
  class HttpError extends Error {
    constructor(status, message) { super(message); this.status = status; }
  }
  async function request(path, method = 'GET', body, headers = {}) {
    const epoch = model.epoch;
    const login = path === '/session' && method === 'POST';
    const local = new AbortController();
    const timer = setTimeout(()=>local.abort(),login ? 45000 : 10000);
    let res,value=null;
    const readJson = () => res.status !== 204 && /^application\/json\b/i.test(res.headers.get('Content-Type') || '') ? res.json() : null;
    try {
      res = await fetch(api + path, {
        ...policy, method,
        headers: body === undefined ? headers : {'Content-Type':'application/json', ...headers},
        body: body === undefined ? undefined : JSON.stringify(body),
        signal: local.signal
      });
      // Only login keeps its deadline until the JSON response has arrived.
      if (login) value=await readJson();
    } catch (error) {
      if (!login) throw error;
      const kind=local.signal.aborted?'timeout':res?'response':'network';
      const failure=new HttpError(res?.status || 0,'登录未完成。');
      failure.kind=kind;
      throw failure;
    } finally { clearTimeout(timer); }
    if (!login) value=await readJson();
    if (epoch !== model.epoch) throw new HttpError(0, '会话已变更，请重试。');
    if (res.status === 401 && path !== '/session' && !model.loginPending) lock(model.signedIn === true ? '管理会话已过期，请重新登录。' : '请登录后使用管理功能。');
    if (!res.ok) throw new HttpError(res.status, value?.error?.message || '设备返回 HTTP ' + res.status);
    return {value, etag:res.headers.get('ETag')};
  }
  function fail(id, error, fallback) {
    if (error.status === 401) return;
    notice(id, (fallback || '操作失败') + '：' + (error instanceof HttpError ? error.message : '未收到有效设备响应，请检查连接后重试。'), true);
  }
  function lock(reason = '请登录后使用管理功能。') {
    if (model.signedIn !== false) model.epoch++;
    model.signedIn = false;
    resetSync();
    if (model.dirty) {
      model.etag = null;
      model.conflict = true;
    }
    model.state = null;
    model.controlItems = [];
    model.controlRevision = null;
    model.media = [];
    selectedMedia.clear();
    if (!model.dirty) { model.etag = null; model.draft = null; }
    $('file').value = '';
    if (activeUpload) activeUpload.abort();
    activeResize?.abort();
    uploadResults=[];renderUploadResults();$('uploadProgress').hidden=true;
    const lostSettings=model.settingsDirty;
    model.settings=null; model.settingsTag=null; model.settingsDirty=false; model.settingsConflict=false; model.durationInvalid=false;
    $('previewEnabled').checked=false; resetPreview(); clearStorage();
    $('storageSummary').setAttribute('aria-busy','false');
    renderSettings();
    notice('controlMessage','');
    notice('mediaMessage','');
    orderNotice(''); notice('settingsMessage',''); notice('pickerMessage',''); notice('storageMessage','');
    renderMedia(); renderDraft(); renderState(); visibility();
    notice('authMessage', reason + (model.dirty ? ' 本标签页还有未保存的列表草稿。' : '') + (lostSettings ? ' 未应用的播放设置未提交。' : ''));
  }
  function visibility() {
    const signedIn = model.signedIn === true;
    $('publicShell').hidden = signedIn;
    $('auth').hidden = signedIn;
    $('control').hidden = !signedIn || model.page !== '/';
    $('playlist').hidden = !signedIn || model.page !== '/playlist';
    $('logout').hidden = !signedIn;
  }
  function unlock() {
    if (model.signedIn === false) model.epoch++;
    model.signedIn = true;
    visibility();
    revealMediaAlias();
    renderDraft();
    if (model.dirty && model.conflict) orderNotice('原草稿仍在本页，未自动保存。请核对草稿，再重新读取设备列表。',true);
  }
  const loginButton = $('auth').querySelector('button');
  loginButton.disabled = false;
  $('auth').addEventListener('submit', async (e) => {
    e.preventDefault();
    if (loginButton.disabled || model.loginPending || model.signedIn===true) return;
    let username = $('username').value;
    let password = $('password').value;
    $('username').value = '';
    $('password').value = '';
    if (!username || !password) return;
    loginButton.disabled = true;
    model.loginPending=true;
    // Invalidate the startup probe and suspend anonymous reads during login.
    const submitEpoch=++model.epoch;
    notice('authMessage','正在登录，请稍候…');
    let authenticated=false;
    try {
      const pending = request('/session','POST',{username,password});
      username = ''; password = '';
      const {value} = await pending;
      if (submitEpoch!==model.epoch) return;
      if (value?.authenticated !== true) throw new Error('session response');
      unlock();
      authenticated=true;
      notice('authMessage','');
    } catch (error) {
      if (submitEpoch!==model.epoch) return;
      visibility();
      const authFailure = error.status === 400 || error.status === 401 || error.status === 403;
      const message=authFailure?'用户名或密码不正确，请重试。':
        error.status===503?'服务暂忙，请重试。':
        error.kind==='timeout'?'等待登录响应超过 45 秒，请重试。':
        error.kind==='network'?'无法连接管理服务，请检查连接后重试。':
        '未收到有效的登录响应，请重试。';
      notice('authMessage',message,true);
      if (authFailure) $('username').focus();
    } finally { model.loginPending=false;loginButton.disabled=false; }
    if (authenticated) await refreshPage();
  });
  $('logout').addEventListener('click', async () => {
    if (model.loginPending || model.signedIn!==true) return;
    if ((model.dirty||model.settingsDirty) && !confirm('退出后列表草稿保留在此标签页，未应用的播放设置将丢弃。确定退出？')) return;
    try { await request('/session','DELETE'); lock('已退出管理。'); }
    catch (error) {
      if (error.status === 401) lock('管理会话已经结束，请重新登录。');
      else fail(model.page === '/' ? 'controlMessage' : 'listMessage',error,'未能退出');
    }
  });
  function revealMediaAlias() {
    if (model.signedIn===true && model.page==='/playlist' &&
        (location.pathname==='/library' || location.hash==='#mediaLibrary')) {
      $('mediaLibrary').scrollIntoView?.({block:'start'});
    }
  }
  function route(load = true) {
    model.page = ['/playlist','/library'].includes(location.pathname) ? '/playlist' : '/';
    for (const id of ['navControl','navPlaylist']) {
      const link = $(id);
      if (link.getAttribute('href') === model.page) link.setAttribute('aria-current','page');
      else link.removeAttribute('aria-current');
    }
    const isControl=model.page==='/';
    const title=isControl?'设备控制':'播放列表';
    $('publicTitle').textContent=title;
    $('publicDescription').textContent=isControl
      ? '播放控制、音量与画面设置。管理功能仅对已登录用户开放。'
      : '素材管理与播放顺序。登录后才能查看或修改设备内容。';
    document.title=title+' · AndroidMediaPlayer';
    visibility(); previewVisibility(); revealMediaAlias();
    if(load&&model.signedIn!==false) void refreshPage();
  }
  document.addEventListener('click',(e)=>{
    const link=e.target.closest('a[data-route]');
    if (!link || e.defaultPrevented || e.metaKey || e.altKey || e.ctrlKey || e.shiftKey || e.button!==0) return;
    e.preventDefault();
    if (link.pathname===location.pathname && link.hash===location.hash) {
      revealMediaAlias(); return;
    }
    history.pushState(null,'',link.pathname+link.hash);
    if (link.pathname!=='/library' && !link.hash) window.scrollTo(0,0);
    route();
  });
  window.addEventListener('popstate',() => route());
  window.addEventListener('beforeunload',(e) => {
    if (!model.dirty && !model.settingsDirty) return;
    e.preventDefault(); e.returnValue = '';
  });

  function formatTime(ms) {
    if (!Number.isFinite(ms)) return '–';
    const sec = Math.floor(Math.max(0,ms) / 1000);
    return Math.floor(sec/60) + ':' + String(sec%60).padStart(2,'0');
  }
  function renderState() {
    const s = model.state;
    const unavailable = model.signedIn === false || !s || model.stateStale;
    const entry = model.controlItems.find((item) => item.entryId === s?.entryId);
    $('now').textContent = titleWithKind(entry?.name || (s?.entryId ? '当前条目 '+s.entryId : '暂无播放条目'),s?.mediaKind || entry?.mediaKind);
    $('status').textContent = s ? (labels[s.status] || s.status || '未知状态') : '未取得状态';
    $('blankNote').textContent = s?.blank ? '设备画面已黑屏' : '';
    $('online').textContent = unavailable ? (model.stateStale ? '连接中断 · 上次状态' : '等待设备') : '设备已连接';
    $('logout').hidden = model.signedIn !== true;
    useIcon($('blank'),s?.blank?'display':'blank',s?.blank?'取消黑屏':'启用黑屏');
    $('blank').setAttribute('aria-pressed',String(!!s?.blank));
    $('blank').disabled = unavailable || model.command;
    $('volume').disabled = unavailable || model.command;
    if (!model.adjust) {
      $('volume').value = Number.isFinite(s?.volume) ? s.volume : 0;
      $('volumeText').textContent = Number.isFinite(s?.volume) ? s.volume + '%' : '–';
    }
    const duration = Number.isFinite(s?.durationMs) ? s.durationMs : 0;
    $('seek').disabled = unavailable || model.command || duration <= 0;
    if (!model.scrub) {
      $('seek').max = duration;
      $('seek').value = s?.positionMs || 0;
      $('elapsed').textContent = formatTime(s?.positionMs);
    }
    $('duration').textContent = duration > 0 ? formatTime(duration) : '–';
    for (const button of $('transport').querySelectorAll('button')) {
      const a = button.dataset.action;
      button.disabled = unavailable || model.command || (a === 'pause' && s.status !== 'playing') || (a === 'resume' && s.status !== 'paused') || ((a === 'next' || a === 'previous') && !model.controlItems.length);
    }
    const key=[s?.entryId,unavailable,model.command].join('|');
    if (key!==model.controlRenderKey) { model.controlRenderKey=key; renderCompact(); }
  }
  async function state() {
    if (model.polling || model.loginPending || model.signedIn === false) return;
    model.polling = true;
    const epoch = model.epoch;
    try {
      const {value:s} = await request('/state');
      if (!s || typeof s.status !== 'string' || !Number.isFinite(s.stateSeq)) throw new Error('state');
      const old = model.state;
      const invalidated = !old || old.playlistRevision !== s.playlistRevision || s.stateSeq < old.stateSeq;
      model.state = s;
      model.stateStale = false;
      if (model.signedIn === null) unlock();
      renderState();
      if (model.page === '/' && (invalidated || model.controlRevision !== s.playlistRevision)) await controlPlaylist();
    } catch (error) {
      if (epoch === model.epoch && error.status !== 401) {
        model.stateStale = true;
        renderState();
      }
    } finally { model.polling = false; }
  }
  async function controlPlaylist() {
    if (model.loadingDraft || model.saving) return;
    if (!model.dirty) return loadDraft(false, true);
    const revision=model.state?.playlistRevision;
    if (model.fetchingControl) return;
    model.fetchingControl=true;
    try {
      const {value}=await request('/playlist');
      model.controlItems=normalized(value).items;
      model.controlRevision=revision;
      renderCompact(); renderSettings();
    } catch (e) { fail('controlOrderMessage',e,'未能读取当前设备列表'); }
    finally { model.fetchingControl=false; }
  }
  async function playback(action, args = {}) {
    if (model.command || model.signedIn === false || model.stateStale || !model.state) return;
    model.command = true; renderState();
    notice('controlMessage','正在提交指令…');
    try {
      const {value} = await request('/playback','POST',{action,...args});
      notice('controlMessage','已提交，等待设备回报…');
      if (Number.isSafeInteger(value?.commandId)) {
        const until = Date.now() + 10000;
        let result;
        while (Date.now() < until) {
          const {value: current} = await request('/playback?commandId='+value.commandId);
          result = current;
          if (current?.status === 'completed' || current?.status === 'failed') break;
          await new Promise(resolve=>setTimeout(resolve,450));
        }
        if (result?.status === 'failed') notice('controlMessage','设备未能执行指令'+(result.detail?'：'+result.detail:'。请检查设备状态后重试。'),true);
        else if (result?.status === 'completed') notice('controlMessage','已执行。');
        else notice('controlMessage','设备已接收，但还没回报执行结果。请刷新设备后判断是否重试。',true);
      } else notice('controlMessage','已提交。');
      await state();
    } catch (error) { fail('controlMessage',error,'未能确认指令，请先查看设备状态'); }
    finally { model.command = false; renderState(); }
  }
  $('reloadControl').onclick = () => { void state(); void controlPlaylist(); };
  $('transport').onclick = (e) => { const action=e.target.closest('button[data-action]')?.dataset.action;if(action) void playback(action); };
  $('blank').onclick = () => playback(model.state?.blank ? 'unblank':'blank');
  $('seek').oninput = () => { model.scrub=true; $('elapsed').textContent=formatTime(Number($('seek').value)); };
  $('seek').onchange = () => { model.scrub=false; void playback('seek',{positionMs:Number($('seek').value)}); };
  $('seek').onpointercancel = $('seek').onblur = () => { model.scrub=false; renderState(); };
  $('volume').oninput = () => { model.adjust=true; $('volumeText').textContent=$('volume').value+'%'; };
  $('volume').onchange = () => { model.adjust=false; void playback('volume',{volume:Number($('volume').value)}); };
  $('volume').onpointercancel = $('volume').onblur = () => { model.adjust=false; renderState(); };

  function bytes(size) {
    if (!Number.isFinite(size) || size < 0) return '–';
    for (const [unit,divisor] of [['TiB',1099511627776],['GiB',1073741824],['MiB',1048576],['KiB',1024]]) {
      if (size>=divisor) return (size/divisor).toFixed(1)+' '+unit;
    }
    return size+' B';
  }
  function clearStorage() {
    for (const id of ['storageAvailable','storageTotal','storageUsed','storageQuota']) $(id).textContent='–';
  }
  async function storage() {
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
  }
  function selectionUI() {
    $('selectionCount').textContent='已选 '+selectedMedia.size+' 项';
    $('addSelected').disabled=editorLocked() || selectedMedia.size===0;
  }
  function renderMedia() {
    const list=$('mediaItems'); list.replaceChildren();
    if (!model.media.length) list.append(node('li','暂无素材。'));
    for (const item of model.media) {
      const row=node('li');row.className='media-row';
      const label=node('label');label.className='media-pick';
      const checked=node('input');checked.type='checkbox';
      checked.checked=selectedMedia.has(item.id);
      checked.disabled=model.signedIn!==true;
      checked.onchange=()=>{
        if (checked.checked) selectedMedia.add(item.id);
        else selectedMedia.delete(item.id);
        selectionUI();
      };
      const name=node('strong',titleWithKind(item.name,item.mediaKind));name.title=item.name;name.className='ellipsis';
      label.append(checked,name);
      const size=node('span',bytes(item.size));size.className='media-size';
      const removeButton=node('button','删除');removeButton.className='danger';
      removeButton.setAttribute('aria-label','永久删除 '+item.name);
      removeButton.disabled=model.deleting || model.uploading || model.signedIn!==true;
      removeButton.onclick=()=>deleteMedia(item);
      row.append(label,size,removeButton);list.append(row);
    }
    $('upload').disabled=model.uploading || model.signedIn!==true;
    $('file').disabled=model.uploading || model.signedIn!==true;
    $('reloadMedia').disabled=model.uploading || model.signedIn!==true;
    $('uploadForm').setAttribute('aria-busy',String(!!model.uploading));
    selectionUI();
  }
  $('addSelected').onclick=()=>{
    if (editorLocked() || !selectedMedia.size) return;
    const chosen=model.media.filter(item=>selectedMedia.has(item.id));
    for (const item of chosen) {
      const id=Array.from(crypto.getRandomValues(new Uint8Array(16)),b=>b.toString(16).padStart(2,'0')).join('');
      model.draft.items.push({entryId:id,mediaId:item.id,name:item.name,mediaKind:item.mediaKind});
    }
    selectedMedia.clear();
    if (!chosen.length) { renderMedia();return; }
    change();
    notice('pickerMessage','已选入草稿。');
  };
  async function media(message='mediaMessage') {
    try {
      const {value}=await request('/media');
      if (!Array.isArray(value?.items)) throw new Error('media');
      model.media=value.items;
      const ids=new Set(model.media.map(m=>m.id));
      for (const id of selectedMedia) if (!ids.has(id)) selectedMedia.delete(id);
      renderMedia(); return true;
    } catch (e) { fail(message,e,'未能刷新素材'); return false; }
  }
  async function deleteMedia(item) {
    if (model.deleting || model.uploading || model.signedIn!==true || model.page!=='/playlist') return;
    if (!confirm('永久删除「'+item.name+'」？此操作不可恢复。')) return;
    model.deleting=true; renderMedia();
    try {
      await request('/media/'+encodeURIComponent(item.id),'DELETE');
      model.media=model.media.filter(m=>m.id!==item.id);
      selectedMedia.delete(item.id);
      renderMedia();
      notice('mediaMessage','已删除。');
      await Promise.all([media(),storage()]);
    } catch (error) {
      if (error.status===409) notice('mediaMessage','不能删除：此素材仍被播放列表引用。请先从列表移除对应条目并保存。',true);
      else if (error.status===404) { notice('mediaMessage','该素材已不存在，请刷新。',true); }
      else fail('mediaMessage',error,'删除未确认，请刷新素材库');
    } finally { model.deleting=false; renderMedia(); }
  }
  $('reloadMedia').onclick=async()=>{ if ((await Promise.all([media(),storage()]))[0]) notice('mediaMessage',''); };
  function renderUploadResults() {
    const list=$('uploadResults');list.replaceChildren();
    list.hidden=!uploadResults.length;
    for(const item of uploadResults){
      const row=node('li'); row.className='upload-'+item.phase;
      const name=node('span',item.name);name.className='upload-result-name';name.title=item.name;
      const status=node('span',item.message);status.className='upload-result-status';
      row.append(name,status);list.append(row);
    }
  }
  // Only the device's exact dimensions rejection can request this fallback.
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
  function sendUpload(file,bar,epoch,displayName=file.name) {
    return new Promise((resolve,reject)=>{
      const xhr=new XMLHttpRequest();
      xhr.open('POST',api+'/media/uploads');
      xhr.setRequestHeader('Content-Type','application/octet-stream');
      xhr.setRequestHeader('X-Filename',encodeURIComponent(displayName));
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
        let detail,code;
        try{const payload=JSON.parse(xhr.responseText)?.error;detail=payload?.message;code=payload?.code;}catch{/* non-JSON response */}
        const error=new HttpError(xhr.status,typeof detail==='string'?detail.slice(0,200):'HTTP '+xhr.status);
        error.code=typeof code==='string'?code:'';
        settle(reject,error);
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
        let issue=null,scaled=null,attempted=false;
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

  function normalized(value) {
    if (!Array.isArray(value?.items)) throw new Error('playlist');
    return {items:value.items.map(({entryId,mediaId,name,mediaKind})=>({entryId,mediaId,name,mediaKind}))};
  }
  function orderNotice(text,error=false) { notice('listMessage',text,error); notice('controlOrderMessage',text,error); }
  function change() {
    model.dirty=true;
    if (!model.conflict) orderNotice('');
    renderDraft(); renderMedia();
  }
  function move(from,to,source='listItems') {
    const items=model.draft?.items;
    if (!items || model.saving || model.loadingDraft || from<0 || to<0 || from===to || from>=items.length || to>=items.length) return;
    const id=items[from].entryId;
    const preferred=document.activeElement?.dataset.rowAction;
    items.splice(to,0,items.splice(from,1)[0]);
    change();
    const row=Array.from($(source).children).find(row=>row.dataset.entryId===id);
    restoreRowFocus(row,preferred);
  }
  function restoreRowFocus(row,preferred) {
    if(!row) return;
    const targets=Array.from(row.querySelectorAll('button:not(:disabled)'));
    (targets.find(button=>button.dataset.rowAction===preferred)||targets[0])?.focus();
  }
  function remove(entryId) {
    model.draft.items=model.draft.items.filter(item=>item.entryId!==entryId);
    change();
  }
  function dragRow(row,item,index,locked,list) {
    const source=list.id;
    row.draggable=!locked;
    row.dataset.entryId=item.entryId;
    row.ondragstart=(e)=> { if (locked) return; model.drag=item.entryId; e.dataTransfer.effectAllowed='move'; e.dataTransfer.setData('text/plain','playlist-item'); };
    row.ondragover=(e)=> { if (!locked && model.drag && model.drag!==item.entryId) { e.preventDefault(); row.classList.add('over'); } };
    row.ondragleave=()=>row.classList.remove('over');
    row.ondrop=(e)=> { if (!locked && model.drag) { e.preventDefault(); const id=model.drag; model.drag=null; row.classList.remove('over'); move(model.draft.items.findIndex(x=>x.entryId===id),index,source); } };
    row.ondragend=()=> { model.drag=null; for (const item of list.children) item.classList.remove('over'); };
  }
  function itemName(item) { return item.name || model.media.find(m=>m.id===item.mediaId)?.name || item.mediaId; }
  function editorLocked() { return !model.draft || !model.etag || model.saving || model.loadingDraft || model.signedIn!==true; }
  function editorBadge() { return model.saving?'保存中':model.conflict?'版本冲突':model.dirty?'未保存':model.draft?'与设备同步':'未读取'; }
  function renderDraft() {
    const locked=editorLocked();
    $('dirty').textContent=editorBadge();
    $('save').disabled=locked || !model.dirty || model.conflict;
    $('reloadPlaylist').disabled=model.saving || model.loadingDraft || model.signedIn!==true;
    const list=$('listItems'); list.replaceChildren();
    const items=model.signedIn===true?model.draft?.items:null;
    if (!items?.length) list.append(node('li','列表为空或未读取，可从素材库选入。'));
    items?.forEach((item,index)=>{
      const row=node('li');row.className='editor-row';
      const name=itemName(item);
      const position=node('span',index+1); position.className='slot';
      const title=node('strong',titleWithKind(name,item.mediaKind)); title.className='ellipsis';title.title=name;
      const buttons=node('div');buttons.className='editor-actions';
      for (const [label,caption,disabled,action] of [
        ['↑','上移',index===0,()=>move(index,index-1)],
        ['↓','下移',index===items.length-1,()=>move(index,index+1)],
        ['移除','移除',false,()=>remove(item.entryId)]
      ]) {
        const button=node('button',label);button.disabled=locked||disabled;button.onclick=action;
        button.dataset.rowAction=caption==='上移'?'up':caption==='下移'?'down':'remove';
        const accessible=name+'：'+caption;
        if(caption==='上移'||caption==='下移') useIcon(button,caption==='上移'?'up':'down',accessible);
        else {button.title=caption;button.setAttribute('aria-label',accessible);}
        buttons.append(button);
      }
      row.append(position,title,buttons);
      dragRow(row,item,index,locked,list);
      list.append(row);
    });
    renderCompact();
  }
  function renderCompact() {
    const list=$('controlItems');
    const active=document.activeElement;
    const oldRow=active&&list.contains(active)?active.closest('li[data-entry-id]'):null;
    const oldAction=oldRow?active.dataset.rowAction:null;
    list.replaceChildren();
    const items=model.signedIn===true ? model.draft?.items || model.controlItems : [];
    const filter=$('controlSearch').value.trim().toLowerCase();
    const locked=editorLocked();
    $('controlDirty').textContent=editorBadge();
    $('saveControlOrder').disabled=locked || !model.dirty || model.conflict;
    $('saveControlOrder').setAttribute('aria-busy',String(!!model.saving));
    $('reloadControlOrder').disabled=model.saving || model.loadingDraft || model.signedIn!==true;
    if (!items.length) list.append(node('li','暂无播放条目。'));
    for (const [index,item] of items.entries()) {
      const name=itemName(item);
      if (filter && !String(name).toLowerCase().includes(filter)) continue;
      const row=node('li'); row.className='track';
      const current=model.state?.entryId===item.entryId;
      row.classList.toggle('current',current);
      const slot=node('span',current?'▶':index+1); slot.className='slot';
      if (current) slot.setAttribute('aria-label','当前播放条目');
      const play=node('button');play.className='track-title';play.title=name;
      play.setAttribute('aria-label','播放 '+name);play.dataset.rowAction='play';
      play.append(icon('play'),node('span',titleWithKind(name,item.mediaKind)));
      if (current) play.setAttribute('aria-current','true');
      const exists=model.controlItems.some(e=>e.entryId===item.entryId);
      play.disabled=!exists || !model.state || model.stateStale;
      play.setAttribute('aria-disabled',String(play.disabled||model.command));
      play.onclick=()=>playback('play',{entryId:item.entryId});
      const nudge=node('div');nudge.className='nudges';
      for (const [label,delta] of [['↑',-1],['↓',1]]) {
        const button=node('button',label);
        const action=delta<0?'上移':'下移';button.dataset.rowAction=delta<0?'up':'down';useIcon(button,button.dataset.rowAction,name+'：'+action);
        button.disabled=locked || !!filter || index+delta<0 || index+delta>=items.length;
        button.onclick=()=>move(index,index+delta,'controlItems'); nudge.append(button);
      }
      row.append(slot,play,nudge);
      dragRow(row,item,index,locked || !!filter,list);
      list.append(row);
    }
    if (filter&&!list.children.length) list.append(node('li','没有匹配的条目。'));
    if (oldRow&&oldAction) restoreRowFocus(Array.from(list.children).find(row=>row.dataset.entryId===oldRow.dataset.entryId),oldAction);
  }
  $('controlSearch').oninput=renderCompact;
  async function loadDraft(allowDiscard=false, quiet=false) {
    if (model.loadingDraft || model.saving || (model.dirty&&!allowDiscard)) return;
    const revision=model.state?.playlistRevision;
    model.loadingDraft=true; renderDraft(); renderMedia();
    try {
      const {value,etag}=await request('/playlist');
      if (!etag || etag.startsWith('W/')) throw new HttpError(0,'设备没有返回可用于保存的 ETag。');
      model.draft=normalized(value);
      model.controlItems=model.draft.items.slice(); model.controlRevision=revision;
      model.etag=etag; model.dirty=false; model.conflict=false;
      if (!quiet) orderNotice('');
    } catch (error) { if(error.status!==401) orderNotice('未能读取设备列表，请检查连接后重试。',true); }
    finally { model.loadingDraft=false; renderDraft(); renderMedia(); renderSettings(); renderState(); }
  }
  $('reloadPlaylist').onclick=$('reloadControlOrder').onclick=()=>{
    if (model.dirty&&!confirm('重新读取会放弃此标签页的列表草稿，确定继续？')) return;
    return loadDraft(true);
  };
  $('save').onclick=$('saveControlOrder').onclick=async()=>{
    if (!model.etag || !model.draft || model.saving || model.conflict) return;
    if (model.page==='/' && (model.draft.items.length!==model.controlItems.length ||
        model.draft.items.some(item=>!model.controlItems.some(old=>old.entryId===item.entryId))) &&
       !confirm('当前草稿还包含添加或移除条目的更改。保存将同步整个列表。确定保存？')) return;
    model.saving=true; renderDraft(); renderMedia();
    try {
      const {value,etag}=await request('/playlist','PUT',{items:model.draft.items.map(({entryId,mediaId,name})=>({entryId,mediaId,name}))},{'If-Match':model.etag});
      model.draft=normalized(value);
      model.controlItems=model.draft.items.slice(); model.controlRevision=null;
      model.etag=etag&&!etag.startsWith('W/')?etag:null;
      model.dirty=false;
      orderNotice(model.etag?'已保存。':'设备已接受保存；请重新读取列表后再编辑。',!model.etag);
      if (!model.settingsDirty) void loadSettings(true);
    } catch (error) {
      if (error.status===409 || error.status===412) {
        model.conflict=true;
        orderNotice('设备列表已被修改。草稿仍在本页，未覆盖设备。请核对草稿，再重新读取设备列表。',true);
      } else if (error.status!==401) orderNotice('未能确认保存，请重新读取设备列表。',true);
    } finally { model.saving=false; renderDraft(); renderMedia(); renderSettings(); renderState(); }
  };

  const validTransitionDuration=ms=>ms===0 || ms===400 || ms===1000;
  function settingsValue(value) {
    if (!own(modes,value?.repeatMode) || !value.customNext || typeof value.customNext!=='object' || Array.isArray(value.customNext)) throw new Error('settings');
    // Settings and playlist have independent versions; a fresh settings map can
    // legitimately contain IDs missing from our current playlist snapshot.
    const customNext=Object.create(null);
    for (const [from,to] of Object.entries(value.customNext)) {
      if (typeof to!=='string') throw new Error('settings mapping');
      customNext[from]=to;
    }
    const result={repeatMode:value.repeatMode,customNext};
    if (validImageDuration(value.imageDurationMs)) result.imageDurationMs=value.imageDurationMs;
    if (own(displayModes,value.displayMode)) result.displayMode=value.displayMode;
    if (validTransitionDuration(value.transitionDurationMs)) result.transitionDurationMs=value.transitionDurationMs;
    return result;
  }
  function renderSettings() {
    const setting=model.signedIn===true?model.settings:null;
    const locked=!setting || !model.settingsTag || model.settingsSaving || model.settingsLoading;
    $('controlMode').value=setting?.repeatMode || '';
    $('controlMode').disabled=locked;
    $('displayMode').value=setting?.displayMode || 'source';
    $('displayMode').disabled=locked;
    $('transitionDuration').value=String(setting?.transitionDurationMs ?? 1000);
    $('transitionDuration').disabled=locked;
    $('saveSettings').disabled=locked || !model.settingsDirty || model.settingsConflict || model.durationInvalid;
    const imageDuration=$('imageDuration');
    if (!model.durationInvalid) imageDuration.value=validImageDuration(setting?.imageDurationMs)?String(setting.imageDurationMs/1000):'';
    imageDuration.disabled=locked;
    $('reloadSettings').disabled=model.settingsSaving || model.settingsLoading || model.signedIn!==true;
    const box=$('settingsJumps');box.replaceChildren();
    box.hidden=setting?.repeatMode!=='custom';
    if (box.hidden) return;
    const loadedIds=new Set(model.controlItems.map(entry=>entry.entryId));
    const unseenRules=Object.keys(setting.customNext).filter(from=>!loadedIds.has(from)).length;
    if (unseenRules) box.append(node('p','另有 '+unseenRules+' 条跳转规则不在当前列表快照中，保存时仍会保留。'));
    if (!model.controlItems.length) box.append(node('p','列表尚无可编辑条目。'));
    for (const [index,item] of model.controlItems.entries()) {
      const row=node('div');row.className='setting';
      const label=node('label',(index+1)+'. '+itemName(item));label.title=itemName(item);
      const pick=node('select');pick.id='jump-'+index;label.htmlFor=pick.id;
      pick.append(option('','按列表顺序'));
      for (const entry of model.controlItems) pick.append(option(entry.entryId,'跳转到 '+itemName(entry)));
      const selected=setting.customNext[item.entryId]||'';
      if (selected&&!loadedIds.has(selected)) pick.append(option(selected,'跳转到尚未读取的条目（已保留）'));
      pick.value=selected; pick.disabled=locked;
      pick.onchange=()=>{
        if (pick.value) setting.customNext[item.entryId]=pick.value;
        else delete setting.customNext[item.entryId];
        model.settingsDirty=true; $('saveSettings').disabled=model.settingsConflict || model.durationInvalid;
        if (!model.settingsConflict) notice('settingsMessage','未应用的播放设置。');
      };
      row.append(label,pick);box.append(row);
    }
  }
  async function loadSettings(quiet=false) {
    if (model.signedIn!==true || model.settingsSaving || model.settingsLoading) return;
    model.settingsLoading=true;renderSettings();
    try {
      const {value,etag}=await request('/player-settings');
      if (!etag||etag.startsWith('W/')) throw new Error('settings etag');
      model.settings=settingsValue(value); model.settingsTag=etag;
      model.settingsDirty=false; model.settingsConflict=false; model.durationInvalid=false;
      if (!quiet) notice('settingsMessage','已读取设备设置。');
    } catch (e) { fail('settingsMessage',e,'未能读取播放设置'); }
    finally { model.settingsLoading=false;renderSettings(); }
  }
  $('reloadSettings').onclick=()=>{
    if (model.settingsDirty&&!confirm('重新读取会放弃尚未应用的播放设置，确定继续？')) return;
    return loadSettings();
  };
  $('controlMode').onchange=()=>{
    if (!model.settings || !own(modes,$('controlMode').value)) return;
    model.settings.repeatMode=$('controlMode').value;
    model.settingsDirty=true; renderSettings();
    if (!model.settingsConflict) notice('settingsMessage','未应用的播放设置。');
  };
  $('displayMode').onchange=()=>{
    const selected=$('displayMode').value;
    if (!model.settings || $('displayMode').disabled || !own(displayModes,selected)) return;
    model.settings.displayMode=selected;
    model.settingsDirty=true;renderSettings();
    if (!model.settingsConflict) notice('settingsMessage','未应用的播放设置。');
  };
  $('transitionDuration').onchange=()=>{
    const control=$('transitionDuration');
    if (!model.settings || control.disabled || !['0','400','1000'].includes(control.value)) return;
    model.settings.transitionDurationMs=Number(control.value);
    model.settingsDirty=true;renderSettings();
    if (!model.settingsConflict) notice('settingsMessage','未应用的播放设置。');
  };
  $('imageDuration').onchange=()=>{
    if (!model.settings||$('imageDuration').disabled) return;
    const seconds=Number($('imageDuration').value);
    const asMillis=seconds*1000;
    const millis=Math.round(asMillis);
    model.durationInvalid=!validImageDuration(millis) || Math.abs(millis-asMillis)>1e-7;
    if (model.durationInvalid) {
      $('saveSettings').disabled=true;
      notice('settingsMessage','图片停留时间须为 0.25–600 秒，最多三位小数。',true);
      return;
    }
    model.settings.imageDurationMs=millis;
    model.settingsDirty=true;renderSettings();
    if (!model.settingsConflict) notice('settingsMessage','未应用的播放设置。');
  };
  $('saveSettings').onclick=async()=>{
    if (!model.settings?.repeatMode || !model.settingsTag || model.settingsSaving || model.settingsConflict || model.durationInvalid) return;
    model.settingsSaving=true;renderSettings();
    try {
      const {value,etag}=await request('/player-settings','PUT',settingsValue(model.settings),{'If-Match':model.settingsTag});
      model.settings=settingsValue(value);model.settingsTag=etag&&!etag.startsWith('W/')?etag:null;
      model.settingsDirty=false;
      notice('settingsMessage','已应用。');
    } catch (e) {
      if (e.status===409 || e.status===412) {
        model.settingsConflict=true;
        notice('settingsMessage','设备播放设置已变更，草稿没有覆盖。请重新读取设备设置。',true);
      } else fail('settingsMessage',e,'未能应用播放设置');
    } finally { model.settingsSaving=false;renderSettings(); }
  };

  let previewUrl=null, previewBusy=false, previewLast=-Infinity, previewEpoch=0, previewSeen=false;
  let previewController=null;
  function setPreviewImage(url) {
    if (previewUrl) URL.revokeObjectURL(previewUrl);
    previewUrl=url;
    const img=$('previewImage');
    img.hidden=!url;
    if (url) img.src=url;
    else img.removeAttribute('src');
  }
  function resetPreview() {
    previewEpoch++;
    previewController?.abort();
    setPreviewImage(null);
    $('previewImage').classList.remove('stale');
    $('previewStatus').textContent='预览已关闭。';
  }
  function previewIsVisible() {
    if (model.signedIn!==true || model.page!=='/' || !$('previewEnabled').checked || document.hidden) return false;
    const bounds=$('previewTile').getBoundingClientRect();
    return bounds.bottom>0 && bounds.top<window.innerHeight && bounds.right>0 && bounds.left<window.innerWidth;
  }
  function stalePreview(text) {
    $('previewImage').classList.toggle('stale',!!previewUrl);
    $('previewStatus').textContent=text+(previewUrl?'（保留上一帧）':'');
  }
  function previewVisibility() {
    if (!$('previewEnabled').checked || model.signedIn!==true) return;
    if (!previewIsVisible()) {
      if (previewSeen) { previewSeen=false; previewEpoch++; previewController?.abort(); }
      stalePreview('预览刷新已暂停');
      return;
    }
    previewSeen=true;
  }
  async function preview() {
    if (!$('previewEnabled').checked || model.signedIn!==true) return;
    previewVisibility();
    if (!previewSeen || previewBusy || Date.now()-previewLast<1000) return;
    previewLast=Date.now();previewBusy=true;
    const epoch=previewEpoch,session=model.epoch;
    const controller=new AbortController();previewController=controller;
    const timer=setTimeout(()=>controller.abort(),5000);
    try {
      const response=await fetch(api+'/preview.jpg',{...policy,signal:controller.signal});
      if (epoch!==previewEpoch || session!==model.epoch || !previewIsVisible()) return;
      if (response.status===401) { lock('管理会话已过期，请重新登录。');return; }
      if (response.status===204) { stalePreview('暂无新鲜预览');return; }
      const ageHeader=response.headers.get('X-Preview-Age-Ms');
      const age=ageHeader===null?NaN:Number(ageHeader);
      if (!response.ok || !/^image\/jpeg\b/i.test(response.headers.get('Content-Type')||'') || !Number.isFinite(age) || age<0 || age>2500) {
        stalePreview('预览不可用或已过期');return;
      }
      const blob=await response.blob();
      if (epoch!==previewEpoch || session!==model.epoch || !previewIsVisible()) return;
      if (!blob.size) { stalePreview('暂无新鲜预览');return; }
      const w=Number(response.headers.get('X-Preview-Width')),h=Number(response.headers.get('X-Preview-Height'));
      setPreviewImage(URL.createObjectURL(blob));
      $('previewImage').classList.remove('stale');
      const kind=kindName(response.headers.get('X-Preview-Media-Kind'));
      $('previewStatus').textContent='设备预览'+(kind?' · '+kind:'')+(Number.isInteger(w)&&Number.isInteger(h)&&w>0&&h>0?' · '+w+'×'+h:'')+' · '+age+' ms 前';
    } catch {
      if (epoch===previewEpoch&&session===model.epoch) stalePreview('暂未收到新鲜预览');
    } finally { clearTimeout(timer);previewBusy=false;previewController=null; }
  }
  $('previewImage').onerror=()=>{ if (previewUrl) { setPreviewImage(null);stalePreview('预览图像无法显示'); } };
  $('previewEnabled').onchange=()=>{
    if (!$('previewEnabled').checked) { previewSeen=false;resetPreview(); return; }
    $('previewStatus').textContent='等待设备返回预览…';
    return preview();
  };
  document.addEventListener('visibilitychange',previewVisibility);
  // The playback console owns the only browser session. Sync uses the same
  // request/expiry path; credentials and peer certificates are never UI inputs.
  const syncPanel = $('paired-sync');
  const syncStatus = $('paired-sync-state');
  const syncStart = $('paired-sync-start');
  const syncStop = $('paired-sync-stop');
  const syncPhases = {
    unpaired:'还未添加同步设备', unavailable:'暂不可用', linking:'等待另一台设备',
    clocking:'正在对时', ready:'已连接，可以同步播放', preparing:'准备播放',
    scheduled:'等待同步起播', playing:'正在同步播放', error:'设备连接或同步中断'
  };
  let syncVersion=0,syncPoll=null,syncCommand=null;
  function resetSync() {
    syncVersion++;
    syncPoll=syncCommand=null;
    if (!syncPanel) return;
    syncPanel.hidden=true;
    syncStart.disabled=syncStop.disabled=true;
    syncStatus.textContent='';
  }
  function syncIsActive() {
    return !!syncPanel && model.signedIn === true && model.page === '/' && !model.loginPending;
  }
  async function refreshSync() {
    if (!syncIsActive() || syncPoll !== null || syncCommand !== null) return;
    const current = syncVersion, task = {};
    syncPoll=task;
    try {
      const {value:s} = await request('/sync');
      if (current!==syncVersion || !syncIsActive()) return;
      if (!s || s.enabled!==true) { resetSync(); return; }
      syncPanel.hidden=false;
      const role=s.role==='leader'?'主机':s.role==='follower'?'从机':'尚未设置';
      syncStatus.textContent=(syncPhases[s.phase] || '同步状态未知')+' · '+role;
      syncStart.disabled=s.role!=='leader' || s.phase!=='ready' || !s.clockReady;
      syncStop.disabled=!s.sessionActive && s.phase!=='scheduled' && s.phase!=='preparing';
    } catch (error) {
      if (current!==syncVersion || !syncIsActive()) return;
      if (error.status===404) { resetSync(); return; }
      syncStart.disabled=syncStop.disabled=true;
      syncStatus.textContent='暂未读到同步状态';
    } finally {
      if (syncPoll===task) syncPoll=null;
    }
  }
  async function submitSync(action) {
    if (!syncIsActive() || syncCommand || (action==='start'?syncStart:syncStop).disabled) return;
    const current=++syncVersion, task={};
    syncPoll=null; syncCommand=task;
    syncStart.disabled=syncStop.disabled=true;
    try {
      await request('/sync','POST',{action});
      if (current===syncVersion && syncIsActive()) syncStatus.textContent='指令已发送，等待设备确认';
    } catch (error) {
      if (current===syncVersion && syncIsActive()) syncStatus.textContent=error.message || '同步指令未完成';
    } finally {
      if (syncCommand===task) syncCommand=null;
    }
  }
  if (syncPanel) {
    syncStart.onclick=()=>submitSync('start');
    syncStop.onclick=()=>submitSync('stop');
    setInterval(()=>{ if(!document.hidden) void refreshSync(); },1500);
  }
  async function refreshPage() {
    if (model.loginPending) return;
    await state();
    if (model.signedIn!==true) return;
    if (model.page==='/') {
      void refreshSync();
      if (!model.state || model.controlRevision!==model.state.playlistRevision) await controlPlaylist();
      if (!model.settings) await loadSettings(true);
    } else {
      await Promise.all([media(),storage(),model.draft?null:loadDraft()]);
      revealMediaAlias();
    }
  }
  route(false);renderState();renderMedia();renderDraft();renderSettings();void refreshPage();
  setInterval(()=>{ if(!document.hidden&&model.page==='/'&&model.signedIn===true&&!model.loginPending) void state(); },1100);
  setInterval(()=>{ void preview(); },1000);
})();
