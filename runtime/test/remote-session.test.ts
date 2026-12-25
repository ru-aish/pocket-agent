import test from 'node:test';
import assert from 'node:assert/strict';
import {PocketRuntime} from '../src/runtime.js';

const session='11111111-1111-1111-1111-111111111111',next='22222222-2222-2222-2222-222222222222';
const wait=()=>new Promise(resolve=>setImmediate(resolve));
function fixture(){
  const calls:any[]=[],released:string[]=[],results:any[]=[];
  const host:any={
    remoteCalls:new Map(),
    remoteToolCall:PocketRuntime.prototype.remoteToolCall,
    revokeRemoteSession:PocketRuntime.prototype.revokeRemoteSession,
    authorizePhone(){},dropPriorImages(){},
    releaseScreen(owner:string){released.push(owner);return {status:'released'};},
    ensureDisplay(_owner:string,signal:AbortSignal){return new Promise((_resolve,reject)=>signal.addEventListener('abort',()=>reject(Error('cancelled')),{once:true}));},
    call(_method:string,payload:any){calls.push(payload);return {status:'ok'};},
    emit(event:any){results.push(event);}
  };
  return {host,calls,released,results};
}
test('remote session allows app listing, rejects shell exec, physical and non-native tools',async()=>{
  const {host,calls,results}=fixture();
  assert.throws(()=>host.remoteToolCall(session,'a','phone_shell',{action:'exec',command:'id'}),/denied/);
  assert.throws(()=>host.remoteToolCall(session,'b','phone_shell',{action:'capture',display_id:0}),/denied/);
  assert.throws(()=>host.remoteToolCall(session,'c','phone_observe',{display_target:'physical'}),/denied/);
  assert.throws(()=>host.remoteToolCall(session,'d','subagent',{}),/not available/);
  host.remoteToolCall(session,'e','phone_apps',{});
  await wait();
  assert.equal(calls.length,1);
  assert.equal(calls[0].owner,'remote-mcp:'+session);
  assert.equal(results[0].requestId,'e');
});
test('remote revocation aborts display queue and prevents native dispatch; session owners are independent',async()=>{
  const {host,calls,released,results}=fixture();
  host.remoteToolCall(session,'a','phone_observe',{});
  assert.throws(()=>host.remoteToolCall(session,'b','phone_apps',{}),/busy/);
  await wait();
  host.revokeRemoteSession(session);
  host.remoteToolCall(next,'c','phone_apps',{});
  await wait();
  assert.equal(calls.length,1);
  assert.equal(calls[0].owner,'remote-mcp:'+next);
  assert.ok(released.includes('remote-mcp:'+session));
  assert.ok(!released.includes('remote-mcp:'+next));
  assert.equal(results.find(event=>event.requestId==='a').result.isError,true);
});
