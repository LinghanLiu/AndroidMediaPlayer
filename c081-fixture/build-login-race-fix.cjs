'use strict';
const assert=require('node:assert/strict');
const fs=require('node:fs');
const [src,final]=process.argv.slice(2);
let s=fs.readFileSync(src,'utf8');
function patch(old,next) { assert.equal(s.split(old).length,2,old);s=s.replace(old,next); }
patch("const model = {page:'',signedIn:null,epoch:0", "const model = {page:'',signedIn:null,loginPending:false,epoch:0");
patch("if (res.status === 401 && path !== '/session') lock(", "if (res.status === 401 && path !== '/session' && !model.loginPending) lock(");
patch("    if (loginButton.disabled) return;", "    if (loginButton.disabled || model.loginPending || model.signedIn===true) return;");
patch("    loginButton.disabled = true;\n    model.epoch++; // Ignore older reads while the explicit login establishes a new session.",
      "    loginButton.disabled = true;\n    model.loginPending=true;\n    // Invalidate the startup probe and suspend anonymous reads during login.\n    const submitEpoch=++model.epoch;");
patch("      const {value} = await pending;\n      if (value?.authenticated !== true)",
      "      const {value} = await pending;\n      if (submitEpoch!==model.epoch) return;\n      if (value?.authenticated !== true)");
patch("    } catch (error) {\n      visibility();\n      const authFailure",
      "    } catch (error) {\n      if (submitEpoch!==model.epoch) return;\n      visibility();\n      const authFailure");
patch("    } finally { loginButton.disabled = false; }",
      "    } finally { model.loginPending=false;loginButton.disabled=false; }");
patch("  $('logout').addEventListener('click', async () => {",
      "  $('logout').addEventListener('click', async () => {\n    if (model.loginPending || model.signedIn!==true) return;");
patch("if (model.polling || model.signedIn === false) return;", "if (model.polling || model.loginPending || model.signedIn === false) return;");
patch("  async function refreshPage() {\n    await state();","  async function refreshPage() {\n    if (model.loginPending) return;\n    await state();");
patch("if(!document.hidden&&model.page==='/'&&model.signedIn!==false) void state();",
      "if(!document.hidden&&model.page==='/'&&model.signedIn===true&&!model.loginPending) void state();");
fs.writeFileSync(final,s,{flag:'wx'});
