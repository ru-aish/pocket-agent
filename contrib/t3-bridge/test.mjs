import {fileURLToPath} from 'node:url';
import assert from 'node:assert/strict';
import {test} from 'node:test';
import {createServer} from 'node:http';
import {request} from 'node:https';
import {execFileSync} from 'node:child_process';
import {once} from 'node:events';
import {mkdtempSync,readFileSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {randomBytes,randomUUID} from 'node:crypto';
import {createBridge,upstreamCaller} from './bridge.mjs';
import {McpServer} from '@modelcontextprotocol/sdk/server/mcp.js';
import {StreamableHTTPServerTransport} from '@modelcontextprotocol/sdk/server/streamableHttp.js';
import {z} from 'zod';

test('Pocket Agent real HTTPS registry: list, read, run, read result; authorization checks',async()=>{
  const pocket=process.env.POCKET_RUNTIME_DIR;
  assert.ok(pocket,'Set POCKET_RUNTIME_DIR to the installed Pocket Agent runtime source');
  const tmp=mkdtempSync(join(tmpdir(),'pocket-t3-test-'));
  const port=async s=>{s.listen(0,'127.0.0.1');await once(s,'listening');return s.address().port;};
  const phone=randomBytes(32).toString('hex'), upstream=randomBytes(32).toString('hex');
  let received=0, sendCalls=0, wrongList=null, changedThread={};
  const mismatches=[];
  const verify=fn=>{try{fn();}catch(err){mismatches.push(err.message);}};
  const commits=new Map();const seen=new Set();let authFailures=0;
  const fixture=createServer(async(req,res)=>{
    if(req.headers.authorization!=='Bearer '+upstream){authFailures++;res.writeHead(401);res.end();return;}
    const m=new McpServer({name:'T3 protocol fixture',version:'1'});
    const id=z.string(), op=z.number().int().nonnegative().optional();
    const resp=v=>({content:[{type:'text',text:JSON.stringify(v)}]});
    const item={threadId:'fixture-thread',title:'Integration smoke test',status:'idle'};
    m.registerTool('t3_thread_list',{inputSchema:{projectId:id,limit:op,includeSubagents:z.boolean().optional()}},
      async(a)=>{seen.add('list');verify(()=>assert.equal(a.projectId,'fixture-project'));return resp({projectId:a.projectId,threads:wrongList?[item,wrongList]:[item]});});
    m.registerTool('t3_thread_read',{inputSchema:{threadId:id,view:id,afterPosition:op,itemId:id.optional(),textOffset:op,limit:op,maxCharsPerItem:op,runLimit:op}},
      async(a)=>{
        seen.add('read');
        const thread={...item,threadId:a.threadId,projectId:a.threadId==='outside'?'other-project':'fixture-project',
          providerInstanceId:'fixture-provider',runtimeMode:'approval-required',status:received?'completed':'idle',...changedThread};
        const own={sourceThreadId:a.threadId,visibility:'local'};
        const rows=[
          {...own,position:0,itemId:'first',type:'user_message',text:'First fixture item.'},
          {...own,position:1,itemId:'turn-item:'+('%253A'.repeat(66)),type:'assistant_message',text:'Fixture context: 7 + 5. '+('x'.repeat(1250))+' END'},
          ...(received?[{...own,position:2,itemId:'answer',runId:'run-1',type:'assistant_message',text:'Fixture answer: 12.'}]:[]),
          {...own,position:3,itemId:'foreign',type:'user_message',sourceThreadId:'outside',visibility:'inherited',text:'Not local'},
          {...own,position:4,itemId:'activity',type:'command_execution',text:'Not conversation'},
        ];
        const page=rows.filter(x=>a.itemId?x.itemId===a.itemId:x.position>(a.afterPosition??-1)).slice(0,a.limit);
        const offset=a.textOffset??0;
        const items=page.map(x=>{
          const end=offset+a.maxCharsPerItem;
          return {...x,text:x.text.slice(offset,end),textTruncated:x.text.length>end,nextTextOffset:x.text.length>end?end:null};
        });
        const last=page.at(-1)?.position??null;
        return resp({thread,items,nextPosition:last,hasMore:last!==null&&last<4,
          recentRuns:received?[{runId:'run-2',status:'queued'},{runId:'run-1',status:'completed'}].slice(0,a.runLimit):[]});
      });
    m.registerTool('t3_thread_send',{inputSchema:{threadId:id,message:id,mode:id,clientRequestId:id}},
      async(a)=>{
        seen.add('write');sendCalls++;verify(()=>assert.equal(a.mode,'queue'));verify(()=>assert.equal(a.threadId,'fixture-thread'));
        if(!commits.has(a.clientRequestId)){verify(()=>assert.match(a.message,/7 \+ 5/));received++;commits.set(a.clientRequestId,'run-'+received);}
        return resp({threadId:a.threadId,runId:commits.get(a.clientRequestId),status:'queued',delivery:'queued'});
      });
    const transport=new StreamableHTTPServerTransport({sessionIdGenerator:undefined,enableJsonResponse:true});
    await m.connect(transport);await transport.handleRequest(req,res);await m.close();
  });
  let bridge,readonly;
  try{
    execFileSync('openssl',['req','-x509','-newkey','rsa:2048','-nodes','-days','1','-keyout',join(tmp,'key'),'-out',join(tmp,'cert'),'-subj','/CN=127.0.0.1','-addext','subjectAltName=IP:127.0.0.1'],{stdio:'ignore'});
    const tls={key:readFileSync(join(tmp,'key')),cert:readFileSync(join(tmp,'cert'))};
    const call=upstreamCaller('http://127.0.0.1:'+await port(fixture)+'/mcp',()=>upstream);
    const config={phoneToken:phone,projectId:'fixture-project',call,tls};
    bridge=createBridge({...config,writeThreadId:'fixture-thread',providerId:'fixture-provider'});
    readonly=createBridge(config);
    const url='https://127.0.0.1:'+await port(bridge)+'/mcp', readUrl='https://127.0.0.1:'+await port(readonly)+'/mcp';
    const headers={authorization:'Bearer '+phone,'content-type':'application/json',accept:'application/json, text/event-stream'};
    const post=(endpoint,body)=>new Promise((resolve,reject)=>{
      const req=request(endpoint,{method:'POST',headers,ca:tls.cert},async res=>{
        try{
          const chunks=[];
          for await(const chunk of res)chunks.push(chunk);
          resolve({status:res.statusCode,payload:JSON.parse(Buffer.concat(chunks).toString())});
        }catch(err){reject(err);}
      });
      req.on('error',reject);
      req.end(body);
    });
    const run={threadId:'fixture-thread',task:'Compute 7 + 5.',operationId:randomUUID()};
    const direct=async(endpoint,name,args,expectedMessage)=>{
      const {status,payload}=await post(endpoint,JSON.stringify({jsonrpc:'2.0',id:1,method:'tools/call',params:{name,arguments:args}}));
      assert.equal(status,200);
      assert.ok(payload.result?.isError||payload.error,JSON.stringify(payload));
      if(expectedMessage!==undefined){
        const details=payload.result?.content?.find(x=>x.type==='text')?.text ?? payload.error?.message;
        assert.equal(details,expectedMessage,JSON.stringify({name,args,payload}));
      }
    };
    await direct(readUrl,'t3_run',run);
    const ownItem='turn-item:'+('%253A'.repeat(66));
    const notFound='Message not found in this thread.';
    const modeConflict='Choose one mode: page, item continuation, or run status.';
    const wrongProject='Thread unavailable in this configured project.';
    for(const [args,message] of [
      [{itemId:'foreign',textOffset:0},notFound],
      [{itemId:'activity',textOffset:0},notFound],
      [{textOffset:1},modeConflict],
      [{itemId:ownItem,afterPosition:0},modeConflict],
      [{runId:'run-1',itemId:ownItem},modeConflict],
      [{itemId:ownItem,threadId:'outside'},wrongProject],
      [{runId:'run-1',threadId:'outside'},wrongProject],
    ]){
      await direct(readUrl,'t3_context',{threadId:'fixture-thread',...args},message);
    }
    for(const overrides of [{archived:true},{providerInstanceId:'other-provider'},{runtimeMode:'full-access'}]){
      changedThread=overrides;
      await direct(url,'t3_run',run);
    }
    changedThread={};
    for(const outside of [{threadId:'outside',projectId:'other-project'},{threadId:'outside'}]){
      wrongList=outside;
      await direct(url,'t3_threads',{});
    }
    wrongList=null;
    assert.equal(sendCalls,0);
    const tooLarge=await post(url,' '.repeat(65537));
    assert.equal(tooLarge.status,413);
    assert.deepEqual(tooLarge.payload,{error:'Body too large'});
    const {spawn}=await import('node:child_process');
    const child=spawn(process.execPath,['--import',join(pocket,'node_modules/tsx/dist/loader.mjs'),fileURLToPath(new URL('./phone-smoke.mjs',import.meta.url))],
      {env:{...process.env,NODE_EXTRA_CA_CERTS:join(tmp,'cert'),POCKET_TEST_URL:url,POCKET_READ_URL:readUrl,POCKET_TEST_TOKEN:phone,POCKET_TEST_OP:randomUUID()},stdio:'inherit'});
    const [code]=await once(child,'exit');assert.deepEqual(mismatches,[]);assert.equal(code,0);assert.equal(received,1);assert.equal(sendCalls,2);assert.equal(authFailures,0);
    assert.deepEqual([...seen].sort(),['list','read','write']);
  }finally{
    for(const s of [bridge,readonly,fixture])if(s){s.closeAllConnections();s.close();}
    rmSync(tmp,{recursive:true,force:true});
  }
});
