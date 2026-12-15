import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {parseHTML} from '../../runtime/node_modules/linkedom/esm/index.js';

const tick=()=>new Promise(resolve=>setImmediate(resolve));

test('mobile wake control is present in every speech mode and follows native confirmation',async t=>{
  const {window,document}=parseHTML(await readFile(new URL('../index.html',import.meta.url),'utf8'));
  Object.assign(globalThis,{window,document,innerWidth:390,innerHeight:844,
    localStorage:{getItem:()=>null,setItem:()=>{}},requestAnimationFrame:()=>1});
  t.mock.method(globalThis,'setInterval',()=>0);
  window.HTMLElement.prototype.close=function(){this.open=false;};
  Object.defineProperty(window.HTMLSelectElement.prototype,'value',{
    configurable:true,get(){return this._value??this.options[0]?.value??'';},set(value){this._value=value;}
  });
  const preferences={stt:'system',wake:false,provider:'none'};
  const pending=[];
  window.PocketNative={request(id,path,raw){
    const body=JSON.parse(raw);
    if(path==='/native/action'&&['wake-on','wake-off'].includes(body.action)){
      pending.push({id,action:body.action});
      return;
    }
    if(path==='/native/preferences')Object.assign(preferences,body);
    const response=path==='/native/snapshot'?{state:{},preferences:{...preferences}}
      :path==='/api/provider/status'?{voice:{},voiceAccount:false,auth:{state:'idle'}}:{};
    queueMicrotask(()=>window.pocketReply(id,response,null));
  }};
  await import('../native-app.js');
  await tick();
  document.querySelector('[data-action="settings"]').onclick();
  const voiceRow=[...document.querySelectorAll('#settings-screen button')]
    .find(button=>button.querySelector('.settings-row-label')?.textContent==='Voice & wake word');
  assert.ok(voiceRow);
  voiceRow.onclick();
  for(const mode of ['system','groq','deepgram','codex']){
    const recognizer=document.querySelector('#settings-screen select');
    recognizer.value=mode;
    recognizer.onchange();
    await tick();
    assert.equal(preferences.stt,mode);
    assert.ok(document.querySelector('#local-wake'),mode+' must expose Hey Jarvis');
  }

  const control=document.querySelector('#local-wake');
  control.checked=true;
  control.onchange();
  assert.equal(pending[0].action,'wake-on');
  assert.equal(control.checked,false,'do not arm visually before a native event');
  window.pocketReply(pending.shift().id,null,'Android denied background listening');
  await tick();
  assert.equal(control.checked,false,'a failed enable stays off');
  assert.equal(document.querySelector('#notice').textContent,'Android denied background listening');

  control.checked=true;
  control.onchange();
  window.pocketReply(pending.shift().id,{},null);
  await tick();
  assert.equal(control.checked,false,'bridge success is not consent or service startup');
  window.pocketEvent('wake',{enabled:true});
  assert.equal(control.checked,true);
  control.checked=false;
  control.onchange();
  assert.equal(pending[0].action,'wake-off');
  window.pocketReply(pending.shift().id,null,'Could not stop');
  await tick();
  assert.equal(control.checked,true,'a failed stop stays on');
  window.pocketEvent('wake',{enabled:false});
  assert.equal(control.checked,false);
});
