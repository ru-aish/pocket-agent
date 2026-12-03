import {fileURLToPath} from 'node:url';
import {readFileSync,mkdtempSync,rmSync} from 'node:fs';
import {randomBytes} from 'node:crypto';
import {execFileSync,spawn} from 'node:child_process';
import {once} from 'node:events';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {createBridge,upstreamCaller} from './bridge.mjs';
import {enroll} from './pair.mjs';
import {Client} from '@modelcontextprotocol/sdk/client/index.js';
import {StreamableHTTPClientTransport} from '@modelcontextprotocol/sdk/client/streamableHttp.js';
const endpoint=new URL(process.env.T3_SMOKE_URL);
if(endpoint.origin!=='http://127.0.0.1:38765')throw Error('Only the disposable local test server is allowed.');
async function pair(file,access){
const codeInfo=JSON.parse(readFileSync(file,'utf8'));
const pairing=codeInfo.token??codeInfo.code??codeInfo.credential;
if(typeof pairing!=='string')throw Error('No pairing code. Fields: '+Object.keys(codeInfo).join(','));
return await enroll(endpoint,async(link,state)=>{
  const r=await fetch(new URL('/oauth/mcp/decision',endpoint),{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify({
    authorization:Object.fromEntries(link.searchParams),
    decision:{_tag:'pairing-code',access,code:pairing}
  })});
  if(!r.ok)throw Error('Disposable T3 OAuth approval rejected: '+r.status+' '+(await r.text()).slice(0,160));
  const response=await r.json();
  const callback=new URL(response.redirectTo), intended=new URL(link.searchParams.get('redirect_uri'));
  if(callback.origin!==intended.origin||callback.pathname!==intended.pathname||callback.searchParams.get('state')!==state)
    throw Error('Invalid OAuth callback.');
  return callback.searchParams.get('code');
});
}
const token=await pair(process.env.T3_SMOKE_PAIRING_FILE,'full-access'); // seeding disposable fixture only
const t=new Client({name:'isolated T3 smoke',version:'0.1.0'});
try{
  await t.connect(new StreamableHTTPClientTransport(endpoint,{requestInit:{headers:{Authorization:'Bearer '+token}}}));
  const list=(await t.listTools()).tools;
  console.log('Real T3 OAuth accepted; actual advertised tools:',list.map(x=>x.name).filter(x=>/project|thread|capabilities/.test(x)).join(' '));
  const call=async(name,args)=>{const r=await t.callTool({name,arguments:args});const output=r.content?.find(x=>x.type==='text')?.text;
    if(r.isError)throw Error(name+' failed: '+(output??'no error text').slice(0,230));
    const d=r.structuredContent??JSON.parse(output??'null');
    if(!d||d.error||/failure/i.test(d._tag??''))throw Error(name+' failed: '+JSON.stringify(d).slice(0,230));return d;};
  const projects=await call('t3_project_list',{limit:20});
  console.log('Real T3 project count:',projects.projects.length);
  const project=projects.projects[0]??await call('t3_project_create',{title:'Disposable Pocket T3 check',workspaceRoot:process.env.T3_SMOKE_FIXTURE});
  const projectId=project.projectId??project.id;
  if(!projectId)throw Error('No project id: '+Object.keys(project));
  console.log('Real T3 selected project.');
  const cat=await call('orchestrator_capabilities',{});
  const pc=(cat.providers??[]).find(p=>p.providerInstanceId==='pi');
  console.log('Simulation provider:',pc?.providerInstanceId,'models available:',pc?.models?.length??0);
  const mock=await call('t3_thread_launch',{projectId,title:'Pocket Agent read-only smoke test',runtimeMode:'approval-required', modelSelection:{instanceId:'pi',model:'fixture/math'}});
  const threads=await call('t3_thread_list',{projectId,limit:20});
  console.log('Real T3 thread count:',threads.threads.length);
  const readToken=await pair(process.env.T3_SMOKE_READ_FILE,'read-only');
  const tmp=mkdtempSync(join(tmpdir(),'pocket-real-'));
  let bridge,writeBridge;
  try {
    execFileSync('openssl',['req','-x509','-newkey','rsa:2048','-nodes','-days','1','-keyout',join(tmp,'key'),'-out',join(tmp,'cert'),'-subj','/CN=127.0.0.1','-addext','subjectAltName=IP:127.0.0.1'],{stdio:'ignore'});
    const phoneToken=randomBytes(32).toString('hex');
    bridge=createBridge({phoneToken,projectId,call:upstreamCaller(endpoint,()=>readToken),tls:{key:readFileSync(join(tmp,'key')),cert:readFileSync(join(tmp,'cert'))}});
    bridge.listen(0,'127.0.0.1');await once(bridge,'listening');
    const supervised=await pair(process.env.T3_SMOKE_WRITE_FILE,'approval-required');
    writeBridge=createBridge({phoneToken,projectId,writeThreadId:mock.threadId,providerId:'pi',call:upstreamCaller(endpoint,()=>supervised),tls:{key:readFileSync(join(tmp,'key')),cert:readFileSync(join(tmp,'cert'))}});
    writeBridge.listen(0,'127.0.0.1');await once(writeBridge,'listening');
    const c=spawn(process.execPath,['--import',join(process.env.POCKET_RUNTIME_DIR,'node_modules/tsx/dist/loader.mjs'),fileURLToPath(new URL('./phone-real.mjs',import.meta.url))],
      {env:{...process.env,NODE_EXTRA_CA_CERTS:join(tmp,'cert'),POCKET_TEST_URL:'https://127.0.0.1:'+bridge.address().port+'/mcp',POCKET_TEST_TOKEN:phoneToken,POCKET_TEST_THREAD:mock.threadId,POCKET_WRITE_URL:'https://127.0.0.1:'+writeBridge.address().port+'/mcp'},stdio:'inherit'});
    const [code]=await once(c,'exit');if(code!==0)throw Error('Pocket real T3 read failed');
  }finally{for(const s of [bridge,writeBridge])if(s){s.closeAllConnections();s.close();}rmSync(tmp,{force:true,recursive:true});}
}finally{await t.close();}
