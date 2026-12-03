import assert from 'node:assert/strict';
import {test} from 'node:test';
import {createServer} from 'node:http';
import {execFileSync} from 'node:child_process';
import {once} from 'node:events';
import {mkdirSync,mkdtempSync,readFileSync,rmSync} from 'node:fs';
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
  let received=0;const commits=new Map();const seen=new Set();let authFailures=0;
  const fixture=createServer(async(req,res)=>{
    if(req.headers.authorization!=='Bearer '+upstream){authFailures++;res.writeHead(401);res.end();return;}
    const m=new McpServer({name:'T3 protocol fixture',version:'1'});
    const id=z.string(), op=z.number().optional();
    const resp=v=>({content:[{type:'text',text:JSON.stringify(v)}]});
    const item={threadId:'fixture-thread',title:'Integration smoke test',status:'idle'};
    m.registerTool('t3_thread_list',{inputSchema:{projectId:id,limit:op,includeSubagents:z.boolean().optional()}},
      async(a)=>{seen.add('list');assert.equal(a.projectId,'fixture-project');return resp({projectId:a.projectId,threads:[item]});});
    m.registerTool('t3_thread_read',{inputSchema:{threadId:id,view:id,afterPosition:op,limit:op,maxCharsPerItem:op,runLimit:op}},
      async(a)=>{
        seen.add('read');
        const thread={...item,threadId:a.threadId,projectId:a.threadId==='outside'?'other-project':'fixture-project',
          providerInstanceId:'fixture-provider',runtimeMode:'approval-required',status:received?'completed':'idle'};
        return resp({thread,items:[{position:1,kind:'message',text:'Fixture context: 7 + 5.'},
          ...(received?[{position:2,kind:'message',text:'Fixture answer: 12.'}]:[])]});
      });
    m.registerTool('t3_thread_send',{inputSchema:{threadId:id,message:id,mode:id,clientRequestId:id}},
      async(a)=>{
        seen.add('write');assert.equal(a.mode,'queue');assert.equal(a.threadId,'fixture-thread');
        if(!commits.has(a.clientRequestId)){assert.match(a.message,/7 \+ 5/);received++;commits.set(a.clientRequestId,'run-'+received);}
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
    const {spawn}=await import('node:child_process');
    const child=spawn(process.execPath,['--import',join(pocket,'node_modules/tsx/dist/loader.mjs'),new URL('./phone-smoke.mjs',import.meta.url).pathname],
      {env:{...process.env,NODE_EXTRA_CA_CERTS:join(tmp,'cert'),POCKET_TEST_URL:url,POCKET_READ_URL:readUrl,POCKET_TEST_TOKEN:phone,POCKET_TEST_OP:randomUUID()},stdio:'inherit'});
    const [code]=await once(child,'exit');assert.equal(code,0);assert.equal(received,1);assert.equal(authFailures,0);
    assert.deepEqual([...seen].sort(),['list','read','write']);
  }finally{
    for(const s of [bridge,readonly,fixture])if(s){s.closeAllConnections();s.close();}
    rmSync(tmp,{recursive:true,force:true});
  }
});
