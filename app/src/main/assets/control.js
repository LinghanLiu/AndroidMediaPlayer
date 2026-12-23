'use strict';
(() => {
  const $ = (id) => document.getElementById(id);
  const api = '/api/v1';
  const modes = {list:'整表循环',single:'单条循环',returnFirst:'结束回到第一条',custom:'自定义跳转'};
  const labels = {idle:'待机',loading:'加载中',preparing:'准备中',buffering:'缓冲中',ready:'就绪',playing:'播放中',paused:'已暂停',stopped:'已停止',ended:'播放结束',completed:'播放结束',error:'播放异常'};
  const own = (object,key) => Object.prototype.hasOwnProperty.call(object,key);
  const model = {page:'',signedIn:null,epoch:0,state:null,controlItems:[],etag:null,draft:null,dirty:false,conflict:false,saving:false,loadingDraft:false,media:[],uploading:false,command:false,polling:false,scrub:false,adjust:false,drag:null};
  const policy = {credentials:'same-origin',mode:'same-origin',cache:'no-store',redirect:'error'};
  const node = (tag, value) => {
    const el = document.createElement(tag);
    if (value !== undefined) el.textContent = value;
    return el;
  };
  function notice(id, value, error = false) {
    $(id).textContent = value;
    $(id).classList.toggle('error', error);
  }
  const option = (value, label) => { const el = node('option', label); el.value = value; return el; };
  const modeOptions = (select) => select.replaceChildren(...Object.entries(modes).map(([id,label]) => option(id,label)));
  modeOptions($('controlMode')); modeOptions($('editMode'));
  class HttpError extends Error {
    constructor(status, message) { super(message); this.status = status; }
  }
  async function request(path, method = 'GET', body, headers = {}) {
    const epoch = model.epoch;
    const local = new AbortController();
    const timer = setTimeout(()=>local.abort(),10000);
    let res;
    try { res = await fetch(api + path, {
      ...policy, method,
      headers: body === undefined ? headers : {'Content-Type':'application/json', ...headers},
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: local.signal
    }); } finally { clearTimeout(timer); }
    let value = null;
    if (res.status !== 204 && /^application\/json\b/i.test(res.headers.get('Content-Type') || '')) value = await res.json();
    if (epoch !== model.epoch) throw new HttpError(0, '会话已变更，请重试。');
    if (res.status === 401 && path !== '/session') lock(model.signedIn === true ? '管理会话已过期，请重新登录。' : '请登录后使用管理功能。');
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
    if (model.dirty) {
      model.etag = null;
      model.conflict = true;
    }
    model.state = null;
    model.controlItems = [];
    model.controlRevision = null;
    model.media = [];
    if (!model.dirty) { model.etag = null; model.draft = null; }
    $('file').value = '';
    $('pickEntry').replaceChildren(option('','列表未读取'));
    notice('controlMessage','');
    notice('mediaMessage','');
    notice('listMessage','');
    renderMedia(); renderDraft(); renderState(); visibility();
    notice('authMessage', reason + (model.dirty ? ' 本标签页还有未保存的草稿。' : ''));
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
    renderDraft();
    if (model.dirty && model.conflict) notice('listMessage','原草稿仍在本页，未自动保存。请核对草稿，再重新读取设备列表。',true);
  }
  const loginButton = $('auth').querySelector('button');
  loginButton.disabled = false;
  $('auth').addEventListener('submit', async (e) => {
    e.preventDefault();
    if (loginButton.disabled) return;
    let username = $('username').value;
    let password = $('password').value;
    $('username').value = '';
    $('password').value = '';
    if (!username || !password) return;
    loginButton.disabled = true;
    model.epoch++; // Ignore older reads while the explicit login establishes a new session.
    notice('authMessage','正在登录…');
    try {
      const pending = request('/session','POST',{username,password});
      username = ''; password = '';
      const {value} = await pending;
      if (value?.authenticated !== true) throw new Error('session response');
      unlock();
      notice('authMessage','');
      await refreshPage();
    } catch (error) {
      visibility();
      const authFailure = error.status === 400 || error.status === 401 || error.status === 403;
      notice('authMessage', authFailure ? '用户名或密码不正确，请重试。' :
        error.status === 429 ? '登录尝试过多，请稍后再试。' : '暂时无法登录，请检查连接后重试。', true);
      if (authFailure) $('username').focus();
    } finally { loginButton.disabled = false; }
  });
  $('logout').addEventListener('click', async () => {
    if (model.dirty && !confirm('退出后草稿只保留在此标签页。确定退出？')) return;
    try { await request('/session','DELETE'); lock('已退出管理。'); }
    catch (error) {
      if (error.status === 401) lock('管理会话已经结束，请重新登录。');
      else fail(model.page === '/' ? 'controlMessage' : 'listMessage',error,'未能退出');
    }
  });
  function route(load = true) {
    model.page = location.pathname === '/playlist' ? '/playlist' : '/';
    for (const id of ['navControl','navPlaylist']) {
      const link = $(id);
      if (link.getAttribute('href') === model.page) link.setAttribute('aria-current','page');
      else link.removeAttribute('aria-current');
    }
    const isControl = model.page === '/';
    const title = isControl ? '设备控制' : '播放列表';
    $('publicTitle').textContent=title;
    $('publicDescription').textContent=isControl
      ? '播放控制、音量与画面设置。管理功能仅对已登录用户开放。'
      : '素材库、播放顺序与跳转设置。登录后才能查看或修改播放列表。';
    document.title = title + ' · AndroidMediaPlayer';
    visibility();
    if (load && model.signedIn !== false) void refreshPage();
  }
  document.addEventListener('click',(e) => {
    const link = e.target.closest('a[data-route]');
    if (!link || e.defaultPrevented || e.metaKey || e.altKey || e.ctrlKey || e.shiftKey || e.button !== 0) return;
    e.preventDefault();
    if (link.pathname === model.page) return;
    history.pushState(null,'',link.pathname); route(); window.scrollTo(0,0);
  });
  window.addEventListener('popstate',() => route());
  window.addEventListener('beforeunload',(e) => {
    if (!model.dirty) return;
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
    $('now').textContent = entry?.name || (s?.entryId ? '当前条目 ' + s.entryId : '暂无播放条目');
    $('status').textContent = s ? (labels[s.status] || s.status || '未知状态') : '未取得状态';
    $('blankNote').textContent = s?.blank ? '设备画面已黑屏' : '';
    $('online').textContent = unavailable ? (model.stateStale ? '连接中断 · 上次状态' : '等待设备') : '设备已连接';
    $('logout').hidden = model.signedIn !== true;
    $('blank').textContent = s?.blank ? '取消黑屏' : '启用黑屏';
    $('blank').disabled = unavailable || model.command;
    $('controlMode').disabled = unavailable || model.command;
    $('controlMode').value = own(modes,s?.mode) ? s.mode : '';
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
    $('playEntry').disabled = unavailable || model.command || !$('pickEntry').value;
  }
  async function state() {
    if (model.polling || model.signedIn === false) return;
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
    const revision = model.state?.playlistRevision;
    if (model.fetchingControl) return;
    model.fetchingControl = true;
    try {
      const {value} = await request('/playlist');
      if (!Array.isArray(value?.items)) throw new Error('playlist');
      model.controlItems = value.items;
      model.controlRevision = revision;
      const pick = $('pickEntry');
      const previous = pick.value;
      const options = model.controlItems.map((item) => option(item.entryId,item.name || item.mediaId));
      pick.replaceChildren(...(options.length ? options : [option('','列表为空')]));
      if (model.controlItems.some((item) => item.entryId === previous)) pick.value = previous;
      renderState();
    } catch (e) { fail('controlMessage',e,'列表未能读取'); }
    finally { model.fetchingControl = false; }
  }
  async function playback(action, args = {}) {
    if (model.command || model.signedIn === false || model.stateStale || !model.state) return;
    model.command = true; renderState();
    notice('controlMessage','正在提交指令…');
    try {
      const {value} = await request('/playback','POST',{action,...args});
      notice('controlMessage','设备已接收指令，正在等待回报…');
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
        else if (result?.status === 'completed') notice('controlMessage','设备已报告指令执行完成。');
        else notice('controlMessage','设备已接收，但还没回报执行结果。请刷新设备后判断是否重试。',true);
      } else notice('controlMessage','设备已接收指令，播放状态以设备回报为准。');
      await state();
    } catch (error) { fail('controlMessage',error,'未能确认指令，请先查看设备状态'); }
    finally { model.command = false; renderState(); }
  }
  $('pickEntry').onchange = renderState;
  $('playEntry').onclick = () => playback('play',{entryId:$('pickEntry').value});
  $('reloadControl').onclick = () => { void state(); void controlPlaylist(); };
  $('transport').onclick = (e) => { if (e.target.dataset.action) void playback(e.target.dataset.action); };
  $('blank').onclick = () => playback(model.state?.blank ? 'unblank':'blank');
  $('controlMode').onchange = () => playback('mode',{mode:$('controlMode').value});
  $('seek').oninput = () => { model.scrub=true; $('elapsed').textContent=formatTime(Number($('seek').value)); };
  $('seek').onchange = () => { model.scrub=false; void playback('seek',{positionMs:Number($('seek').value)}); };
  $('seek').onpointercancel = $('seek').onblur = () => { model.scrub=false; renderState(); };
  $('volume').oninput = () => { model.adjust=true; $('volumeText').textContent=$('volume').value+'%'; };
  $('volume').onchange = () => { model.adjust=false; void playback('volume',{volume:Number($('volume').value)}); };
  $('volume').onpointercancel = $('volume').onblur = () => { model.adjust=false; renderState(); };

  function bytes(size) {
    if (!Number.isFinite(size)) return '';
    if (size < 1024) return size + ' B';
    if (size < 1048576) return (size/1024).toFixed(1) + ' KiB';
    return (size/1048576).toFixed(1) + ' MiB';
  }
  function renderMedia() {
    const list = $('mediaItems'); list.replaceChildren();
    if (!model.media.length) list.append(node('li','暂无素材'));
    for (const item of model.media) {
      const label = node('div');
      label.append(node('strong',item.name),node('p',bytes(item.size)));
      label.lastChild.className='muted';
      const add = node('button','选入列表');
      add.disabled = !model.draft || !model.etag || model.saving || model.loadingDraft || model.signedIn === false;
      add.onclick = () => {
        if (add.disabled) return;
        const random = crypto.getRandomValues(new Uint8Array(16));
        const id = Array.from(random,(b)=>b.toString(16).padStart(2,'0')).join('');
        model.draft.items.push({entryId:id,mediaId:item.id,name:item.name});
        change();
        $('mediaMessage').textContent='已选入草稿，保存后才会提交。';
      };
      const row = node('li'); row.className='inline';
      row.append(label,add); list.append(row);
    }
    $('upload').disabled = model.uploading || model.signedIn === false;
  }
  async function media() {
    try {
      const {value} = await request('/media');
      if (!Array.isArray(value?.items)) throw new Error('media');
      model.media=value.items;
      renderMedia(); return true;
    } catch (e) { fail('mediaMessage',e,'素材未能刷新'); return false; }
  }
  $('reloadMedia').onclick = async () => { if (await media()) notice('mediaMessage','素材库已刷新。'); };
  $('uploadForm').addEventListener('submit', async (e) => {
    e.preventDefault();
    const file = $('file').files[0];
    if (!file || model.uploading || model.signedIn === false) return;
    model.uploading=true; renderMedia();
    const epoch=model.epoch;
    const bar=$('uploadProgress'); bar.hidden=false; bar.removeAttribute('value');
    notice('mediaMessage','正在上传到设备素材库…');
    try {
      await new Promise((resolve,reject) => {
        const xhr=new XMLHttpRequest();
        xhr.open('POST',api+'/media/uploads');
        xhr.setRequestHeader('Content-Type','application/octet-stream');
        xhr.setRequestHeader('X-Filename',encodeURIComponent(file.name));
        xhr.upload.onprogress=(event) => { if (event.lengthComputable && event.total) bar.value=100*event.loaded/event.total; };
        xhr.onerror=()=>reject(new Error('network'));
        xhr.ontimeout=()=>reject(new Error('timeout'));
        xhr.onload=()=> {
          if (epoch !== model.epoch) return reject(new HttpError(0,'会话已变更。'));
          if (xhr.status === 401) { lock('管理会话已过期，请重新登录。'); return reject(new HttpError(401,'登录已过期')); }
          if (xhr.status>=200 && xhr.status<300) return resolve();
          let detail;
          try { detail=JSON.parse(xhr.responseText)?.error?.message; } catch { /* non-JSON response */ }
          reject(new HttpError(xhr.status,detail || 'HTTP '+xhr.status));
        };
        xhr.send(file);
      });
      $('file').value='';
      const refreshed=await media();
      if (epoch===model.epoch) notice('mediaMessage',refreshed?'已上传入库。点击「选入列表」再保存，才会加入播放列表。':'上传已完成。素材列表未刷新，请点击「刷新素材」。',!refreshed);
    } catch (error) { fail('mediaMessage',error,'未能确认上传，请刷新素材库再决定是否重传'); }
    finally { model.uploading=false; bar.hidden=true; renderMedia(); }
  });
  function normalized(value) {
    if (!Array.isArray(value?.items) || !own(modes,value.mode)) throw new Error('playlist');
    let items=value.items.map(({entryId,mediaId,name})=>({entryId,mediaId,name}));
    const ids=new Set(items.map(item=>item.entryId));
    const customNext=Object.create(null);
    for (const [from,to] of Object.entries(value.customNext || {})) {
      if (ids.has(from) && ids.has(to)) customNext[from]=to;
    }
    return {items,mode:value.mode,customNext};
  }
  function change() {
    model.dirty=true;
    if (!model.conflict) notice('listMessage','');
    renderDraft(); renderMedia();
  }
  function move(from,to) {
    const items=model.draft.items;
    if (model.saving || model.loadingDraft || from<0 || to<0 || from===to || from>=items.length || to>=items.length) return;
    items.splice(to,0,items.splice(from,1)[0]);
    change();
    $('listItems').children[to]?.querySelector('button:not(:disabled)')?.focus();
  }
  function remove(entryId) {
    model.draft.items=model.draft.items.filter(item=>item.entryId!==entryId);
    for (const [from,to] of Object.entries(model.draft.customNext)) {
      if (from===entryId || to===entryId) delete model.draft.customNext[from];
    }
    change();
  }
  function renderDraft() {
    const {dirty,conflict,etag,saving,loadingDraft}=model;
    const draft=model.signedIn === true ? model.draft : null;
    const locked = !draft || !etag || saving || loadingDraft || model.signedIn === false;
    $('dirty').textContent=saving?'保存中':conflict?'版本冲突':dirty?'未保存':draft?'与设备同步':'未读取';
    $('editMode').disabled=locked;
    $('editMode').value=draft?.mode || '';
    $('save').disabled=locked || !dirty || conflict;
    $('reloadPlaylist').disabled=saving || loadingDraft || model.signedIn === false;
    const list=$('listItems'); list.replaceChildren();
    if (!draft?.items.length) list.append(node('li',draft?'列表为空，可从素材库选入。':'读取设备列表后可开始编辑。'));
    draft?.items.forEach((item,index) => {
      const row=node('li'); row.draggable=!locked;
      const itemName=(entry)=>entry.name || model.media.find(m=>m.id===entry.mediaId)?.name || entry.mediaId;
      row.append(node('strong',(index+1)+'. '+itemName(item)));
      const buttons=node('div'); buttons.className='btn-row';
      for (const [caption,disabled,action] of [
        ['上移',index===0,()=>move(index,index-1)],
        ['下移',index===draft.items.length-1,()=>move(index,index+1)],
        ['移除',false,()=>remove(item.entryId)]
      ]) {
        const button=node('button',caption); button.disabled=locked||disabled; button.onclick=action;
        button.setAttribute('aria-label', itemName(item) + '：' + caption); buttons.append(button);
      }
      row.append(buttons);
      if (draft.mode==='custom') {
        const select=node('select'); select.disabled=locked;
        select.setAttribute('aria-label',itemName(item)+' 播毕后跳转');
        select.append(option('','按列表顺序（默认）'));
        draft.items.forEach((target,i)=>select.append(option(target.entryId, '跳转到 '+(i+1)+'. '+itemName(target))));
        select.value=draft.customNext[item.entryId] || '';
        select.onchange=()=> {
          if (select.value) draft.customNext[item.entryId]=select.value;
          else delete draft.customNext[item.entryId];
          model.dirty=true;
          $('dirty').textContent=model.conflict?'版本冲突':'未保存';
          $('save').disabled=model.conflict;
          if (!model.conflict) notice('listMessage','');
        };
        row.append(select);
      }
      row.ondragstart=(e)=> { if (locked) return; model.drag=item.entryId; e.dataTransfer.effectAllowed='move'; e.dataTransfer.setData('text/plain','playlist-item'); };
      row.ondragover=(e)=> { if (!locked && model.drag && model.drag!==item.entryId) { e.preventDefault(); row.classList.add('over'); } };
      row.ondragleave=()=>row.classList.remove('over');
      row.ondrop=(e)=> { if (!locked && model.drag) { e.preventDefault(); const id=model.drag; model.drag=null; row.classList.remove('over'); move(draft.items.findIndex(x=>x.entryId===id),index); } };
      row.ondragend=()=> { model.drag=null; for (const item of list.children) item.classList.remove('over'); };
      list.append(row);
    });
  }
  async function loadDraft(allowDiscard = false) {
    if (model.loadingDraft || model.saving || (model.dirty&&!allowDiscard)) return;
    model.loadingDraft=true; renderDraft(); renderMedia();
    try {
      const {value,etag}=await request('/playlist');
      if (!etag || etag.startsWith('W/')) throw new HttpError(0,'设备没有返回可用于保存的 ETag。');
      model.draft=normalized(value);
      model.etag=etag; model.dirty=false; model.conflict=false;
      notice('listMessage','已读取设备列表。');
    } catch (error) { fail('listMessage',error,'未能读取列表'); }
    finally { model.loadingDraft=false; renderDraft(); renderMedia(); }
  }
  $('reloadPlaylist').onclick=()=> {
    if (model.dirty && !confirm('重新读取会放弃本页未保存的草稿，确定继续？')) return;
    void loadDraft(true);
  };
  $('editMode').onchange=()=> { if (model.draft) { model.draft.mode=$('editMode').value; change(); } };
  $('save').onclick=async ()=> {
    if (!model.etag || !model.draft || model.saving || model.conflict) return;
    model.saving=true; renderDraft(); renderMedia();
    try {
      const draft=normalized(model.draft);
      const {value,etag}=await request('/playlist','PUT',draft,{'If-Match':model.etag});
      model.draft=normalized(value);
      model.etag=etag && !etag.startsWith('W/') ? etag : null;
      model.dirty=false; model.controlRevision=null;
      notice('listMessage',model.etag?'已保存到设备。':'设备已接受保存；请重新读取列表后再编辑。',!model.etag);
    } catch (error) {
      if (error.status===409 || error.status===412) {
        model.conflict=true;
        notice('listMessage','设备列表已被修改。草稿仍在本页，未覆盖设备。请核对草稿，再重新读取设备列表。',true);
      } else fail('listMessage',error,'未能确认保存，请查看设备列表');
    } finally { model.saving=false; renderDraft(); renderMedia(); }
  };
  async function refreshPage() {
    await state();
    if (model.signedIn !== true) return;
    if (model.page==='/') { if (!model.state || model.controlRevision !== model.state.playlistRevision) await controlPlaylist(); }
    else { await Promise.all([media(),model.draft?null:loadDraft()]); }
  }
  route(false); renderState(); renderMedia(); renderDraft(); void refreshPage();
  setInterval(()=> { if (!document.hidden && model.page==='/' && model.signedIn!==false) void state(); },1100);
})();
