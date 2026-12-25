import { PocketRuntime } from './runtime.js';
declare const PocketNative:any;
try {
 const runtime=new PocketRuntime(PocketNative);
 (globalThis as any).PocketAgent={dispatch:(json:string)=>runtime.dispatch(json),debugList:()=>runtime.debugToolList(),debugCall:(requestId:string,name:string,args:any)=>runtime.debugToolCall(requestId,name,args),remoteCall:(sessionId:string,requestId:string,name:string,args:any)=>runtime.remoteToolCall(sessionId,requestId,name,args),remoteRevoke:(sessionId:string)=>runtime.revokeRemoteSession(sessionId)};
} catch(error) {
 PocketNative.emit(JSON.stringify({type:'error',error:String(error)}));
 throw error;
}
