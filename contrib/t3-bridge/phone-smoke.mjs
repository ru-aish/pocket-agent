import assert from 'node:assert/strict';
import {pathToFileURL} from 'node:url';
const e=process.env;
const {McpToolRegistry}=await import(pathToFileURL(e.POCKET_RUNTIME_DIR+'/src/mcp.ts'));
assert.equal((await fetch(e.POCKET_TEST_URL,{method:'POST',body:'{}'})).status,401);
assert.equal((await fetch(e.POCKET_TEST_URL,{method:'POST',headers:{Origin:'https://test.invalid',Authorization:'Bearer '+e.POCKET_TEST_TOKEN},body:'{}'})).status,403);
const m=new McpToolRegistry();
const c={id:'t3',name:'T3',url:e.POCKET_TEST_URL,authMode:'bearer',bearerToken:e.POCKET_TEST_TOKEN};
try{
  await m.refresh([c]);assert.deepEqual(m.errorsForSettings(),[]);
  assert.deepEqual(m.toolNames,['mcp_t3_t3_context','mcp_t3_t3_run','mcp_t3_t3_threads']);
  const tool=(name,args)=>m.tools.find(t=>t.name==='mcp_t3_t3_'+name).execute('test',args);
  async function use(name,args){const r=await tool(name,args);assert.equal(r.isError,false,JSON.stringify(r));return JSON.parse(r.content[0].text);}
  assert.equal((await use('threads',{})).threads[0].threadId,'fixture-thread');
  const first=await use('context',{threadId:'fixture-thread'});
  assert.deepEqual(first.messages.map(m=>m.position),[0,1]);
  const long=first.messages[1];assert.equal(long.nextTextOffset,1200);assert.equal(long.truncated,true);
  const tail=(await use('context',{threadId:'fixture-thread',itemId:long.itemId,textOffset:long.nextTextOffset})).message;
  assert.equal(long.text+tail.text,'Fixture context: 7 + 5. '+('x'.repeat(1250))+' END');
  assert.equal(tail.nextTextOffset,null);
  assert.deepEqual((await use('context',{threadId:'fixture-thread',afterPosition:0})).messages.map(m=>m.position),[1]);
  assert.equal((await tool('context',{threadId:'outside'})).isError,true);
  const task={threadId:'fixture-thread',task:'Compute 7 + 5.',operationId:e.POCKET_TEST_OP};
  assert.equal((await tool('run',{...task,threadId:'outside'})).isError,true);
  assert.equal((await use('run',task)).runId,'run-1');
  assert.equal((await use('run',task)).runId,'run-1');
  const result=await use('context',{threadId:'fixture-thread'});
  assert.equal(result.thread.status,'completed');assert.equal(result.messages.at(-1).text,'Fixture answer: 12.');
  assert.equal(result.messages.at(-1).runId,'run-1');
  assert.deepEqual(result.recentRuns,[{runId:'run-2',status:'queued'},{runId:'run-1',status:'completed'}]);
  assert.deepEqual((await use('context',{threadId:'fixture-thread',runId:'run-1'})).run,{runId:'run-1',status:'completed'});
  assert.equal((await tool('context',{threadId:'fixture-thread',runId:'missing-run'})).isError,true);
  const hiddenPage=await use('context',{threadId:'fixture-thread',afterPosition:result.nextPosition});
  assert.deepEqual(hiddenPage.messages,[]);assert.equal(hiddenPage.nextPosition,4);
  await m.refresh([{...c,url:e.POCKET_READ_URL}]);
  assert.deepEqual(m.toolNames,['mcp_t3_t3_context','mcp_t3_t3_threads']);
  console.log('Pocket Agent MCP runtime verified: discovery, context, task receipt, duplicate protection, result, denied scope, and read-only mode.');
}finally{await m.close();}
