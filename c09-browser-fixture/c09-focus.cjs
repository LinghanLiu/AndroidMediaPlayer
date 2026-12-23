'use strict';
const fs=require('node:fs');
const path=require('node:path');
const assert=require('node:assert/strict');
const dir=path.resolve(__dirname,'../handoff/c09-web');
const p=path.join(dir,'control.js');
let s=fs.readFileSync(p,'utf8');
function repl(a,b){assert.equal(s.split(a).length,2,a);s=s.replace(a,b);}
repl("    refresh:'M20 8V4l-3 3m3 1a8 8 0 1 0 0 8'","    refresh:'M20 8V4l-3 3m3 1a8 8 0 1 0 0 8',\n    upload:'M12 16V4m-5 5 5-5 5 5M4 16v4h16v-4'");
repl("  for (const button of document.querySelectorAll('button[data-icon]')) useIcon(button,button.dataset.icon,button.textContent.trim());",
`  for (const button of document.querySelectorAll('button[data-icon]')) useIcon(button,button.dataset.icon,button.textContent.trim());
  for (const button of document.querySelectorAll('button[data-with-icon]')) {
    const label=button.textContent.trim();
    button.setAttribute('aria-label',label);button.title=label;button.classList.add('icon-with-text');
    button.replaceChildren(icon(button.dataset.withIcon),node('span',label));
  }`);
repl("    const id=items[from].entryId;\n    items.splice", "    const id=items[from].entryId;\n    const preferred=document.activeElement?.dataset.rowAction;\n    items.splice");
repl("    row?.querySelector('button:not(:disabled)')?.focus();","    restoreRowFocus(row,preferred);");
repl("  function remove(entryId) {",`  function restoreRowFocus(row,preferred) {
    if(!row) return;
    const targets=Array.from(row.querySelectorAll('button:not(:disabled)'));
    (targets.find(button=>button.dataset.rowAction===preferred)||targets[0])?.focus();
  }
  function remove(entryId) {`);
repl("        const accessible=name+'：'+caption;","        button.dataset.rowAction=caption==='上移'?'up':caption==='下移'?'down':'remove';\n        const accessible=name+'：'+caption;");
repl("    const list=$('controlItems'); list.replaceChildren();",
`    const list=$('controlItems');
    const active=document.activeElement;
    const oldRow=active&&list.contains(active)?active.closest('li[data-entry-id]'):null;
    const oldAction=oldRow?active.dataset.rowAction:null;
    list.replaceChildren();`);
repl("      play.setAttribute('aria-label','播放 '+name);","      play.setAttribute('aria-label','播放 '+name);play.dataset.rowAction='play';");
repl("      play.disabled=!exists || !model.state || model.stateStale || model.command;",
"      play.disabled=!exists || !model.state || model.stateStale;\n      play.setAttribute('aria-disabled',String(play.disabled||model.command));");
repl("        const action=delta<0?'上移':'下移';useIcon(button,delta<0?'up':'down',name+'：'+action);",
"        const action=delta<0?'上移':'下移';button.dataset.rowAction=delta<0?'up':'down';useIcon(button,button.dataset.rowAction,name+'：'+action);");
repl("    if (filter&&!list.children.length) list.append(node('li','没有匹配的条目。'));",
`    if (filter&&!list.children.length) list.append(node('li','没有匹配的条目。'));
    if (oldRow&&oldAction) restoreRowFocus(Array.from(list.children).find(row=>row.dataset.entryId===oldRow.dataset.entryId),oldAction);`);
fs.writeFileSync(p,s);
for(const name of ['index.html','playlist.html','library.html']) {
 const file=path.join(dir,name);
 let html=fs.readFileSync(file,'utf8');
 assert.match(html,/id="upload">上传入库/);
 fs.writeFileSync(file,html.replace('id="upload">','id="upload" data-with-icon="upload">'));
}
fs.appendFileSync(path.join(dir,'control.css'),`
.icon-with-text{display:inline-flex;align-items:center;gap:5px}
button[aria-disabled=true]:not(:disabled){opacity:.58;cursor:not-allowed}
`);
