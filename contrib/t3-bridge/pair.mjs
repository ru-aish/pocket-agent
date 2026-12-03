import {createServer} from 'node:http';
import {randomBytes} from 'node:crypto';
import {writeFileSync,renameSync,rmSync} from 'node:fs';
import {pathToFileURL} from 'node:url';
import {auth} from '@modelcontextprotocol/sdk/client/auth.js';
export async function enroll(serverUrl, getCode){
  const url=new URL(serverUrl);
  if(url.username||url.password||url.search||url.hash||
    !(url.protocol==='https:'||(url.protocol==='http:'&&url.hostname==='127.0.0.1')))
    throw Error('Expected an HTTPS T3 endpoint or HTTP loopback.');
  const state=randomBytes(32).toString('base64url');
  let redirectUrl,info,tokens,verifier,authorizationUrl;
  const safeFetch=(input,init)=> {
    if(new URL(input instanceof Request?input.url:input).origin!==url.origin)throw Error('T3 OAuth endpoint is not on the configured origin.');
    const timeout=AbortSignal.timeout(10000);
    const signal=init?.signal?AbortSignal.any([init.signal,timeout]):timeout;
    return fetch(input,{...init,signal,redirect:'error'});
  };
  let callbackResolve;
  const codePromise=new Promise(r=>{callbackResolve=r;});
  const listener=createServer((req,res)=>{
    const u=new URL(req.url,'http://127.0.0.1');
    const good=req.method==='GET'&&u.pathname==='/callback'&&u.searchParams.get('state')===state;
    res.writeHead(good?200:400,{'content-type':'text/plain','cache-control':'no-store','referrer-policy':'no-referrer'});
    res.end(good?'Pocket T3 sign-in returned. You can close this tab.':'Invalid callback.');
    if(good)callbackResolve(u.searchParams.get('code'));
  });
  await new Promise((resolve,reject)=>listener.once('error',reject).listen(0,'127.0.0.1',resolve));
  redirectUrl='http://127.0.0.1:'+listener.address().port+'/callback';
  const provider={
    redirectUrl,
    clientMetadata:{client_name:'Pocket T3 bridge',redirect_uris:[redirectUrl],grant_types:['authorization_code'],response_types:['code'],token_endpoint_auth_method:'none'},
    state:()=>state,clientInformation:()=>info,saveClientInformation:v=>{info=v},tokens:()=>tokens,saveTokens:v=>{tokens=v},
    redirectToAuthorization:v=>{authorizationUrl=v},saveCodeVerifier:v=>{verifier=v},codeVerifier:()=>verifier,
  };
  let timer;
  try{
    const first=await auth(provider,{serverUrl:url,fetchFn:safeFetch});
    if(first!=='REDIRECT'||!authorizationUrl||authorizationUrl.origin!==url.origin||authorizationUrl.username||authorizationUrl.password)throw Error('Expected an authorization link on the configured T3 host.');
    if(!getCode&&authorizationUrl)console.log('Open on this computer and approve Read only or Supervised: '+authorizationUrl.href);
    const code=await Promise.race([getCode?getCode(authorizationUrl,state):codePromise,new Promise(r=>{timer=setTimeout(()=>r(null),300000)})]);
    if(!code)throw Error('T3 sign-in was not approved or expired.');
    const second=await auth(provider,{serverUrl:url,authorizationCode:code,fetchFn:safeFetch});
    if(second!=='AUTHORIZED'||!tokens?.access_token)throw Error('No access token received.');
    return tokens.access_token;
  }finally{clearTimeout(timer);listener.close();listener.closeAllConnections();}
}
if(process.argv[1]&&import.meta.url===pathToFileURL(process.argv[1]).href){
  const [, ,endpoint,file]=process.argv;
  if(!endpoint||!file)throw Error('Usage: node pair.mjs T3_MCP_URL PRIVATE_TOKEN_FILE');
  const token=await enroll(endpoint);
  const tmp=file+'.'+randomBytes(6).toString('hex')+'.tmp';
  try{writeFileSync(tmp,token+'\n',{mode:0o600,flag:'wx'});renameSync(tmp,file);}
  finally{rmSync(tmp,{force:true});}
  console.log('T3 credential saved. Do not copy it to the phone.');
}
