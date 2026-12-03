import {randomUUID} from 'node:crypto';
import assert from 'node:assert/strict';
import {pathToFileURL} from 'node:url';
const e=process.env;
const {McpToolRegistry}=await import(pathToFileURL(e.POCKET_RUNTIME_DIR+'/src/mcp.ts'));
const m=new McpToolRegistry();
try {
  await m.refresh([{id:'t3',name:'T3',url:e.POCKET_TEST_URL,authMode:'bearer',bearerToken:e.POCKET_TEST_TOKEN}]);
  assert.deepEqual(m.errorsForSettings(),[]);
  assert.deepEqual(m.toolNames,['mcp_t3_t3_context','mcp_t3_t3_threads']);
  const tool=async(name,args)=>{
    const r=await m.tools.find(t=>t.name==='mcp_t3_t3_'+name).execute('real-smoke',args);
    assert.equal(r.isError,false,JSON.stringify(r));
    return JSON.parse(r.content[0].text);
  };
  const l=await tool('threads',{});assert.ok(l.threads.some(t=>t.threadId===e.POCKET_TEST_THREAD));
  const r=await tool('context',{threadId:e.POCKET_TEST_THREAD});
  assert.equal(r.thread.title,'Pocket Agent read-only smoke test');
  console.log('Verified Pocket Agent MCP → HTTPS bridge → authenticated, real T3: list and read.');
  await m.refresh([{id:'t3',name:'T3',url:e.POCKET_WRITE_URL,authMode:'bearer',bearerToken:e.POCKET_TEST_TOKEN}]);
  assert.ok(m.toolNames.includes('mcp_t3_t3_run'));
  const receipt=await tool('run',{threadId:e.POCKET_TEST_THREAD,task:'Compute 7 + 5.',operationId:randomUUID()});
  assert.ok(receipt.runId);
  for(let i=0;i<28;i++){
    const d=await tool('context',{threadId:e.POCKET_TEST_THREAD});
    if(d.thread.status==='completed'&&d.messages.some(x=>x.text?.includes('fixture answer: 12'))){
      console.log('Verified real T3 queued and completed a simulated Pi task from Pocket Agent.');break;
    }
    if(['failed','cancelled','interrupted'].includes(d.thread.status)||i===27)throw Error('Real T3 task did not complete: '+JSON.stringify(d));
    await new Promise(r=>setTimeout(r,500));
  }
}finally{await m.close();}
