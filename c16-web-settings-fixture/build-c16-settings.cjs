'use strict';
const assert=require('node:assert/strict');
const fs=require('node:fs');
const path=require('node:path');
const crypto=require('node:crypto');
const [base,dst]=process.argv.slice(2);
const css=fs.readFileSync(path.join(base,'control.css'),'utf8');
assert.equal(crypto.createHash('sha256').update(css).digest('hex'),'a019c8b2ca225c9d1952b91105b7872c94965db7796423233ff70cf5e4caebe7');
const patch=`
/* C16: one aligned label/control grid in the existing playback panel. */
#settingsCard{--setting-label:5.25rem;--setting-meta:2.7rem;--setting-gap:8px}
#settingsCard .control-strip{display:grid;grid-template-columns:minmax(0,1fr);gap:3px;margin-top:9px;padding-top:4px;border-top:1px solid var(--line)}
#settingsCard .control-strip>div,#settingsCard #settingsJumps .setting{
  display:grid;grid-template-columns:var(--setting-label) minmax(0,1fr) var(--setting-meta);
  gap:0 var(--setting-gap);align-items:center;min-width:0;min-height:44px
}
#settingsCard .control-strip label,#settingsCard #settingsJumps label{grid-column:1;white-space:nowrap;text-align:left}
#settingsCard .control-strip :is(select,input),#settingsCard #settingsJumps select{
  grid-column:2;min-width:0;width:100%;max-width:100%;margin:0;box-sizing:border-box
}
#settingsCard .control-strip :is(output,span[aria-hidden]){
  grid-column:3;min-width:0;justify-self:end;text-align:right;
  color:var(--muted);font-variant-numeric:tabular-nums
}
#settingsCard #settingsJumps label{overflow:hidden;text-overflow:ellipsis}
#settingsCard #settingsJumps .setting{margin-top:3px}
#settingsCard #settingsJumps+.btn-row{margin-top:7px;padding-left:calc(var(--setting-label) + var(--setting-gap))}
@media(max-width:490px){#settingsCard{--setting-label:4.75rem;--setting-meta:2.4rem;--setting-gap:6px}}
`;
fs.writeFileSync(path.join(dst,'control.css'),css+patch,{flag:'wx'});
