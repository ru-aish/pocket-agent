#!/usr/bin/env node
import {createInterface} from 'node:readline';
import {join} from 'node:path';
if(process.argv.includes('--version')){console.log('1.0.0');process.exit(0);}
const sessionDir=process.cwd();
const sessionId='00000000-0000-4000-8000-000000000002';
const sessionFile=join(sessionDir,'pocket-t3-fixture.jsonl');
const model={id:'math',name:'Math fixture',api:'openai-completions',provider:'fixture',baseUrl:'http://127.0.0.1',reasoning:false,input:['text'],cost:{input:0,output:0,cacheRead:0,cacheWrite:0},contextWindow:32768,maxTokens:2048};
const messages=[];
const emit=(obj)=>process.stdout.write(JSON.stringify(obj)+'\n');
const state=()=>({model,thinkingLevel:'off',isStreaming:false,isCompacting:false,steeringMode:'one-at-a-time',followUpMode:'one-at-a-time',sessionFile,sessionId,autoCompactionEnabled:false,messageCount:messages.length,pendingMessageCount:0});
for await(const line of createInterface({input:process.stdin})){
  if(!line.trim())continue;
  const r=JSON.parse(line);
  const response={type:'response',id:r.id,command:r.type,success:true};
  switch(r.type){
    case 'get_state':response.data=state();break;
    case 'get_available_models':response.data={models:[model]};break;
    case 'get_messages':response.data={messages};break;
    case 'set_model':response.data=model;break;
    case 'get_session_stats':response.data={messages:messages.length};break;
    case 'prompt':{
      emit(response);
      const value=r.message?.includes('long smoke result')?'Long fixture result: '+('abcdefghij'.repeat(140))+' END.':/7\s*\+\s*5/.test(r.message??'')?'Pocket T3 fixture answer: 12.':'Pocket T3 fixture received a synthetic prompt.';
      const message={role:'assistant',content:[{type:'text',text:value}],usage:{input:1,output:1,cacheRead:0,cacheWrite:0,totalTokens:2,cost:{input:0,output:0,cacheRead:0,cacheWrite:0,total:0}},stopReason:'stop',timestamp:Date.now(),model:'math',provider:'fixture',api:'openai-completions'};
      messages.push(message);

      emit({type:'agent_start'});emit({type:'turn_start'});emit({type:'message_start',message:{...message,content:[]}});
      emit({type:'message_update',message,assistantMessageEvent:{type:'text_end',contentIndex:0,content:value,partial:message}});
      emit({type:'message_end',message});emit({type:'turn_end',message,toolResults:[]});
      emit({type:'agent_end',messages});emit({type:'agent_settled'});continue;
    }
    default: response.success=false;response.error="Unsupported fixture RPC command: "+r.type;
  }
  emit(response);
}
