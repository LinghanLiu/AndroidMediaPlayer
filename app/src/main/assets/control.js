'use strict';
(() => {
  const $ = (id) => document.getElementById(id);
  const api = '/api/v1';
  const modes = {list:'列表循环',single:'单曲循环',returnFirst:'回到第一个',onDemand:'播完黑屏',custom:'自定义'};
  const displayModes={source:'资源比例',window:'窗口比例'};
  const labels = {idle:'待机',loading:'加载中',preparing:'准备中',buffering:'缓冲中',ready:'就绪',playing:'播放中',paused:'已暂停',stopped:'已停止',ended:'播放结束',completed:'播放结束',error:'播放异常'};
  const own = (object,key) => Object.prototype.hasOwnProperty.call(object,key);
  const model = {page:'',signedIn:null,loginPending:false,epoch:0,state:null,controlItems:[],etag:null,draft:null,dirty:false,conflict:false,saving:false,loadingDraft:false,media:[],mediaFilter:'all',mediaSort:'default',sideTab:'queue',uploading:false,command:false,polling:false,scrub:false,adjust:false,drag:null};
  const selectedMedia=new Set();
  let uploadResults=[],activeUpload=null,activeResize=null;
  const kindLabel={image:'图片',video:'视频',audio:'音频',ndi:'NDI',welcome:'欢迎词'};
  const kindName=(id)=>own(kindLabel,id)?kindLabel[id]:'';
  const kindTag=(id)=>{
    const label=kindName(id);
    if (!label) return null;
    const tag=node('span',label);
    tag.className='kind-tag '+id;
    return tag;
  };
  const titleWithKind=(title,id)=>kindName(id)?'['+kindName(id)+'] '+title:title;
  const validImageDuration=(value)=>Number.isInteger(value)&&value>=250&&value<=600000;
  const validOptionalDuration=(value)=>value===-1||(Number.isInteger(value)&&value>=250&&value<=600000);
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
  function useIconWithText(button,name,text,label=text) {
    button.setAttribute('aria-label',label);button.title=label;
    button.classList.add('icon-with-text');
    button.dataset.renderedIcon=name;
    button.replaceChildren(icon(name),node('span',text));
  }
  function setBadgeTone(el,tone) {
    el.classList.remove('live','accent','warn','danger');
    if (tone) el.classList.add(tone);
  }
  for (const button of document.querySelectorAll('[data-icon]')) useIcon(button,button.dataset.icon,button.textContent.trim());
  for (const button of document.querySelectorAll('button[data-with-icon]')) {
    const label=button.textContent.trim();
    useIconWithText(button,button.dataset.withIcon,label);
  }
  function notice(id, value, error = false) {
    $(id).textContent = value;
    $(id).classList.toggle('error', error);
  }
  let activeUiDialogCancel = null;
  function openUiDialog({title = '确认操作', message = '', mode = 'confirm', defaultValue = '', suffix = '', confirmText = '确定', cancelText = '取消', danger = false} = {}) {
    if (activeUiDialogCancel) activeUiDialogCancel();
    const modal = $('uiDialogModal');
    const form = $('uiDialogForm');
    const titleEl = $('uiDialogTitle');
    const msgEl = $('uiDialogMessage');
    const inputWrap = $('uiDialogInputWrap');
    const inputEl = $('uiDialogInput');
    const suffixEl = $('uiDialogSuffix');
    const cancelBtn = $('uiDialogCancel');
    const confirmBtn = $('uiDialogConfirm');
    const closeBtn = $('uiDialogClose');
    if (!modal || !form) {
      return Promise.resolve(mode === 'prompt' ? window.prompt(message, defaultValue) : window.confirm(message));
    }
    titleEl.textContent = title;
    msgEl.textContent = message;
    msgEl.hidden = !message;
    const isPrompt = mode === 'prompt';
    inputWrap.hidden = !isPrompt;
    inputEl.value = isPrompt ? String(defaultValue ?? '') : '';
    inputEl.required = isPrompt;
    suffixEl.textContent = suffix || '';
    suffixEl.hidden = !isPrompt || !suffix;
    cancelBtn.textContent = cancelText;
    confirmBtn.textContent = confirmText;
    confirmBtn.classList.toggle('danger', !!danger);
    confirmBtn.classList.toggle('primary', !danger);
    modal.hidden = false;
    return new Promise((resolve) => {
      let settled = false;
      const finish = (val) => {
        if (settled) return;
        settled = true;
        activeUiDialogCancel = null;
        modal.hidden = true;
        form.onsubmit = null;
        cancelBtn.onclick = null;
        closeBtn.onclick = null;
        modal.onclick = null;
        document.removeEventListener('keydown', onKey);
        resolve(val);
      };
      const cancel = () => finish(isPrompt ? null : false);
      const onKey = (e) => { if (e.key === 'Escape') { e.preventDefault(); cancel(); } };
      activeUiDialogCancel = cancel;
      form.onsubmit = (e) => { e.preventDefault(); finish(isPrompt ? inputEl.value : true); };
      cancelBtn.onclick = cancel;
      closeBtn.onclick = cancel;
      modal.onclick = (e) => { if (e.target === modal) cancel(); };
      document.addEventListener('keydown', onKey);
      setTimeout(() => {
        if (isPrompt) { inputEl.focus(); inputEl.select(); }
        else { (danger ? cancelBtn : confirmBtn).focus(); }
      }, 0);
    });
  }
  const uiConfirm = (message, opts = {}) => openUiDialog({mode: 'confirm', message, ...opts});
  const uiPrompt = (message, defaultValue = '', opts = {}) => openUiDialog({mode: 'prompt', message, defaultValue, ...opts});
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
    if (!res.ok) {
      const httpError = new HttpError(res.status, value?.error?.message || '设备返回 HTTP ' + res.status);
      httpError.code = value?.error?.code;
      throw httpError;
    }
    return {value, etag:res.headers.get('ETag')};
  }
  function fail(id, error, fallback) {
    if (error.status === 401) return;
    notice(id, (fallback || '操作失败') + '：' + (error instanceof HttpError ? error.message : '未收到有效设备响应，请检查连接后重试。'), true);
  }
  function lock(reason = '请登录后使用管理功能。') {
    if (model.signedIn !== false) model.epoch++;
    model.signedIn = false;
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
    $('selectedFilesNote').textContent = '';
    setUploadDrawer(false);
    if (activeUpload) activeUpload.abort();
    activeResize?.abort();
    uploadResults=[];renderUploadResults();$('uploadProgress').hidden=true;
    const lostSettings=model.settingsDirty;
    model.settings=null; model.settingsTag=null; model.settingsDirty=false; model.settingsConflict=false; model.durationInvalid=false;
    model.sync=null; model.syncDirty=false; model.syncSaving=false;
    $('previewEnabled').checked=false; resetPreview(); clearStorage();
    $('storageSummary').setAttribute('aria-busy','false');
    renderSettings(); renderSync();
    notice('controlMessage','');
    notice('mediaMessage','');
    orderNotice(''); notice('settingsMessage',''); notice('pickerMessage',''); notice('storageMessage','');
    renderMedia(); renderDraft(); renderState(); visibility();
    notice('authMessage', reason + (model.dirty ? ' 本标签页还有未保存的列表草稿。' : '') + (lostSettings ? ' 未应用的播放设置未提交。' : ''));
  }
  function visibility() {
    const signedIn = model.signedIn === true;
    $('authShell').hidden = signedIn;
    $('publicShell').hidden = signedIn;
    $('auth').hidden = signedIn;
    $('mainNav').hidden = !signedIn;
    $('topActions').hidden = !signedIn;
    $('control').hidden = !signedIn || model.page !== '/';
    $('playlist').hidden = !signedIn || model.page !== '/playlist';
    $('logout').hidden = !signedIn;
  }
  function setSideTab(tab) {
    model.sideTab = tab === 'settings' ? 'settings' : 'queue';
    const isQueue = model.sideTab === 'queue';
    $('controlQueue').hidden = !isQueue;
    $('settingsCard').hidden = isQueue;
    $('tabQueueBtn').classList.toggle('active', isQueue);
    $('tabQueueBtn').setAttribute('aria-selected', String(isQueue));
    $('tabSettingsBtn').classList.toggle('active', !isQueue);
    $('tabSettingsBtn').setAttribute('aria-selected', String(!isQueue));
  }
  $('tabQueueBtn').onclick = () => setSideTab('queue');
  $('tabSettingsBtn').onclick = () => setSideTab('settings');
  function setUploadDrawer(open) {
    $('uploadDrawer').hidden = !open;
    $('toggleUploadDrawer').setAttribute('aria-expanded', String(!!open));
  }
  $('toggleUploadDrawer').onclick = () => setUploadDrawer($('uploadDrawer').hidden);
  $('closeUploadDrawer').onclick = () => { if (!model.uploading) setUploadDrawer(false); };
  let lastForegroundActivity = -Infinity;
  function renewOnForegroundActivity(event) {
    // Passive status/preview polling and script-generated input never signal user activity.
    if (!event.isTrusted || event.repeat || document.hidden || model.signedIn !== true || model.loginPending) return;
    const time = performance.now();
    if (time - lastForegroundActivity < 60000) return;
    lastForegroundActivity = time;
    void request('/session/activity','POST').catch(() => {});
  }
  for (const type of ['pointerdown','keydown','wheel'])
    document.addEventListener(type,renewOnForegroundActivity,{passive:true});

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
      $('username').value = '';
      unlock();
      authenticated=true;
      notice('authMessage','');
    } catch (error) {
      if (submitEpoch!==model.epoch) return;
      visibility();
      const authFailure = error.status === 401 && error.code === 'invalid_credentials';
      const message=authFailure?'用户名或密码不正确，请重试。':
        error.status===403?'此连接无法登录，请检查设备管理页面。':
        error.status===503?'服务暂忙，请稍候再试。':
        error.status===400?'登录信息未能提交，请检查后重试。':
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
    if ((model.dirty||model.settingsDirty) && !(await uiConfirm('退出后列表草稿保留在此标签页，未应用的播放设置将丢弃。确定退出？', {title: '退出登录', confirmText: '确定退出'}))) return;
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
    const title=isControl?'设备控制':'列表与素材';
    $('publicTitle').textContent=title;
    $('publicDescription').textContent=isControl
      ? '播放控制、音量与画面设置。管理功能仅对已登录用户开放。'
      : '素材管理与播放顺序。登录后才能查看或修改设备内容。';
    document.title=title+' · 智播系统';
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
    const disconnected = model.signedIn === false || !s || model.stateStale;
    const displayMissing = s?.status === 'display_unavailable';
    const unavailable = disconnected || displayMissing;
    const entry = model.controlItems.find((item) => item.entryId === s?.entryId);
    const nowTitle = entry?.name || (s?.entryId ? '当前条目 ' + s.entryId : '暂无播放条目');
    const nowKind = s?.mediaKind || entry?.mediaKind;
    const nowTag = kindTag(nowKind);
    const nowSpan = node('span', nowTitle); nowSpan.className = 'ellipsis'; nowSpan.title = nowTitle;
    $('now').replaceChildren(...(nowTag ? [nowTag, nowSpan] : [nowSpan]));
    $('status').textContent = displayMissing ? '请在盒子上打开播放器后再控制播放' :
      s ? (labels[s.status] || s.status || '未知状态') : '未取到状态';
    setBadgeTone($('status'), displayMissing || s?.status === 'paused' ? 'warn' : s?.status === 'playing' ? 'live' : s?.status === 'error' ? 'danger' : '');
    const fpsEl = $('fpsBadge');
    if (!unavailable && s?.status === 'playing' && (s?.mediaKind === 'video' || s?.mediaKind === 'ndi') && Number.isFinite(s?.outputFps)) {
      const outNum = Number(s.outputFps);
      const hasDec = Number.isFinite(s.decodeFps);
      const decNum = hasDec ? Number(s.decodeFps) : null;
      const outFps = outNum.toFixed(1);
      const decFps = hasDec ? decNum.toFixed(1) : null;
      const decType = s.videoDecoder === 'NDI' ? 'NDI 硬解' : s.videoDecoder === 'MediaCodec' ? '硬解' : s.videoDecoder === 'FFmpeg' ? '软解' : '';
      const lag = hasDec && decNum >= 5 ? decNum - outNum : 0;
      const lagging = lag >= 4;
      const prefix = decType ? decType + ' · ' : '';
      fpsEl.textContent = prefix + (lagging ? outFps + '/' + Math.round(decNum) : outFps) + ' fps';
      setBadgeTone(fpsEl, lag >= 10 ? 'danger' : (lagging || s.videoDecoder === 'FFmpeg') ? 'warn' : 'accent');
      const decoderDesc = s.videoDecoder === 'NDI' ? 'NDI 零拷贝硬解' : s.videoDecoder === 'MediaCodec' ? 'MediaCodec（硬解）' : s.videoDecoder === 'FFmpeg' ? 'FFmpeg（软解）' : '未知';
      fpsEl.title = '解码器：' + decoderDesc + ' · 输出 ' + outFps + ' fps' + (decFps !== null ? ' · 解码 ' + decFps + ' fps' : '');
      fpsEl.hidden = false;
    } else {
      fpsEl.hidden = true;
      fpsEl.textContent = '';
      fpsEl.removeAttribute('title');
      setBadgeTone(fpsEl, 'accent');
    }
    $('blankNote').textContent = s?.blank ? '黑屏输出中' : '';
    $('blankNote').hidden = !s?.blank;
    $('online').textContent = disconnected ? (model.stateStale ? '连接中断' : '等待设备') :
      displayMissing ? '播放暂不可用' : '设备在线';
    setBadgeTone($('online'), disconnected ? (model.stateStale ? 'danger' : '') : displayMissing ? 'warn' : 'live');
    $('previewEnabled').disabled=displayMissing;
    $('logout').hidden = model.signedIn !== true;
    useIconWithText($('blank'), s?.blank ? 'display' : 'blank', s?.blank ? '黑屏中' : '黑屏', s?.blank ? '取消黑屏' : '启用黑屏');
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
      button.disabled = (button.id === 'reloadControl' ? disconnected : unavailable) || model.command || (a === 'pause' && s.status !== 'playing') || (a === 'resume' && s.status !== 'paused') || ((a === 'next' || a === 'previous') && !model.controlItems.length);
    }
    const key=[s?.entryId,unavailable,model.command].join('|');
    if (key!==model.controlRenderKey) { model.controlRenderKey=key; renderCompact(); }
    if ($('previewEnabled')?.checked) syncVideoPreview();
  }
  async function state() {
    if (model.polling || model.loginPending || model.signedIn === false) return;
    model.polling = true;
    const epoch = model.epoch;
    const t0 = performance.now();
    try {
      const {value:s} = await request('/state');
      if (!s || typeof s.status !== 'string' || !Number.isFinite(s.stateSeq)) throw new Error('state');
      const rttMs = Math.min(500, Math.max(0, performance.now() - t0));
      const old = model.state;
      const invalidated = !old || old.playlistRevision !== s.playlistRevision || s.stateSeq < old.stateSeq;
      model.state = s;
      model.stateAtMs = performance.now() - rttMs * 0.5;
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
  let commandSeq = 0, controlNoticeTimer = null;
  function flashControlNotice(text, isError = false, autoClearMs = 0) {
    if (controlNoticeTimer) { clearTimeout(controlNoticeTimer); controlNoticeTimer = null; }
    notice('controlMessage', text, isError);
    if (autoClearMs > 0) {
      controlNoticeTimer = setTimeout(() => {
        controlNoticeTimer = null;
        if ($('controlMessage')?.textContent === text) notice('controlMessage', '');
      }, autoClearMs);
    }
  }
  async function playback(action, args = {}) {
    if (model.signedIn === false || model.stateStale || !model.state || model.state.status==='display_unavailable') return;
    const seq = ++commandSeq;
    const isMediaSwitch = action === 'play' || action === 'next' || action === 'previous';

    // Optimistic UI update for instant responsiveness (never lock all controls)
    if (action === 'blank' || action === 'unblank') {
      model.state = { ...model.state, blank: action === 'blank' };
      renderState();
    } else if (action === 'volume' && Number.isFinite(args.volume)) {
      model.state = { ...model.state, volume: args.volume };
      renderState();
    } else if (action === 'seek' && Number.isFinite(args.positionMs)) {
      model.state = { ...model.state, positionMs: args.positionMs };
      renderState();
    } else if (action === 'play' && args.entryId) {
      model.state = { ...model.state, entryId: args.entryId };
      renderState();
    }

    if (isMediaSwitch) flashControlNotice('正在切换…');
    else notice('controlMessage', '');
    try {
      const {value} = await request('/playback','POST',{action,...args});
      if (seq !== commandSeq) return;
      if (Number.isSafeInteger(value?.commandId)) {
        // Fast adaptive background receipt check (never blocks subsequent clicks)
        const delays = isMediaSwitch ? [120, 180, 250, 350, 450] : [60, 100, 160, 240];
        const maxWaitMs = isMediaSwitch ? 5000 : 1800;
        const until = Date.now() + maxWaitMs;
        let step = 0, result = null;
        while (Date.now() < until) {
          await new Promise(resolve => setTimeout(resolve, delays[Math.min(step++, delays.length - 1)]));
          if (seq !== commandSeq) return;
          const {value: current} = await request('/playback?commandId=' + value.commandId);
          if (seq !== commandSeq) return;
          result = current;
          if (current?.status === 'completed' || current?.status === 'failed') break;
        }
        if (seq !== commandSeq) return;
        if (result?.status === 'failed') {
          flashControlNotice('执行失败' + (result.detail ? '：' + result.detail : ''), true);
        } else {
          notice('controlMessage', '');
        }
      } else {
        notice('controlMessage', '');
      }
      if (seq === commandSeq) void state();
    } catch (error) {
      if (seq === commandSeq) fail('controlMessage', error, '指令发送失败');
    }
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
    $('storageMeter').value = 0;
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
      const pct = value.mediaQuotaBytes > 0 ? Math.min(100, Math.round((value.mediaUsedBytes / value.mediaQuotaBytes) * 100)) : 0;
      $('storageMeter').value = pct;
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
  function filteredMedia() {
    const query = $('mediaSearch').value.trim().toLowerCase();
    const inPlaylistIds = new Set((model.draft?.items || model.controlItems || []).map(item => item.mediaId));
    let list = model.media.filter(item => {
      if (model.mediaFilter === 'video' && item.mediaKind !== 'video') return false;
      if (model.mediaFilter === 'image' && item.mediaKind !== 'image') return false;
      if (model.mediaFilter === 'unused' && inPlaylistIds.has(item.id)) return false;
      if (query && !String(item.name).toLowerCase().includes(query)) return false;
      return true;
    });
    if (model.mediaSort === 'default') list = list.slice().sort((a, b) => (b.modifiedAtMs || 0) - (a.modifiedAtMs || 0));
    else if (model.mediaSort === 'oldest') list = list.slice().sort((a, b) => (a.modifiedAtMs || 0) - (b.modifiedAtMs || 0));
    else if (model.mediaSort === 'name') list = list.slice().sort((a, b) => String(a.name).localeCompare(String(b.name), 'zh-CN'));
    else if (model.mediaSort === 'sizeDesc') list = list.slice().sort((a, b) => (b.size || 0) - (a.size || 0));
    else if (model.mediaSort === 'sizeAsc') list = list.slice().sort((a, b) => (a.size || 0) - (b.size || 0));
    return { list, inPlaylistIds };
  }
  function selectionUI() {
    $('selectionCount').textContent='已选 '+selectedMedia.size+' 项';
    $('addSelected').disabled=editorLocked() || selectedMedia.size===0;
  }
  function renderMedia() {
    const list=$('mediaItems'); list.replaceChildren();
    const { list: visible, inPlaylistIds } = filteredMedia();
    $('mediaCount').textContent = visible.length === model.media.length ? String(model.media.length) : visible.length + ' / ' + model.media.length;
    const selectAll = $('mediaSelectAll');
    const selectedVisible = visible.filter(item => selectedMedia.has(item.id)).length;
    selectAll.disabled = model.signedIn !== true || !visible.length;
    selectAll.checked = visible.length > 0 && selectedVisible === visible.length;
    selectAll.indeterminate = selectedVisible > 0 && selectedVisible < visible.length;
    if (!model.media.length) {
      const empty = node('li','暂无素材，点击上方“上传素材”添加文件。'); empty.className = 'empty-row'; list.append(empty);
    } else if (!visible.length) {
      const empty = node('li','没有符合当前搜索或筛选条件的素材。'); empty.className = 'empty-row'; list.append(empty);
    }
    for (const item of visible) {
      const row=node('li');
      const isPicked = selectedMedia.has(item.id);
      row.className='media-row'+(isPicked?' selected':'');
      const label=node('label');label.className='media-pick';
      const checked=node('input');checked.type='checkbox';
      checked.checked=isPicked;
      checked.disabled=model.signedIn!==true;
      checked.onchange=()=>{
        if (checked.checked) selectedMedia.add(item.id);
        else selectedMedia.delete(item.id);
        renderMedia();
      };
      const tag = kindTag(item.mediaKind);
      const name=node('span',item.name);name.title=item.name;name.className='ellipsis';
      label.append(checked,...(tag?[tag]:[]),name);
      const inUse = inPlaylistIds.has(item.id) ? node('span','已入列') : node('span');
      if (inPlaylistIds.has(item.id)) inUse.className = 'in-use-tag';
      const size=node('span', item.mediaKind === 'welcome' ? '节目文件' : item.mediaKind === 'ndi' ? '直播源' : bytes(item.size));size.className='media-size';
      const actWrap = node('div'); actWrap.className = 'btn-row';
      if (item.mediaKind === 'welcome') {
        const editButton = node('button', '编辑');
        editButton.type = 'button'; editButton.className = 'ghost small';
        editButton.disabled = model.signedIn !== true;
        editButton.onclick = () => openWelcomeModal(item.id);
        actWrap.append(editButton);
      } else if (item.mediaKind === 'ndi') {
        const editButton = node('button', '编辑');
        editButton.type = 'button'; editButton.className = 'ghost small';
        editButton.disabled = model.signedIn !== true;
        editButton.onclick = () => void openNdiModal(item.id);
        actWrap.append(editButton);
      } else {
        const renameButton = node('button', '重命名');
        renameButton.type = 'button'; renameButton.className = 'ghost small';
        renameButton.setAttribute('aria-label', '重命名 ' + item.name);
        renameButton.disabled = model.deleting || model.uploading || model.signedIn !== true;
        renameButton.onclick = () => renameMedia(item);
        actWrap.append(renameButton);
      }
      const removeButton=node('button','删除');removeButton.className='danger';
      removeButton.setAttribute('aria-label','永久删除 '+item.name);
      removeButton.disabled=model.deleting || model.uploading || model.signedIn!==true;
      removeButton.onclick=()=>deleteMedia(item);
      actWrap.append(removeButton);
      row.append(label,inUse,size,actWrap);list.append(row);
    }
    if ($('upload')) $('upload').disabled=model.uploading || model.signedIn!==true;
    $('file').disabled=model.uploading || model.signedIn!==true;
    $('dropzone')?.classList.toggle('uploading', !!model.uploading);
    $('reloadMedia').disabled=model.uploading || model.signedIn!==true;
    $('uploadForm').setAttribute('aria-busy',String(!!model.uploading));
    selectionUI();
  }
  $('mediaSearch').oninput = renderMedia;
  $('mediaSort').onchange = () => { model.mediaSort = $('mediaSort').value; renderMedia(); };
  $('mediaFilterGroup').onclick = (e) => {
    const btn = e.target.closest('button[data-filter]');
    if (!btn) return;
    model.mediaFilter = btn.dataset.filter;
    for (const b of $('mediaFilterGroup').querySelectorAll('button[data-filter]')) {
      b.classList.toggle('active', b === btn);
    }
    renderMedia();
  };
  $('mediaSelectAll').onchange = () => {
    const { list } = filteredMedia();
    for (const item of list) {
      if ($('mediaSelectAll').checked) selectedMedia.add(item.id);
      else selectedMedia.delete(item.id);
    }
    renderMedia();
  };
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
    const sc = $('playlistScroll');
    if (sc) sc.scrollTop = sc.scrollHeight;
    notice('pickerMessage','已加入 '+chosen.length+' 项到右侧播放列表。');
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
  async function renameMedia(item) {
    if (model.deleting || model.uploading || model.signedIn!==true || model.page!=='/playlist') return;
    const keepExt = item.mediaKind === 'video' || item.mediaKind === 'image' || item.mediaKind === 'audio';
    const dot = keepExt ? item.name.lastIndexOf('.') : -1;
    const baseName = dot > 0 ? item.name.slice(0, dot) : item.name;
    const ext = dot > 0 ? item.name.slice(dot) : '';
    const tip = ext ? '请输入新的素材名称（原后缀将自动保留）：' : '请输入新的素材名称：';
    const entered = await uiPrompt(tip, baseName, {title: '重命名素材', suffix: ext, confirmText: '保存名称'});
    if (entered === null) return;
    const trimmed = entered.trim();
    if (!trimmed) {
      notice('mediaMessage', '名称不能为空。', true);
      return;
    }
    if (trimmed === item.name || (ext && trimmed === baseName)) return;
    model.deleting = true; renderMedia();
    try {
      const {value} = await request('/media/' + encodeURIComponent(item.id), 'PUT', {name: trimmed});
      const updatedName = value?.name || (ext && !trimmed.toLowerCase().endsWith(ext.toLowerCase()) ? trimmed + ext : trimmed);
      for (const m of model.media) if (m.id === item.id) m.name = updatedName;
      for (const c of model.controlItems) if (c.mediaId === item.id) c.name = updatedName;
      if (model.draft?.items) {
        for (const d of model.draft.items) if (d.mediaId === item.id) d.name = updatedName;
      }
      renderMedia();
      renderDraft();
      renderState();
      notice('mediaMessage', '已重命名为「' + updatedName + '」，播放列表已同步更新。');
      triggerAutoClusterSync('rename', false, 'mediaMessage');
    } catch (error) {
      if (error.status === 404) notice('mediaMessage', '该素材已不存在，请刷新。', true);
      else fail('mediaMessage', error, '重命名失败');
    } finally {
      model.deleting = false; renderMedia();
    }
  }
  async function deleteMedia(item) {
    if (model.deleting || model.uploading || model.signedIn!==true || model.page!=='/playlist') return;
    if (!(await uiConfirm('永久删除「'+item.name+'」？此操作不可恢复。', {title: '删除素材', confirmText: '永久删除', danger: true}))) return;
    model.deleting=true; renderMedia();
    try {
      await request('/media/'+encodeURIComponent(item.id),'DELETE');
      model.media=model.media.filter(m=>m.id!==item.id);
      selectedMedia.delete(item.id);
      renderMedia();
      notice('mediaMessage','已删除。');
      await Promise.all([media(),storage()]);
      triggerAutoClusterSync('delete', true, 'mediaMessage');
    } catch (error) {
      if (error.status===409) {
        notice('mediaMessage', error.code==='media_active'
          ? '不能删除：该素材正在播放或预览中，请稍候或先切换/停止播放后再删。'
          : '不能删除：此素材仍被播放列表引用，请先从列表移除并保存。', true);
      }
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
  async function startUpload(rawFiles) {
    if(model.uploading || model.signedIn!==true) return;
    const files=Array.from(rawFiles || []);
    if(!files.length) return;
    setUploadDrawer(true);
    model.uploading=true;
    const epoch=model.epoch;
    $('file').value='';
    $('selectedFilesNote').textContent='正在上传 ' + files.length + ' 个文件…';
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
        let issue=null,scaled=null,attempted=false,slicedSummary='';
        const isVideoFile = (file.type && file.type.startsWith('video/')) || /\.(mp4|mov|mkv|m4v|webm|ts)$/i.test(file.name);
        const smartSliceOn = !!($('smartWallSliceCheck') && $('smartWallSliceCheck').checked);
        if (isVideoFile && smartSliceOn && window.AmpMediaSlicer) {
          try {
            result.message='智能探测视频规格…'; renderUploadResults();
            const probe = await window.AmpMediaSlicer.probeVideo(file);
            if (epoch !== model.epoch) return;
            result.message = probe.reason; renderUploadResults();
            const layout = typeof updateProjFinalResPreview === 'function' ? updateProjFinalResPreview() : null;
            const multiScreen = layout && (layout.cols * layout.rows > 1) && projClusterNodes.length > 1;
            if (probe.needsSlice && multiScreen && window.AmpMediaSlicer.supported()) {
              const slices = projClusterNodes.map((n, nIdx) => {
                const slot = projSlotSelections.get(n.host) || `${nIdx % layout.cols},${Math.floor(nIdx / layout.cols)}`;
                const [c, r] = slot.split(',').map(Number);
                const ox = layout.colX[c] || 0;
                const oy = layout.rowY[r] || 0;
                const w = layout.colW[c] || 1920;
                const h = layout.rowH[r] || 1080;
                return {
                  host: n.host,
                  col: c, row: r,
                  label: `r${r + 1}c${c + 1}`,
                  cropLeft: ox / layout.totalW,
                  cropRight: (ox + w) / layout.totalW,
                  cropTop: oy / layout.totalH,
                  cropBottom: (oy + h) / layout.totalH,
                  outW: w, outH: h
                };
              });
              const outputs = await window.AmpMediaSlicer.sliceVideoForWall(file, slices, (si, total, frac, s) => {
                bar.value = Math.round(((si + frac) / total) * 100);
                result.message = `PC 硬件切片 ${si + 1}/${total} (${s.label}) ${Math.round(frac * 100)}%`;
                renderUploadResults();
              });
              if (epoch !== model.epoch) return;
              const sliceGroupId = 'sg_' + Date.now() + '_' + Math.random().toString(36).slice(2, 8);
              for (let oi = 0; oi < outputs.length; oi++) {
                const o = outputs[oi];
                result.message = `正在推送切片 ${oi + 1}/${outputs.length} 到 ${o.host}…`;
                renderUploadResults();
                const pushUrl = `${api}/cluster/push-media?host=${encodeURIComponent(o.host)}&name=${encodeURIComponent(o.filename)}&kind=video&sliceGroup=${encodeURIComponent(sliceGroupId)}&origName=${encodeURIComponent(file.name)}&preSliced=1`;
                const resp = await fetch(pushUrl, { method: 'POST', credentials: 'same-origin', body: o.blob });
                if (!resp.ok) throw new HttpError(resp.status, `推送到 ${o.host} 失败`);
              }
              slicedSummary = `已在 PC 端切片并分发至 ${outputs.length} 台设备（已绑定逻辑节目）`;
            }
          } catch (probeErr) {
            // Fall back cleanly to direct upload if probe/slicing fails
            console.warn('Smart probe/slice skipped:', probeErr);
          }
        }
        if (!slicedSummary) {
          try{await sendUpload(file,bar,epoch);}
          catch(error){issue=error;}
        }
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
          result.message=slicedSummary || (attempted?'已等比缩小至 '+scaled.width+'×'+scaled.height+'，已入库':'已入库');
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
      if (succeeded > 0) triggerAutoClusterSync('upload', false, 'mediaMessage');
    }finally{
      model.uploading=false;bar.hidden=true;activeUpload=null;$('selectedFilesNote').textContent='';renderMedia();
    }
  }
  $('file').addEventListener('change', () => {
    const files = Array.from($('file').files || []);
    if (files.length) void startUpload(files);
  });
  const dropzone = $('dropzone');
  dropzone.addEventListener('dragover', (e) => {
    if (model.uploading || model.signedIn !== true) return;
    e.preventDefault();
    dropzone.classList.add('drag-over');
  });
  dropzone.addEventListener('dragleave', () => dropzone.classList.remove('drag-over'));
  dropzone.addEventListener('drop', (e) => {
    e.preventDefault();
    dropzone.classList.remove('drag-over');
    if (model.uploading || model.signedIn !== true || !e.dataTransfer?.files?.length) return;
    void startUpload(e.dataTransfer.files);
  });
  $('uploadForm').addEventListener('submit',(e)=>{
    e.preventDefault();
    const files=Array.from($('file').files || []);
    if(files.length) void startUpload(files);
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
    setBadgeTone($('dirty'), model.conflict ? 'danger' : model.dirty ? 'warn' : model.draft ? 'accent' : '');
    $('save').disabled=locked || !model.dirty || model.conflict;
    $('reloadPlaylist').disabled=model.saving || model.loadingDraft || model.signedIn!==true;
    const list=$('listItems'); list.replaceChildren();
    const items=model.signedIn===true?model.draft?.items:null;
    $('playlistCount').textContent = String(items?.length || 0);
    if (!items?.length) {
      const empty = node('li','列表为空或未读取，可从左侧素材库勾选加入。'); empty.className='empty-row'; list.append(empty);
    }
    items?.forEach((item,index)=>{
      const row=node('li');row.className='editor-row';
      const name=itemName(item);
      const position=node('span',index+1); position.className='slot';
      const main=node('div'); main.className='editor-main';
      const tag=kindTag(item.mediaKind);
      const title=node('span',name); title.className='ellipsis';title.title=name;
      main.append(...(tag?[tag]:[]),title);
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
        else {button.className='remove-btn';button.title=caption;button.setAttribute('aria-label',accessible);}
        buttons.append(button);
      }
      row.append(position,main,buttons);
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
    $('controlCount').textContent = String(items.length);
    if ($('controlDirty')) {
      $('controlDirty').textContent=editorBadge();
      setBadgeTone($('controlDirty'), model.conflict ? 'danger' : model.dirty ? 'warn' : model.draft ? 'accent' : '');
    }
    if ($('controlDirtyDot')) $('controlDirtyDot').hidden = !model.dirty && !model.conflict;
    if ($('saveControlOrder')) {
      $('saveControlOrder').disabled=locked || !model.dirty || model.conflict;
      $('saveControlOrder').setAttribute('aria-busy',String(!!model.saving));
    }
    $('reloadControlOrder').disabled=model.saving || model.loadingDraft || model.signedIn!==true;
    if (!items.length) {
      const empty = node('li','暂无播放条目。'); empty.className='empty-row'; list.append(empty);
    }
    for (const [index,item] of items.entries()) {
      const name=itemName(item);
      if (filter && !String(name).toLowerCase().includes(filter)) continue;
      const row=node('li'); row.className='track';
      row.dataset.entryId=item.entryId;
      const current=model.state?.entryId===item.entryId;
      row.classList.toggle('current',current);
      const slot=node('span',current?'▶':index+1); slot.className='slot';
      if (current) slot.setAttribute('aria-label','当前播放条目');
      const play=node('button');play.className='track-title';play.title=name;
      play.setAttribute('aria-label','播放 '+name);play.dataset.rowAction='play';
      const tag = kindTag(item.mediaKind);
      const titleSpan = node('span', name); titleSpan.className = 'ellipsis';
      play.append(...(tag ? [tag] : [icon('play')]), titleSpan);
      if (current) play.setAttribute('aria-current','true');
      const exists=model.controlItems.some(e=>e.entryId===item.entryId);
      play.disabled=!exists || !model.state || model.stateStale || model.state.status==='display_unavailable';
      play.setAttribute('aria-disabled',String(play.disabled||model.command));
      play.onclick=()=>playback('play',{entryId:item.entryId});
      row.append(slot,play);
      list.append(row);
    }
    if (filter&&!list.children.length) {
      const empty = node('li','没有匹配的条目。'); empty.className='empty-row'; list.append(empty);
    }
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
  $('reloadPlaylist').onclick=$('reloadControlOrder').onclick=async()=>{
    if (model.dirty&&!(await uiConfirm('重新读取会放弃此标签页的列表草稿，确定继续？', {title: '放弃草稿并重新读取', confirmText: '继续读取', danger: true}))) return;
    return loadDraft(true);
  };
  const savePlaylistFn = async()=>{
    if (!model.etag || !model.draft || model.saving || model.conflict) return;
    if (model.page==='/' && (model.draft.items.length!==model.controlItems.length ||
        model.draft.items.some(item=>!model.controlItems.some(old=>old.entryId===item.entryId))) &&
       !(await uiConfirm('当前草稿还包含添加或移除条目的更改。保存将同步整个列表。确定保存？', {title: '确认保存列表', confirmText: '确定保存'}))) return;
    model.saving=true; renderDraft(); renderMedia();
    try {
      const {value,etag}=await request('/playlist','PUT',{items:model.draft.items.map(({entryId,mediaId,name})=>({entryId,mediaId,name}))},{'If-Match':model.etag});
      model.draft=normalized(value);
      model.controlItems=model.draft.items.slice(); model.controlRevision=null;
      model.etag=etag&&!etag.startsWith('W/')?etag:null;
      model.dirty=false;
      orderNotice(model.etag?'已保存。':'设备已接受保存；请重新读取列表后再编辑。',!model.etag);
      if (!model.settingsDirty) void loadSettings(true);
      triggerAutoClusterSync('playlist', false, 'orderMessage');
    } catch (error) {
      if (error.status===409 || error.status===412) {
        model.conflict=true;
        orderNotice('设备列表已被修改。草稿仍在本页，未覆盖设备。请核对草稿，再重新读取设备列表。',true);
      } else if (error.status!==401) orderNotice('未能确认保存，请重新读取设备列表。',true);
    } finally { model.saving=false; renderDraft(); renderMedia(); renderSettings(); renderState(); }
  };
  if ($('save')) $('save').onclick = savePlaylistFn;
  if ($('saveControlOrder')) $('saveControlOrder').onclick = savePlaylistFn;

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
    result.welcomeDurationMs = validOptionalDuration(value.welcomeDurationMs) ? value.welcomeDurationMs : -1;
    result.ndiDurationMs = validOptionalDuration(value.ndiDurationMs) ? value.ndiDurationMs : -1;
    if (own(displayModes,value.displayMode)) result.displayMode=value.displayMode;
    if (validTransitionDuration(value.transitionDurationMs)) result.transitionDurationMs=value.transitionDurationMs;
    result.autoPlay = typeof value.autoPlay === 'boolean' ? value.autoPlay : true;
    return result;
  }
  function renderSettings() {
    const setting=model.signedIn===true?model.settings:null;
    const saving = model.settingsSaving || model.syncSaving || model.rotationSaving;
    const locked=!setting || !model.settingsTag || saving || model.settingsLoading;
    const anyDirty = model.settingsDirty || model.syncDirty || model.rotationDirty;
    $('controlMode').value=setting?.repeatMode || 'list';
    $('controlMode').disabled=locked;
    $('displayMode').value=setting?.displayMode || 'window';
    $('displayMode').disabled=locked;
    $('previewStage')?.classList.toggle('fill-window', (setting?.displayMode || 'window') === 'window');
    $('transitionDuration').value=String(setting?.transitionDurationMs ?? 0);
    $('transitionDuration').disabled=locked;
    if ($('autoPlay')) {
      $('autoPlay').checked = setting?.autoPlay !== false;
      $('autoPlay').disabled = locked;
    }
    if ($('screenRotation')) {
      $('screenRotation').disabled = saving || model.settingsLoading || model.signedIn !== true;
    }
    $('saveSettings').disabled=saving || model.settingsLoading || !anyDirty || (model.settingsDirty && (!setting || !model.settingsTag || model.settingsConflict || model.durationInvalid));
    $('settingsDirtyDot').hidden = !anyDirty && !model.settingsConflict;
    $('settingsBadge').textContent = saving ? '应用中' : model.settingsConflict ? '版本冲突' : anyDirty ? '未应用' : setting ? '已同步' : '未读取';
    setBadgeTone($('settingsBadge'), model.settingsConflict ? 'danger' : anyDirty ? 'warn' : setting ? 'accent' : '');
    const imageDuration=$('imageDuration');
    if (!model.durationInvalid) imageDuration.value=validImageDuration(setting?.imageDurationMs)?String(setting.imageDurationMs/1000):'';
    imageDuration.disabled=locked;
    const welcomeDuration=$('welcomeDuration');
    if (welcomeDuration) {
      if (!model.durationInvalid) {
        const wd = setting?.welcomeDurationMs ?? -1;
        welcomeDuration.value = wd === -1 ? '-1' : (validImageDuration(wd) ? String(wd/1000) : '-1');
      }
      welcomeDuration.disabled=locked;
    }
    const ndiDuration=$('ndiDuration');
    if (ndiDuration) {
      if (!model.durationInvalid) {
        const nd = setting?.ndiDurationMs ?? -1;
        ndiDuration.value = nd === -1 ? '-1' : (validImageDuration(nd) ? String(nd/1000) : '-1');
      }
      ndiDuration.disabled=locked;
    }
    $('reloadSettings').disabled=saving || model.settingsLoading || model.signedIn!==true;
    const box=$('settingsJumps');box.replaceChildren();
    box.hidden=setting?.repeatMode!=='custom';
    if (box.hidden) { closeJumpModal(); return; }
    const loadedIds=new Set(model.controlItems.map(entry=>entry.entryId));
    const indexById=new Map(model.controlItems.map((entry,idx)=>[entry.entryId,idx]));
    const unseenRules=Object.keys(setting.customNext).filter(from=>!loadedIds.has(from)).length;
    if (unseenRules) box.append(node('p','另有 '+unseenRules+' 条跳转规则不在当前列表快照中，保存时仍会保留。'));
    if (!model.controlItems.length) { box.append(node('p','列表尚无可编辑条目。')); closeJumpModal(); return; }

    const configuredItems=model.controlItems.filter(it=>!!setting.customNext[it.entryId]);
    const summary=node('div'); summary.className='jump-summary';
    const top=node('div'); top.className='jump-summary-top';
    const stat=node('span','已配置 '+configuredItems.length+' / '+model.controlItems.length+' 条（其余播完黑屏）');
    stat.className='jump-summary-stat';
    const openBtn=node('button','配置跳转规则…');
    openBtn.type='button'; openBtn.className='primary small'; openBtn.disabled=locked;
    openBtn.onclick=()=>{ model.jumpEditingId=null; $('jumpModal').hidden=false; renderJumpModal(); };
    top.append(stat, openBtn);
    summary.append(top);
    if (configuredItems.length) {
      const prev=node('div'); prev.className='jump-summary-preview';
      for (const it of configuredItems.slice(0, 3)) {
        const si=indexById.get(it.entryId);
        const tid=setting.customNext[it.entryId];
        const desc = tid===it.entryId ? '↻ 循环本条'
          : indexById.has(tid) ? ('→ #'+(indexById.get(tid)+1)+' '+itemName(model.controlItems[indexById.get(tid)]))
          : '→ 外部条目';
        const line=node('span','#'+(si+1)+' '+itemName(it)+'  '+desc);
        line.className='ellipsis';
        prev.append(line);
      }
      if (configuredItems.length > 3) prev.append(node('span','… 另有 '+(configuredItems.length-3)+' 条已配置'));
      summary.append(prev);
    }
    box.append(summary);
    if (!$('jumpModal').hidden) renderJumpModal();
  }
  function closeJumpModal() {
    const m=$('jumpModal');
    if (m) m.hidden=true;
    model.jumpEditingId=null;
  }
  function markSettingsDirty() {
    model.settingsDirty=true;
    $('saveSettings').disabled=model.settingsConflict || model.durationInvalid;
    $('settingsDirtyDot').hidden=false;
    if (!model.settingsConflict) {
      $('settingsBadge').textContent='未应用';
      setBadgeTone($('settingsBadge'),'warn');
      notice('settingsMessage','');
    }
  }
  const bpPos = new Map();
  const bpView = { panX: 24, panY: 24, zoom: 1.0 };
  const BP_W = 214, BP_H = 84;
  function ensureBlueprintPositions(items, reset = false) {
    if (reset) bpPos.clear();
    const cols = Math.max(2, Math.min(5, Math.ceil(Math.sqrt(items.length * 1.4))));
    const gapX = 286, gapY = 148, padX = 48, padY = 64;
    items.forEach((item, idx) => {
      if (!bpPos.has(item.entryId)) {
        const col = idx % cols;
        const row = Math.floor(idx / cols);
        bpPos.set(item.entryId, { x: padX + col * gapX, y: padY + row * gapY });
      }
    });
  }
  function svgEl(tag, attrs = {}) {
    const el = document.createElementNS('http://www.w3.org/2000/svg', tag);
    for (const [k, v] of Object.entries(attrs)) el.setAttribute(k, String(v));
    return el;
  }
  function wirePath(x1, y1, x2, y2, isLoop) {
    if (isLoop) {
      // Smooth UE-style pill arch above the node
      const topY = y1 - 84;
      const midX = (x1 + x2) / 2;
      return 'M ' + x1 + ' ' + y1 +
             ' C ' + (x1 + 90) + ' ' + y1 + ', ' + (x1 + 74) + ' ' + topY + ', ' + midX + ' ' + topY +
             ' C ' + (x2 - 74) + ' ' + topY + ', ' + (x2 - 90) + ' ' + y2 + ', ' + x2 + ' ' + y2;
    }
    const dx = x2 - x1;
    const dy = y2 - y1;
    if (dx >= 24) {
      // Unreal Engine Blueprint ComputeSplineTangent: horizontal exit/entry with organic S-curve tension
      const t = Math.max(85, Math.min(280, dx * 0.55 + Math.abs(dy) * 0.28));
      return 'M ' + x1 + ' ' + y1 + ' C ' + (x1 + t) + ' ' + y1 + ', ' + (x2 - t) + ' ' + y2 + ', ' + x2 + ' ' + y2;
    }
    // Backward / wrap-around UE spline: single silky cubic arch with zero middle kink
    const span = Math.hypot(dx, dy);
    const tx = Math.max(135, Math.min(340, span * 0.42 + 95));
    if (Math.abs(dy) < 96) {
      // Same-row backward loop: graceful arch below the cards
      const drop = 118;
      return 'M ' + x1 + ' ' + y1 +
             ' C ' + (x1 + tx) + ' ' + (y1 + drop) + ', ' + (x2 - tx) + ' ' + (y2 + drop) + ', ' + x2 + ' ' + y2;
    }
    const lift = Math.sign(dy) * Math.min(80, Math.abs(dy) * 0.22);
    return 'M ' + x1 + ' ' + y1 +
           ' C ' + (x1 + tx) + ' ' + (y1 + lift) + ', ' + (x2 - tx) + ' ' + (y2 - lift) + ', ' + x2 + ' ' + y2;
  }
  function renderBlueprintEditor(body, setting, locked, indexById) {
    const items = model.controlItems;
    ensureBlueprintPositions(items);

    const topBar = node('div'); topBar.className = 'jump-batch';
    const modeTabs = node('div'); modeTabs.className = 'bp-mode-tabs';
    const bpBtn = node('button', '蓝图连线'); bpBtn.type = 'button'; bpBtn.className = 'active';
    const lsBtn = node('button', '列表视图'); lsBtn.type = 'button';
    lsBtn.onclick = () => { model.jumpViewMode = 'list'; model.jumpEditingId = null; renderJumpModal(); };
    modeTabs.append(bpBtn, lsBtn);

    const batchClear = node('button', '全部断开'); batchClear.type = 'button'; batchClear.className = 'ghost small'; batchClear.disabled = locked;
    batchClear.onclick = () => { for (const it of items) delete setting.customNext[it.entryId]; markSettingsDirty(); renderSettings(); };
    const batchChain = node('button', '一键顺序串联'); batchChain.type = 'button'; batchChain.className = 'ghost small'; batchChain.disabled = locked;
    batchChain.onclick = () => { for (let i = 0; i < items.length; i++) setting.customNext[items[i].entryId] = items[(i + 1) % items.length].entryId; markSettingsDirty(); renderSettings(); };
    const batchFirst = node('button', '全部回第1条'); batchFirst.type = 'button'; batchFirst.className = 'ghost small'; batchFirst.disabled = locked;
    batchFirst.onclick = () => { const f = items[0].entryId; for (const it of items) setting.customNext[it.entryId] = f; markSettingsDirty(); renderSettings(); };
    const autoLayout = node('button', '整理布局'); autoLayout.type = 'button'; autoLayout.className = 'ghost small';

    const zoomGroup = node('div'); zoomGroup.className = 'bp-zoom-group';
    const zoomOut = node('button', '−'); zoomOut.type = 'button'; zoomOut.title = '缩小画布';
    const zoomVal = node('span', Math.round(bpView.zoom * 100) + '%'); zoomVal.className = 'bp-zoom-val';
    const zoomIn = node('button', '+'); zoomIn.type = 'button'; zoomIn.title = '放大画布';
    const zoomFit = node('button', '适应全图'); zoomFit.type = 'button'; zoomFit.title = '缩放以查看全部节点';
    zoomGroup.append(zoomOut, zoomVal, zoomIn, zoomFit);

    const hint = node('span', '滚轮缩放 · 拖空白平移 · 蓝点拖线 · 点连线断开'); hint.className = 'bp-hint';
    topBar.append(modeTabs, batchClear, batchChain, batchFirst, autoLayout, zoomGroup, hint);

    const viewport = node('div'); viewport.className = 'bp-viewport';
    const stage = node('div'); stage.className = 'bp-stage';
    const applyTransform = () => {
      stage.style.transform = 'translate(' + bpView.panX + 'px, ' + bpView.panY + 'px) scale(' + bpView.zoom + ')';
      const gridStep = Math.max(10, Math.round(24 * bpView.zoom));
      viewport.style.backgroundSize = gridStep + 'px ' + gridStep + 'px';
      viewport.style.backgroundPosition = (bpView.panX % gridStep) + 'px ' + (bpView.panY % gridStep) + 'px';
      zoomVal.textContent = Math.round(bpView.zoom * 100) + '%';
    };
    const fitToView = () => {
      const vr = viewport.getBoundingClientRect();
      if (vr.width < 50 || vr.height < 50 || !items.length) return;
      let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
      for (const it of items) {
        const p = bpPos.get(it.entryId);
        if (!p) continue;
        minX = Math.min(minX, p.x); minY = Math.min(minY, p.y - 42);
        maxX = Math.max(maxX, p.x + BP_W); maxY = Math.max(maxY, p.y + BP_H);
      }
      const pad = 48;
      const bw = Math.max(100, maxX - minX + pad * 2);
      const bh = Math.max(100, maxY - minY + pad * 2);
      bpView.zoom = Math.max(0.35, Math.min(1.15, Math.min(vr.width / bw, vr.height / bh)));
      bpView.panX = Math.round((vr.width - (maxX - minX) * bpView.zoom) / 2 - minX * bpView.zoom);
      bpView.panY = Math.round((vr.height - (maxY - minY) * bpView.zoom) / 2 - minY * bpView.zoom);
      applyTransform();
    };
    const zoomAt = (nextZoom, cx, cy) => {
      const clamped = Math.max(0.35, Math.min(1.6, nextZoom));
      const worldX = (cx - bpView.panX) / bpView.zoom;
      const worldY = (cy - bpView.panY) / bpView.zoom;
      bpView.zoom = clamped;
      bpView.panX = Math.round(cx - worldX * clamped);
      bpView.panY = Math.round(cy - worldY * clamped);
      applyTransform();
    };
    zoomOut.onclick = () => { const r = viewport.getBoundingClientRect(); zoomAt(bpView.zoom - 0.15, r.width / 2, r.height / 2); };
    zoomIn.onclick = () => { const r = viewport.getBoundingClientRect(); zoomAt(bpView.zoom + 0.15, r.width / 2, r.height / 2); };
    zoomFit.onclick = fitToView;
    autoLayout.onclick = () => { ensureBlueprintPositions(items, true); renderJumpModal(); requestAnimationFrame(fitToView); };

    viewport.onwheel = (e) => {
      e.preventDefault();
      const r = viewport.getBoundingClientRect();
      const factor = e.deltaY < 0 ? 1.12 : 0.89;
      zoomAt(bpView.zoom * factor, e.clientX - r.left, e.clientY - r.top);
    };
    viewport.onpointerdown = (e) => {
      if (e.target.closest('.bp-node') || e.target.classList.contains('bp-wire')) return;
      e.preventDefault();
      viewport.setPointerCapture(e.pointerId);
      const sx = e.clientX, sy = e.clientY, ox = bpView.panX, oy = bpView.panY;
      viewport.onpointermove = (ev) => {
        bpView.panX = Math.round(ox + (ev.clientX - sx));
        bpView.panY = Math.round(oy + (ev.clientY - sy));
        applyTransform();
      };
      const endPan = () => { viewport.onpointermove = null; viewport.onpointerup = null; viewport.onpointercancel = null; };
      viewport.onpointerup = endPan;
      viewport.onpointercancel = endPan;
    };

    const svg = svgEl('svg', { class: 'bp-wires' });
    const defs = svgEl('defs');
    const mkArrow = (id, color) => {
      const m = svgEl('marker', { id, viewBox: '0 0 10 10', refX: '8', refY: '5', markerWidth: '6', markerHeight: '6', orient: 'auto-start-reverse' });
      m.append(svgEl('path', { d: 'M 0 1 L 10 5 L 0 9 z', fill: color }));
      return m;
    };
    defs.append(mkArrow('bpArrowBlue', '#38bdf8'), mkArrow('bpArrowGreen', '#34d399'), mkArrow('bpArrowDraft', '#facc15'));
    svg.append(defs);
    const wiresGroup = svgEl('g');
    const draftWire = svgEl('path', { class: 'bp-wire draft', 'marker-end': 'url(#bpArrowDraft)' });
    draftWire.setAttribute('visibility', 'hidden');
    svg.append(wiresGroup, draftWire);
    stage.append(svg);

    const nodeEls = new Map();
    const drawWires = () => {
      wiresGroup.replaceChildren();
      for (const it of items) {
        const tid = setting.customNext[it.entryId];
        if (!tid || !indexById.has(tid)) continue;
        const p1 = bpPos.get(it.entryId);
        const p2 = bpPos.get(tid);
        if (!p1 || !p2) continue;
        const isLoop = tid === it.entryId;
        const path = svgEl('path', {
          class: 'bp-wire' + (isLoop ? ' loop' : ''),
          d: wirePath(p1.x + BP_W, p1.y + BP_H / 2, p2.x, p2.y + BP_H / 2, isLoop),
          'marker-end': isLoop ? 'url(#bpArrowGreen)' : 'url(#bpArrowBlue)'
        });
        if (!locked) {
          path.onclick = (e) => {
            e.stopPropagation();
            delete setting.customNext[it.entryId];
            markSettingsDirty(); renderSettings();
          };
        }
        wiresGroup.append(path);
      }
    };

    let wiringFrom = null, hoverTarget = null;
    const clearDropHighlight = () => {
      if (hoverTarget && nodeEls.has(hoverTarget)) nodeEls.get(hoverTarget).classList.remove('drop-target');
      hoverTarget = null;
    };

    items.forEach((item, index) => {
      const p = bpPos.get(item.entryId);
      const selected = setting.customNext[item.entryId] || '';
      const isLoop = selected === item.entryId;
      const isLinked = !!selected && !isLoop && indexById.has(selected);

      const card = node('div');
      card.className = 'bp-node ' + (item.mediaKind === 'image' ? 'kind-image' : item.mediaKind === 'ndi' ? 'kind-ndi' : 'kind-video');
      card.style.transform = 'translate(' + p.x + 'px, ' + p.y + 'px)';
      card.dataset.entryId = item.entryId;

      const inPin = node('span'); inPin.className = 'bp-pin in';
      const outPin = node('span'); outPin.className = 'bp-pin out' + (isLoop ? ' loop' : isLinked ? ' linked' : '');
      outPin.title = '按住拖动到目标节点连线（拖回自身为单曲循环）';

      const head = node('div'); head.className = 'bp-node-head';
      const idxTag = node('span', '#' + (index + 1)); idxTag.className = 'bp-node-idx';
      const title = node('span', itemName(item)); title.className = 'bp-node-title ellipsis'; title.title = itemName(item);
      head.append(idxTag, title);

      const foot = node('div'); foot.className = 'bp-node-foot';
      const st = node('span');
      if (isLoop) { st.className = 'bp-node-state loop'; st.textContent = '↻ 循环本条'; }
      else if (isLinked) { st.className = 'bp-node-state linked'; st.textContent = '→ #' + (indexById.get(selected) + 1) + ' ' + itemName(items[indexById.get(selected)]); }
      else { st.className = 'bp-node-state'; st.textContent = '播完黑屏'; }

      const btns = node('div'); btns.className = 'bp-node-btns';
      const loopBtn = node('button', '↻'); loopBtn.type = 'button'; loopBtn.className = 'bp-mini' + (isLoop ? ' active' : '');
      loopBtn.title = '切换单曲循环'; loopBtn.disabled = locked;
      loopBtn.onclick = (e) => {
        e.stopPropagation();
        if (isLoop) delete setting.customNext[item.entryId];
        else setting.customNext[item.entryId] = item.entryId;
        markSettingsDirty(); renderSettings();
      };
      btns.append(loopBtn);
      if (selected) {
        const clrBtn = node('button', '×'); clrBtn.type = 'button'; clrBtn.className = 'bp-mini danger';
        clrBtn.title = '断开连线（播完黑屏）'; clrBtn.disabled = locked;
        clrBtn.onclick = (e) => {
          e.stopPropagation();
          delete setting.customNext[item.entryId];
          markSettingsDirty(); renderSettings();
        };
        btns.append(clrBtn);
      }
      foot.append(st, btns);
      card.append(inPin, head, foot, outPin);

      // Drag from output pin to connect a wire (zoom-aware coordinates)
      if (!locked) {
        outPin.onpointerdown = (e) => {
          e.stopPropagation();
          e.preventDefault();
          wiringFrom = item.entryId;
          outPin.setPointerCapture(e.pointerId);
          draftWire.setAttribute('visibility', 'visible');
          const vr = viewport.getBoundingClientRect();
          const sx = p.x + BP_W, sy = p.y + BP_H / 2;
          const move = (ev) => {
            const mx = (ev.clientX - vr.left - bpView.panX) / bpView.zoom;
            const my = (ev.clientY - vr.top - bpView.panY) / bpView.zoom;
            let hit = null;
            for (const cand of items) {
              const cp = bpPos.get(cand.entryId);
              if (mx >= cp.x - 16 && mx <= cp.x + BP_W + 16 && my >= cp.y - 14 && my <= cp.y + BP_H + 14) {
                hit = cand.entryId; break;
              }
            }
            if (hit !== hoverTarget) {
              clearDropHighlight();
              if (hit && nodeEls.has(hit)) { hoverTarget = hit; nodeEls.get(hit).classList.add('drop-target'); }
            }
            if (hit === wiringFrom) {
              draftWire.setAttribute('d', wirePath(sx, sy, p.x, p.y + BP_H / 2, true));
            } else {
              draftWire.setAttribute('d', wirePath(sx, sy, mx, my, false));
            }
          };
          const up = () => {
            outPin.onpointermove = null; outPin.onpointerup = null; outPin.onpointercancel = null;
            draftWire.setAttribute('visibility', 'hidden');
            const targetId = hoverTarget;
            clearDropHighlight();
            const fromId = wiringFrom;
            wiringFrom = null;
            if (fromId && targetId) {
              setting.customNext[fromId] = targetId;
              markSettingsDirty(); renderSettings();
            }
          };
          outPin.onpointermove = move;
          outPin.onpointerup = up;
          outPin.onpointercancel = up;
        };
      }

      // Drag card body to reposition node smoothly (zoom-aware)
      card.onpointerdown = (e) => {
        if (e.target.closest('button') || e.target.classList.contains('bp-pin')) return;
        e.stopPropagation();
        e.preventDefault();
        card.setPointerCapture(e.pointerId);
        const startX = e.clientX, startY = e.clientY;
        const origX = p.x, origY = p.y;
        card.onpointermove = (ev) => {
          p.x = Math.round(origX + (ev.clientX - startX) / bpView.zoom);
          p.y = Math.round(origY + (ev.clientY - startY) / bpView.zoom);
          card.style.transform = 'translate(' + p.x + 'px, ' + p.y + 'px)';
          drawWires();
        };
        const endDrag = () => { card.onpointermove = null; card.onpointerup = null; card.onpointercancel = null; };
        card.onpointerup = endDrag;
        card.onpointercancel = endDrag;
      };

      nodeEls.set(item.entryId, card);
      stage.append(card);
    });

    drawWires();
    viewport.append(stage);
    body.append(topBar, viewport);
    applyTransform();
  }
  function renderJumpModal() {
    const body=$('jumpModalBody');
    const setting=model.signedIn===true?model.settings:null;
    if (!body || !setting || setting.repeatMode!=='custom') { closeJumpModal(); return; }
    const locked=model.settingsSaving || model.settingsLoading || !model.settingsTag;
    const indexById=new Map(model.controlItems.map((entry,idx)=>[entry.entryId,idx]));
    body.replaceChildren();
    $('jumpModalApply').disabled=locked || !model.settingsDirty || model.settingsConflict || model.durationInvalid;

    if ((model.jumpViewMode || 'blueprint') === 'blueprint') {
      renderBlueprintEditor(body, setting, locked, indexById);
      return;
    }

    // View 2: Target Picker View (replaces list cleanly — zero nested scrollbars!)
    if (model.jumpEditingId && indexById.has(model.jumpEditingId)) {
      const srcIdx=indexById.get(model.jumpEditingId);
      const srcItem=model.controlItems[srcIdx];
      const selected=setting.customNext[srcItem.entryId]||'';
      const head=node('div'); head.className='jump-picker-head';
      const backBtn=node('button','← 返回列表'); backBtn.type='button'; backBtn.className='ghost small';
      backBtn.onclick=()=>{ model.jumpEditingId=null; renderJumpModal(); };
      const title=node('span','为 #'+(srcIdx+1)+' '+itemName(srcItem)+' 选择播完后的下一条');
      title.className='ellipsis';
      head.append(backBtn, title);

      const choose=(val)=>{
        if (val) setting.customNext[srcItem.entryId]=val;
        else delete setting.customNext[srcItem.entryId];
        model.jumpEditingId=null;
        markSettingsDirty(); renderSettings();
      };
      const quick=node('div'); quick.className='jump-picker-quick';
      const qNone=node('button','无（播完黑屏）'); qNone.type='button'; qNone.className='ghost small'+(!selected?' active':'');
      qNone.onclick=()=>choose('');
      const qLoop=node('button','↻ 循环本条'); qLoop.type='button'; qLoop.className='ghost small'+(selected===srcItem.entryId?' active':'');
      qLoop.onclick=()=>choose(srcItem.entryId);
      const nextEntry=model.controlItems[(srcIdx+1)%model.controlItems.length];
      const qNext=node('button','⏭ 顺序下一条 (#'+(((srcIdx+1)%model.controlItems.length)+1)+')'); qNext.type='button'; qNext.className='ghost small';
      qNext.onclick=()=>choose(nextEntry.entryId);
      quick.append(qNone, qLoop, qNext);

      const pSearch=node('input'); pSearch.type='search'; pSearch.className='jump-search';
      pSearch.placeholder='搜索目标节目名称或序号…';
      const scroller=node('div'); scroller.className='modal-scroll';
      const fillOpts=()=>{
        scroller.replaceChildren();
        const pq=pSearch.value.trim().toLowerCase();
        for (const [ti,entry] of model.controlItems.entries()) {
          const tLabel='#'+(ti+1)+' '+itemName(entry);
          if (pq && !tLabel.toLowerCase().includes(pq)) continue;
          const optBtn=node('button', tLabel + (entry.entryId===srcItem.entryId?'（单曲循环本条）':''));
          optBtn.type='button'; optBtn.className='jump-opt ellipsis'+(selected===entry.entryId?' active':'');
          optBtn.title=tLabel;
          optBtn.onclick=()=>choose(entry.entryId);
          scroller.append(optBtn);
        }
        if (!scroller.children.length) {
          const empty=node('p','没有匹配的目标节目。'); empty.className='jump-empty'; scroller.append(empty);
        }
      };
      pSearch.oninput=fillOpts;
      fillOpts();
      body.append(head, quick, pSearch, scroller);
      return;
    }

    // View 1: Rule List View (single clean scroll container)
    const configuredCount=model.controlItems.filter(it=>!!setting.customNext[it.entryId]).length;
    const toolbar=node('div'); toolbar.className='jump-toolbar';
    const modeTabs = node('div'); modeTabs.className = 'bp-mode-tabs';
    const bpBtn = node('button', '蓝图连线'); bpBtn.type = 'button';
    bpBtn.onclick = () => { model.jumpViewMode = 'blueprint'; renderJumpModal(); };
    const lsBtn = node('button', '列表视图'); lsBtn.type = 'button'; lsBtn.className = 'active';
    modeTabs.append(bpBtn, lsBtn);
    const searchInput=node('input');
    searchInput.type='search'; searchInput.className='jump-search';
    searchInput.placeholder='搜索节目名称或序号…';
    searchInput.value=model.jumpFilter||'';
    const onlyBtn=node('button', (model.jumpOnlyConfigured?'查看全部':'仅看已设')+' ('+configuredCount+')');
    onlyBtn.type='button'; onlyBtn.className='ghost small'+(model.jumpOnlyConfigured?' active':'');
    onlyBtn.onclick=()=>{ model.jumpOnlyConfigured=!model.jumpOnlyConfigured; renderJumpModal(); };
    toolbar.append(modeTabs, searchInput, onlyBtn);

    const batchRow=node('div'); batchRow.className='jump-batch';
    const batchClear=node('button','全部清空(播完黑屏)'); batchClear.type='button'; batchClear.className='ghost small'; batchClear.disabled=locked;
    batchClear.onclick=()=>{
      for (const it of model.controlItems) delete setting.customNext[it.entryId];
      markSettingsDirty(); renderSettings();
    };
    const batchChain=node('button','全部顺序串联'); batchChain.type='button'; batchChain.className='ghost small'; batchChain.disabled=locked;
    batchChain.onclick=()=>{
      const items=model.controlItems;
      for (let i=0;i<items.length;i++) setting.customNext[items[i].entryId]=items[(i+1)%items.length].entryId;
      markSettingsDirty(); renderSettings();
    };
    const batchFirst=node('button','全部返回第1条'); batchFirst.type='button'; batchFirst.className='ghost small'; batchFirst.disabled=locked;
    batchFirst.onclick=()=>{
      const firstId=model.controlItems[0].entryId;
      for (const it of model.controlItems) setting.customNext[it.entryId]=firstId;
      markSettingsDirty(); renderSettings();
    };
    batchRow.append(batchClear, batchChain, batchFirst);

    const scroller=node('div'); scroller.className='modal-scroll';
    const renderRows=()=>{
      scroller.replaceChildren();
      const q=(model.jumpFilter||'').trim().toLowerCase();
      let shown=0;
      for (const [index,item] of model.controlItems.entries()) {
        const selected=setting.customNext[item.entryId]||'';
        if (model.jumpOnlyConfigured && !selected) continue;
        const labelTxt='#'+(index+1)+' '+itemName(item);
        if (q && !labelTxt.toLowerCase().includes(q)) continue;
        shown++;
        const row=node('div'); row.className='jump-row';
        const src=node('span',labelTxt); src.className='jump-src ellipsis'; src.title=labelTxt;
        const targetBtn=node('button'); targetBtn.type='button'; targetBtn.disabled=locked;
        if (!selected) {
          targetBtn.className='jump-pill none';
          targetBtn.textContent='无（播完黑屏）';
        } else if (selected===item.entryId) {
          targetBtn.className='jump-pill loop';
          targetBtn.textContent='↻ 循环本条';
        } else if (indexById.has(selected)) {
          const ti=indexById.get(selected);
          targetBtn.className='jump-pill target';
          targetBtn.textContent='→ #'+(ti+1)+' '+itemName(model.controlItems[ti]);
        } else {
          targetBtn.className='jump-pill target';
          targetBtn.textContent='→ 已保留外部条目';
        }
        targetBtn.title=targetBtn.textContent;
        targetBtn.onclick=()=>{ model.jumpEditingId=item.entryId; renderJumpModal(); };
        row.append(src, targetBtn);
        scroller.append(row);
      }
      if (!shown) {
        const empty=node('p', model.jumpOnlyConfigured ? '暂无已设置的跳转规则，默认全部播完黑屏。' : '没有匹配的节目。');
        empty.className='jump-empty'; scroller.append(empty);
      }
    };
    searchInput.oninput=()=>{ model.jumpFilter=searchInput.value; renderRows(); };
    renderRows();
    body.append(toolbar, batchRow, scroller);
  }
  $('closeJumpModal').onclick=closeJumpModal;
  $('jumpModalDone').onclick=closeJumpModal;
  $('jumpModal').onclick=(e)=>{ if (e.target===$('jumpModal')) closeJumpModal(); };
  $('jumpModalApply').onclick=async()=>{ await $('saveSettings').onclick(); if (!model.settingsDirty) closeJumpModal(); };
  async function loadSettings(quiet=false) {
    if (model.signedIn!==true || model.settingsSaving || model.settingsLoading) return;
    model.settingsLoading=true;renderSettings();
    try {
      const {value,etag}=await request('/player-settings');
      if (!etag||etag.startsWith('W/')) throw new Error('settings etag');
      model.settings=settingsValue(value); model.settingsTag=etag;
      model.settingsDirty=false; model.settingsConflict=false; model.durationInvalid=false;
      if (!quiet) notice('settingsMessage','');
    } catch (e) { fail('settingsMessage',e,'未能读取播放设置'); }
    finally { model.settingsLoading=false;renderSettings(); }
  }
  $('reloadSettings').onclick=async()=>{
    if ((model.settingsDirty || model.syncDirty || model.rotationDirty) && !(await uiConfirm('重新读取会放弃尚未应用的播放与同步设置，确定继续？', {title: '放弃未应用设置', confirmText: '继续读取', danger: true}))) return;
    model.syncDirty=false;
    model.rotationDirty=false;
    notice('syncMessage','');
    void loadSync(true);
    void loadScreenRotation();
    return loadSettings();
  };
  $('controlMode').onchange=()=>{
    if (!model.settings || !own(modes,$('controlMode').value)) return;
    model.settings.repeatMode=$('controlMode').value;
    model.settingsDirty=true; renderSettings();
    if (!model.settingsConflict) notice('settingsMessage','');
  };
  $('displayMode').onchange=()=>{
    const selected=$('displayMode').value;
    if (!model.settings || $('displayMode').disabled || !own(displayModes,selected)) return;
    model.settings.displayMode=selected;
    model.settingsDirty=true;renderSettings();
    if (!model.settingsConflict) notice('settingsMessage','');
  };
  $('transitionDuration').onchange=()=>{
    const control=$('transitionDuration');
    if (!model.settings || control.disabled || !['0','400','1000'].includes(control.value)) return;
    model.settings.transitionDurationMs=Number(control.value);
    model.settingsDirty=true;renderSettings();
    if (!model.settingsConflict) notice('settingsMessage','');
  };
  if ($('autoPlay')) {
    $('autoPlay').onchange=()=>{
      if (!model.settings || $('autoPlay').disabled) return;
      model.settings.autoPlay = !!$('autoPlay').checked;
      model.settingsDirty=true; renderSettings();
      if (!model.settingsConflict) notice('settingsMessage','');
    };
  }
  $('imageDuration').onchange=()=>{
    if (!model.settings||$('imageDuration').disabled) return;
    const seconds=Number($('imageDuration').value);
    const asMillis=seconds*1000;
    const millis=Math.round(asMillis);
    model.durationInvalid=!validImageDuration(millis) || Math.abs(millis-asMillis)>1e-7;
    if (model.durationInvalid) {
      $('saveSettings').disabled=true;
      notice('settingsMessage','图片停留时间须为 0.25–600 秒。',true);
      return;
    }
    model.settings.imageDurationMs=millis;
    model.settingsDirty=true;renderSettings();
    if (!model.settingsConflict) notice('settingsMessage','');
  };
  const bindOptionalDuration=(elId, field, label)=>{
    const el=$(elId);
    if (!el) return;
    el.onchange=()=>{
      if (!model.settings||el.disabled) return;
      const raw=String(el.value).trim();
      const seconds=Number(raw);
      if (raw === '-1' || seconds === -1) {
        model.durationInvalid=false;
        model.settings[field]=-1;
        model.settingsDirty=true;renderSettings();
        if (!model.settingsConflict) notice('settingsMessage','');
        return;
      }
      const asMillis=seconds*1000;
      const millis=Math.round(asMillis);
      model.durationInvalid=!validImageDuration(millis) || Math.abs(millis-asMillis)>1e-7;
      if (model.durationInvalid) {
        $('saveSettings').disabled=true;
        notice('settingsMessage', label + '须为 -1（无限）或 0.25–600 秒。', true);
        return;
      }
      model.settings[field]=millis;
      model.settingsDirty=true;renderSettings();
      if (!model.settingsConflict) notice('settingsMessage','');
    };
  };
  bindOptionalDuration('welcomeDuration', 'welcomeDurationMs', '欢迎词停留时间');
  bindOptionalDuration('ndiDuration', 'ndiDurationMs', 'NDI 停留时间');
  $('saveSettings').onclick=async()=>{
    if (model.settingsSaving || model.syncSaving || model.rotationSaving) return;
    const savePlay = model.settingsDirty;
    const saveSync = model.syncDirty;
    const saveRot = !!model.rotationDirty;
    if (!savePlay && !saveSync && !saveRot) return;
    if (savePlay && (!model.settings?.repeatMode || !model.settingsTag || model.settingsConflict || model.durationInvalid)) return;
    let groupId = 1;
    if (saveSync) {
      groupId = Number($('syncGroup').value);
      if (!Number.isInteger(groupId) || groupId < 1 || groupId > 99) {
        notice('settingsMessage', '多机同步分组号须为 1–99 的整数。', true);
        return;
      }
    }
    if (savePlay) model.settingsSaving=true;
    if (saveSync) model.syncSaving=true;
    if (saveRot) model.rotationSaving=true;
    renderSettings(); renderSync();
    try {
      if (savePlay) {
        const {value,etag}=await request('/player-settings','PUT',settingsValue(model.settings),{'If-Match':model.settingsTag});
        model.settings=settingsValue(value);model.settingsTag=etag&&!etag.startsWith('W/')?etag:null;
        model.settingsDirty=false;
      }
      if (saveSync) {
        const {value} = await request('/sync', 'PUT', {
          role: $('syncRole').value,
          groupId,
          masterHost: $('syncMasterHost').value.trim()
        });
        model.sync = value;
        model.syncDirty = false;
        notice('syncMessage', '');
      }
      if (saveRot && $('screenRotation')) {
        const deg = Number($('screenRotation').value) || 0;
        const { value } = await request('/projection', 'PUT', { screenRotation: deg });
        const appliedDeg = value?.screenRotation || 0;
        model.savedRotation = appliedDeg;
        model.rotationDirty = false;
        if ($('screenRotation')) $('screenRotation').value = String(appliedDeg);
        if ($('projGrpRotation')) $('projGrpRotation').value = String(appliedDeg);
        if (projCfg && projActiveHost === 'local') projCfg.screenRotation = appliedDeg;
        const remoteHosts = projClusterNodes.filter(n => !n.isLocal).map(n => n.host);
        if (remoteHosts.length > 0) {
          await request('/projection/group/action', 'POST', { hosts: remoteHosts, patch: { screenRotation: appliedDeg } }).catch(() => {});
        }
        // Display rotation takes a moment to settle on hardware; refresh /state so displayWidth/Height updates
        setTimeout(() => { void state(); }, 700);
      }
      notice('settingsMessage','已应用');
      triggerAutoClusterSync('settings', false, 'settingsMessage');
      setTimeout(() => { if ($('settingsMessage')?.textContent === '已应用') notice('settingsMessage',''); }, 1800);
    } catch (e) {
      if (e.status===409 || e.status===412) {
        model.settingsConflict=true;
        notice('settingsMessage','设备播放设置已变更，草稿没有覆盖。请重新读取设备设置。',true);
      } else fail('settingsMessage',e,'未能应用设置');
    } finally {
      model.settingsSaving=false;
      model.syncSaving=false;
      model.rotationSaving=false;
      renderSettings(); renderSync();
    }
  };

  let previewActive=false, previewRetryTimer=null, previewStreamId=0;
  let previewVideoMediaId=null, previewDirectImgId=null;
  const unsupportedPreviewMedia=new Set();
  function clearPreviewRetry() {
    if (previewRetryTimer) { clearTimeout(previewRetryTimer); previewRetryTimer=null; }
  }
  function stopVideoPreview() {
    const vid=$('previewVideo');
    if (!vid) return;
    if (previewVideoMediaId !== null || !vid.hidden) {
      previewVideoMediaId=null;
      try { vid.pause(); } catch {}
      vid.hidden=true;
      vid.removeAttribute('src');
      try { vid.load(); } catch {}
    }
  }
  function stopPreviewStream() {
    clearPreviewRetry();
    previewActive=false;
    previewDirectImgId=null;
    previewStreamId++;
    const img=$('previewImage');
    img.hidden=true;
    img.classList.remove('stale');
    img.removeAttribute('src');
  }
  function stopAllPreview() {
    stopPreviewStream();
    stopVideoPreview();
  }
  function syncPreviewChrome() {
    const on = $('previewEnabled').checked;
    $('previewTile').classList.toggle('collapsed', !on);
    $('previewStage').hidden = !on;
    $('previewStage').classList.toggle('fill-window', model.settings?.displayMode === 'window');
    $('previewSwitchText').textContent = on ? '预览已开启' : '显示设备预览';
  }
  function resetPreview() {
    stopAllPreview();
    $('previewStatus').textContent='预览已关闭。';
    syncPreviewChrome();
  }
  function previewCanStream() {
    return model.signedIn===true && model.page==='/' && $('previewEnabled').checked &&
      !document.hidden && model.state?.status!=='display_unavailable';
  }
  function activeMediaItem() {
    const s = model.state;
    if (!s || s.blank) return null;
    if (s.status !== 'playing' && s.status !== 'paused' && s.status !== 'starting' && s.status !== 'preparing' && s.status !== 'completed') return null;
    const item = model.controlItems.find((e) => e.entryId === s.entryId);
    const id = item?.mediaId || null;
    if (!id) return null;
    return { mediaId: id, kind: s.mediaKind || item?.mediaKind || '' };
  }
  function syncVideoPreview() {
    if (!previewCanStream()) {
      stopAllPreview();
      if ($('previewEnabled').checked && model.signedIn===true) {
        $('previewStatus').textContent = model.state?.status==='display_unavailable'
          ? '在盒子上打开播放器后可预览'
          : '预览刷新已暂停';
      }
      return;
    }
    if (model.state?.blank) {
      stopAllPreview();
      $('previewStatus').textContent = '设备黑屏输出中';
      return;
    }
    const active = activeMediaItem();
    const vid = $('previewVideo');
    if (model.state?.mediaKind === 'ndi' || (active && active.kind === 'ndi')) {
      stopAllPreview();
      const fpsStr = Number.isFinite(model.state?.outputFps) && model.state.outputFps > 0
        ? '（' + Number(model.state.outputFps).toFixed(1) + ' fps）' : '';
      $('previewStatus').textContent = 'NDI 实时信号正在盒子端硬件直出' + fpsStr;
      return;
    }
    if (active && active.kind === 'welcome') {
      stopVideoPreview();
      const cacheKey = active.mediaId + ':' + (model.media.find((m) => m.id === active.mediaId)?.modifiedAtMs || 0);
      if (previewDirectImgId !== cacheKey) {
        stopPreviewStream();
        previewDirectImgId = cacheKey;
        const img = $('previewImage');
        img.classList.remove('stale');
        $('previewStatus').textContent = '实时画面预览';
        void renderWelcomePreviewToImg(active.mediaId, cacheKey, img);
      }
      return;
    }
    // Direct full-res image preview (crisp original PNG/JPEG, 0 box CPU load)
    if (active && active.kind === 'image' && !unsupportedPreviewMedia.has(active.mediaId)) {
      stopVideoPreview();
      if (previewDirectImgId !== active.mediaId) {
        stopPreviewStream();
        previewDirectImgId = active.mediaId;
        const img = $('previewImage');
        img.classList.remove('stale');
        img.hidden = false;
        $('previewStatus').textContent = '实时画面预览';
        img.src = api + '/media/' + encodeURIComponent(active.mediaId) + '/stream';
      }
      return;
    }
    // Direct LAN Range video preview (0 box CPU/GPU load, 30-60 FPS for 2K/4K/8K)
    if (!vid || !active || active.kind !== 'video' || unsupportedPreviewMedia.has(active.mediaId)) {
      stopVideoPreview();
      if (previewDirectImgId !== null) stopPreviewStream();
      startPreviewStream();
      return;
    }
    stopPreviewStream();
    const mediaId = active.mediaId;
    if (previewVideoMediaId !== mediaId) {
      previewVideoMediaId = mediaId;
      vid.hidden = false;
      $('previewStatus').textContent = '正在加载实时画面…';
      vid.src = api + '/media/' + encodeURIComponent(mediaId) + '/stream';
      vid.loop = true;
    }
    const s = model.state;
    const elapsedSinceState = (s.status === 'playing' && Number.isFinite(model.stateAtMs))
      ? Math.max(0, (performance.now() - model.stateAtMs) / 1000) : 0;
    const rawTarget = Number.isFinite(s?.positionMs) ? Math.max(0, s.positionMs / 1000) + elapsedSinceState : 0;
    const dur = Number.isFinite(vid.duration) && vid.duration > 0 ? vid.duration : 0;
    const targetSec = dur > 0 ? (rawTarget % dur) : rawTarget;
    if (vid.readyState >= 1) {
      if (s.status === 'playing') {
        if (vid.paused) {
          vid.playbackRate = 1.0;
          if (dur === 0 || targetSec < dur - 0.1) { try { vid.currentTime = targetSec; } catch {} }
          void vid.play().catch(() => {});
        } else {
          // Signed drift (>0 means browser is behind box; <0 means browser is ahead)
          let drift = targetSec - vid.currentTime;
          if (dur > 2) {
            if (drift > dur * 0.5) drift -= dur;
            else if (drift < -dur * 0.5) drift += dur;
          }
          const absDrift = Math.abs(drift);
          if (absDrift > 1.8) {
            // Hard seek only for large jumps (initial lock, manual seek, or clip wrap)
            vid.playbackRate = 1.0;
            if (dur === 0 || targetSec < dur - 0.1) { try { vid.currentTime = targetSec; } catch {} }
          } else if (absDrift > 0.12) {
            // Smooth PLL rate nudge (0.92x - 1.08x) — eliminates visible keyframe jumps!
            const rate = Math.max(0.92, Math.min(1.08, 1.0 + drift * 0.12));
            if (Math.abs(vid.playbackRate - rate) > 0.005) vid.playbackRate = rate;
          } else if (vid.playbackRate !== 1.0) {
            vid.playbackRate = 1.0;
          }
        }
        $('previewStatus').textContent = '实时画面预览';
      } else if (s.status === 'paused') {
        vid.playbackRate = 1.0;
        if (!vid.paused) try { vid.pause(); } catch {}
        if (Math.abs(vid.currentTime - targetSec) > 0.2) {
          try { vid.currentTime = targetSec; } catch {}
        }
        $('previewStatus').textContent = '实时画面预览 · 已暂停';
      }
    }
  }
  function startPreviewStream() {
    if (!previewCanStream()) {
      stopAllPreview();
      if ($('previewEnabled').checked && model.signedIn===true) {
        $('previewStatus').textContent = model.state?.status==='display_unavailable'
          ? '在盒子上打开播放器后可预览'
          : '预览刷新已暂停';
      }
      return;
    }
    if (previewActive) return;
    clearPreviewRetry();
    previewActive=true;
    const token=++previewStreamId;
    const img=$('previewImage');
    img.classList.remove('stale');
    img.hidden=false;
    $('previewStatus').textContent='正在连接画面预览…';
    img.src=api+'/preview.mjpeg?t='+Date.now()+'_'+token;
  }
  function previewVisibility() {
    if (!$('previewEnabled').checked || model.signedIn!==true) return;
    syncVideoPreview();
  }
  $('previewVideo').onloadedmetadata = () => {
    if (previewVideoMediaId) syncVideoPreview();
  };
  $('previewVideo').onplaying = () => {
    if (previewVideoMediaId) $('previewStatus').textContent = '实时画面预览';
  };
  $('previewVideo').onerror = () => {
    const failedId = previewVideoMediaId;
    if (failedId) {
      unsupportedPreviewMedia.add(failedId);
      stopVideoPreview();
      startPreviewStream();
    }
  };
  $('previewImage').onload=()=>{
    if (!previewActive) return;
    $('previewImage').classList.remove('stale');
    $('previewStatus').textContent='实时画面预览';
  };
  $('previewImage').onerror=()=>{
    if (!previewActive) return;
    const token=previewStreamId;
    previewActive=false;
    $('previewImage').classList.add('stale');
    $('previewStatus').textContent='画面预览已中断，正在重连…';
    clearPreviewRetry();
    previewRetryTimer=setTimeout(()=>{
      previewRetryTimer=null;
      if (token===previewStreamId && previewCanStream()) startPreviewStream();
    },1500);
  };
  $('previewEnabled').onchange=()=>{
    syncPreviewChrome();
    if (!$('previewEnabled').checked) { resetPreview(); return; }
    startPreviewStream();
  };
  document.addEventListener('visibilitychange',previewVisibility);
  function renderSync() {
    const s = model.signedIn === true ? model.sync : null;
    const locked = !s || model.syncSaving;
    const roleSel = $('syncRole');
    const grpIn = $('syncGroup');
    const hostIn = $('syncMasterHost');
    if (!model.syncDirty && s) {
      roleSel.value = s.role || 'standalone';
      grpIn.value = String(s.groupId || 1);
      hostIn.value = s.masterHost || '';
    }
    roleSel.disabled = locked;
    grpIn.disabled = locked;
    hostIn.disabled = locked;
    $('syncMasterRow').hidden = roleSel.value !== 'slave';

    const badge = $('syncStatusBadge');
    const detail = $('syncDetail');
    const peersEl = $('syncPeers');
    peersEl.replaceChildren();
    peersEl.hidden = true;
    const setSyncBadge = (text, tone) => { if (badge) { badge.textContent = text; setBadgeTone(badge, tone); } };
    if (!s || s.role === 'standalone') {
      setSyncBadge('关闭', '');
      detail.textContent = '';
      return;
    }
    if (s.role === 'master') {
      const peers = Array.isArray(s.peers) ? s.peers : [];
      setSyncBadge('主端 · ' + peers.length + ' 台从端', peers.length ? 'live' : 'accent');
      detail.textContent = '主端广播中 · 分组 ' + s.groupId + ' · ' + peers.length + ' 台从端在线';
      if (peers.length) {
        peersEl.hidden = false;
        for (const p of peers) {
          const li = node('li');
          const ip = node('span', p.ip || p.id);
          const sign = p.driftMs > 0 ? '+' : '';
          const meta = node('span', '误差 ' + sign + p.driftMs + ' ms · 条目 #' + (p.index >= 0 ? p.index + 1 : '–'));
          meta.className = 'sync-peer-meta';
          li.append(ip, meta);
          peersEl.append(li);
        }
      }
      return;
    }
    if (s.clockSynced && s.masterIp) {
      const sign = s.driftMs > 0 ? '+' : '';
      setSyncBadge('已锁定 ' + sign + s.driftMs + 'ms', Math.abs(s.driftMs) > 50 ? 'warn' : 'live');
      detail.textContent = '主端 ' + s.masterIp + ' · 误差 ' + sign + s.driftMs + ' ms';
    } else {
      setSyncBadge('等待主端', 'warn');
      detail.textContent = '正在监听分组 ' + s.groupId + ' 的主机时钟广播…';
    }
  }
  async function loadSync(quiet = true) {
    if (model.signedIn !== true || model.syncSaving) return;
    try {
      const { value } = await request('/sync');
      if (value && typeof value.role === 'string') {
        model.sync = value;
        renderSync();
      }
    } catch (e) {
      if (!quiet) fail('syncMessage', e, '未能读取同步状态');
    }
  }
  function onSyncInput() {
    if (!model.sync) return;
    model.syncDirty = true;
    $('syncMasterRow').hidden = $('syncRole').value !== 'slave';
    renderSettings();
  }
  $('syncRole').onchange = onSyncInput;
  $('syncGroup').oninput = onSyncInput;
  $('syncMasterHost').oninput = onSyncInput;

  // --- Studio Welcome Banner Editor (Editable Program File) ---
  const WL_FONTS = {
    sans: '"Microsoft YaHei", "PingFang SC", "Noto Sans CJK SC", SimHei, sans-serif',
    serif: '"Songti SC", SimSun, "Noto Serif CJK SC", serif',
    kaiti: 'KaiTi, "Kaiti SC", STKaiti, serif',
    fangsong: 'FangSong, STFangsong, serif',
    round: '"YouYuan", "PingFang SC", "Microsoft YaHei", sans-serif'
  };
  const WL_PRESETS = {
    red:     { bgType:'radial', bgColor1:'#991b1b', bgColor2:'#450a0a', bgAngle:135, decor:'goldFrame', titleColor:'#fde047', subColor:'#fef08a', titleBold:true, titleShadow:true, titleStroke:false, subShadow:true, subStroke:false },
    blue:    { bgType:'linear', bgColor1:'#0f294a', bgColor2:'#020617', bgAngle:135, decor:'corners',   titleColor:'#f8fafc', subColor:'#38bdf8', titleBold:true, titleShadow:true, titleStroke:false, subShadow:true, subStroke:false },
    gold:    { bgType:'radial', bgColor1:'#27272a', bgColor2:'#09090b', bgAngle:135, decor:'goldFrame', titleColor:'#f5d08a', subColor:'#d4d4d8', titleBold:true, titleShadow:true, titleStroke:false, subShadow:true, subStroke:false },
    emerald: { bgType:'linear', bgColor1:'#064e3b', bgColor2:'#022c22', bgAngle:135, decor:'bar',       titleColor:'#ecfdf5', subColor:'#6ee7b7', titleBold:true, titleShadow:true, titleStroke:false, subShadow:true, subStroke:false },
    purple:  { bgType:'radial', bgColor1:'#3b0764', bgColor2:'#0f0524', bgAngle:135, decor:'goldFrame', titleColor:'#fde68a', subColor:'#e9d5ff', titleBold:true, titleShadow:true, titleStroke:false, subShadow:true, subStroke:false },
    light:   { bgType:'linear', bgColor1:'#ffffff', bgColor2:'#e2e8f0', bgAngle:180, decor:'bar',       titleColor:'#0f172a', subColor:'#475569', titleBold:true, titleShadow:false, titleStroke:false, subShadow:false, subStroke:false }
  };
  const wlState = {
    titleBold: true, titleItalic: false, titleShadow: true, titleStroke: false,
    subBold: false, subItalic: false, subShadow: true, subStroke: false,
    bgImgEl: null, bgImgId: '', saving: false, editMediaId: null, activeTab: 'title'
  };

  function readWlConfig() {
    return {
      title: $('wlTitle').value,
      titleFont: $('wlTitleFont').value,
      titleAlign: $('wlTitleAlign').value,
      titleSize: Number($('wlTitleSize').value) || 108,
      titleSpacing: Number($('wlTitleSpacing').value) || 0,
      titleLineHeight: Number($('wlTitleLineHeight').value) || 1.35,
      titlePosX: Number($('wlTitlePosX').value) || 50,
      titlePosY: Number($('wlTitlePosY').value) || 44,
      titleColor: $('wlTitleColor').value,
      titleBold: !!wlState.titleBold,
      titleItalic: !!wlState.titleItalic,
      titleShadow: !!wlState.titleShadow,
      titleShadowColor: $('wlTitleShadowColor').value,
      titleShadowBlur: Number($('wlTitleShadowBlur').value) || 0,
      titleShadowX: Number($('wlTitleShadowX').value) || 0,
      titleShadowY: Number($('wlTitleShadowY').value) || 0,
      titleStroke: !!wlState.titleStroke,
      titleStrokeColor: $('wlTitleStrokeColor').value,
      titleStrokeWidth: Number($('wlTitleStrokeWidth').value) || 4,
      sub: $('wlSub').value,
      subFont: $('wlSubFont').value,
      subAlign: $('wlSubAlign').value,
      subSize: Number($('wlSubSize').value) || 46,
      subSpacing: Number($('wlSubSpacing').value) || 0,
      subLineHeight: Number($('wlSubLineHeight').value) || 1.35,
      subPosX: Number($('wlSubPosX').value) || 50,
      subPosY: Number($('wlSubPosY').value) || 64,
      subColor: $('wlSubColor').value,
      subBold: !!wlState.subBold,
      subItalic: !!wlState.subItalic,
      subShadow: !!wlState.subShadow,
      subShadowColor: $('wlSubShadowColor').value,
      subShadowBlur: Number($('wlSubShadowBlur').value) || 0,
      subShadowX: Number($('wlSubShadowX').value) || 0,
      subShadowY: Number($('wlSubShadowY').value) || 0,
      subStroke: !!wlState.subStroke,
      subStrokeColor: $('wlSubStrokeColor').value,
      subStrokeWidth: Number($('wlSubStrokeWidth').value) || 3,
      bgType: $('wlBgType').value,
      bgColor1: $('wlBgColor1').value,
      bgColor2: $('wlBgColor2').value,
      bgAngle: Number($('wlBgAngle').value) || 135,
      bgImageId: $('wlBgType').value === 'image' ? ($('wlBgImage').value || '') : '',
      bgFit: $('wlBgFit').value || 'cover',
      bgDim: Number($('wlBgDim').value) || 0,
      decor: $('wlDecor').value || 'none'
    };
  }
  function applyWlConfig(cfg) {
    if (!cfg || typeof cfg !== 'object') return;
    const setVal = (id, v) => { if (v !== undefined && v !== null && $(id)) $(id).value = String(v); };
    const legFont = cfg.font || 'sans';
    const legAlign = cfg.align || 'center';
    const legLine = cfg.lineHeight ?? 1.35;
    const legPosY = cfg.posY ?? 50;
    const hasInd = cfg.titlePosY !== undefined || cfg.subPosY !== undefined;

    setVal('wlTitle', cfg.title ?? '');
    setVal('wlTitleFont', cfg.titleFont || legFont);
    setVal('wlTitleAlign', cfg.titleAlign || legAlign);
    setVal('wlTitleSize', cfg.titleSize ?? 108);
    setVal('wlTitleSpacing', cfg.titleSpacing ?? 2);
    setVal('wlTitleLineHeight', cfg.titleLineHeight ?? legLine);
    setVal('wlTitlePosX', cfg.titlePosX ?? 50);
    setVal('wlTitlePosY', hasInd ? (cfg.titlePosY ?? 44) : Math.max(15, legPosY - 8));
    setVal('wlTitleColor', cfg.titleColor || '#fde047');
    wlState.titleBold = cfg.titleBold !== undefined ? !!cfg.titleBold : (cfg.bold !== false);
    wlState.titleItalic = cfg.titleItalic !== undefined ? !!cfg.titleItalic : !!cfg.italic;
    wlState.titleShadow = cfg.titleShadow !== undefined ? !!cfg.titleShadow : (cfg.shadow !== false);
    wlState.titleStroke = cfg.titleStroke !== undefined ? !!cfg.titleStroke : !!cfg.stroke;
    setVal('wlTitleShadowColor', cfg.titleShadowColor || '#000000');
    setVal('wlTitleShadowBlur', cfg.titleShadowBlur ?? 18);
    setVal('wlTitleShadowX', cfg.titleShadowX ?? 0);
    setVal('wlTitleShadowY', cfg.titleShadowY ?? 6);
    setVal('wlTitleStrokeColor', cfg.titleStrokeColor || '#000000');
    setVal('wlTitleStrokeWidth', cfg.titleStrokeWidth ?? 5);

    setVal('wlSub', cfg.sub ?? '');
    setVal('wlSubFont', cfg.subFont || legFont);
    setVal('wlSubAlign', cfg.subAlign || legAlign);
    setVal('wlSubSize', cfg.subSize ?? 46);
    setVal('wlSubSpacing', cfg.subSpacing ?? 1);
    setVal('wlSubLineHeight', cfg.subLineHeight ?? legLine);
    setVal('wlSubPosX', cfg.subPosX ?? 50);
    setVal('wlSubPosY', hasInd ? (cfg.subPosY ?? 64) : Math.min(85, legPosY + 14));
    setVal('wlSubColor', cfg.subColor || '#fef08a');
    wlState.subBold = !!cfg.subBold;
    wlState.subItalic = cfg.subItalic !== undefined ? !!cfg.subItalic : !!cfg.italic;
    wlState.subShadow = cfg.subShadow !== undefined ? !!cfg.subShadow : (cfg.shadow !== false);
    wlState.subStroke = !!cfg.subStroke;
    setVal('wlSubShadowColor', cfg.subShadowColor || '#000000');
    setVal('wlSubShadowBlur', cfg.subShadowBlur ?? 10);
    setVal('wlSubShadowX', cfg.subShadowX ?? 0);
    setVal('wlSubShadowY', cfg.subShadowY ?? 4);
    setVal('wlSubStrokeColor', cfg.subStrokeColor || '#000000');
    setVal('wlSubStrokeWidth', cfg.subStrokeWidth ?? 3);

    const bgType = cfg.bgType === 'gradient' ? 'radial' : (cfg.bgType || 'radial');
    setVal('wlBgType', bgType);
    setVal('wlBgColor1', cfg.bgColor1 || '#991b1b');
    setVal('wlBgColor2', cfg.bgColor2 || '#450a0a');
    setVal('wlBgAngle', cfg.bgAngle ?? 135);
    setVal('wlBgFit', cfg.bgFit || 'cover');
    setVal('wlBgDim', cfg.bgDim ?? 35);
    setVal('wlDecor', cfg.decor || 'none');
    populateWlBgImages();
    if (cfg.bgImageId) setVal('wlBgImage', cfg.bgImageId);
  }
  function drawSpacedLine(ctx, text, x, y, align, spacing, isStroke) {
    if (!spacing || Math.abs(spacing) < 0.05) {
      if (isStroke) ctx.strokeText(text, x, y);
      else ctx.fillText(text, x, y);
      return;
    }
    const chars = Array.from(text);
    const widths = chars.map((ch) => ctx.measureText(ch).width);
    const total = widths.reduce((a, b) => a + b, 0) + spacing * Math.max(0, chars.length - 1);
    let curX = align === 'left' ? x : align === 'right' ? x - total : x - total / 2;
    const prevAlign = ctx.textAlign;
    ctx.textAlign = 'left';
    for (let i = 0; i < chars.length; i++) {
      if (isStroke) ctx.strokeText(chars[i], curX, y);
      else ctx.fillText(chars[i], curX, y);
      curX += widths[i] + spacing;
    }
    ctx.textAlign = prevAlign;
  }
  function drawWelcomeToCanvas(canvas, cfg, bgImgEl) {
    const { W, H } = welcomeDisplaySize();
    if (canvas.width !== W || canvas.height !== H) { canvas.width = W; canvas.height = H; }
    const ctx = canvas.getContext('2d');
    const scale = Math.min(W, H) / 1080;
    ctx.clearRect(0, 0, W, H);

    // 1. Background
    const bgType = cfg.bgType === 'gradient' ? 'radial' : (cfg.bgType || 'radial');
    if (bgType === 'image' && bgImgEl && bgImgEl.naturalWidth > 0) {
      ctx.fillStyle = cfg.bgColor2 || '#020617';
      ctx.fillRect(0, 0, W, H);
      const iw = bgImgEl.naturalWidth, ih = bgImgEl.naturalHeight;
      const fit = cfg.bgFit || 'cover';
      if (fit === 'fill') {
        ctx.drawImage(bgImgEl, 0, 0, W, H);
      } else {
        const bgScale = fit === 'contain' ? Math.min(W / iw, H / ih) : Math.max(W / iw, H / ih);
        const dw = iw * bgScale, dh = ih * bgScale;
        ctx.drawImage(bgImgEl, (W - dw) / 2, (H - dh) / 2, dw, dh);
      }
      const dim = (Number(cfg.bgDim) || 0) / 100;
      if (dim > 0) { ctx.fillStyle = 'rgba(2, 6, 23, ' + dim.toFixed(2) + ')'; ctx.fillRect(0, 0, W, H); }
    } else if (bgType === 'solid') {
      ctx.fillStyle = cfg.bgColor1 || '#991b1b';
      ctx.fillRect(0, 0, W, H);
    } else if (bgType === 'linear') {
      const rad = ((Number(cfg.bgAngle) || 135) * Math.PI) / 180;
      const dx = Math.cos(rad) * W * 0.5, dy = Math.sin(rad) * H * 0.5;
      const grad = ctx.createLinearGradient(W * 0.5 - dx, H * 0.5 - dy, W * 0.5 + dx, H * 0.5 + dy);
      grad.addColorStop(0, cfg.bgColor1 || '#0f294a');
      grad.addColorStop(1, cfg.bgColor2 || '#020617');
      ctx.fillStyle = grad;
      ctx.fillRect(0, 0, W, H);
    } else {
      const grad = ctx.createRadialGradient(W * 0.5, H * 0.45, Math.round(80 * scale), W * 0.5, H * 0.5, Math.max(W, H) * 0.65);
      grad.addColorStop(0, cfg.bgColor1 || '#991b1b');
      grad.addColorStop(1, cfg.bgColor2 || '#450a0a');
      ctx.fillStyle = grad;
      ctx.fillRect(0, 0, W, H);
    }

    // 2. Decorative frame
    const decor = cfg.decor || 'none';
    if (decor !== 'none') {
      const accent = cfg.titleColor || '#fde047';
      ctx.save();
      if (decor === 'goldFrame') {
        const m1 = 44 * scale, m2 = 58 * scale;
        ctx.strokeStyle = accent; ctx.globalAlpha = 0.6; ctx.lineWidth = Math.max(2, 3 * scale);
        ctx.strokeRect(m1, m1, W - m1 * 2, H - m1 * 2);
        ctx.globalAlpha = 0.28; ctx.lineWidth = Math.max(1, 1.5 * scale);
        ctx.strokeRect(m2, m2, W - m2 * 2, H - m2 * 2);
      } else if (decor === 'corners') {
        const m = 52 * scale, len = 84 * scale;
        ctx.strokeStyle = accent; ctx.globalAlpha = 0.65; ctx.lineWidth = Math.max(3, 5 * scale);
        ctx.beginPath();
        ctx.moveTo(m, m + len); ctx.lineTo(m, m); ctx.lineTo(m + len, m);
        ctx.moveTo(W - m - len, m); ctx.lineTo(W - m, m); ctx.lineTo(W - m, m + len);
        ctx.moveTo(m, H - m - len); ctx.lineTo(m, H - m); ctx.lineTo(m + len, H - m);
        ctx.moveTo(W - m - len, H - m); ctx.lineTo(W - m, H - m); ctx.lineTo(W - m, H - m - len);
        ctx.stroke();
      } else if (decor === 'bar') {
        ctx.fillStyle = accent; ctx.globalAlpha = 0.6;
        const bh = Math.max(4, 8 * scale);
        ctx.fillRect(0, 0, W, bh); ctx.fillRect(0, H - bh, W, bh);
      }
      ctx.restore();
    }

    // 3. Independent text layers (with cross-orientation safe-margin auto-fit matching WelcomeBannerRenderer)
    const measureSpacedLine = (text, spacing) => {
      if (!text) return 0;
      if (!spacing || Math.abs(spacing) < 0.05) return ctx.measureText(text).width;
      const chars = Array.from(text);
      let total = 0;
      for (const ch of chars) total += ctx.measureText(ch).width;
      return total + spacing * Math.max(0, chars.length - 1);
    };
    const drawLayer = (text, fontKey, align, sizePx, spacingPx, lineH, posX, posY, color, bold, italic, shadow, shColor, shBlur, shX, shY, stroke, stColor, stWidth) => {
      if (!String(text || '').trim()) return;
      const lines = String(text).replace(/\r/g, '').split('\n');
      const alignMode = align || 'center';
      const ax = W * (Math.max(5, Math.min(95, Number(posX) || 50)) / 100);
      const fam = WL_FONTS[fontKey] || WL_FONTS.sans;
      const fontPrefix = (italic ? 'italic ' : 'normal ') + (bold ? '700 ' : '400 ');

      let sz = Math.max(12, Math.round(sizePx * scale));
      let sp = (Number(spacingPx) || 0) * scale;
      ctx.font = fontPrefix + sz + 'px ' + fam;

      const marginX = W * 0.06;
      const maxSafeW = alignMode === 'left'
        ? Math.max(W * 0.25, (W - marginX) - ax)
        : alignMode === 'right'
          ? Math.max(W * 0.25, ax - marginX)
          : Math.max(W * 0.25, Math.min(ax - marginX, (W - marginX) - ax) * 2);
      let maxLineW = 0;
      for (const line of lines) {
        if (line) maxLineW = Math.max(maxLineW, measureSpacedLine(line, sp));
      }
      const fit = (maxLineW > maxSafeW && maxLineW > 0) ? (maxSafeW / maxLineW) : 1;
      const effScale = scale * fit;
      if (fit < 0.999) {
        sz = Math.max(12, Math.round(sz * fit));
        sp = (Number(spacingPx) || 0) * effScale;
        ctx.font = fontPrefix + sz + 'px ' + fam;
      }

      const step = sz * (Number(lineH) || 1.35);
      const totalH = lines.length * step;
      let y = H * (Math.max(5, Math.min(95, Number(posY) || 50)) / 100) - totalH / 2 + step * 0.5;
      ctx.textAlign = alignMode;
      ctx.textBaseline = 'middle';
      for (const line of lines) {
        if (stroke && stWidth > 0) {
          ctx.shadowColor = 'transparent'; ctx.shadowBlur = 0; ctx.shadowOffsetX = 0; ctx.shadowOffsetY = 0;
          ctx.lineWidth = Math.max(1.5, stWidth * effScale * 2);
          ctx.strokeStyle = stColor || '#000000';
          ctx.lineJoin = 'round';
          drawSpacedLine(ctx, line, ax, y, ctx.textAlign, sp, true);
        }
        if (shadow) {
          ctx.shadowColor = shColor || '#000000';
          ctx.shadowBlur = Math.max(0, (Number(shBlur) || 0) * effScale);
          ctx.shadowOffsetX = (Number(shX) || 0) * effScale;
          ctx.shadowOffsetY = (Number(shY) || 0) * effScale;
        } else {
          ctx.shadowColor = 'transparent'; ctx.shadowBlur = 0; ctx.shadowOffsetX = 0; ctx.shadowOffsetY = 0;
        }
        ctx.fillStyle = color || '#ffffff';
        drawSpacedLine(ctx, line, ax, y, ctx.textAlign, sp, false);
        y += step;
      }
      ctx.shadowColor = 'transparent'; ctx.shadowBlur = 0; ctx.shadowOffsetX = 0; ctx.shadowOffsetY = 0;
    };

    const hasInd = cfg.titlePosY !== undefined || cfg.subPosY !== undefined;
    const legY = Number(cfg.posY) || 50;
    drawLayer(
      cfg.title, cfg.titleFont || cfg.font, cfg.titleAlign || cfg.align,
      Number(cfg.titleSize) || 108, cfg.titleSpacing ?? 2, cfg.titleLineHeight ?? cfg.lineHeight ?? 1.35,
      cfg.titlePosX ?? 50, hasInd ? (cfg.titlePosY ?? 44) : (String(cfg.sub || '').trim() ? legY - 8 : legY),
      cfg.titleColor || '#fde047', cfg.titleBold !== undefined ? cfg.titleBold : cfg.bold !== false,
      cfg.titleItalic ?? cfg.italic, cfg.titleShadow !== undefined ? cfg.titleShadow : cfg.shadow !== false,
      cfg.titleShadowColor || '#000000', cfg.titleShadowBlur ?? 18, cfg.titleShadowX ?? 0, cfg.titleShadowY ?? 6,
      cfg.titleStroke ?? cfg.stroke, cfg.titleStrokeColor || '#000000', cfg.titleStrokeWidth ?? 5
    );
    drawLayer(
      cfg.sub, cfg.subFont || cfg.font, cfg.subAlign || cfg.align,
      Number(cfg.subSize) || 46, cfg.subSpacing ?? 1, cfg.subLineHeight ?? cfg.lineHeight ?? 1.35,
      cfg.subPosX ?? 50, hasInd ? (cfg.subPosY ?? 64) : legY + 14,
      cfg.subColor || '#fef08a', !!cfg.subBold,
      cfg.subItalic ?? cfg.italic, cfg.subShadow !== undefined ? cfg.subShadow : cfg.shadow !== false,
      cfg.subShadowColor || '#000000', cfg.subShadowBlur ?? 10, cfg.subShadowX ?? 0, cfg.subShadowY ?? 4,
      !!cfg.subStroke, cfg.subStrokeColor || '#000000', cfg.subStrokeWidth ?? 3
    );
  }
  async function renderWelcomePreviewToImg(mediaId, cacheKey, imgEl) {
    try {
      const { value } = await request('/welcome/' + encodeURIComponent(mediaId));
      if (!value || !value.config || previewDirectImgId !== cacheKey) return;
      const cfg = value.config;
      let bgImg = null;
      if (cfg.bgType === 'image' && cfg.bgImageId) {
        bgImg = await new Promise((resolve) => {
          const im = new Image();
          im.onload = () => resolve(im);
          im.onerror = () => resolve(null);
          im.src = api + '/media/' + encodeURIComponent(cfg.bgImageId) + '/stream';
        });
      }
      if (previewDirectImgId !== cacheKey) return;
      const off = document.createElement('canvas');
      drawWelcomeToCanvas(off, cfg, bgImg);
      const blob = await new Promise((resolve) => off.toBlob(resolve, 'image/png'));
      if (!blob || previewDirectImgId !== cacheKey) return;
      if (imgEl.dataset.blobUrl) { try { URL.revokeObjectURL(imgEl.dataset.blobUrl); } catch {} }
      const url = URL.createObjectURL(blob);
      imgEl.dataset.blobUrl = url;
      imgEl.src = url;
      imgEl.hidden = false;
    } catch { /* ignore transient preview error */ }
  }

  function syncWlControlsVis() {
    const bgType = $('wlBgType').value;
    const isImg = bgType === 'image';
    const isSolid = bgType === 'solid';
    const isLinear = bgType === 'linear';
    $('wlBgImgWrap').hidden = !isImg;
    $('wlBgFitWrap').hidden = !isImg;
    $('wlDimWrap').hidden = !isImg;
    $('wlBg1Wrap').hidden = isImg;
    $('wlBg2Wrap').hidden = isImg || isSolid;
    $('wlBgAngleWrap').hidden = !isLinear;
    $('wlTitleShadowOpts').hidden = !wlState.titleShadow;
    $('wlTitleStrokeOpts').hidden = !wlState.titleStroke;
    $('wlSubShadowOpts').hidden = !wlState.subShadow;
    $('wlSubStrokeOpts').hidden = !wlState.subStroke;
    const pairs = [
      ['wlTitleSizeVal', 'wlTitleSize'], ['wlTitleSpacingVal', 'wlTitleSpacing'],
      ['wlTitlePosXVal', 'wlTitlePosX'], ['wlTitlePosYVal', 'wlTitlePosY'],
      ['wlTitleShadowBlurVal', 'wlTitleShadowBlur'], ['wlTitleShadowXVal', 'wlTitleShadowX'],
      ['wlTitleShadowYVal', 'wlTitleShadowY'], ['wlTitleStrokeWidthVal', 'wlTitleStrokeWidth'],
      ['wlSubSizeVal', 'wlSubSize'], ['wlSubSpacingVal', 'wlSubSpacing'],
      ['wlSubPosXVal', 'wlSubPosX'], ['wlSubPosYVal', 'wlSubPosY'],
      ['wlSubShadowBlurVal', 'wlSubShadowBlur'], ['wlSubShadowXVal', 'wlSubShadowX'],
      ['wlSubShadowYVal', 'wlSubShadowY'], ['wlSubStrokeWidthVal', 'wlSubStrokeWidth'],
      ['wlBgAngleVal', 'wlBgAngle'], ['wlBgDimVal', 'wlBgDim']
    ];
    for (const [valId, srcId] of pairs) { if ($(valId) && $(srcId)) $(valId).textContent = $(srcId).value; }
    $('wlTitleLineHeightVal').textContent = Number($('wlTitleLineHeight').value).toFixed(2);
    $('wlSubLineHeightVal').textContent = Number($('wlSubLineHeight').value).toFixed(2);
    for (const btn of document.querySelectorAll('#welcomeModal button[data-wstyle]')) {
      btn.classList.toggle('active', !!wlState[btn.dataset.wstyle]);
    }
    $('wlTabTitle').hidden = wlState.activeTab !== 'title';
    $('wlTabSub').hidden = wlState.activeTab !== 'sub';
    $('wlTabBg').hidden = wlState.activeTab !== 'bg';
    for (const btn of $('wlTabs').querySelectorAll('button[data-wltab]')) {
      btn.classList.toggle('active', btn.dataset.wltab === wlState.activeTab);
    }
  }
  function populateWlBgImages() {
    const sel = $('wlBgImage');
    const prev = sel.value;
    sel.replaceChildren();
    const imgs = model.media.filter((m) => m.mediaKind === 'image');
    if (!imgs.length) { sel.append(option('', '素材库暂无图片')); return; }
    for (const m of imgs) sel.append(option(m.id, m.name));
    if (prev && imgs.some((m) => m.id === prev)) sel.value = prev;
  }
  function loadWlBgImage() {
    const id = $('wlBgImage').value;
    if (!id) { wlState.bgImgEl = null; wlState.bgImgId = ''; renderWelcomeCanvas(); return; }
    if (wlState.bgImgId === id && wlState.bgImgEl) { renderWelcomeCanvas(); return; }
    const img = new Image();
    img.onload = () => {
      if ($('wlBgImage').value === id) { wlState.bgImgEl = img; wlState.bgImgId = id; renderWelcomeCanvas(); }
    };
    img.onerror = () => { wlState.bgImgEl = null; wlState.bgImgId = ''; renderWelcomeCanvas(); };
    img.src = api + '/media/' + encodeURIComponent(id) + '/stream';
  }
  function welcomeDisplaySize() {
    const dw = Number(model.state?.displayWidth);
    const dh = Number(model.state?.displayHeight);
    if (Number.isInteger(dw) && Number.isInteger(dh) && dw >= 320 && dh >= 240 && dw <= 4096 && dh <= 4096) {
      return { W: dw, H: dh };
    }
    return { W: 1920, H: 1080 };
  }
  function renderWelcomeCanvas() {
    const canvas = $('welcomeCanvas');
    if (!canvas) return;
    syncWlControlsVis();
    const { W, H } = welcomeDisplaySize();
    const wrap = canvas.parentElement;
    if (wrap) {
      wrap.style.aspectRatio = W + ' / ' + H;
      wrap.classList.toggle('is-portrait', H > W);
    }
    if ($('wlResBadge')) $('wlResBadge').textContent = '适配 ' + W + '×' + H;
    drawWelcomeToCanvas(canvas, readWlConfig(), wlState.bgImgEl);
  }
  async function openWelcomeModal(editMediaId = null) {
    if (model.signedIn !== true) return;
    await state();
    wlState.editMediaId = typeof editMediaId === 'string' && editMediaId ? editMediaId : null;
    wlState.activeTab = 'title';
    populateWlBgImages();
    notice('wlMessage', '');
    const titleEl = $('welcomeModalTitle');
    if (wlState.editMediaId) {
      if (titleEl) titleEl.textContent = '编辑欢迎词节目';
      $('wlSaveLib').textContent = '保存修改';
      $('wlSaveAdd').hidden = true;
      $('welcomeModal').hidden = false;
      notice('wlMessage', '正在读取…');
      try {
        const { value } = await request('/welcome/' + encodeURIComponent(wlState.editMediaId));
        if (value) {
          $('wlName').value = value.name || '';
          applyWlConfig(value.config);
        }
        notice('wlMessage', '');
      } catch (e) {
        fail('wlMessage', e, '读取失败');
      }
    } else {
      if (titleEl) titleEl.textContent = '制作欢迎词节目';
      $('wlSaveLib').textContent = '仅保存到素材库';
      $('wlSaveAdd').hidden = false;
      if (!$('wlName').value.trim()) {
        const d = new Date();
        $('wlName').value = '欢迎词_' + String(d.getMonth() + 1).padStart(2, '0') + String(d.getDate()).padStart(2, '0') + '_' + String(d.getHours()).padStart(2, '0') + String(d.getMinutes()).padStart(2, '0');
      }
      $('welcomeModal').hidden = false;
    }
    if ($('wlBgType').value === 'image') loadWlBgImage();
    else renderWelcomeCanvas();
  }
  function closeWelcomeModal() {
    if (wlState.saving) return;
    wlState.editMediaId = null;
    $('welcomeModal').hidden = true;
  }
  async function saveWelcomeBanner(addToPlaylist) {
    if (wlState.saving || model.signedIn !== true) return;
    renderWelcomeCanvas();
    const progName = ($('wlName').value.trim() || '欢迎词').replace(/\.png$/i, '');
    const config = readWlConfig();
    wlState.saving = true;
    $('wlSaveLib').disabled = true;
    $('wlSaveAdd').disabled = true;
    notice('wlMessage', '正在保存…');
    try {
      if (wlState.editMediaId) {
        const editId = wlState.editMediaId;
        const { value: updated } = await request('/welcome/' + encodeURIComponent(editId), 'PUT', { name: progName, config });
        previewDirectImgId = null;
        await Promise.all([media(), storage(), controlPlaylist()]);
        if (model.draft && Array.isArray(model.draft.items)) {
          for (const it of model.draft.items) {
            if (it.mediaId === editId && updated?.name) it.name = updated.name;
          }
          renderDraft();
        }
        notice('mediaMessage', '已更新「' + (updated?.name || progName) + '」');
        wlState.saving = false;
        closeWelcomeModal();
        if (model.page === '/' && $('previewEnabled')?.checked) syncVideoPreview();
        return;
      }
      const { value: created } = await request('/welcome', 'POST', { name: progName, config });
      if (!created || !created.id) throw new Error('未能创建欢迎词节目');
      await Promise.all([media(), storage()]);
      if (addToPlaylist && created?.id && model.draft) {
        const entryId = Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, '0')).join('');
        model.draft.items.push({ entryId, mediaId: created.id, name: created.name || progName, mediaKind: 'welcome' });
        change();
        const sc = $('playlistScroll');
        if (sc) sc.scrollTop = sc.scrollHeight;
        notice('pickerMessage', '已加入右侧播放列表，请点击“保存列表”。');
      } else {
        notice('mediaMessage', '已保存到素材库。');
      }
      $('wlName').value = '';
      wlState.saving = false;
      closeWelcomeModal();
    } catch (e) {
      fail('wlMessage', e, '保存失败');
    } finally {
      wlState.saving = false;
      $('wlSaveLib').disabled = false;
      $('wlSaveAdd').disabled = false;
    }
  }
  $('openWelcomeEditor').onclick = () => openWelcomeModal(null);
  $('closeWelcomeModal').onclick = closeWelcomeModal;
  $('welcomeModal').onclick = (e) => { if (e.target === $('welcomeModal')) closeWelcomeModal(); };
  $('wlSaveLib').onclick = () => saveWelcomeBanner(false);
  $('wlSaveAdd').onclick = () => saveWelcomeBanner(true);
  if ($('wlResetBtn')) $('wlResetBtn').onclick = () => {
    const keepTitle = $('wlTitle') ? $('wlTitle').value : '';
    const keepSub = $('wlSub') ? $('wlSub').value : '';
    applyWlConfig({ title: keepTitle || '热烈欢迎各位领导莅临指导', sub: keepSub });
    wlState.bgImgEl = null;
    renderWelcomeCanvas();
    notice('wlMessage', '已恢复欢迎词默认排版与样式');
  };
  $('wlTabs').onclick = (e) => {
    const btn = e.target.closest('button[data-wltab]');
    if (!btn) return;
    wlState.activeTab = btn.dataset.wltab;
    syncWlControlsVis();
  };
  for (const id of [
    'wlTitle', 'wlTitleFont', 'wlTitleAlign', 'wlTitleSize', 'wlTitleSpacing', 'wlTitleLineHeight',
    'wlTitlePosX', 'wlTitlePosY', 'wlTitleColor', 'wlTitleShadowColor', 'wlTitleShadowBlur',
    'wlTitleShadowX', 'wlTitleShadowY', 'wlTitleStrokeColor', 'wlTitleStrokeWidth',
    'wlSub', 'wlSubFont', 'wlSubAlign', 'wlSubSize', 'wlSubSpacing', 'wlSubLineHeight',
    'wlSubPosX', 'wlSubPosY', 'wlSubColor', 'wlSubShadowColor', 'wlSubShadowBlur',
    'wlSubShadowX', 'wlSubShadowY', 'wlSubStrokeColor', 'wlSubStrokeWidth',
    'wlBgColor1', 'wlBgColor2', 'wlBgAngle', 'wlBgFit', 'wlBgDim', 'wlDecor'
  ]) {
    if ($(id)) $(id).oninput = renderWelcomeCanvas;
  }
  $('wlBgType').onchange = () => {
    if ($('wlBgType').value === 'image') { populateWlBgImages(); loadWlBgImage(); }
    else renderWelcomeCanvas();
  };
  $('wlBgImage').onchange = loadWlBgImage;
  for (const pillsId of ['wlTitlePills', 'wlSubPills']) {
    $(pillsId).onclick = (e) => {
      const btn = e.target.closest('button[data-wstyle]');
      if (!btn) return;
      wlState[btn.dataset.wstyle] = !wlState[btn.dataset.wstyle];
      renderWelcomeCanvas();
    };
  }
  $('wlPresets').onclick = (e) => {
    const btn = e.target.closest('button[data-preset]');
    const p = btn && WL_PRESETS[btn.dataset.preset];
    if (!p) return;
    $('wlBgType').value = p.bgType;
    $('wlBgColor1').value = p.bgColor1;
    $('wlBgColor2').value = p.bgColor2;
    $('wlBgAngle').value = String(p.bgAngle ?? 135);
    $('wlDecor').value = p.decor || 'none';
    $('wlTitleColor').value = p.titleColor;
    $('wlSubColor').value = p.subColor;
    wlState.titleBold = !!p.titleBold; wlState.titleShadow = !!p.titleShadow; wlState.titleStroke = !!p.titleStroke;
    wlState.subShadow = !!p.subShadow; wlState.subStroke = !!p.subStroke;
    renderWelcomeCanvas();
  };

  // --- NDI LAN Auto-Discovery & Source Binding ---
  let ndiPollTimer = null;
  let ndiData = { sdkAvailable: false, scanning: false, discovered: [], bindings: [] };
  function renderNdiModal() {
    const discEl = $('ndiDiscoveredList');
    if (!discEl) return;
    const disc = Array.isArray(ndiData.discovered) ? ndiData.discovered : [];
    $('ndiDiscCount').textContent = String(disc.length);
    const badge = $('ndiSdkBadge');
    const hint = $('ndiSdkHint');
    if (ndiData.sdkAvailable) {
      badge.textContent = 'NDI 解码就绪';
      setBadgeTone(badge, 'live');
      hint.hidden = true;
    } else {
      badge.textContent = ndiData.scanning ? 'mDNS 扫描中' : '发现就绪';
      setBadgeTone(badge, 'accent');
      hint.textContent = '局域网 NDI 源自动检索已启用；如需在盒子上解码输出 NDI 画面，请将 libndi.so (arm64-v8a) 放入工程重新打包。';
      hint.hidden = false;
    }

    discEl.replaceChildren();
    if (!disc.length) {
      const empty = node('p', '暂未检测到局域网 NDI 信号。请开启发流端（如 OBS / NDI Tools）后点“重新扫描”。');
      empty.className = 'jump-empty';
      discEl.append(empty);
    } else {
      for (const src of disc) {
        const row = node('div'); row.className = 'ndi-row';
        const info = node('div'); info.className = 'ndi-row-info';
        const nm = node('span', src.ndiName); nm.className = 'ndi-row-name ellipsis'; nm.title = src.ndiName;
        const meta = node('span', (src.host ? src.host + (src.port ? ':' + src.port : '') : '正在解析地址…') + ' · 在线');
        meta.className = 'ndi-row-meta';
        info.append(nm, meta);
        const isEditing = !!(ndiEditState && ndiEditState.mediaId);
        const addBtn = node('button', isEditing ? '选用此源' : '加入列表');
        addBtn.type = 'button'; addBtn.className = 'primary small';
        addBtn.disabled = !ndiData.sdkAvailable;
        addBtn.onclick = () => {
          if (ndiEditState && ndiEditState.mediaId) {
            $('ndiManualSource').value = src.ndiName || '';
            if (!$('ndiManualAlias').value.trim()) $('ndiManualAlias').value = src.ndiName || '';
            ndiEditState.host = src.host || '';
            ndiEditState.port = Number(src.port) || 0;
            notice('ndiMessage', '已填入源「' + src.ndiName + '」，点击“保存修改”生效');
          } else {
            addNdiToPlaylist(src.ndiName, src.ndiName, src.host || '', src.port || 0);
          }
        };
        const playBtn = node('button', '试播');
        playBtn.type = 'button'; playBtn.className = 'ghost small';
        playBtn.disabled = !ndiData.sdkAvailable;
        playBtn.onclick = () => playNdiSource(src.ndiName, src.host || '', src.port || 0);
        const stopBtn = node('button', '停止');
        stopBtn.type = 'button'; stopBtn.className = 'ghost small';
        stopBtn.onclick = () => stopNdiPreview();
        row.append(info, addBtn, playBtn, stopBtn);
        discEl.append(row);
      }
    }
  }
  async function loadNdi(quiet = true) {
    if (model.signedIn !== true) return;
    try {
      const { value } = await request('/ndi');
      if (value) { ndiData = value; renderNdiModal(); }
    } catch (e) {
      if (!quiet) fail('ndiMessage', e, '未能读取 NDI 状态');
    }
  }
  async function bindNdiSource(ndiName, name, host, port) {
    try {
      const { value } = await request('/ndi/bindings', 'POST', { ndiName, name, host, port });
      if (value) { ndiData = value; renderNdiModal(); }
      notice('ndiMessage', '已绑定 ' + (name || ndiName));
    } catch (e) {
      fail('ndiMessage', e, '绑定 NDI 失败');
    }
  }
  async function addNdiToPlaylist(ndiName, name, host, port) {
    try {
      const label = name || ndiName || ('NDI ' + host);
      const { value: created } = await request('/ndi/to-library', 'POST', { ndiName, name: label, host, port });
      if (!created || !created.id) throw new Error('未能创建 NDI 素材');
      const entryId = 'ndi_' + Date.now().toString(36) + '_' + Math.random().toString(36).slice(2, 6);
      if (model.draft && Array.isArray(model.draft.items) && model.dirty) {
        model.draft.items.push({ entryId, mediaId: created.id, name: created.name || label, mediaKind: 'ndi' });
        change();
        await media();
        notice('ndiMessage', '已将「' + (created.name || label) + '」加入右侧草稿列表，请点击“保存列表”。');
        return;
      }
      const { value: pl, etag } = await request('/playlist');
      const items = Array.isArray(pl?.items) ? pl.items.map(({ entryId: eid, mediaId }) => ({ entryId: eid, mediaId })) : [];
      items.push({ entryId, mediaId: created.id });
      const { value: saved, etag: nextEtag } = await request('/playlist', 'PUT', { items }, etag ? { 'If-Match': etag } : {});
      if (model.draft && saved && Array.isArray(saved.items)) {
        model.etag = nextEtag || etag;
        model.draft = { items: saved.items.map(({ entryId: eid, mediaId, name: nm, mediaKind }) => ({ entryId: eid, mediaId, name: nm, mediaKind })) };
        model.dirty = false;
        renderDraft();
      }
      triggerAutoClusterSync('welcome', false);
      await Promise.all([media(), controlPlaylist()]);
      notice('ndiMessage', '已将「' + (created.name || label) + '」加入素材库和播放列表，可直接与视频、图片一起切换！');
    } catch (e) {
      fail('ndiMessage', e, '加入播放列表失败');
    }
  }
  async function stopNdiPreview() {
    try {
      await request('/playback', 'POST', { action: 'stop' });
      notice('ndiMessage', '已停止当前播放');
      void state();
    } catch (e) {
      fail('ndiMessage', e, '停止播放失败');
    }
  }
  async function playNdiSource(ndiName, host, port) {
    try {
      await request('/ndi/play', 'POST', { ndiName, host, port });
      notice('ndiMessage', '已切换至 NDI 实时信号：' + ndiName);
      void state();
    } catch (e) {
      fail('ndiMessage', e, '播放 NDI 失败');
    }
  }
  async function unbindNdiSource(id) {
    try {
      const { value } = await request('/ndi/bindings/' + encodeURIComponent(id), 'DELETE');
      if (value) { ndiData = value; renderNdiModal(); }
      notice('ndiMessage', '已解绑');
    } catch (e) {
      fail('ndiMessage', e, '解绑失败');
    }
  }
  let ndiEditState = { mediaId: null, host: '', port: 0 };
  async function openNdiModal(editMediaId = null) {
    if (model.signedIn !== true) return;
    ndiEditState = { mediaId: (typeof editMediaId === 'string' && editMediaId) ? editMediaId : null, host: '', port: 0 };
    notice('ndiMessage', '');
    const titleEl = $('ndiModalTitle');
    const submitBtn = $('ndiManualForm')?.querySelector('button[type="submit"]');
    if (ndiEditState.mediaId) {
      if (titleEl) titleEl.textContent = '编辑 NDI 信号';
      if (submitBtn) submitBtn.textContent = '保存修改';
      $('ndiManualSource').value = '';
      $('ndiManualAlias').value = '';
      $('ndiModal').hidden = false;
      notice('ndiMessage', '正在读取…');
      try {
        const { value } = await request('/ndi/media/' + encodeURIComponent(ndiEditState.mediaId));
        if (value) {
          $('ndiManualSource').value = value.ndiName || '';
          $('ndiManualAlias').value = value.name || '';
          ndiEditState.host = value.host || '';
          ndiEditState.port = Number(value.port) || 0;
        }
        notice('ndiMessage', '');
      } catch (e) { fail('ndiMessage', e, '未能读取 NDI 信息'); }
    } else {
      if (titleEl) titleEl.textContent = 'NDI 局域网信号';
      if (submitBtn) submitBtn.textContent = '加入列表';
      $('ndiManualSource').value = '';
      $('ndiManualAlias').value = '';
      $('ndiModal').hidden = false;
    }
    void loadNdi(false);
    if (ndiPollTimer) clearInterval(ndiPollTimer);
    ndiPollTimer = setInterval(() => { if (!$('ndiModal').hidden) void loadNdi(true); }, 2000);
  }
  function closeNdiModal() {
    ndiEditState = { mediaId: null, host: '', port: 0 };
    $('ndiModal').hidden = true;
    if (ndiPollTimer) { clearInterval(ndiPollTimer); ndiPollTimer = null; }
  }
  $('openNdiModal').onclick = () => void openNdiModal(null);
  $('closeNdiModal').onclick = closeNdiModal;
  $('ndiDoneBtn').onclick = closeNdiModal;
  $('ndiModal').onclick = (e) => { if (e.target === $('ndiModal')) closeNdiModal(); };
  $('ndiScanBtn').onclick = async () => {
    notice('ndiMessage', '正在扫描局域网 NDI 源…');
    try {
      const { value } = await request('/ndi/scan', 'POST');
      if (value) { ndiData = value; renderNdiModal(); }
      setTimeout(() => void loadNdi(true), 1200);
    } catch (e) { fail('ndiMessage', e, '扫描失败'); }
  };
  $('ndiManualForm').onsubmit = async (e) => {
    e.preventDefault();
    const src = $('ndiManualSource').value.trim();
    const alias = $('ndiManualAlias').value.trim();
    if (!src) return;
    if (ndiEditState.mediaId) {
      try {
        await request('/ndi/media/' + encodeURIComponent(ndiEditState.mediaId), 'PUT', {
          ndiName: src,
          name: alias || src,
          host: ndiEditState.host,
          port: ndiEditState.port
        });
        triggerAutoClusterSync('ndi', false, 'mediaMessage');
        await Promise.all([media(), controlPlaylist()]);
        if (model.draft) renderDraft();
        closeNdiModal();
      } catch (err) {
        fail('ndiMessage', err, '保存 NDI 失败');
      }
      return;
    }
    await addNdiToPlaylist(src, alias || src, '', 0);
    $('ndiManualSource').value = '';
    $('ndiManualAlias').value = '';
  };

  // --- Mobile Screen Cast (Apple AirPlay + Android Miracast + DLNA) ---
  let castData = null;
  function renderCastModal() {
    if (!castData) return;
    if (document.activeElement !== $('castDeviceName')) {
      $('castDeviceName').value = castData.deviceName || '智播系统';
    }
    $('castAirplayToggle').checked = !!castData.airplayEnabled;
    $('castAirplayToggle').disabled = !castData.airplayAvailable;
    const apBadge = $('castAirplayBadge');
    if (!castData.airplayAvailable) {
      apBadge.textContent = '不可用'; setBadgeTone(apBadge, 'danger');
    } else if (castData.airplayMirroring) {
      apBadge.textContent = '镜像投屏中'; setBadgeTone(apBadge, 'live');
    } else if (castData.airplayRunning) {
      apBadge.textContent = '已就绪'; setBadgeTone(apBadge, 'live');
    } else {
      apBadge.textContent = '已关闭'; setBadgeTone(apBadge, '');
    }
    $('castDlnaToggle').checked = !!castData.dlnaEnabled;
    const dlBadge = $('castDlnaBadge');
    dlBadge.textContent = castData.dlnaRunning ? '已就绪' : '已关闭';
    setBadgeTone(dlBadge, castData.dlnaRunning ? 'live' : '');
    $('castMiracastToggle').checked = !!castData.miracastEnabled;
    $('castMiracastToggle').disabled = !castData.miracastAvailable;
    const mBadge = $('castMiracastBadge');
    if (!castData.miracastAvailable) {
      mBadge.textContent = '不可用'; setBadgeTone(mBadge, 'danger');
    } else if (castData.miracastMirroring) {
      mBadge.textContent = '镜像投屏中'; setBadgeTone(mBadge, 'live');
    } else if (castData.miracastRunning) {
      mBadge.textContent = '已就绪'; setBadgeTone(mBadge, 'live');
    } else {
      mBadge.textContent = '已关闭'; setBadgeTone(mBadge, '');
    }
  }
  async function loadCast(quiet = true) {
    if (model.signedIn !== true) return;
    try {
      const { value } = await request('/cast');
      if (value) { castData = value; renderCastModal(); }
    } catch (e) { if (!quiet) fail('castMessage', e, '读取投屏状态失败'); }
  }
  async function saveCastConfig(patch) {
    try {
      const { value } = await request('/cast/config', 'POST', patch);
      if (value) { castData = value; renderCastModal(); }
      notice('castMessage', '投屏设置已生效');
    } catch (e) { fail('castMessage', e, '保存投屏设置失败'); }
  }
  function openCastModal() {
    if (model.signedIn !== true) return;
    notice('castMessage', '');
    $('castModal').hidden = false;
    void loadCast(false);
  }
  function closeCastModal() { $('castModal').hidden = true; }
  $('openCastModal').onclick = openCastModal;
  $('closeCastModal').onclick = closeCastModal;
  $('castDoneBtn').onclick = closeCastModal;
  $('castModal').onclick = (e) => { if (e.target === $('castModal')) closeCastModal(); };
  $('castNameForm').onsubmit = async (e) => {
    e.preventDefault();
    const name = $('castDeviceName').value.trim();
    if (name) await saveCastConfig({ deviceName: name });
  };
  $('castAirplayToggle').onchange = () => saveCastConfig({ airplayEnabled: $('castAirplayToggle').checked });
  $('castMiracastToggle').onchange = () => saveCastConfig({ miracastEnabled: $('castMiracastToggle').checked });
  $('castDlnaToggle').onchange = () => saveCastConfig({ dlnaEnabled: $('castDlnaToggle').checked });

  function renderClusterDevices(data) {
    const listEl = $('clusterDeviceList');
    const devices = (data && Array.isArray(data.devices)) ? data.devices : [];
    $('clusterCountBadge').textContent = devices.length + ' 台';
    listEl.textContent = '';
    if (!devices.length) {
      const empty = document.createElement('p');
      empty.className = 'muted small-note';
      empty.textContent = '暂未发现局域网内的智播设备，请点击「重新扫描」。';
      listEl.appendChild(empty);
      return;
    }
    devices.forEach((d) => {
      const card = document.createElement('div');
      card.className = 'cast-card';
      const head = document.createElement('div');
      head.className = 'cast-card-head';
      const left = document.createElement('div');
      const strong = document.createElement('strong');
      strong.textContent = d.name || '智播系统';
      left.appendChild(strong);
      const tag = document.createElement('span');
      tag.className = 'badge' + (d.self ? ' accent' : ' ok');
      tag.textContent = d.self ? '本机' : '在线';
      left.appendChild(tag);
      if (d.syncRole && d.syncRole !== 'standalone') {
        const sTag = document.createElement('span');
        sTag.className = 'badge';
        sTag.textContent = (d.syncRole === 'master' ? '主端' : '从端') + ' · 组#' + (d.syncGroup || 1);
        left.appendChild(sTag);
      }
      head.appendChild(left);
      if (!d.self && d.url) {
        const link = document.createElement('a');
        link.className = 'button ghost small';
        link.href = d.url;
        link.target = '_blank';
        link.rel = 'noopener noreferrer';
        link.textContent = '打开控台 →';
        head.appendChild(link);
      }
      card.appendChild(head);
      const meta = document.createElement('p');
      meta.className = 'muted small-note';
      const ips = Array.isArray(d.ips) && d.ips.length ? d.ips.join(' / ') : (d.ip || '未知 IP');
      const phaseMap = { PLAYING: '播放中', PAUSED: '已暂停', STOPPED: '已停止', IDLE: '空闲', PREPARING: '加载中', STARTING: '启动中' };
      meta.textContent = 'IP：' + ips + ' · 状态：' + (phaseMap[d.phase] || d.phase || '空闲');
      card.appendChild(meta);
      listEl.appendChild(card);
    });
  }
  async function loadCluster(scan) {
    try {
      if (scan) notice('clusterMessage', '正在广播扫描局域网设备…');
      const { value } = await request(scan ? '/cluster/scan' : '/cluster/devices', scan ? 'POST' : 'GET');
      if (value) renderClusterDevices(value);
      notice('clusterMessage', scan ? '搜索完成' : '');
    } catch (e) { fail('clusterMessage', e, '搜索局域网设备失败'); }
  }
  let netData = null;
  function renderNetworkAp(data) {
    netData = data || null;
    if (!netData) return;
    $('apToggle').checked = !!netData.apActive;
    const badge = $('apStatusBadge');
    badge.className = 'badge' + (netData.apActive ? ' ok' : '');
    badge.textContent = netData.apActive ? '已开启' : '未开启';
    $('apInfoText').textContent = '热点名称：' + netData.apSsid + ' · 密码：' + netData.apPassword
      + (netData.apActive && netData.apUrl ? (' · 管理地址：' + netData.apUrl) : '');
  }
  async function loadNetworkStatus() {
    try {
      const { value } = await request('/network/status');
      if (value) renderNetworkAp(value);
    } catch (_) { }
  }
  async function updateNetworkAp(patch) {
    try {
      notice('clusterMessage', '正在更新应急热点配置…');
      const { value } = await request('/network/ap', 'POST', patch);
      if (value) renderNetworkAp(value);
      notice('clusterMessage', '应急热点配置已更新');
    } catch (e) { fail('clusterMessage', e, '更新应急热点失败'); }
  }
  function openClusterModal() {
    if (model.signedIn !== true) return;
    notice('clusterMessage', '');
    $('clusterModal').hidden = false;
    void loadNetworkStatus();
    void loadCluster(true);
  }
  function closeClusterModal() { $('clusterModal').hidden = true; }
  $('openClusterModal').onclick = openClusterModal;
  $('closeClusterModal').onclick = closeClusterModal;
  $('clusterDoneBtn').onclick = closeClusterModal;
  $('clusterScanBtn').onclick = () => { void loadNetworkStatus(); void loadCluster(true); };
  $('apToggle').onchange = () => void updateNetworkAp({ enabled: $('apToggle').checked });
  $('clusterModal').onclick = (e) => { if (e.target === $('clusterModal')) closeClusterModal(); };

  let sysTimer = null;
  function renderSystemHealth(h) {
    if (!h) return;
    $('sysVersionBadge').textContent = '版本 ' + (h.versionCode ? ('v' + h.versionCode) : '1.0');
    $('sysTemp').textContent = typeof h.socTempC === 'number' ? (h.socTempC.toFixed(1) + ' °C') : '–';
    $('sysMem').textContent = typeof h.memUsedPercent === 'number' ? (h.memUsedPercent + '%') : '–';
    $('sysDisk').textContent = typeof h.storageUsedPercent === 'number' ? (h.storageUsedPercent + '%') : '–';
    const parts = [];
    if (h.ethIp) parts.push('有线 ' + h.ethIp);
    if (h.wifiIp) parts.push('无线 ' + (h.wifiSsid ? h.wifiSsid + ' ' : '') + h.wifiIp);
    $('sysNetLine').textContent = '网络地址：' + (parts.length ? parts.join(' / ') : '未连接');
  }
  async function loadSystemHealth() {
    try {
      const { value } = await request('/system/health');
      if (value) renderSystemHealth(value);
    } catch (e) { fail('systemMessage', e, '读取设备状态失败'); }
  }
  function openSystemModal() {
    if (model.signedIn !== true) return;
    notice('systemMessage', '');
    $('sysUpgradeProgress').hidden = true;
    $('sysBackupProgressWrap').hidden = true;
    $('systemModal').hidden = false;
    void loadSystemHealth();
    if (sysTimer) clearInterval(sysTimer);
    sysTimer = setInterval(() => { if (!$('systemModal').hidden) void loadSystemHealth(); }, 3000);
  }
  function closeSystemModal() {
    $('systemModal').hidden = true;
    if (sysTimer) { clearInterval(sysTimer); sysTimer = null; }
  }
  $('openSystemModal').onclick = openSystemModal;
  $('closeSystemModal').onclick = closeSystemModal;
  $('systemDoneBtn').onclick = closeSystemModal;
  $('sysRefreshBtn').onclick = () => void loadSystemHealth();
  $('systemModal').onclick = (e) => { if (e.target === $('systemModal')) closeSystemModal(); };
  $('sysRebootBtn').onclick = async () => {
    if (!(await uiConfirm('确认要立即重启设备吗？重启约需 30 秒。', {title: '重启设备', confirmText: '立即重启', danger: true}))) return;
    try {
      const { value } = await request('/system/reboot', 'POST', {});
      notice('systemMessage', (value && value.message) || '正在重启设备…');
    } catch (e) { fail('systemMessage', e, '重启失败'); }
  };
  async function forceReloadAllAfterDataChange() {
    model.draft = null;
    model.dirty = false;
    model.conflict = false;
    model.controlRevision = -1;
    model.settings = null;
    try {
      await state();
      await Promise.all([media(), storage(), loadSettings(true), loadSync(true), loadScreenRotation(), loadSystemHealth()]);
      await loadDraft(true, true);
      revealMediaAlias();
    } catch (_) { }
  }
  $('sysResetBtn').onclick = async () => {
    if (!(await uiConfirm('警告：重置设备将清空所有素材库、播放列表和全部配置，并自动重启设备，且无法撤销！\n\n确认继续重置吗？', {title: '重置设备', confirmText: '确认重置', danger: true}))) return;
    try {
      notice('systemMessage', '正在重置设备…');
      const { value } = await request('/system/reset', 'POST', {});
      notice('systemMessage', (value && value.message) || '设备已重置，正在重启…');
      if (value && value.rebooting) {
        setTimeout(() => window.location.reload(), 32000);
      } else {
        await forceReloadAllAfterDataChange();
      }
    } catch (e) { fail('systemMessage', e, '重置失败'); }
  };
  function downloadBackupWithProgress(endpoint, filename, label) {
    const wrap = $('sysBackupProgressWrap');
    const txt = $('sysBackupProgressText');
    const prog = $('sysRestoreProgress');
    prog.value = 0;
    txt.textContent = '正在准备' + label + '…';
    wrap.hidden = false;
    $('sysExportBasicBtn').disabled = true;
    $('sysExportFullBtn').disabled = true;
    notice('systemMessage', '');
    const xhr = new XMLHttpRequest();
    xhr.open('GET', api + endpoint);
    xhr.withCredentials = true;
    xhr.responseType = 'blob';
    xhr.onprogress = (ev) => {
      const total = (ev.lengthComputable && ev.total > 0)
        ? ev.total
        : Number(xhr.getResponseHeader('X-Estimated-Bytes') || 0);
      const mb = (ev.loaded / (1024 * 1024)).toFixed(1);
      if (total > 0) {
        const pct = Math.min(99, Math.round((ev.loaded * 100) / total));
        const totalMb = (total / (1024 * 1024)).toFixed(1);
        prog.value = pct;
        txt.textContent = '正在下载' + label + '：' + pct + '%（' + mb + ' / ' + totalMb + ' MB）';
      } else {
        txt.textContent = '正在打包下载' + label + '（已接收 ' + mb + ' MB）…';
      }
    };
    xhr.onload = () => {
      $('sysExportBasicBtn').disabled = false;
      $('sysExportFullBtn').disabled = false;
      if (xhr.status >= 200 && xhr.status < 300 && xhr.response) {
        prog.value = 100;
        const blobUrl = URL.createObjectURL(xhr.response);
        const a = document.createElement('a');
        a.href = blobUrl;
        a.download = filename;
        document.body.appendChild(a);
        a.click();
        a.remove();
        setTimeout(() => URL.revokeObjectURL(blobUrl), 30000);
        const sizeStr = xhr.response.size >= 1048576
          ? ((xhr.response.size / 1048576).toFixed(2) + ' MB')
          : (Math.max(1, Math.round(xhr.response.size / 1024)) + ' KB');
        txt.textContent = label + '已完成（' + sizeStr + '）';
      } else {
        wrap.hidden = true;
        notice('systemMessage', label + '失败 (HTTP ' + xhr.status + ')');
      }
    };
    xhr.onerror = () => {
      $('sysExportBasicBtn').disabled = false;
      $('sysExportFullBtn').disabled = false;
      wrap.hidden = true;
      notice('systemMessage', label + '中断，请检查网络连接');
    };
    xhr.send();
  }
  $('sysExportBasicBtn').onclick = () => {
    downloadBackupWithProgress('/system/config/export', 'zhibo-basic-backup-' + new Date().toISOString().slice(0, 10) + '.json', '基础备份');
  };
  $('sysExportFullBtn').onclick = () => {
    downloadBackupWithProgress('/system/backup/full', 'zhibo-full-backup-' + new Date().toISOString().slice(0, 10) + '.zip', '全量备份');
  };
  let selectedApkFile = null;
  function setApkSelection(file) {
    selectedApkFile = file || null;
    $('sysApkSelectedNote').textContent = selectedApkFile
      ? (selectedApkFile.name + ' (' + (selectedApkFile.size / (1024 * 1024)).toFixed(1) + ' MB)')
      : '';
  }
  $('sysApkInput').onchange = () => setApkSelection($('sysApkInput').files && $('sysApkInput').files[0]);
  const apkDrop = $('sysApkDropzone');
  apkDrop.ondragover = (e) => { e.preventDefault(); apkDrop.classList.add('over'); };
  apkDrop.ondragleave = () => apkDrop.classList.remove('over');
  apkDrop.ondrop = (e) => {
    e.preventDefault();
    apkDrop.classList.remove('over');
    const f = e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files[0];
    if (f) setApkSelection(f);
  };
  $('sysImportConfigBtn').onclick = () => { $('sysImportConfigInput').value = ''; $('sysImportConfigInput').click(); };
  $('sysImportConfigInput').onchange = async () => {
    const file = $('sysImportConfigInput').files && $('sysImportConfigInput').files[0];
    if (!file) return;
    const isZip = file.name.toLowerCase().endsWith('.zip');
    const tip = isZip
      ? ('确认恢复全量备份「' + file.name + '」？将覆盖当前素材库、播放列表与全部设置。')
      : ('确认恢复基础备份「' + file.name + '」？将覆盖当前设备设置。');
    if (!(await uiConfirm(tip, {title: '恢复备份', confirmText: '确认恢复', danger: true}))) return;
    const wrap = $('sysBackupProgressWrap');
    const txt = $('sysBackupProgressText');
    const prog = $('sysRestoreProgress');
    prog.value = 0; wrap.hidden = false;
    $('sysImportConfigBtn').disabled = true;
    txt.textContent = isZip ? '正在上传并恢复全量备份…' : '正在恢复基础备份…';
    const xhr = new XMLHttpRequest();
    xhr.open('POST', api + '/system/restore');
    xhr.withCredentials = true;
    xhr.setRequestHeader('Content-Type', isZip ? 'application/zip' : 'application/json');
    xhr.upload.onprogress = (ev) => {
      if (ev.lengthComputable) {
        const pct = Math.round((ev.loaded * 100) / ev.total);
        prog.value = pct;
        txt.textContent = '正在上传备份文件：' + pct + '%';
      }
    };
    xhr.onload = () => {
      $('sysImportConfigBtn').disabled = false;
      try {
        const body = JSON.parse(xhr.responseText || '{}');
        if (xhr.status >= 200 && xhr.status < 300) {
          prog.value = 100;
          txt.textContent = body.message || '恢复成功，设备正在重启…';
          if (body.rebooting) {
            setTimeout(() => window.location.reload(), 32000);
          } else {
            void forceReloadAllAfterDataChange();
          }
        } else {
          wrap.hidden = true;
          notice('systemMessage', body.message || ('恢复失败 (HTTP ' + xhr.status + ')'));
        }
      } catch (_) {
        txt.textContent = xhr.status >= 200 && xhr.status < 300 ? '恢复成功' : '恢复失败';
      }
    };
    xhr.onerror = () => {
      $('sysImportConfigBtn').disabled = false;
      wrap.hidden = true;
      notice('systemMessage', '上传中断，请检查网络连接');
    };
    xhr.send(file);
  };
  $('sysUpgradeBtn').onclick = async () => {
    const file = selectedApkFile || ($('sysApkInput').files && $('sysApkInput').files[0]);
    if (!file) { notice('systemMessage', '请先选择升级包文件'); return; }
    if (!(await uiConfirm('确认使用「' + file.name + '」升级系统？升级完成后将自动重新启动。', {title: '系统升级', confirmText: '开始升级'}))) return;
    const prog = $('sysUpgradeProgress');
    prog.value = 0; prog.hidden = false;
    $('sysUpgradeBtn').disabled = true;
    notice('systemMessage', '正在上传安装包…');
    const xhr = new XMLHttpRequest();
    xhr.open('POST', api + '/system/upgrade');
    xhr.withCredentials = true;
    xhr.setRequestHeader('Content-Type', 'application/vnd.android.package-archive');
    xhr.upload.onprogress = (ev) => {
      if (ev.lengthComputable) {
        const pct = Math.round((ev.loaded * 100) / ev.total);
        prog.value = pct;
        notice('systemMessage', '正在上传安装包 ' + pct + '%…');
      }
    };
    xhr.onload = () => {
      $('sysUpgradeBtn').disabled = false;
      try {
        const body = JSON.parse(xhr.responseText || '{}');
        if (xhr.status >= 200 && xhr.status < 300) {
          prog.value = 100;
          notice('systemMessage', body.message || '安装包已上传，设备正在升级重启…');
        } else {
          notice('systemMessage', body.message || ('升级失败 (HTTP ' + xhr.status + ')'));
        }
      } catch (_) {
        notice('systemMessage', xhr.status >= 200 && xhr.status < 300 ? '安装包已上传，设备正在升级…' : '升级失败');
      }
    };
    xhr.onerror = () => {
      $('sysUpgradeBtn').disabled = false;
      notice('systemMessage', '上传中断，请检查网络连接');
    };
    xhr.send(file);
  };

  // ================= PROJECTION BLENDING EDITOR =================
  let projCfg = null;
  let projSelectedIdx = 0;
  let projDraggingIdx = -1;
  let projSaveTimer = null;
  let projPendingPatch = null;
  let projScalableFile = null;
  let projActiveHost = 'local';
  let projClusterNodes = [{ host: 'local', isLocal: true, name: '本机', syncRole: 'standalone', groupId: 1 }];
  let projGroupGridOn = false;
  let projMoveMode = 'single'; // 'single' | 'row' | 'col' | 'all'
  const projSavedSnapshots = new Map(); // host -> deep copy of last saved baseline
  const projSlotSelections = new Map(); // host -> "col,row" persisted across refreshes

  function setProjMoveMode(mode) {
    projMoveMode = mode;
    if ($('projMoveModeSeg')) {
      Array.from($('projMoveModeSeg').querySelectorAll('button')).forEach(b => {
        b.classList.toggle('active', b.dataset.movemode === mode);
      });
    }
    renderProjCanvas();
  }

  function projAffectedIndices(idx, gc, gr) {
    if (projMoveMode === 'all') {
      const all = [];
      for (let i = 0; i < gc * gr; i++) all.push(i);
      return all;
    }
    const r = Math.floor(idx / gc), c = idx % gc;
    if (projMoveMode === 'row') {
      const row = [];
      for (let i = 0; i < gc; i++) row.push(r * gc + i);
      return row;
    }
    if (projMoveMode === 'col') {
      const col = [];
      for (let j = 0; j < gr; j++) col.push(j * gc + c);
      return col;
    }
    return [idx];
  }

  function syncSelectedPointToBox() {
    if (!projCfg || !projCfg.testPattern) return;
    projCfg.selectedPoint = projSelectedIdx;
    queueProjPatch({ selectedPoint: projSelectedIdx }, false);
  }

  function projHostQuery() {
    return projActiveHost && projActiveHost !== 'local' ? ('?host=' + encodeURIComponent(projActiveHost)) : '';
  }

  function projRoleLabel(role) {
    if (role === 'master') return '主端';
    if (role === 'slave') return '从端';
    return '独立';
  }

  let projActiveTab = 'grid';
  const projSeamValuesX = [];
  const projSeamValuesY = [];
  const projSlotRotations = new Map();
  let projOverlapUnit = 'percent'; // 'percent' | 'px' (click any seam value pill to toggle)

  function toggleProjOverlapUnit() {
    const [baseOutW, baseOutH] = projPhysicalBaseRes();
    const rot = Number($('projGrpRotation')?.value ?? (projCfg ? (projCfg.screenRotation || 0) : 0)) || 0;
    const outW = (rot === 90 || rot === 270) ? baseOutH : baseOutW;
    const outH = (rot === 90 || rot === 270) ? baseOutW : baseOutH;
    const nextUnit = projOverlapUnit === 'px' ? 'percent' : 'px';
    for (let i = 0; i < projSeamValuesX.length; i++) {
      const v = Number(projSeamValuesX[i]) || 0;
      projSeamValuesX[i] = nextUnit === 'px'
        ? Math.round(outW * Math.min(45, v) / 100)
        : Math.round((v * 100 / Math.max(1, outW)) * 2) / 2;
    }
    for (let i = 0; i < projSeamValuesY.length; i++) {
      const v = Number(projSeamValuesY[i]) || 0;
      projSeamValuesY[i] = nextUnit === 'px'
        ? Math.round(outH * Math.min(45, v) / 100)
        : Math.round((v * 100 / Math.max(1, outH)) * 2) / 2;
    }
    projOverlapUnit = nextUnit;
    renderProjSeamInputs();
    renderProjGroupAssign();
    renderProjCanvas();
  }

  function renderProjSeamInputs() {
    const box = $('projSeamOverlapsBox');
    if (!box) return;
    const unit = projOverlapUnit;
    const cols = Math.max(1, Math.min(8, Number($('projGrpCols')?.value) || 2));
    const rows = Math.max(1, Math.min(8, Number($('projGrpRows')?.value) || 1));
    box.hidden = (cols <= 1 && rows <= 1);
    box.innerHTML = '';
    if (box.hidden) return;

    const [baseOutW, baseOutH] = projPhysicalBaseRes();
    const rot = Number($('projGrpRotation')?.value ?? (projCfg ? (projCfg.screenRotation || 0) : 0)) || 0;
    const outW = (rot === 90 || rot === 270) ? baseOutH : baseOutW;
    const outH = (rot === 90 || rot === 270) ? baseOutW : baseOutH;
    const totalSeams = Math.max(0, cols - 1) + Math.max(0, rows - 1);

    // Quick unified slider when there are > 2 seams (e.g. 4x4, 8x8)
    if (totalSeams > 2) {
      const bulkRow = document.createElement('div');
      bulkRow.className = 'proj-seam-row is-bulk';
      const head = document.createElement('div');
      head.className = 'proj-seam-head';
      const lbl = document.createElement('span');
      lbl.textContent = `统一全部 ${totalSeams} 条接缝`;
      const stat = document.createElement('button');
      stat.type = 'button';
      stat.className = 'proj-unit-btn';
      stat.title = '点击切换 像素(px) / 百分比(%)';
      stat.onclick = toggleProjOverlapUnit;
      const refDim = cols > 1 ? outW : outH;
      const maxVal = unit === 'px' ? Math.round(refDim * 0.45) : 45;
      const initVal = unit === 'px'
        ? Math.min(maxVal, Number(projSeamValuesX[0] ?? projSeamValuesY[0] ?? Math.round(refDim * 0.15)))
        : Math.min(45, Number(projSeamValuesX[0] ?? projSeamValuesY[0] ?? 15));
      stat.textContent = unit === 'px' ? `${Math.round(initVal)}px ⇄` : `${initVal}% ⇄`;
      head.append(lbl, stat);
      const inputs = document.createElement('div');
      inputs.className = 'proj-seam-inputs';
      const rng = document.createElement('input');
      rng.type = 'range'; rng.min = '0'; rng.max = String(maxVal); rng.step = unit === 'px' ? '2' : '0.5';
      rng.value = String(initVal);
      const num = document.createElement('input');
      num.type = 'number'; num.min = '0'; num.max = String(maxVal); num.step = unit === 'px' ? '1' : '0.5';
      num.value = String(initVal);
      const applyAll = (v) => {
        const clamped = Math.max(0, Math.min(maxVal, Number(v) || 0));
        rng.value = String(clamped);
        num.value = String(clamped);
        stat.textContent = unit === 'px' ? `${Math.round(clamped)}px ⇄` : `${clamped}% ⇄`;
        for (let s = 0; s < cols - 1; s++) projSeamValuesX[s] = clamped;
        for (let s = 0; s < rows - 1; s++) projSeamValuesY[s] = clamped;
        box.querySelectorAll('.proj-seam-row[data-seam-axis]').forEach((rEl) => {
          const rRng = rEl.querySelector('input[type="range"]');
          const rNum = rEl.querySelector('input[type="number"]');
          const rStat = rEl.querySelector('.proj-unit-btn');
          const dim = rEl.dataset.seamAxis === 'x' ? outW : outH;
          const cap = unit === 'px' ? Math.round(dim * 0.45) : 45;
          const val = Math.min(cap, clamped);
          if (rRng) rRng.value = String(val);
          if (rNum) rNum.value = String(val);
          if (rStat) {
            const px = unit === 'px' ? Math.round(val) : Math.round(dim * val / 100);
            const pct = dim > 0 ? ((px / dim) * 100).toFixed(1) : '0.0';
            rStat.textContent = unit === 'px' ? `${px}px (${pct}%)` : `${pct}% (${px}px)`;
          }
        });
        renderProjGroupAssign();
        renderProjCanvas();
      };
      rng.oninput = () => applyAll(rng.value);
      num.oninput = () => applyAll(num.value);
      inputs.append(rng, num);
      bulkRow.append(head, inputs);
      box.appendChild(bulkRow);
    }

    const buildSeamRow = (axis, s, label, arr, baseDim, defPct, defPx) => {
      const maxVal = unit === 'px' ? Math.round(baseDim * 0.45) : 45;
      if (arr[s] === undefined) arr[s] = unit === 'px' ? defPx : defPct;
      const curVal = Math.max(0, Math.min(maxVal, Number(arr[s]) || 0));
      arr[s] = curVal;

      const row = document.createElement('div');
      row.className = 'proj-seam-row';
      row.dataset.seamAxis = axis;
      row.dataset.seamIndex = String(s);
      row.onmouseenter = () => { projActiveSeam = { axis, index: s }; renderProjCanvas(); };
      row.onmouseleave = () => { if (projActiveSeam && projActiveSeam.axis === axis && projActiveSeam.index === s) { projActiveSeam = null; renderProjCanvas(); } };
      const head = document.createElement('div');
      head.className = 'proj-seam-head';
      const lbl = document.createElement('span');
      lbl.textContent = label;
      const stat = document.createElement('button');
      stat.type = 'button';
      stat.className = 'proj-unit-btn';
      stat.title = '点击切换 像素(px) / 百分比(%)';
      stat.onclick = toggleProjOverlapUnit;
      const fmtStat = (v) => {
        const px = unit === 'px' ? Math.round(v) : Math.round(baseDim * v / 100);
        const pct = baseDim > 0 ? ((px / baseDim) * 100).toFixed(1) : '0.0';
        return unit === 'px' ? `${px}px (${pct}%)` : `${pct}% (${px}px)`;
      };
      stat.textContent = fmtStat(curVal);
      head.append(lbl, stat);

      const inputs = document.createElement('div');
      inputs.className = 'proj-seam-inputs';
      const rng = document.createElement('input');
      rng.type = 'range'; rng.min = '0'; rng.max = String(maxVal); rng.step = unit === 'px' ? '2' : '0.5';
      rng.value = String(curVal);
      const num = document.createElement('input');
      num.type = 'number'; num.min = '0'; num.max = String(maxVal); num.step = unit === 'px' ? '1' : '0.5';
      num.value = String(curVal);

      const onVal = (v) => {
        const clamped = Math.max(0, Math.min(maxVal, Number(v) || 0));
        arr[s] = clamped;
        rng.value = String(clamped);
        num.value = String(clamped);
        stat.textContent = fmtStat(clamped);
        projActiveSeam = { axis, index: s };
        renderProjGroupAssign();
        renderProjCanvas();
      };
      rng.oninput = () => onVal(rng.value);
      num.oninput = () => onVal(num.value);

      inputs.append(rng, num);
      row.append(head, inputs);
      box.appendChild(row);
    };

    for (let s = 0; s < cols - 1; s++) {
      buildSeamRow('x', s, `横向接缝 列${s + 1} ↔ 列${s + 2}`, projSeamValuesX, outW, 15, Math.round(outW * 0.15));
    }
    for (let s = 0; s < rows - 1; s++) {
      buildSeamRow('y', s, `纵向接缝 行${s + 1} ↕ 行${s + 2}`, projSeamValuesY, outH, 15, Math.round(outH * 0.15));
    }
  }

  function updateProjFinalResPreview() {
    const [baseOutW, baseOutH] = projPhysicalBaseRes();
    const cols = Math.max(1, Math.min(8, Number($('projGrpCols')?.value) || 2));
    const rows = Math.max(1, Math.min(8, Number($('projGrpRows')?.value) || 1));
    const unit = projOverlapUnit;
    const screenRotation = Number($('projGrpRotation')?.value ?? (projCfg ? (projCfg.screenRotation || 0) : 0)) || 0;
    const effW = (screenRotation === 90 || screenRotation === 270) ? baseOutH : baseOutW;
    const effH = (screenRotation === 90 || screenRotation === 270) ? baseOutW : baseOutH;

    const colW = new Array(cols).fill(effW);
    const rowH = new Array(rows).fill(effH);

    const seamPxX = [];
    for (let s = 0; s < cols - 1; s++) {
      const minW = Math.min(colW[s], colW[s + 1]);
      const raw = projSeamValuesX[s] !== undefined ? projSeamValuesX[s] : (unit === 'px' ? Math.round(minW * 0.15) : 15);
      const px = unit === 'px' ? Math.round(raw) : Math.round(minW * Math.min(45, Math.max(0, raw)) / 100);
      seamPxX.push(Math.max(0, Math.min(Math.round(minW * 0.45), px)));
    }
    const seamPxY = [];
    for (let s = 0; s < rows - 1; s++) {
      const minH = Math.min(rowH[s], rowH[s + 1]);
      const raw = projSeamValuesY[s] !== undefined ? projSeamValuesY[s] : (unit === 'px' ? Math.round(minH * 0.15) : 15);
      const px = unit === 'px' ? Math.round(raw) : Math.round(minH * Math.min(45, Math.max(0, raw)) / 100);
      seamPxY.push(Math.max(0, Math.min(Math.round(minH * 0.45), px)));
    }
    const blendEnabled = seamPxX.some(v => v > 0) || seamPxY.some(v => v > 0);

    const colX = [0];
    for (let c = 1; c < cols; c++) colX[c] = colX[c - 1] + colW[c - 1] - seamPxX[c - 1];
    const totalW = colX[cols - 1] + colW[cols - 1];

    const rowY = [0];
    for (let r = 1; r < rows; r++) rowY[r] = rowY[r - 1] + rowH[r - 1] - seamPxY[r - 1];
    const totalH = rowY[rows - 1] + rowH[rows - 1];

    if ($('projFinalResVal')) $('projFinalResVal').textContent = `${totalW} × ${totalH}`;
    if ($('projFinalResSub')) {
      const parts = [blendEnabled ? '投影融合模式' : '无融合拼接模式', `统一 ${effW}×${effH} · ${screenRotation}°`];
      if (seamPxX.length) parts.push(`横向重叠 [${seamPxX.join(', ')}]px`);
      if (seamPxY.length) parts.push(`纵向重叠 [${seamPxY.join(', ')}]px`);
      $('projFinalResSub').textContent = parts.join(' · ');
    }
    return { outW: effW, outH: effH, cols, rows, colW, rowH, colX, rowY, seamPxX, seamPxY, totalW, totalH, blendEnabled, unit, screenRotation };
  }

  let autoClusterSyncTimer = null;
  let autoClusterSyncInFlight = false;
  let autoClusterSyncPendingGc = false;
  function triggerAutoClusterSync(reason, gcUnused, msgId) {
    if (model.signedIn !== true) return;
    const remoteCount = projClusterNodes.filter(n => !n.isLocal).length;
    if (remoteCount <= 0) return;
    if (gcUnused) autoClusterSyncPendingGc = true;
    if (autoClusterSyncTimer) clearTimeout(autoClusterSyncTimer);
    autoClusterSyncTimer = setTimeout(async () => {
      autoClusterSyncTimer = null;
      if (autoClusterSyncInFlight || model.signedIn !== true) return;
      autoClusterSyncInFlight = true;
      const doGc = autoClusterSyncPendingGc;
      autoClusterSyncPendingGc = false;
      try {
        const { value } = await request('/cluster/sync-all', 'POST', { gcUnused: doGc });
        if (value && (value.hostsAttempted || 0) > 0 && msgId && $(msgId)) {
          const delPart = (value.deletedFiles || 0) > 0 ? `，清理旧素材 ${value.deletedFiles} 个` : '';
          notice(msgId, `已自动同步至 ${value.hostsSucceeded}/${value.hostsAttempted} 台从机（新增 ${value.transferredFiles}，秒传 ${value.skippedFiles}${delPart}）`, value.hostsSucceeded < value.hostsAttempted);
        }
      } catch (_) {
      } finally {
        autoClusterSyncInFlight = false;
      }
    }, 1200);
  }

  function formatStorageGb(bytes) {
    const n = Number(bytes || 0);
    if (!n || n <= 0) return '';
    return (n / (1024 * 1024 * 1024)).toFixed(1) + 'G';
  }

  function renderProjClusterUi() {
    const tabs = $('projPeerTabs');
    if (tabs) {
      tabs.innerHTML = '';
      projClusterNodes.forEach((n) => {
        const b = document.createElement('button');
        b.type = 'button';
        b.className = 'proj-peer-tab' + (n.host === projActiveHost ? ' active' : '');
        const online = n.online !== false;
        const dot = online ? '● ' : '○ ';
        const tag = `组#${n.groupId || 1} ${projRoleLabel(n.syncRole)}`;
        const fpsStr = (online && n.fps > 0) ? ` · ${Number(n.fps).toFixed(0)}fps` : '';
        const freeStr = (online && n.freeStorageBytes > 0) ? ` · 余${formatStorageGb(n.freeStorageBytes)}` : '';
        const offStr = online ? '' : ' · 离线';
        const label = (n.isLocal ? '本机' : (n.name || n.host)) + `（${tag}${fpsStr}${freeStr}${offStr}）`;
        b.textContent = dot + label;
        if (!online) b.style.opacity = '0.6';
        b.onclick = () => {
          if (projActiveHost === n.host) return;
          projActiveHost = n.host;
          projSelectedIdx = 0;
          renderProjClusterUi();
          void loadProjection();
        };
        tabs.appendChild(b);
      });
    }
    const hasPeers = projClusterNodes.length > 1;
    if ($('projApplyRenderGroupBtn')) $('projApplyRenderGroupBtn').hidden = !hasPeers;
    if ($('projApplyColorGroupBtn')) $('projApplyColorGroupBtn').hidden = !hasPeers;
    renderProjGroupAssign();
  }

  function renderProjGroupAssign() {
    const { cols, rows, colW, colX } = updateProjFinalResPreview();
    const list = $('projGrpAssignList');
    if (!list) return;
    list.innerHTML = '';
    projClusterNodes.forEach((n, idx) => {
      const chip = document.createElement('div');
      chip.className = 'proj-assign-row';
      const title = document.createElement('span');
      const roleStr = `组#${n.groupId || 1}·${projRoleLabel(n.syncRole)}`;
      title.textContent = (n.isLocal ? '本机' : (n.name || n.host)) + ` (${roleStr})`;

      const controlsWrap = document.createElement('div');
      controlsWrap.style.cssText = 'display:flex;gap:6px;align-items:center;';

      const sel = document.createElement('select');
      sel.dataset.host = n.host;
      sel.dataset.role = 'slot';
      let savedVal = projSlotSelections.get(n.host);
      const fallbackIdx = Math.min(idx, rows * cols - 1);
      const fallbackVal = `${fallbackIdx % cols},${Math.floor(fallbackIdx / cols)}`;
      let matched = false;
      for (let r = 0; r < rows; r++) {
        for (let c = 0; c < cols; c++) {
          const ox = colX[c] || 0;
          const w = colW[c] || 1920;
          const opt = document.createElement('option');
          opt.value = `${c},${r}`;
          opt.textContent = `${r + 1}行${c + 1}列 (X:${ox}–${ox + w})`;
          if (savedVal && opt.value === savedVal) { opt.selected = true; matched = true; }
          sel.appendChild(opt);
        }
      }
      if (!matched) {
        sel.value = fallbackVal;
        projSlotSelections.set(n.host, fallbackVal);
      }
      sel.onchange = () => { projSlotSelections.set(n.host, sel.value); updateProjFinalResPreview(); renderProjCanvas(); };

      chip.append(title, sel);
      list.appendChild(chip);
    });
  }

  async function loadProjCluster() {
    try {
      const { value } = await request('/projection/cluster', 'GET');
      if (value && Array.isArray(value.nodes) && value.nodes.length > 0) {
        projClusterNodes = value.nodes;
        if (!projClusterNodes.some(n => n.host === projActiveHost)) projActiveHost = 'local';
      }
      const wl = value && value.wallLayout;
      if (wl && typeof wl === 'object') {
        if ($('projGrpCols') && wl.totalCols) $('projGrpCols').value = String(wl.totalCols);
        if ($('projGrpRows') && wl.totalRows) $('projGrpRows').value = String(wl.totalRows);
        if (wl.overlapUnit === 'px' || wl.overlapUnit === 'percent') projOverlapUnit = wl.overlapUnit;
        if (Array.isArray(wl.seamOverlapsX)) projSeamValuesX = wl.seamOverlapsX.map(Number);
        if (Array.isArray(wl.seamOverlapsY)) projSeamValuesY = wl.seamOverlapsY.map(Number);
        if ($('projGrpRotation') && wl.screenRotation !== undefined) $('projGrpRotation').value = String(wl.screenRotation);
        if ($('projGrpSliceMode') && wl.sliceMode) $('projGrpSliceMode').value = wl.sliceMode;
        if ($('projLinkSync') && wl.linkSync !== undefined) $('projLinkSync').checked = !!wl.linkSync;
        if (Array.isArray(wl.assignments)) {
          wl.assignments.forEach(a => {
            if (a && a.host !== undefined && a.col !== undefined && a.row !== undefined) {
              projSlotSelections.set(a.host, `${a.col},${a.row}`);
            }
          });
        }
        if (typeof renderProjSeamInputs === 'function') renderProjSeamInputs();
      }
      renderProjClusterUi();
    } catch (_) {
      renderProjClusterUi();
    }
  }

  function defaultProjPoints(cols, rows) {
    const pts = [];
    for (let j = 0; j < rows; j++) {
      const y = j / (rows - 1);
      for (let i = 0; i < cols; i++) {
        pts.push(i / (cols - 1), y);
      }
    }
    return pts;
  }

  function catmullRom1D(p0, p1, p2, p3, t) {
    const t2 = t * t, t3 = t2 * t;
    return 0.5 * ((2 * p1) + (-p0 + p2) * t + (2 * p0 - 5 * p1 + 4 * p2 - p3) * t2 + (-p0 + 3 * p1 - 3 * p2 + p3) * t3);
  }

  function sampleProjPt(pts, gc, gr, c, r) {
    if (c >= 0 && c < gc && r >= 0 && r < gr) {
      const i = (r * gc + c) * 2;
      return [pts[i], pts[i + 1]];
    }
    const cc = Math.max(0, Math.min(gc - 1, c));
    const rc = Math.max(0, Math.min(gr - 1, r));
    const cr = c < 0 ? 1 : (c >= gc ? gc - 2 : cc);
    const rr = r < 0 ? 1 : (r >= gr ? gr - 2 : rc);
    const ie = (rc * gc + cc) * 2;
    const ii = (rr * gc + cr) * 2;
    return [2 * pts[ie] - pts[ii], 2 * pts[ie + 1] - pts[ii + 1]];
  }

  function evalProjGrid(pts, gc, gr, isCurve, u, v) {
    const gx = Math.max(0, Math.min(1, u)) * (gc - 1);
    const gy = Math.max(0, Math.min(1, v)) * (gr - 1);
    const c1 = Math.min(gc - 2, Math.floor(gx));
    const r1 = Math.min(gr - 2, Math.floor(gy));
    const tx = gx - c1, ty = gy - r1;
    if (!isCurve) {
      const i00 = (r1 * gc + c1) * 2, i10 = i00 + 2;
      const i01 = ((r1 + 1) * gc + c1) * 2, i11 = i01 + 2;
      const topX = pts[i00] + (pts[i10] - pts[i00]) * tx;
      const botX = pts[i01] + (pts[i11] - pts[i01]) * tx;
      const topY = pts[i00 + 1] + (pts[i10 + 1] - pts[i00 + 1]) * tx;
      const botY = pts[i01 + 1] + (pts[i11 + 1] - pts[i01 + 1]) * tx;
      return [topX + (botX - topX) * ty, topY + (botY - topY) * ty];
    }
    const colX = [], colY = [];
    for (let dr = -1; dr <= 2; dr++) {
      const rx = [], ry = [];
      for (let dc = -1; dc <= 2; dc++) {
        const p = sampleProjPt(pts, gc, gr, c1 + dc, r1 + dr);
        rx.push(p[0]); ry.push(p[1]);
      }
      colX.push(catmullRom1D(rx[0], rx[1], rx[2], rx[3], tx));
      colY.push(catmullRom1D(ry[0], ry[1], ry[2], ry[3], tx));
    }
    return [
      catmullRom1D(colX[0], colX[1], colX[2], colX[3], ty),
      catmullRom1D(colY[0], colY[1], colY[2], colY[3], ty)
    ];
  }

  function projOutputRes() {
    let w = (model.state && model.state.displayWidth > 0) ? model.state.displayWidth : 1920;
    let h = (model.state && model.state.displayHeight > 0) ? model.state.displayHeight : 1080;
    if (projCfg && projActiveHost === 'local') {
      const rot = Number(projCfg.screenRotation) || 0;
      const wantPortrait = (rot === 90 || rot === 270);
      if (wantPortrait && w > h) [w, h] = [h, w];
      else if (!wantPortrait && h > w) [w, h] = [h, w];
    }
    return [w, h];
  }

  function projPhysicalBaseRes() {
    const [w, h] = projOutputRes();
    return [Math.max(w, h), Math.min(w, h)];
  }

  function syncProjCanvasDpr(canvas) {
    const dpr = Math.min(3, Math.max(1, window.devicePixelRatio || 1));
    const rect = canvas.getBoundingClientRect();
    const cssW = Math.max(320, Math.round(rect.width || 960));
    const cssH = Math.max(180, Math.round(rect.height || 540));
    const targetW = Math.round(cssW * dpr);
    const targetH = Math.round(cssH * dpr);
    if (canvas.width !== targetW || canvas.height !== targetH) {
      canvas.width = targetW;
      canvas.height = targetH;
    }
    return { dpr, cssW, cssH };
  }

  function projCanvasLayout(canvas) {
    const dpr = Math.min(3, Math.max(1, window.devicePixelRatio || 1));
    const cssW = canvas.width / dpr;
    const cssH = canvas.height / dpr;
    const marginX = Math.max(24, Math.round(cssW * 0.055));
    const marginY = Math.max(24, Math.round(cssH * 0.07));
    const availW = Math.max(80, cssW - marginX * 2);
    const availH = Math.max(80, cssH - marginY * 2);
    const [outW, outH] = projOutputRes();
    const aspect = (outW > 0 && outH > 0) ? (outW / outH) : (16 / 9);
    let w = availW;
    let h = w / aspect;
    if (h > availH) {
      h = availH;
      w = h * aspect;
    }
    const padX = Math.round((cssW - w) / 2);
    const padY = Math.round((cssH - h) / 2);
    return { dpr, cssW, cssH, padX, padY, w: Math.round(w), h: Math.round(h) };
  }

  let projActiveSeam = null; // { axis: 'x'|'y', index: number } | null

  function renderProjLayoutCanvas(ctx, cssW, cssH) {
    const layout = updateProjFinalResPreview();
    const { cols, rows, colW, rowH, colX, rowY, seamPxX, seamPxY, totalW, totalH, blendEnabled } = layout;

    ctx.clearRect(0, 0, cssW, cssH);
    ctx.fillStyle = '#060b16';
    ctx.fillRect(0, 0, cssW, cssH);

    // Subtle studio dot grid
    ctx.fillStyle = 'rgba(148,163,184,0.10)';
    for (let gx = 20; gx < cssW; gx += 24) {
      for (let gy = 20; gy < cssH; gy += 24) {
        ctx.fillRect(gx, gy, 1.5, 1.5);
      }
    }

    const padX = 52, padTop = 44, padBot = 42;
    const availW = Math.max(120, cssW - padX * 2);
    const availH = Math.max(100, cssH - padTop - padBot);
    const scale = Math.min(availW / Math.max(1, totalW), availH / Math.max(1, totalH));
    const drawW = totalW * scale;
    const drawH = totalH * scale;
    const ox0 = Math.round((cssW - drawW) / 2);
    const oy0 = Math.round(padTop + (availH - drawH) / 2);

    // Outer synthesized wall bounding frame
    ctx.strokeStyle = 'rgba(56,189,248,0.45)';
    ctx.lineWidth = 1.25;
    ctx.setLineDash([6, 4]);
    ctx.strokeRect(ox0 - 2, oy0 - 2, drawW + 4, drawH + 4);
    ctx.setLineDash([]);

    // Top total-width dimension callout (always centered inside canvas bounds, never clipped)
    ctx.strokeStyle = 'rgba(56,189,248,0.65)';
    ctx.lineWidth = 1;
    const dimY = Math.max(20, oy0 - 18);
    ctx.beginPath();
    ctx.moveTo(ox0, dimY); ctx.lineTo(ox0 + drawW, dimY);
    ctx.moveTo(ox0, dimY - 4); ctx.lineTo(ox0, dimY + 4);
    ctx.moveTo(ox0 + drawW, dimY - 4); ctx.lineTo(ox0 + drawW, dimY + 4);
    ctx.stroke();
    ctx.font = 'bold 12px ui-monospace, SFMono-Regular, Menlo, monospace';
    const topLabel = `${cols}×${rows} 合成总画布 ${totalW} × ${totalH} px (${blendEnabled ? '投影融合' : '无融合拼接'})`;
    const topTw = ctx.measureText(topLabel).width + 16;
    const topCx = Math.max(topTw / 2 + 8, Math.min(cssW - topTw / 2 - 8, ox0 + drawW / 2));
    ctx.fillStyle = '#060b16';
    ctx.fillRect(topCx - topTw / 2, dimY - 10, topTw, 20);
    ctx.fillStyle = '#38bdf8';
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.fillText(topLabel, topCx, dimY);

    // Left total-height dimension callout
    const dimX = Math.max(24, ox0 - 18);
    ctx.strokeStyle = 'rgba(56,189,248,0.5)';
    ctx.beginPath();
    ctx.moveTo(dimX, oy0); ctx.lineTo(dimX, oy0 + drawH);
    ctx.moveTo(dimX - 4, oy0); ctx.lineTo(dimX + 4, oy0);
    ctx.moveTo(dimX - 4, oy0 + drawH); ctx.lineTo(dimX + 4, oy0 + drawH);
    ctx.stroke();
    ctx.save();
    ctx.translate(dimX - 12, oy0 + drawH / 2);
    ctx.rotate(-Math.PI / 2);
    ctx.fillStyle = 'rgba(148,163,184,0.9)';
    ctx.font = '11px ui-monospace, SFMono-Regular, Menlo, monospace';
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.fillText(`${totalH} px`, 0, 0);
    ctx.restore();

    // Map slots to assigned cluster nodes (unified rotation & resolution with Master)
    const slotMap = new Map();
    projClusterNodes.forEach((n, idx) => {
      const slot = projSlotSelections.get(n.host) || `${idx % cols},${Math.floor(idx / cols)}`;
      slotMap.set(slot, { node: n, rot: layout.screenRotation || 0 });
    });

    // Draw each screen tile with strict clipping + adaptive Level-of-Detail (LOD)
    const tilePalette = ['rgba(56,189,248,0.13)', 'rgba(99,102,241,0.14)', 'rgba(14,165,233,0.13)', 'rgba(139,92,246,0.14)'];
    const rot = layout.screenRotation || 0;
    for (let r = 0; r < rows; r++) {
      for (let c = 0; c < cols; c++) {
        const sx = ox0 + colX[c] * scale;
        const sy = oy0 + rowY[r] * scale;
        const sw = colW[c] * scale;
        const sh = rowH[r] * scale;
        const assigned = slotMap.get(`${c},${r}`);
        const isActive = assigned && assigned.node.host === projActiveHost;

        ctx.fillStyle = isActive ? 'rgba(245,158,11,0.18)' : tilePalette[(r * cols + c) % tilePalette.length];
        ctx.fillRect(sx, sy, sw, sh);
        ctx.strokeStyle = isActive ? '#f59e0b' : 'rgba(56,189,248,0.68)';
        ctx.lineWidth = isActive ? 2 : (sw < 48 ? 0.9 : 1.25);
        ctx.strokeRect(sx + 0.5, sy + 0.5, Math.max(1, sw - 1), Math.max(1, sh - 1));

        // Strict clip so labels NEVER bleed outside a tile on dense walls (e.g. 6x6, 8x8)
        ctx.save();
        ctx.beginPath();
        ctx.rect(sx + 2, sy + 2, Math.max(0, sw - 4), Math.max(0, sh - 4));
        ctx.clip();

        const cx = sx + sw / 2;
        const cy = sy + sh / 2;
        ctx.textAlign = 'center';
        ctx.textBaseline = 'middle';
        const hostTitle = assigned
          ? (assigned.node.isLocal ? '本机' : (assigned.node.name || assigned.node.host))
          : '未分配';

        if (sw >= 150 && sh >= 78) {
          // Full studio readout (e.g. 2x1, 2x2, 3x2)
          ctx.fillStyle = isActive ? '#fde68a' : '#f1f5f9';
          ctx.font = `bold ${Math.max(11, Math.min(15, Math.round(Math.min(sw, sh) * 0.11)))}px system-ui, -apple-system, sans-serif`;
          ctx.fillText(`${r + 1}行${c + 1}列 · ${hostTitle}`, cx, cy - 15);
          ctx.fillStyle = '#38bdf8';
          ctx.font = '11px ui-monospace, SFMono-Regular, Menlo, monospace';
          ctx.fillText(`${colW[c]}×${rowH[r]} · ${rot}°`, cx, cy + 4);
          ctx.fillStyle = 'rgba(148,163,184,0.85)';
          ctx.font = '10px ui-monospace, SFMono-Regular, Menlo, monospace';
          ctx.fillText(`X:${colX[c]}–${colX[c] + colW[c]}  Y:${rowY[r]}–${rowY[r] + rowH[r]}`, cx, cy + 20);
        } else if (sw >= 82 && sh >= 44) {
          // Medium readout (e.g. 3x3, 4x4)
          ctx.fillStyle = isActive ? '#fde68a' : '#f1f5f9';
          ctx.font = 'bold 11.5px system-ui, -apple-system, sans-serif';
          ctx.fillText(assigned ? `${r + 1}-${c + 1} ${hostTitle}` : `${r + 1}-${c + 1}`, cx, cy - 7);
          ctx.fillStyle = '#38bdf8';
          ctx.font = '10px ui-monospace, SFMono-Regular, Menlo, monospace';
          ctx.fillText(`${colW[c]}×${rowH[r]}`, cx, cy + 8);
        } else if (sw >= 32 && sh >= 22) {
          // Compact badge (e.g. 6x6, 8x8)
          ctx.fillStyle = isActive ? '#fde68a' : 'rgba(241,245,249,0.92)';
          ctx.font = `bold ${sw < 42 ? 9.5 : 10.5}px ui-monospace, SFMono-Regular, Menlo, monospace`;
          ctx.fillText(`${r + 1}-${c + 1}`, cx, cy);
          if (assigned) {
            ctx.fillStyle = isActive ? '#f59e0b' : '#34d399';
            ctx.beginPath();
            ctx.arc(sx + sw - 6, sy + 6, 3, 0, Math.PI * 2);
            ctx.fill();
          }
        } else if (assigned) {
          ctx.fillStyle = isActive ? '#f59e0b' : '#34d399';
          ctx.beginPath();
          ctx.arc(cx, cy, Math.max(2.5, Math.min(sw, sh) * 0.2), 0, Math.PI * 2);
          ctx.fill();
        }
        ctx.restore();
      }
    }

    // Draw expressive overlap bands with collision-free smart pill LOD
    const drawPill = (px, py, text, bg, fg) => {
      ctx.save();
      ctx.font = 'bold 10.5px ui-monospace, SFMono-Regular, Menlo, monospace';
      const tw = ctx.measureText(text).width + 12;
      const clampedX = Math.max(tw / 2 + 6, Math.min(cssW - tw / 2 - 6, px));
      ctx.fillStyle = bg;
      ctx.beginPath();
      ctx.roundRect ? ctx.roundRect(clampedX - tw / 2, py - 10, tw, 20, 6) : ctx.rect(clampedX - tw / 2, py - 10, tw, 20);
      ctx.fill();
      ctx.strokeStyle = fg;
      ctx.lineWidth = 1;
      ctx.stroke();
      ctx.fillStyle = fg;
      ctx.textAlign = 'center';
      ctx.textBaseline = 'middle';
      ctx.fillText(text, clampedX, py);
      ctx.restore();
    };

    const avgTileW = drawW / Math.max(1, cols);
    const avgTileH = drawH / Math.max(1, rows);
    const showAllXPills = cols <= 4 && avgTileW >= 100;
    const showAllYPills = rows <= 4 && avgTileH >= 52;

    for (let s = 0; s < cols - 1; s++) {
      const ov = seamPxX[s] || 0;
      const sx = ox0 + colX[s + 1] * scale;
      const sw = ov * scale;
      const isHi = projActiveSeam && projActiveSeam.axis === 'x' && projActiveSeam.index === s;
      if (blendEnabled && ov > 0) {
        const grad = ctx.createLinearGradient(sx, 0, sx + sw, 0);
        grad.addColorStop(0, isHi ? 'rgba(245,158,11,0.28)' : 'rgba(16,185,129,0.10)');
        grad.addColorStop(0.5, isHi ? 'rgba(251,191,36,0.68)' : 'rgba(45,212,191,0.36)');
        grad.addColorStop(1, isHi ? 'rgba(245,158,11,0.28)' : 'rgba(16,185,129,0.10)');
        ctx.fillStyle = grad;
        ctx.fillRect(sx, oy0, Math.max(1.5, sw), drawH);
        ctx.strokeStyle = isHi ? '#fbbf24' : '#34d399';
        ctx.lineWidth = isHi ? 1.8 : 1;
        ctx.setLineDash([4, 3]);
        ctx.strokeRect(sx + 0.5, oy0 + 0.5, Math.max(1, sw - 1), drawH - 1);
        ctx.setLineDash([]);
        if (showAllXPills || isHi) {
          const pct = ((ov / Math.min(colW[s], colW[s + 1])) * 100).toFixed(1);
          drawPill(sx + sw / 2, oy0 + drawH + 18, `列${s + 1}↔${s + 2} ${ov}px (${pct}%)`,
            isHi ? 'rgba(120,53,15,0.95)' : 'rgba(6,78,59,0.92)', isHi ? '#fde68a' : '#6ee7b7');
        }
      } else {
        ctx.strokeStyle = isHi ? '#fbbf24' : 'rgba(248,250,252,0.45)';
        ctx.lineWidth = isHi ? 1.8 : 1.1;
        ctx.setLineDash([3, 3]);
        ctx.beginPath(); ctx.moveTo(sx, oy0); ctx.lineTo(sx, oy0 + drawH); ctx.stroke();
        ctx.setLineDash([]);
        if (showAllXPills || isHi) {
          drawPill(sx, oy0 + drawH + 18, '0px 纯拼接', 'rgba(30,41,59,0.9)', '#cbd5e1');
        }
      }
    }

    for (let s = 0; s < rows - 1; s++) {
      const ov = seamPxY[s] || 0;
      const sy = oy0 + rowY[s + 1] * scale;
      const sh = ov * scale;
      const isHi = projActiveSeam && projActiveSeam.axis === 'y' && projActiveSeam.index === s;
      if (blendEnabled && ov > 0) {
        const grad = ctx.createLinearGradient(0, sy, 0, sy + sh);
        grad.addColorStop(0, isHi ? 'rgba(245,158,11,0.28)' : 'rgba(16,185,129,0.10)');
        grad.addColorStop(0.5, isHi ? 'rgba(251,191,36,0.68)' : 'rgba(45,212,191,0.36)');
        grad.addColorStop(1, isHi ? 'rgba(245,158,11,0.28)' : 'rgba(16,185,129,0.10)');
        ctx.fillStyle = grad;
        ctx.fillRect(ox0, sy, drawW, Math.max(1.5, sh));
        ctx.strokeStyle = isHi ? '#fbbf24' : '#34d399';
        ctx.lineWidth = isHi ? 1.8 : 1;
        ctx.setLineDash([4, 3]);
        ctx.strokeRect(ox0 + 0.5, sy + 0.5, drawW - 1, Math.max(1, sh - 1));
        ctx.setLineDash([]);
        if (showAllYPills || isHi) {
          const pct = ((ov / Math.min(rowH[s], rowH[s + 1])) * 100).toFixed(1);
          drawPill(ox0 + drawW / 2, sy + sh / 2, `行${s + 1}↕${s + 2} ${ov}px (${pct}%)`,
            isHi ? 'rgba(120,53,15,0.95)' : 'rgba(6,78,59,0.92)', isHi ? '#fde68a' : '#6ee7b7');
        }
      } else {
        ctx.strokeStyle = isHi ? '#fbbf24' : 'rgba(248,250,252,0.45)';
        ctx.lineWidth = isHi ? 1.8 : 1.1;
        ctx.setLineDash([3, 3]);
        ctx.beginPath(); ctx.moveTo(ox0, sy); ctx.lineTo(ox0 + drawW, sy); ctx.stroke();
        ctx.setLineDash([]);
      }
    }

    // Compact summary footer pill inside canvas when seams are dense (no pill pile-up)
    if ((!showAllXPills && cols > 1) || (!showAllYPills && rows > 1)) {
      if (!projActiveSeam) {
        const parts = [`单屏 ${colW[0]}×${rowH[0]} · ${rot}°`];
        if (cols > 1) {
          const uniqX = [...new Set(seamPxX)];
          parts.push(`横向接缝 ×${cols - 1} (${uniqX.length === 1 ? uniqX[0] + 'px' : '独立'})`);
        }
        if (rows > 1) {
          const uniqY = [...new Set(seamPxY)];
          parts.push(`纵向接缝 ×${rows - 1} (${uniqY.length === 1 ? uniqY[0] + 'px' : '独立'})`);
        }
        drawPill(cssW / 2, Math.min(cssH - 18, oy0 + drawH + 22), parts.join('  ·  '), 'rgba(15,23,42,0.92)', '#94a3b8');
      }
    }
  }

  function renderProjCanvas() {
    const canvas = $('projCanvas');
    if (!canvas || !projCfg) return;
    const { dpr, cssW, cssH } = syncProjCanvasDpr(canvas);
    const ctx = canvas.getContext('2d');
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);

    const gridBtns = $('projGridActionBtns');
    if (gridBtns) gridBtns.hidden = projActiveTab !== 'grid';

    if (projActiveTab === 'layout') {
      renderProjLayoutCanvas(ctx, cssW, cssH);
      return;
    }

    const { padX, padY, w, h } = projCanvasLayout(canvas);
    const [outW, outH] = projOutputRes();

    ctx.clearRect(0, 0, cssW, cssH);
    ctx.fillStyle = '#050912';
    ctx.fillRect(0, 0, cssW, cssH);

    // Output screen frame [0..1] (crisp hairline)
    ctx.strokeStyle = 'rgba(148,163,184,0.32)';
    ctx.lineWidth = 0.85;
    ctx.setLineDash([4, 3]);
    ctx.strokeRect(Math.round(padX) + 0.5, Math.round(padY) + 0.5, Math.round(w), Math.round(h));
    ctx.setLineDash([]);

    // Output resolution label & calibrated global pixel ruler ticks on canvas frame
    const offX = Math.max(0, projCfg.canvasOffsetX || 0);
    const offY = Math.max(0, projCfg.canvasOffsetY || 0);
    const totW = projCfg.canvasTotalW || 0;
    const totH = projCfg.canvasTotalH || 0;
    ctx.fillStyle = 'rgba(148,163,184,0.88)';
    ctx.font = '10.5px ui-monospace, SFMono-Regular, Menlo, monospace';
    ctx.textAlign = 'left';
    ctx.textBaseline = 'bottom';
    const stitchedInfo = (totW > outW || totH > outH || offX > 0 || offY > 0)
      ? ` · 合成 ${totW || (offX + outW)}×${totH || (offY + outH)} (X:${offX}–${offX + outW} Y:${offY}–${offY + outH})`
      : '';
    ctx.fillText(`本机 ${outW}×${outH}${stitchedInfo}`, padX, padY - 6);

    // Bottom X global pixel ruler ticks
    ctx.strokeStyle = 'rgba(148,163,184,0.35)';
    ctx.lineWidth = 0.75;
    ctx.fillStyle = 'rgba(148,163,184,0.62)';
    ctx.textAlign = 'center';
    ctx.textBaseline = 'top';
    for (let i = 0; i <= 4; i++) {
      const f = i / 4;
      const tx = Math.round(padX + f * w) + 0.5;
      ctx.beginPath();
      ctx.moveTo(tx, padY + h);
      ctx.lineTo(tx, padY + h + 4);
      ctx.stroke();
      ctx.fillText(`${offX + Math.round(f * outW)}`, tx, padY + h + 5);
    }
    // Left Y global pixel ruler ticks
    ctx.textAlign = 'right';
    ctx.textBaseline = 'middle';
    for (let i = 0; i <= 2; i++) {
      const f = i / 2;
      const ty = Math.round(padY + f * h) + 0.5;
      ctx.beginPath();
      ctx.moveTo(padX - 4, ty);
      ctx.lineTo(padX, ty);
      ctx.stroke();
      ctx.fillText(`${offY + Math.round(f * outH)}`, padX - 6, ty);
    }

    const gc = Math.max(2, projCfg.gridCols || 2);
    const gr = Math.max(2, projCfg.gridRows || 2);
    const pts = (Array.isArray(projCfg.points) && projCfg.points.length === gc * gr * 2)
      ? projCfg.points : defaultProjPoints(gc, gr);
    const isCurve = projCfg.warpType === 'curve';
    const toX = nx => padX + nx * w;
    const toY = ny => padY + ny * h;

    // Fine warped mesh lines (anti-aliased hairlines)
    const subX = isCurve ? 48 : Math.max(16, (gc - 1) * 4);
    const subY = isCurve ? 28 : Math.max(10, (gr - 1) * 4);
    ctx.lineCap = 'round';
    ctx.lineJoin = 'round';
    ctx.strokeStyle = 'rgba(56,189,248,0.28)';
    ctx.lineWidth = 0.75;
    for (let r = 0; r <= gr - 1; r++) {
      const v = r / (gr - 1);
      ctx.beginPath();
      for (let s = 0; s <= subX; s++) {
        const p = evalProjGrid(pts, gc, gr, isCurve, s / subX, v);
        if (s === 0) ctx.moveTo(toX(p[0]), toY(p[1]));
        else ctx.lineTo(toX(p[0]), toY(p[1]));
      }
      ctx.stroke();
    }
    for (let c = 0; c <= gc - 1; c++) {
      const u = c / (gc - 1);
      ctx.beginPath();
      for (let s = 0; s <= subY; s++) {
        const p = evalProjGrid(pts, gc, gr, isCurve, u, s / subY);
        if (s === 0) ctx.moveTo(toX(p[0]), toY(p[1]));
        else ctx.lineTo(toX(p[0]), toY(p[1]));
      }
      ctx.stroke();
    }

    // Outer warped boundary highlight (crisp 1.25px)
    ctx.strokeStyle = '#38bdf8';
    ctx.lineWidth = 1.25;
    const drawEdge = (fn) => {
      ctx.beginPath();
      for (let s = 0; s <= 48; s++) {
        const [u, v] = fn(s / 48);
        const p = evalProjGrid(pts, gc, gr, isCurve, u, v);
        if (s === 0) ctx.moveTo(toX(p[0]), toY(p[1]));
        else ctx.lineTo(toX(p[0]), toY(p[1]));
      }
      ctx.stroke();
    };
    drawEdge(t => [t, 0]);
    drawEdge(t => [t, 1]);
    drawEdge(t => [0, t]);
    drawEdge(t => [1, t]);

    // Edge-blend feather boundary lines & pixel calibration tags (green hairline)
    ctx.strokeStyle = '#34d399';
    ctx.lineWidth = 1.1;
    ctx.setLineDash([4, 3]);
    const drawBlendTag = (u, v, text, align) => {
      const p = evalProjGrid(pts, gc, gr, isCurve, u, v);
      const tx = toX(p[0]), ty = toY(p[1]);
      ctx.save();
      ctx.setLineDash([]);
      ctx.font = '10.5px ui-monospace, SFMono-Regular, Menlo, monospace';
      ctx.textAlign = align || 'center';
      ctx.textBaseline = 'middle';
      const tw = ctx.measureText(text).width + 8;
      const bx = align === 'left' ? tx + 4 : (align === 'right' ? tx - tw - 4 : tx - tw / 2);
      ctx.fillStyle = 'rgba(5, 12, 22, 0.82)';
      ctx.fillRect(bx, ty - 8, tw, 16);
      ctx.fillStyle = '#34d399';
      ctx.fillText(text, bx + 4, ty);
      ctx.restore();
    };
    if (projCfg.blendLeft > 0.002) {
      drawEdge(t => [projCfg.blendLeft, t]);
      const pxL = Math.round(projCfg.blendLeft * outW);
      drawBlendTag(projCfg.blendLeft, 0.5, `左 ${pxL}px (X=${offX + pxL})`, 'left');
    }
    if (projCfg.blendRight > 0.002) {
      drawEdge(t => [1 - projCfg.blendRight, t]);
      const pxR = Math.round(projCfg.blendRight * outW);
      drawBlendTag(1 - projCfg.blendRight, 0.5, `右 ${pxR}px (X=${offX + outW - pxR})`, 'right');
    }
    if (projCfg.blendTop > 0.002) {
      drawEdge(t => [t, projCfg.blendTop]);
      const pxT = Math.round(projCfg.blendTop * outH);
      drawBlendTag(0.5, projCfg.blendTop, `上 ${pxT}px (Y=${offY + pxT})`, 'center');
    }
    if (projCfg.blendBottom > 0.002) {
      drawEdge(t => [t, 1 - projCfg.blendBottom]);
      const pxB = Math.round(projCfg.blendBottom * outH);
      drawBlendTag(0.5, 1 - projCfg.blendBottom, `下 ${pxB}px (Y=${offY + outH - pxB})`, 'center');
    }
    ctx.setLineDash([]);

    // Control point handles ONLY visible & editable on 'grid' (几何校正) tab!
    const count = gc * gr;
    if (projSelectedIdx >= count) projSelectedIdx = 0;
    if (projActiveTab === 'grid') {
      const affected = new Set(projAffectedIndices(projSelectedIdx, gc, gr));
      for (let idx = 0; idx < count; idx++) {
        const x = toX(pts[idx * 2]);
        const y = toY(pts[idx * 2 + 1]);
        const selected = idx === projSelectedIdx;
        const linked = !selected && affected.has(idx);
        ctx.beginPath();
        ctx.arc(x, y, selected ? 5.8 : (linked ? 4.8 : 3.6), 0, Math.PI * 2);
        ctx.fillStyle = selected ? '#f59e0b' : (linked ? '#fbbf24' : '#38bdf8');
        ctx.fill();
        ctx.lineWidth = 1.25;
        ctx.strokeStyle = '#0f172a';
        ctx.stroke();
      }
      const rSel = Math.floor(projSelectedIdx / gc) + 1;
      const cSel = (projSelectedIdx % gc) + 1;
      const pxX = (offX + pts[projSelectedIdx * 2] * outW).toFixed(1);
      const pxY = (offY + pts[projSelectedIdx * 2 + 1] * outH).toFixed(1);
      $('projPointInfo').textContent = `当前点 (行 ${rSel}, 列 ${cSel})：X ${pxX} · Y ${pxY} px（拖拽或方向键微调）`;
    } else if (projActiveTab === 'blend') {
      $('projPointInfo').textContent = '边缘羽化预览（单机与拼接均支持四周羽化；如需调整网格请切回「几何校正」）';
    } else {
      $('projPointInfo').textContent = '色彩调节预览（网格控制点已锁定，如需调整请切回「几何校正」）';
    }
  }

  function renderProjUi() {
    if (!projCfg) return;
    $('projEnabled').checked = !!projCfg.enabled;
    $('projTestPattern').checked = !!projCfg.testPattern;
    if ($('projPatternType')) $('projPatternType').value = projCfg.patternType || 'grid';
    const isScalable = projCfg.mode === 'scalable';
    const badge = $('projStatusBadge');
    if (badge) {
      if (!projCfg.enabled) {
        badge.textContent = '已关闭';
        badge.className = 'badge';
      } else if (isScalable && projCfg.scalableLoaded) {
        badge.textContent = `已导入：${projCfg.scalableName || '融合文件'}`;
        badge.className = 'badge accent';
      } else {
        badge.textContent = `${projCfg.gridCols}×${projCfg.gridRows} ${projCfg.warpType === 'curve' ? '曲线' : '直线'}融合中`;
        badge.className = 'badge accent';
      }
    }

    const [outW, outH] = projOutputRes();
    if ($('projGrpRotation') && projActiveHost === 'local') {
      $('projGrpRotation').value = String(projCfg.screenRotation || 0);
    }

    const layoutBadge = $('projLayoutModeBadge');
    if (layoutBadge) {
      const isStitched = (projCfg.canvasTotalW || 0) > outW || (projCfg.canvasTotalH || 0) > outH
        || (projCfg.cropLeft || 0) > 0.001 || (projCfg.cropRight ?? 1) < 0.999
        || (projCfg.cropTop || 0) > 0.001 || (projCfg.cropBottom ?? 1) < 0.999;
      layoutBadge.textContent = isStitched
        ? `已拼接 ${projCfg.canvasTotalW || outW}×${projCfg.canvasTotalH || outH}`
        : '单机模式';
      layoutBadge.className = isStitched ? 'badge accent' : 'badge';
    }

    $('projCols').value = projCfg.gridCols || 2;
    $('projRows').value = projCfg.gridRows || 2;
    $('projWarpType').value = projCfg.warpType === 'curve' ? 'curve' : 'linear';
    const curDensity = (projCfg.meshDensity === 'low' || projCfg.meshDensity === 'high') ? projCfg.meshDensity : 'medium';
    document.querySelectorAll('#projMeshDensitySeg button[data-density]').forEach(btn => {
      btn.classList.toggle('active', btn.dataset.density === curDensity);
    });
    if ($('projEdgeSmooth')) $('projEdgeSmooth').checked = !!projCfg.edgeSmooth;

    const fmtPxPct = (pct, dim) => `${Math.round((pct / 100) * dim)}px (${pct}%)`;
    const setRange = (id, valId, v, fmt) => {
      $(id).value = v;
      $(valId).textContent = fmt(v);
      const rBtn = document.querySelector(`.proj-val-reset[data-reset-for="${id}"]`);
      if (rBtn) rBtn.classList.toggle('is-modified', Math.abs(Number(v) - Number(rBtn.dataset.default ?? 0)) > 1e-4);
    };
    setRange('projBlendLeft', 'projBlendLeftVal', Math.round((projCfg.blendLeft || 0) * 1000) / 10, v => fmtPxPct(v, outW));
    setRange('projBlendRight', 'projBlendRightVal', Math.round((projCfg.blendRight || 0) * 1000) / 10, v => fmtPxPct(v, outW));
    setRange('projBlendTop', 'projBlendTopVal', Math.round((projCfg.blendTop || 0) * 1000) / 10, v => fmtPxPct(v, outH));
    setRange('projBlendBottom', 'projBlendBottomVal', Math.round((projCfg.blendBottom || 0) * 1000) / 10, v => fmtPxPct(v, outH));
    setRange('projGamma', 'projGammaVal', Number((projCfg.blendGamma || 2.2).toFixed(2)), v => Number(v).toFixed(2));
    setRange('projBlack', 'projBlackVal', Math.round((projCfg.blackLevel || 0) * 1000) / 10, v => v + '%');
    setRange('projBright', 'projBrightVal', Math.round((projCfg.brightness || 0) * 100), v => (v > 0 ? '+' + v : '' + v));
    setRange('projContrast', 'projContrastVal', Math.round((projCfg.contrast || 1) * 100), v => v + '%');
    setRange('projGainR', 'projGainRVal', Math.round((projCfg.gainR ?? 1) * 255), v => String(v));
    setRange('projGainG', 'projGainGVal', Math.round((projCfg.gainG ?? 1) * 255), v => String(v));
    setRange('projGainB', 'projGainBVal', Math.round((projCfg.gainB ?? 1) * 255), v => String(v));
    if ($('projMinR')) setRange('projMinR', 'projMinRVal', Math.round((projCfg.minR || 0) * 255), v => String(v));
    if ($('projMinG')) setRange('projMinG', 'projMinGVal', Math.round((projCfg.minG || 0) * 255), v => String(v));
    if ($('projMinB')) setRange('projMinB', 'projMinBVal', Math.round((projCfg.minB || 0) * 255), v => String(v));

    if ($('projMaskBadge')) {
      if (projCfg.maskLoaded) {
        $('projMaskBadge').textContent = projCfg.maskName || '已设置';
        $('projMaskBadge').className = 'badge accent';
        if ($('projClearMaskBtn')) $('projClearMaskBtn').hidden = false;
      } else {
        $('projMaskBadge').textContent = '未设置';
        $('projMaskBadge').className = 'badge';
        if ($('projClearMaskBtn')) $('projClearMaskBtn').hidden = true;
      }
    }
    renderProjSeamInputs();
    renderProjGroupAssign();
    renderProjCanvas();
    updateProjUndoBtn();
  }

  let projInFlight = false;
  function queueProjPatch(patch, immediate) {
    projPendingPatch = Object.assign(projPendingPatch || {}, patch);
    const flush = async () => {
      if (projInFlight) return;
      const payload = projPendingPatch;
      if (!payload) return;
      projPendingPatch = null;
      if (projSaveTimer) { clearTimeout(projSaveTimer); projSaveTimer = null; }
      projInFlight = true;
      try {
        const { value } = await request('/projection' + projHostQuery(), 'PUT', payload);
        // Never clobber live control points while the user is actively dragging.
        if (projDraggingIdx < 0) {
          projCfg = value;
          renderProjUi();
        }
      } catch (e) {
        fail('projMessage', e, '未能应用融合设置');
      } finally {
        projInFlight = false;
        if (projPendingPatch) {
          projSaveTimer = setTimeout(() => void flush(), 16);
        }
      }
    };
    if (immediate) {
      if (projSaveTimer) { clearTimeout(projSaveTimer); projSaveTimer = null; }
      void flush();
    } else if (!projSaveTimer && !projInFlight) {
      // True throttle (never reset timer on every pointermove) so HDMI follows drag smoothly at ~40fps.
      projSaveTimer = setTimeout(() => void flush(), 24);
    }
  }

  async function loadProjection(captureBaseline) {
    try {
      const { value } = await request('/projection' + projHostQuery(), 'GET');
      projCfg = value;
      if (captureBaseline || !projSavedSnapshots.has(projActiveHost)) {
        projSavedSnapshots.set(projActiveHost, JSON.parse(JSON.stringify(value)));
      }
      renderProjUi();
    } catch (e) {
      fail('projMessage', e, '未能读取投影融合配置');
    }
  }

  const openProjectionModal = async () => {
    $('projectionModal').hidden = false;
    notice('projMessage', '');
    await Promise.all([state(), loadProjCluster(), loadProjection(true)]);
  };
  const closeProjectionModal = () => { $('projectionModal').hidden = true; };
  if ($('openProjectionModal')) $('openProjectionModal').onclick = () => void openProjectionModal();
  if ($('closeProjectionModal')) $('closeProjectionModal').onclick = closeProjectionModal;
  if ($('projDoneBtn')) $('projDoneBtn').onclick = closeProjectionModal;
  if ($('projectionModal')) $('projectionModal').onclick = e => { if (e.target === $('projectionModal')) closeProjectionModal(); };

  const projUndoStacks = new Map(); // host -> Array<string> (JSON snapshots, max 40 steps)
  let projLastNudgeUndoAt = 0;
  function updateProjUndoBtn() {
    const btn = $('projRevertBtn');
    if (!btn) return;
    const stack = projUndoStacks.get(projActiveHost) || [];
    btn.disabled = stack.length === 0;
    btn.title = stack.length > 0 ? `撤销上一步 (Ctrl+Z · 可撤销 ${stack.length} 步)` : '暂无可撤销的操作 (Ctrl+Z)';
  }
  function pushProjUndo() {
    if (!projCfg) return;
    let stack = projUndoStacks.get(projActiveHost);
    if (!stack) { stack = []; projUndoStacks.set(projActiveHost, stack); }
    const snap = JSON.stringify(projCfg);
    if (stack.length > 0 && stack[stack.length - 1] === snap) return;
    stack.push(snap);
    if (stack.length > 40) stack.shift();
    updateProjUndoBtn();
  }
  async function performProjUndo() {
    const stack = projUndoStacks.get(projActiveHost);
    if (!stack || stack.length === 0) return;
    const raw = stack.pop();
    updateProjUndoBtn();
    try {
      const prev = JSON.parse(raw);
      const { value } = await request('/projection' + projHostQuery(), 'PUT', prev);
      projCfg = value;
      projSelectedIdx = Math.min(projSelectedIdx, Math.max(0, ((projCfg.gridCols || 2) * (projCfg.gridRows || 2)) - 1));
      renderProjUi();
      notice('projMessage', `已撤销（剩余 ${stack.length} 步）`);
    } catch (e) {
      stack.push(raw);
      updateProjUndoBtn();
      fail('projMessage', e, '撤销失败');
    }
  }

  const syncRemoteSwitch = (patch) => {
    if (projActiveHost !== 'local') return;
    const remoteHosts = projClusterNodes.filter(n => !n.isLocal).map(n => n.host);
    if (remoteHosts.length > 0) {
      void request('/projection/group/action', 'POST', { hosts: remoteHosts, patch }).catch(() => {});
    }
  };
  if ($('projEnabled')) $('projEnabled').onchange = () => {
    if (!projCfg) return;
    pushProjUndo();
    projCfg.enabled = $('projEnabled').checked;
    renderProjUi();
    queueProjPatch({ enabled: projCfg.enabled }, true);
    syncRemoteSwitch({ enabled: projCfg.enabled });
  };
  if ($('projTestPattern')) $('projTestPattern').onchange = () => {
    if (!projCfg) return;
    pushProjUndo();
    projCfg.testPattern = $('projTestPattern').checked;
    projCfg.selectedPoint = projCfg.testPattern ? projSelectedIdx : -1;
    renderProjUi();
    queueProjPatch({ testPattern: projCfg.testPattern, selectedPoint: projCfg.selectedPoint }, true);
    syncRemoteSwitch({ testPattern: projCfg.testPattern });
  };
  if ($('projPatternType')) $('projPatternType').onchange = () => {
    if (!projCfg) return;
    pushProjUndo();
    projCfg.patternType = $('projPatternType').value;
    projCfg.testPattern = true;
    projCfg.enabled = true;
    projCfg.selectedPoint = projSelectedIdx;
    renderProjUi();
    queueProjPatch({ patternType: projCfg.patternType, testPattern: true, enabled: true, selectedPoint: projSelectedIdx }, true);
    syncRemoteSwitch({ patternType: projCfg.patternType, testPattern: true, enabled: true });
  };
  if ($('projMoveModeSeg')) $('projMoveModeSeg').onclick = e => {
    const btn = e.target.closest('button[data-movemode]');
    if (btn) setProjMoveMode(btn.dataset.movemode);
  };
  if ($('projSaveSnapBtn')) $('projSaveSnapBtn').onclick = async () => {
    if (!projCfg) return;
    try {
      const { value } = await request('/projection' + projHostQuery(), 'PUT', projCfg);
      projCfg = value;
      renderProjUi();
      notice('projMessage', '已保存当前参数到设备');
    } catch (e) { fail('projMessage', e, '保存失败'); }
  };
  if ($('projRevertBtn')) $('projRevertBtn').onclick = () => void performProjUndo();
  if ($('projModeSeg')) $('projModeSeg').onclick = e => {
    const btn = e.target.closest('button[data-projmode]');
    if (!btn || !projCfg) return;
    pushProjUndo();
    const mode = btn.dataset.projmode;
    projCfg.mode = mode;
    renderProjUi();
    queueProjPatch({ mode }, true);
  };
  if ($('projResetAllBtn')) $('projResetAllBtn').onclick = async () => {
    if (!(await uiConfirm('确认恢复当前设备的默认投影融合参数？', {title: '恢复默认参数', confirmText: '恢复默认', danger: true}))) return;
    pushProjUndo();
    try {
      const { value } = await request('/projection/reset' + projHostQuery(), 'POST');
      projCfg = value;
      projSelectedIdx = 0;
      renderProjUi();
      notice('projMessage', '已恢复默认参数（可点击撤销恢复）');
    } catch (e) { fail('projMessage', e, '重置失败'); }
  };

  if ($('projTabs')) $('projTabs').onclick = e => {
    const btn = e.target.closest('button[data-projtab]');
    if (!btn) return;
    const tab = btn.dataset.projtab;
    projActiveTab = tab;
    projDraggingIdx = -1;
    Array.from($('projTabs').querySelectorAll('button')).forEach(b => b.classList.toggle('active', b === btn));
    if ($('projTabLayout')) $('projTabLayout').hidden = tab !== 'layout';
    if ($('projTabGrid')) $('projTabGrid').hidden = tab !== 'grid';
    if ($('projTabBlend')) $('projTabBlend').hidden = tab !== 'blend';
    if ($('projTabColor')) $('projTabColor').hidden = tab !== 'color';
    if (tab === 'layout') {
      renderProjSeamInputs();
      renderProjGroupAssign();
    }
    renderProjCanvas();
  };

  if ($('projExitLayoutBtn')) $('projExitLayoutBtn').onclick = async () => {
    try {
      const allHosts = projClusterNodes.map(n => n.host);
      const resetPatch = {
        cropLeft: 0, cropRight: 1, cropTop: 0, cropBottom: 1,
        blendLeft: 0, blendRight: 0, blendTop: 0, blendBottom: 0,
        canvasOffsetX: 0, canvasOffsetY: 0, canvasTotalW: 0, canvasTotalH: 0
      };
      if (allHosts.length > 1) {
        await request('/projection/group/action', 'POST', { hosts: allHosts, clearWallLayout: true, patch: resetPatch });
      } else {
        await request('/projection/group/action', 'POST', { hosts: ['local'], clearWallLayout: true, patch: resetPatch });
      }
      await loadProjection();
      notice('projMessage', allHosts.length > 1
        ? `已将全组 ${allHosts.length} 台设备退出多机拼接并恢复单机独立模式（保留各自几何网格）`
        : '已退出多机拼接，恢复为单机独立模式（保留网格设置）');
    } catch (e) { fail('projMessage', e, '恢复单机失败'); }
  };

  if ($('projApplyRenderGroupBtn')) $('projApplyRenderGroupBtn').onclick = async () => {
    if (!projCfg) return;
    const remoteHosts = projClusterNodes.filter(n => n.host !== projActiveHost).map(n => n.host);
    if (!remoteHosts.length) return;
    try {
      const patch = { meshDensity: projCfg.meshDensity || 'medium', edgeSmooth: !!projCfg.edgeSmooth };
      const { value } = await request('/projection/group/action', 'POST', { hosts: remoteHosts, patch });
      const ok = (value?.results || []).filter(r => r.ok).length;
      notice('projMessage', `已将网格密度与边缘抗锯齿同步至其余 ${ok}/${remoteHosts.length} 台设备`, ok < remoteHosts.length);
    } catch (e) { fail('projMessage', e, '全组同步失败'); }
  };

  if ($('projApplyColorGroupBtn')) $('projApplyColorGroupBtn').onclick = async () => {
    if (!projCfg) return;
    const remoteHosts = projClusterNodes.filter(n => n.host !== projActiveHost).map(n => n.host);
    if (!remoteHosts.length) return;
    try {
      const patch = {
        brightness: projCfg.brightness, contrast: projCfg.contrast,
        gainR: projCfg.gainR, gainG: projCfg.gainG, gainB: projCfg.gainB,
        minR: projCfg.minR, minG: projCfg.minG, minB: projCfg.minB
      };
      const { value } = await request('/projection/group/action', 'POST', { hosts: remoteHosts, patch });
      const ok = (value?.results || []).filter(r => r.ok).length;
      notice('projMessage', `已将当前色彩校准同步至其余 ${ok}/${remoteHosts.length} 台设备`, ok < remoteHosts.length);
    } catch (e) { fail('projMessage', e, '色彩全组同步失败'); }
  };

  if ($('syncClusterMediaBtn')) $('syncClusterMediaBtn').onclick = async () => {
    const btn = $('syncClusterMediaBtn');
    btn.disabled = true;
    notice('syncMessage', '正在向局域网从机同步素材与播放列表（含欢迎词/NDI，自动清理从机无用旧素材）…');
    try {
      const { value } = await request('/cluster/sync-all', 'POST', { gcUnused: true });
      if ((value.hostsAttempted || 0) === 0) {
        notice('syncMessage', '当前局域网未发现其他在线从机盒子。');
      } else {
        const delPart = (value.deletedFiles || 0) > 0 ? `，清理旧素材 ${value.deletedFiles} 个` : '';
        notice('syncMessage', `同步完成：成功 ${value.hostsSucceeded}/${value.hostsAttempted} 台从机，传输 ${value.transferredFiles} 个文件，跳过已存在 ${value.skippedFiles} 个${delPart}。`, value.hostsSucceeded < value.hostsAttempted);
      }
    } catch (e) {
      fail('syncMessage', e, '同步到从机失败');
    } finally {
      btn.disabled = false;
    }
  };
  if ($('projClusterRefreshBtn')) $('projClusterRefreshBtn').onclick = async () => {
    notice('projMessage', '正在扫描局域网设备…');
    await loadProjCluster();
    notice('projMessage', `已发现 ${projClusterNodes.length} 台设备`);
  };
  if ($('projGrpCols')) $('projGrpCols').oninput = () => { renderProjSeamInputs(); renderProjGroupAssign(); renderProjCanvas(); };
  if ($('projGrpRows')) $('projGrpRows').oninput = () => { renderProjSeamInputs(); renderProjGroupAssign(); renderProjCanvas(); };
  if ($('projGrpRotation')) $('projGrpRotation').onchange = () => { renderProjSeamInputs(); renderProjGroupAssign(); renderProjCanvas(); };
  async function loadScreenRotation() {
    if (!$('screenRotation')) return;
    try {
      const { value } = await request('/projection', 'GET');
      const deg = Number(value?.screenRotation || 0) || 0;
      model.savedRotation = deg;
      if (!model.rotationDirty) {
        $('screenRotation').value = String(deg);
        if ($('projGrpRotation')) $('projGrpRotation').value = String(deg);
      }
    } catch (_) {}
  }
  if ($('screenRotation')) {
    void loadScreenRotation();
    $('screenRotation').onchange = () => {
      const deg = Number($('screenRotation').value) || 0;
      model.rotationDirty = (deg !== (model.savedRotation || 0));
      renderSettings();
      if (!model.settingsConflict) notice('settingsMessage', '');
    };
  }
  renderProjSeamInputs();
  if ($('projGroupGridBtn')) $('projGroupGridBtn').onclick = async () => {
    projGroupGridOn = !projGroupGridOn;
    const hosts = projClusterNodes.map(n => n.host);
    try {
      await request('/projection/group/action', 'POST', {
        hosts,
        patch: { enabled: true, testPattern: projGroupGridOn }
      });
      $('projGroupGridBtn').textContent = projGroupGridOn ? '关闭全组测试画面' : '全组测试画面';
      await loadProjection();
      notice('projMessage', projGroupGridOn ? '已开启全组测试画面' : '已关闭全组测试画面');
    } catch (e) { fail('projMessage', e, '全组联动失败'); }
  };
  if ($('projApplyGroupLayoutBtn')) $('projApplyGroupLayoutBtn').onclick = async () => {
    const totalCols = Math.max(1, Math.min(8, Number($('projGrpCols').value) || 2));
    const totalRows = Math.max(1, Math.min(8, Number($('projGrpRows').value) || 1));
    const overlapUnit = projOverlapUnit;
    const screenRotation = Number($('projGrpRotation')?.value ?? 0) || 0;
    const seamOverlapsX = Array.from({ length: Math.max(0, totalCols - 1) }, (_, s) =>
      projSeamValuesX[s] !== undefined ? projSeamValuesX[s] : (overlapUnit === 'px' ? 288 : 15));
    const seamOverlapsY = Array.from({ length: Math.max(0, totalRows - 1) }, (_, s) =>
      projSeamValuesY[s] !== undefined ? projSeamValuesY[s] : (overlapUnit === 'px' ? 162 : 15));
    const blendEnabled = seamOverlapsX.some(v => Number(v) > 0) || seamOverlapsY.some(v => Number(v) > 0);
    const sliceMode = $('projGrpSliceMode').value || 'auto';
    const linkSync = !!($('projLinkSync') && $('projLinkSync').checked);
    const assignments = Array.from($('projGrpAssignList').querySelectorAll('select[data-role="slot"]')).map(sel => {
      projSlotSelections.set(sel.dataset.host, sel.value);
      const [col, row] = sel.value.split(',').map(Number);
      return { host: sel.dataset.host, col, row };
    });
    try {
      const { value } = await request('/projection/group/layout', 'POST', {
        totalCols, totalRows, blendEnabled, overlapUnit, screenRotation, seamOverlapsX, seamOverlapsY, sliceMode, linkSync, assignments
      });
      if ($('screenRotation')) $('screenRotation').value = String(screenRotation);
      const okCount = (value.results || []).filter(r => r.ok).length;
      await Promise.all([loadProjCluster(), loadProjection(), loadSync(true)]);
      notice('projMessage', `已应用拼接方案（统一 ${screenRotation}° · 合成 ${value.totalWidth}×${value.totalHeight}，成功 ${okCount}/${assignments.length} 台）`);
    } catch (e) { fail('projMessage', e, '下发拼接方案失败'); }
  };

  const onGridDimChange = () => {
    if (!projCfg) return;
    const cols = Math.max(2, Math.min(16, Math.round(Number($('projCols').value) || 2)));
    const rows = Math.max(2, Math.min(16, Math.round(Number($('projRows').value) || 2)));
    $('projCols').value = cols;
    $('projRows').value = rows;
    if (cols === projCfg.gridCols && rows === projCfg.gridRows) return;
    pushProjUndo();
    queueProjPatch({ gridCols: cols, gridRows: rows, enabled: true }, true);
  };
  if ($('projCols')) $('projCols').onchange = onGridDimChange;
  if ($('projRows')) $('projRows').onchange = onGridDimChange;
  if ($('projWarpType')) $('projWarpType').onchange = () => {
    if (!projCfg) return;
    pushProjUndo();
    projCfg.warpType = $('projWarpType').value;
    renderProjUi();
    queueProjPatch({ warpType: projCfg.warpType, enabled: true }, true);
  };
  document.querySelectorAll('#projMeshDensitySeg button[data-density]').forEach(btn => {
    btn.onclick = () => {
      if (!projCfg) return;
      const nextDensity = btn.dataset.density || 'medium';
      if (projCfg.meshDensity === nextDensity) return;
      pushProjUndo();
      projCfg.meshDensity = nextDensity;
      renderProjUi();
      queueProjPatch({ meshDensity: nextDensity }, true);
    };
  });
  if ($('projEdgeSmooth')) $('projEdgeSmooth').onchange = () => {
    if (!projCfg) return;
    pushProjUndo();
    projCfg.edgeSmooth = $('projEdgeSmooth').checked;
    queueProjPatch({ edgeSmooth: projCfg.edgeSmooth }, true);
  };

  if ($('projResetPointsBtn')) $('projResetPointsBtn').onclick = () => {
    if (!projCfg) return;
    pushProjUndo();
    const pts = defaultProjPoints(projCfg.gridCols || 2, projCfg.gridRows || 2);
    projCfg.points = pts;
    projCfg.mode = 'grid';
    renderProjCanvas();
    queueProjPatch({ points: pts, mode: 'grid' }, true);
  };
  if ($('projResetGridSecBtn')) $('projResetGridSecBtn').onclick = () => {
    if (!projCfg) return;
    const pts = defaultProjPoints(2, 2);
    Object.assign(projCfg, { gridCols: 2, gridRows: 2, warpType: 'linear', points: pts, mode: 'grid' });
    projSelectedIdx = 0;
    renderProjUi();
    queueProjPatch({ gridCols: 2, gridRows: 2, warpType: 'linear', points: pts, mode: 'grid' }, true);
    notice('projMessage', '已恢复几何网格初值');
  };
  if ($('projResetBlendBtn')) $('projResetBlendBtn').onclick = () => {
    if (!projCfg) return;
    const p = { blendLeft: 0, blendRight: 0, blendTop: 0, blendBottom: 0, blendGamma: 2.2, blackLevel: 0 };
    Object.assign(projCfg, p);
    renderProjUi();
    queueProjPatch(p, true);
    notice('projMessage', '已恢复边缘融合初值');
  };
  if ($('projResetColorBtn')) $('projResetColorBtn').onclick = () => {
    if (!projCfg) return;
    const p = { brightness: 0, contrast: 1, gainR: 1, gainG: 1, gainB: 1, minR: 0, minG: 0, minB: 0 };
    Object.assign(projCfg, p);
    renderProjUi();
    queueProjPatch(p, true);
    notice('projMessage', '已恢复色彩调节初值');
  };
  if ($('projResetPointBtn')) $('projResetPointBtn').onclick = () => {
    if (!projCfg) return;
    pushProjUndo();
    const gc = projCfg.gridCols || 2, gr = projCfg.gridRows || 2;
    const r = Math.floor(projSelectedIdx / gc), c = projSelectedIdx % gc;
    projCfg.points[projSelectedIdx * 2] = c / (gc - 1);
    projCfg.points[projSelectedIdx * 2 + 1] = r / (gr - 1);
    projCfg.mode = 'grid';
    renderProjCanvas();
    queueProjPatch({ points: projCfg.points.slice(), mode: 'grid' }, true);
  };

  if ($('projChannelPresets')) $('projChannelPresets').onclick = e => {
    const btn = e.target.closest('button[data-ch]');
    if (!btn || !projCfg) return;
    const ov = Math.max(0, Math.min(0.45, (Number($('projOverlap').value) || 15) / 100));
    const ch = btn.dataset.ch;
    let p = { cropLeft: 0, cropRight: 1, cropTop: 0, cropBottom: 1, blendLeft: 0, blendRight: 0, blendTop: 0, blendBottom: 0, enabled: true, mode: 'grid' };
    const slice = (total, col) => {
      const span = 1 / (total - (total - 1) * ov);
      const step = span * (1 - ov);
      return {
        cropLeft: col * step,
        cropRight: col === total - 1 ? 1 : (col * step + span),
        blendLeft: col > 0 ? ov : 0,
        blendRight: col < total - 1 ? ov : 0
      };
    };
    if (ch === '2l') Object.assign(p, slice(2, 0));
    else if (ch === '2r') Object.assign(p, slice(2, 1));
    else if (ch === '3l') Object.assign(p, slice(3, 0));
    else if (ch === '3m') Object.assign(p, slice(3, 1));
    else if (ch === '3r') Object.assign(p, slice(3, 2));
    Object.assign(projCfg, p);
    renderProjUi();
    queueProjPatch(p, true);
  };

  const RESET_SVG = '<svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><path d="M3 12a9 9 0 1 0 3-6.7L3 8"/><path d="M3 3v5h5"/></svg>';
  const syncSliderResetBtn = (id) => {
    const btn = document.querySelector(`.proj-val-reset[data-reset-for="${id}"]`);
    const el = $(id);
    if (!btn || !el) return;
    const def = Number(btn.dataset.default ?? 0);
    btn.classList.toggle('is-modified', Math.abs(Number(el.value) - def) > 1e-4);
  };
  document.querySelectorAll('.proj-val-reset').forEach(btn => {
    btn.innerHTML = RESET_SVG;
  });

  const bindProjRange = (id, key, scale, valId, fmt) => {
    const el = $(id);
    if (!el) return;
    let sliderUndoCaptured = false;
    const applyVal = (raw, immediate) => {
      if (!projCfg) return;
      el.value = String(raw);
      $(valId).textContent = fmt(raw);
      projCfg[key] = raw * scale;
      syncSliderResetBtn(id);
      if (key.startsWith('blend')) renderProjCanvas();
      queueProjPatch({ [key]: projCfg[key], enabled: true }, !!immediate);
    };
    el.addEventListener('pointerdown', () => { sliderUndoCaptured = false; });
    el.oninput = () => {
      if (!sliderUndoCaptured) { pushProjUndo(); sliderUndoCaptured = true; }
      applyVal(Number(el.value), false);
    };
    el.addEventListener('change', () => { sliderUndoCaptured = false; });
    const resetBtn = document.querySelector(`.proj-val-reset[data-reset-for="${id}"]`);
    if (resetBtn) {
      resetBtn.onclick = (e) => {
        e.preventDefault();
        e.stopPropagation();
        const def = Number(resetBtn.dataset.default ?? 0);
        if (Math.abs(Number(el.value) - def) > 1e-4) pushProjUndo();
        applyVal(def, true);
      };
    }
  };
  bindProjRange('projBlendLeft', 'blendLeft', 0.01, 'projBlendLeftVal', v => `${Math.round((v / 100) * projOutputRes()[0])}px (${v}%)`);
  bindProjRange('projBlendRight', 'blendRight', 0.01, 'projBlendRightVal', v => `${Math.round((v / 100) * projOutputRes()[0])}px (${v}%)`);
  bindProjRange('projBlendTop', 'blendTop', 0.01, 'projBlendTopVal', v => `${Math.round((v / 100) * projOutputRes()[1])}px (${v}%)`);
  bindProjRange('projBlendBottom', 'blendBottom', 0.01, 'projBlendBottomVal', v => `${Math.round((v / 100) * projOutputRes()[1])}px (${v}%)`);
  bindProjRange('projGamma', 'blendGamma', 1, 'projGammaVal', v => Number(v).toFixed(2));
  bindProjRange('projBlack', 'blackLevel', 0.01, 'projBlackVal', v => v + '%');
  bindProjRange('projBright', 'brightness', 0.01, 'projBrightVal', v => (v > 0 ? '+' + v : '' + v));
  bindProjRange('projContrast', 'contrast', 0.01, 'projContrastVal', v => v + '%');
  bindProjRange('projGainR', 'gainR', 1 / 255, 'projGainRVal', v => String(v));
  bindProjRange('projGainG', 'gainG', 1 / 255, 'projGainGVal', v => String(v));
  bindProjRange('projGainB', 'gainB', 1 / 255, 'projGainBVal', v => String(v));
  bindProjRange('projMinR', 'minR', 1 / 255, 'projMinRVal', v => String(v));
  bindProjRange('projMinG', 'minG', 1 / 255, 'projMinGVal', v => String(v));
  bindProjRange('projMinB', 'minB', 1 / 255, 'projMinBVal', v => String(v));

  if ($('projUploadMaskBtn') && $('projMaskInput')) {
    $('projUploadMaskBtn').onclick = () => $('projMaskInput').click();
    $('projMaskInput').onchange = async () => {
      const file = $('projMaskInput').files && $('projMaskInput').files[0];
      $('projMaskInput').value = '';
      if (!file) return;
      notice('projMessage', '正在上传遮罩图…');
      try {
        const hostPart = projActiveHost && projActiveHost !== 'local' ? ('&host=' + encodeURIComponent(projActiveHost)) : '';
        const res = await fetch(api + '/projection/mask?name=' + encodeURIComponent(file.name) + hostPart, {
          method: 'POST', credentials: 'same-origin', body: file
        });
        const body = await res.json();
        if (!res.ok) throw new Error(body.message || ('HTTP ' + res.status));
        projCfg = body;
        renderProjUi();
        notice('projMessage', '遮罩图已应用');
      } catch (e) { notice('projMessage', '上传遮罩失败：' + e.message, true); }
    };
  }
  if ($('projClearMaskBtn')) $('projClearMaskBtn').onclick = async () => {
    try {
      const { value } = await request('/projection/mask' + projHostQuery(), 'DELETE');
      projCfg = value;
      renderProjUi();
      notice('projMessage', '已清除遮罩图');
    } catch (e) { fail('projMessage', e, '清除遮罩失败'); }
  };

  const projCanvas = $('projCanvas');
  let projDragStartClientX = 0, projDragStartClientY = 0;
  let projDragStartPts = null;
  let projDragMoved = false;

  if (projCanvas) {
    const pointerToNorm = ev => {
      const rect = projCanvas.getBoundingClientRect();
      const cx = ev.clientX - rect.left;
      const cy = ev.clientY - rect.top;
      const { padX, padY, w, h } = projCanvasLayout(projCanvas);
      return [(cx - padX) / w, (cy - padY) / h, cx, cy];
    };
    projCanvas.addEventListener('pointerdown', ev => {
      if (projActiveTab !== 'grid') return;
      if (!projCfg || !Array.isArray(projCfg.points)) return;
      projCanvas.focus();
      const [, , cx, cy] = pointerToNorm(ev);
      const { padX, padY, w, h } = projCanvasLayout(projCanvas);
      let best = -1, bestDist = 20 * 20;
      const count = projCfg.points.length / 2;
      for (let i = 0; i < count; i++) {
        const px = padX + projCfg.points[i * 2] * w;
        const py = padY + projCfg.points[i * 2 + 1] * h;
        const d2 = (px - cx) * (px - cx) + (py - cy) * (py - cy);
        if (d2 < bestDist) { bestDist = d2; best = i; }
      }
      if (best >= 0) {
        projSelectedIdx = best;
        projDraggingIdx = best;
        projDragStartClientX = ev.clientX;
        projDragStartClientY = ev.clientY;
        projDragStartPts = projCfg.points.slice();
        projDragMoved = false;
        projCanvas.setPointerCapture(ev.pointerId);
        renderProjCanvas();
        syncSelectedPointToBox();
      }
    });
    projCanvas.addEventListener('pointermove', ev => {
      if (projActiveTab !== 'grid') return;
      if (projDraggingIdx < 0 || !projCfg || !projDragStartPts) return;
      const distPx = Math.hypot(ev.clientX - projDragStartClientX, ev.clientY - projDragStartClientY);
      if (!projDragMoved && distPx < 5) return;
      if (!projDragMoved) pushProjUndo();
      projDragMoved = true;
      const { w, h } = projCanvasLayout(projCanvas);
      const dxNorm = (ev.clientX - projDragStartClientX) / w;
      const dyNorm = (ev.clientY - projDragStartClientY) / h;
      const gc = Math.max(2, projCfg.gridCols || 2), gr = Math.max(2, projCfg.gridRows || 2);
      const targets = projAffectedIndices(projDraggingIdx, gc, gr);
      for (const idx of targets) {
        projCfg.points[idx * 2] = Math.max(0, Math.min(1, projDragStartPts[idx * 2] + dxNorm));
        projCfg.points[idx * 2 + 1] = Math.max(0, Math.min(1, projDragStartPts[idx * 2 + 1] + dyNorm));
      }
      projCfg.enabled = true;
      projCfg.mode = 'grid';
      renderProjCanvas();
      queueProjPatch({ points: projCfg.points.slice(), enabled: true, mode: 'grid', selectedPoint: projSelectedIdx }, false);
    });
    const endDrag = () => {
      const wasMoved = projDragMoved;
      projDraggingIdx = -1;
      projDragMoved = false;
      projDragStartPts = null;
      if (wasMoved && projCfg) {
        queueProjPatch({ points: projCfg.points.slice(), enabled: true, mode: 'grid', selectedPoint: projSelectedIdx }, true);
      }
    };
    projCanvas.addEventListener('pointerup', endDrag);
    projCanvas.addEventListener('pointercancel', endDrag);
    window.addEventListener('resize', () => {
      if ($('projectionModal') && !$('projectionModal').hidden) renderProjCanvas();
    });
  }

  // Global keyboard shortcuts while Projection Modal is open
  window.addEventListener('keydown', ev => {
    const modal = $('projectionModal');
    if (!modal || modal.hidden || !projCfg) return;
    if ((ev.ctrlKey || ev.metaKey) && !ev.shiftKey && ev.key.toLowerCase() === 'z') {
      ev.preventDefault();
      void performProjUndo();
      return;
    }
    if (projActiveTab !== 'grid' || !Array.isArray(projCfg.points)) return;
    const tag = (ev.target && ev.target.tagName) ? ev.target.tagName.toUpperCase() : '';
    if (tag === 'INPUT' || tag === 'SELECT' || tag === 'TEXTAREA') return;

    const gc = Math.max(2, projCfg.gridCols || 2);
    const gr = Math.max(2, projCfg.gridRows || 2);
    const count = gc * gr;
    let r = Math.floor(projSelectedIdx / gc);
    let c = projSelectedIdx % gc;

    if (ev.key === 'Home' || ev.key === 'End') {
      ev.preventDefault();
      const modes = ['single', 'row', 'col', 'all'];
      const cur = modes.indexOf(projMoveMode);
      const next = (cur + (ev.key === 'Home' ? -1 : 1) + modes.length) % modes.length;
      setProjMoveMode(modes[next]);
      return;
    }
    if (ev.key === '[' || ev.key === ']' || ev.key === '{' || ev.key === '}') {
      ev.preventDefault();
      const inc = (ev.key === ']' || ev.key === '}') ? 1 : -1;
      const nextCols = ev.shiftKey ? gc : Math.max(2, Math.min(16, gc + inc));
      const nextRows = ev.shiftKey ? Math.max(2, Math.min(16, gr + inc)) : gr;
      if (nextCols !== gc || nextRows !== gr) {
        queueProjPatch({ gridCols: nextCols, gridRows: nextRows, enabled: true }, true);
      }
      return;
    }
    if (ev.key === 'Tab') {
      ev.preventDefault();
      projSelectedIdx = (projSelectedIdx + (ev.shiftKey ? -1 : 1) + count) % count;
      renderProjCanvas();
      syncSelectedPointToBox();
      return;
    }
    const lower = ev.key.toLowerCase();
    if (lower === 'w' || lower === 'a' || lower === 's' || lower === 'd') {
      ev.preventDefault();
      if (lower === 'w') r = (r - 1 + gr) % gr;
      else if (lower === 's') r = (r + 1) % gr;
      else if (lower === 'a') c = (c - 1 + gc) % gc;
      else if (lower === 'd') c = (c + 1) % gc;
      projSelectedIdx = r * gc + c;
      renderProjCanvas();
      syncSelectedPointToBox();
      return;
    }
    if (lower === 'r') {
      ev.preventDefault();
      pushProjUndo();
      const targets = projAffectedIndices(projSelectedIdx, gc, gr);
      for (const idx of targets) {
        const rr = Math.floor(idx / gc), cc = idx % gc;
        projCfg.points[idx * 2] = cc / (gc - 1);
        projCfg.points[idx * 2 + 1] = rr / (gr - 1);
      }
      renderProjCanvas();
      queueProjPatch({ points: projCfg.points.slice() }, true);
      return;
    }

    const step = ev.shiftKey ? 0.01 : 0.001;
    let dx = 0, dy = 0;
    if (ev.key === 'ArrowLeft') dx = -step;
    else if (ev.key === 'ArrowRight') dx = step;
    else if (ev.key === 'ArrowUp') dy = -step;
    else if (ev.key === 'ArrowDown') dy = step;
    else return;
    ev.preventDefault();
    const now = Date.now();
    if (now - projLastNudgeUndoAt > 600) pushProjUndo();
    projLastNudgeUndoAt = now;
    const targets = projAffectedIndices(projSelectedIdx, gc, gr);
    for (const idx of targets) {
      projCfg.points[idx * 2] = Math.max(0, Math.min(1, projCfg.points[idx * 2] + dx));
      projCfg.points[idx * 2 + 1] = Math.max(0, Math.min(1, projCfg.points[idx * 2 + 1] + dy));
    }
    projCfg.enabled = true;
    renderProjCanvas();
    queueProjPatch({ points: projCfg.points.slice(), enabled: true, selectedPoint: projSelectedIdx }, false);
  });

  // Unified Projection Import / Export (supports both 智播系统 exports & Scalable .ol/.pol/.txt)
  if ($('projExportBtn')) $('projExportBtn').onclick = () => {
    notice('projMessage', '正在生成融合文件，请稍候…');
    const url = api + '/projection/export' + projHostQuery();
    const a = document.createElement('a');
    a.href = url;
    a.download = 'zhibo-projection-1920x1080.txt';
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => notice('projMessage', '已开始下载融合文件'), 800);
  };
  if ($('projImportBtn') && $('projImportInput')) {
    $('projImportBtn').onclick = () => $('projImportInput').click();
    $('projImportInput').onchange = () => {
      const file = $('projImportInput').files && $('projImportInput').files[0];
      $('projImportInput').value = '';
      if (!file) return;
      $('projImportBtn').disabled = true;
      notice('projMessage', '正在导入融合文件…');
      const xhr = new XMLHttpRequest();
      const hostPart = projActiveHost && projActiveHost !== 'local' ? ('&host=' + encodeURIComponent(projActiveHost)) : '';
      xhr.open('POST', api + '/projection/scalable?name=' + encodeURIComponent(file.name) + hostPart);
      xhr.withCredentials = true;
      xhr.setRequestHeader('Content-Type', 'application/octet-stream');
      xhr.upload.onprogress = ev => {
        if (ev.lengthComputable) {
          const pct = Math.round((ev.loaded * 100) / ev.total);
          notice('projMessage', pct >= 100 ? '正在解析融合数据…' : (`正在导入融合文件：${pct}%`));
        }
      };
      xhr.onload = () => {
        $('projImportBtn').disabled = false;
        try {
          const body = JSON.parse(xhr.responseText || '{}');
          if (xhr.status >= 200 && xhr.status < 300) {
            projCfg = body;
            projSavedSnapshots.set(projActiveHost, JSON.parse(JSON.stringify(body)));
            renderProjUi();
            notice('projMessage', '融合文件已导入并生效');
          } else {
            notice('projMessage', body.message || ('导入失败 (HTTP ' + xhr.status + ')'), true);
          }
        } catch (_) {
          notice('projMessage', '导入失败', true);
        }
      };
      xhr.onerror = () => {
        $('projImportBtn').disabled = false;
        notice('projMessage', '导入中断，请检查网络连接', true);
      };
      xhr.send(file);
    };
  }

  async function refreshPage() {
    if (model.loginPending) return;
    await state();
    if (model.signedIn!==true) return;
    void loadProjCluster();
    if (model.page==='/') {
      if (!model.state || model.controlRevision!==model.state.playlistRevision) await controlPlaylist();
      if (!model.settings) await loadSettings(true);
      void loadSync(true);
      if ($('previewEnabled').checked) previewVisibility();
    } else {
      await Promise.all([media(),storage(),model.draft?null:loadDraft()]);
      revealMediaAlias();
    }
  }
  route(false);renderState();renderMedia();renderDraft();renderSettings();renderSync();void refreshPage();
  setInterval(()=>{ if(!document.hidden&&model.page==='/'&&model.signedIn===true&&!model.loginPending) void state(); },1100);
  setInterval(()=>{ if(!document.hidden&&model.page==='/'&&model.signedIn===true&&!model.loginPending) void loadSync(true); },2000);
  setInterval(()=>{ if($('previewEnabled').checked&&model.signedIn===true&&model.page==='/') previewVisibility(); },2000);
})();
