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
  const second=await tool('run',{threadId:e.POCKET_TEST_THREAD,task:'Return the long smoke result.',operationId:randomUUID()});
  assert.notEqual(receipt.runId,second.runId);
  const context=args=>tool('context',{threadId:e.POCKET_TEST_THREAD,...args});
  for(const runId of [receipt.runId,second.runId]){
    for(let i=0;i<32;i++){
      const {run}=await context({runId});
      assert.equal(run.runId,runId);
      if(run.status==='completed')break;
      if(['failed','cancelled','interrupted'].includes(run.status)||i===31)throw Error('Real T3 task did not complete: '+JSON.stringify(run));
      await new Promise(r=>setTimeout(r,500));
    }
  }
  const messages=[];
  let afterPosition;
  for(let n=0;n<10;n++){
    const page=await context(afterPosition===undefined?{}:{afterPosition});
    messages.push(...page.messages);
    if(!page.hasMore)break;
    assert.ok(page.nextPosition!==null&&page.nextPosition!==afterPosition);
    afterPosition=page.nextPosition;
  }
  assert.ok(messages.some(x=>x.runId===receipt.runId&&x.text?.includes('fixture answer: 12')));
  const long=messages.find(x=>x.runId===second.runId&&x.text?.startsWith('Long fixture result: '));
  assert.ok(long?.truncated);
  const tail=(await context({itemId:long.itemId,textOffset:long.nextTextOffset})).message;
  assert.equal(tail.runId,second.runId);assert.equal(tail.nextTextOffset,null);
  assert.equal(long.text+tail.text,'Long fixture result: '+('abcdefghij'.repeat(140))+' END.');
  console.log('Verified real T3: two runs tracked by receipt, paginated output, and full long-message continuation.');
}finally{await m.close();}
