package dev.pocket.agent;

import android.content.Context;
import android.content.Intent;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.InvocationTargetException;
import org.json.JSONArray;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class DevBridgeDeviceTest {
    private Context context() {return InstrumentationRegistry.getInstrumentation().getTargetContext();}

    private Object server() throws Exception {return server("");}
    private Object server(String token) throws Exception {
        Class<?> type=Class.forName("dev.pocket.agent.DevMcpServer");
        Constructor<?> constructor=type.getDeclaredConstructor(Context.class,String.class);
        constructor.setAccessible(true);
        Object result=constructor.newInstance(context(),token);
        type.getMethod("start",int.class,boolean.class).invoke(result,5000,false);
        return result;
    }
    private Object controlledServer(String token) throws Exception {
        Class<?> type=Class.forName("dev.pocket.agent.DevMcpServer");
        Constructor<?> constructor=type.getDeclaredConstructor(Context.class,String.class,boolean.class);
        constructor.setAccessible(true);
        Object result=constructor.newInstance(context(),token,true);
        type.getMethod("start",int.class,boolean.class).invoke(result,5000,false);
        return result;
    }
    private JSONObject history(String method,Class<?> arg1, Object first, JSONObject request) throws Exception {
        Class<?> type=Class.forName("dev.pocket.agent.DevHistory");
        Method call=type.getDeclaredMethod(method,arg1,JSONObject.class);
        call.setAccessible(true);
        try {return (JSONObject)call.invoke(null,first,request);}
        catch(InvocationTargetException error) {
            if(error.getCause() instanceof Exception)throw (Exception)error.getCause();
            throw error;
        }
    }
    private String request(String token,String method,String origin) throws Exception {
        return request(token,method,origin,false);
    }
    private String request(String token,String method,String origin,boolean chunked) throws Exception {
        JSONObject body=new JSONObject().put("jsonrpc","2.0").put("id",1).put("method",method);
        if(method.equals("initialize"))body.put("params",new JSONObject().put("protocolVersion","2025-11-25"));
        return wire(token,null,"POST",body,origin,chunked);
    }
    private String wire(String token,String session,String httpMethod,JSONObject body,String origin,boolean chunked) throws Exception {
        return wire(8767,token,session,httpMethod,body,origin,chunked);
    }
    private String wire(int port,String token,String session,String httpMethod,JSONObject body,String origin,boolean chunked) throws Exception {
        byte[] bytes=body==null?new byte[0]:body.toString().getBytes(StandardCharsets.UTF_8);
        try(Socket socket=new Socket("127.0.0.1",port)) {
            socket.setSoTimeout(9000);
            String auth=token==null||token.isEmpty()?"":"Authorization: Bearer "+token+"\r\n";
            String headers=httpMethod+" /mcp HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nAccept: application/json, text/event-stream\r\n"+auth+
                (session==null?"":"Mcp-Session-Id: "+session+"\r\n")+
                (chunked?"Transfer-Encoding: chunked\r\n":"Content-Length: "+bytes.length+"\r\n")+"Connection: close\r\n"+(origin==null?"":"Origin: https://untrusted.example\r\n")+"\r\n";
            socket.getOutputStream().write(headers.getBytes(StandardCharsets.UTF_8));
            if(chunked)socket.getOutputStream().write((Integer.toHexString(bytes.length)+"\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().write(bytes);
            if(chunked)socket.getOutputStream().write("\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            java.io.ByteArrayOutputStream response=new java.io.ByteArrayOutputStream();
            byte[] buffer=new byte[8192];int n;
            try {
                while((n=socket.getInputStream().read(buffer))!=-1)response.write(buffer,0,n);
            } catch (java.net.SocketException resetAfterEarlyRejection) {
                // The bridge rejects untrusted Origin before reading the POST body.
                // TCP may reset on close with unread input after sending a valid 403.
                // Preserve any HTTP response for the test's status assertions; a
                // reset before any response is still a genuine connection failure.
                if (response.size()==0) throw resetAfterEarlyRejection;
            }
            return response.toString("UTF-8");
        }
    }
    private void startAgent() throws Exception {
        Context c=context();
        c.startActivity(new Intent(c,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        c.startForegroundService(new Intent(c,AgentService.class).setAction(AgentService.ACTION_START));
        long end=System.currentTimeMillis()+30000;
        while(System.currentTimeMillis()<end) {
            RuntimeHost host=AgentService.peekHost();
            if(host!=null)try {if(host.developmentToolList().get(2,TimeUnit.SECONDS).length()>0)return;}
            catch(Exception ignored){}
            Thread.sleep(150);
        }
        throw new AssertionError("Development tools did not start");
    }
    @Test public void localMcpNeedsNoBearerListsSameModelToolsAndBlocksUntrustedOrigin() throws Exception {
        Assume.assumeTrue(BuildConfig.DEVELOPMENT_TOOLS);
        startAgent();
        Object bridge=server();
        try {
            assertTrue(request(null,"ping","https://untrusted.example").startsWith("HTTP/1.1 403"));
            assertTrue(request(null,"initialize",null).contains("pocket-agent-development"));
            assertTrue(request(null,"ping",null,true).contains("\"result\":{}"));
            String tools=request(null,"tools/list",null);
            assertTrue(tools,tools.contains("phone_capabilities"));
            assertTrue("The installed runtime must expose the on-phone shell: "+tools,tools.contains("phone_shell"));
            assertTrue(tools,tools.contains("memory_search"));
            assertTrue(tools,tools.contains("subagent"));
            assertTrue(tools,tools.contains("debug_history"));
        } finally {bridge.getClass().getMethod("stop").invoke(bridge);}
    }
    private static final String TEST_TOKEN="instrumentation-test-token";
    private static JSONObject rpc(int id,String method,JSONObject params) throws Exception {
        JSONObject request=new JSONObject().put("jsonrpc","2.0").put("id",id).put("method",method);
        if(params!=null)request.put("params",params);
        return request;
    }
    private String initializeRemote() throws Exception {
        String response=wire(TEST_TOKEN,null,"POST",rpc(0,"initialize",
            new JSONObject().put("protocolVersion","2025-11-25")
                .put("capabilities",new JSONObject())
                .put("clientInfo",new JSONObject().put("name","instrumentation").put("version","1"))),null,false);
        assertTrue(response,response.startsWith("HTTP/1.1 200"));
        String headers=response.split("\r\n\r\n",2)[0];
        for(String h:headers.split("\r\n")) if(h.toLowerCase(java.util.Locale.ROOT).startsWith("mcp-session-id:")) {
            String session=h.substring(h.indexOf(':')+1).trim();
            assertFalse("Empty MCP session ID",session.isEmpty());
            wire(TEST_TOKEN,session,"POST",new JSONObject().put("jsonrpc","2.0").put("method","notifications/initialized"),null,false);
            return session;
        }
        throw new AssertionError("No MCP session header in initialize response");
    }
    private String remote(String session,int id,String method,JSONObject params) throws Exception {
        return wire(TEST_TOKEN,session,"POST",rpc(id,method,params),null,false);
    }
    private String remoteTool(String session,int id,String name,JSONObject args) throws Exception {
        return remote(session,id,"tools/call",new JSONObject().put("name",name).put("arguments",args));
    }
    private static JSONObject resultJson(String response) throws Exception {
        assertTrue(response,response.startsWith("HTTP/1.1 200"));
        return new JSONObject(response.split("\r\n\r\n",2)[1]);
    }
    private static void assertRejected(String response) throws Exception {
        if(response.startsWith("HTTP/1.1 4"))return;
        JSONObject body=resultJson(response);
        assertTrue("Request unexpectedly succeeded: "+response,body.has("error")||
            (body.has("result")&&body.getJSONObject("result").optBoolean("isError",false)));
    }
    private java.util.Set<String> listNames(String session) throws Exception {
        JSONArray tools=resultJson(remote(session,1,"tools/list",null)).getJSONObject("result").getJSONArray("tools");
        java.util.Set<String> names=new java.util.HashSet<>();
        for(int i=0;i<tools.length();i++)names.add(tools.getJSONObject(i).getString("name"));
        return names;
    }
    @Test public void bearerModeStillProtectsWirelessBridge() throws Exception {
        Assume.assumeTrue(BuildConfig.DEVELOPMENT_TOOLS);
        Object bridge=server(TEST_TOKEN);
        try {
            assertTrue(request(null,"ping",null).startsWith("HTTP/1.1 401"));
            assertTrue(request("wrong","ping",null).startsWith("HTTP/1.1 401"));
            assertRejected(request(TEST_TOKEN,"ping",null));
            assertTrue(request(TEST_TOKEN,"ping","https://untrusted.example").startsWith("HTTP/1.1 403"));
            String session=initializeRemote();
            assertTrue(remote(session,2,"ping",null).contains("\"result\":{}"));
            assertRejected(remote("forged-session",3,"ping",null));
            assertRejected(wire(null,session,"POST",rpc(4,"ping",null),null,false));
            String delete=wire(TEST_TOKEN,session,"DELETE",null,null,false);
            assertTrue(delete,delete.startsWith("HTTP/1.1 2"));
            assertRejected(remote(session,5,"ping",null));
            String renewed=initializeRemote();
            assertNotEquals(session,renewed);
        } finally {bridge.getClass().getMethod("stop").invoke(bridge);}
    }
    @Test public void wirelessListenerUsesIndependentEphemeralPortAndNeverFallsThroughToLocalDiagnostics() throws Exception {
        Assume.assumeTrue(BuildConfig.DEVELOPMENT_TOOLS);
        Object local=server();
        Object wireless=null;
        try {
            Class<?> type=Class.forName("dev.pocket.agent.DevMcpServer");
            Constructor<?> constructor=type.getDeclaredConstructor(Context.class,String.class,boolean.class,int.class);
            constructor.setAccessible(true);
            wireless=constructor.newInstance(context(),TEST_TOKEN,false,0);
            type.getMethod("start",int.class,boolean.class).invoke(wireless,5000,false);
            int port=(Integer)type.getMethod("getListeningPort").invoke(wireless);
            assertTrue(port>0&&port!=8767);
            assertTrue(wire(port,null,null,"POST",rpc(1,"ping",null),null,false).startsWith("HTTP/1.1 401"));
            assertTrue(request(null,"ping",null).contains("\"result\":{}"));
            assertTrue(wire(port,TEST_TOKEN,null,"POST",rpc(2,"initialize",new JSONObject()),null,false).contains("pocket-agent-remote"));
        } finally {
            if(wireless!=null)wireless.getClass().getMethod("stop").invoke(wireless);
            local.getClass().getMethod("stop").invoke(local);
        }
    }
    @Test public void stoppingAndRestartingWirelessInvalidatesAllOldSessions() throws Exception {
        Assume.assumeTrue(BuildConfig.DEVELOPMENT_TOOLS);
        Object first=server(TEST_TOKEN);
        String old;
        try {
            old=initializeRemote();
            assertTrue(remote(old,2,"ping",null).contains("\"result\":{}"));
        } finally {first.getClass().getMethod("stop").invoke(first);}
        Object restarted=server(TEST_TOKEN);
        try {
            assertRejected(remote(old,3,"ping",null));
            String fresh=initializeRemote();
            assertNotEquals(old,fresh);
            assertTrue(remote(fresh,2,"ping",null).contains("\"result\":{}"));
        } finally {restarted.getClass().getMethod("stop").invoke(restarted);}
    }
    @Test public void wirelessReadOnlyScopeRejectsPrivacySensitiveToolsAndReplays() throws Exception {
        Assume.assumeTrue(BuildConfig.DEVELOPMENT_TOOLS);
        startAgent();
        Object bridge=server(TEST_TOKEN);
        try {
            String session=initializeRemote();
            java.util.Set<String> names=listNames(session);
            assertTrue(names.toString(),names.containsAll(java.util.Arrays.asList(
                "phone_capabilities","phone_apps","phone_observe","phone_screen","phone_shell")));
            for(String denied:java.util.Arrays.asList("phone_act","phone_open_app","debug_history",
                "debug_state","phone_contacts","phone_sms","subagent","memory_search")) {
                assertFalse("Exposed ungranted tool "+denied,names.contains(denied));
            }
            assertRejected(remoteTool(session,2,"debug_history",new JSONObject()));
            assertRejected(remoteTool(session,3,"phone_contacts",new JSONObject()));
            assertRejected(remoteTool(session,4,"phone_shell",new JSONObject().put("action","exec").put("command","echo synthetic")));
            assertRejected(remoteTool(session,5,"phone_shell",new JSONObject().put("action","image").put("path","/dev/null")));
            assertRejected(remoteTool(session,6,"phone_shell",new JSONObject().put("action","capture").put("display_id",0)));
            assertRejected(remoteTool(session,7,"phone_observe",new JSONObject().put("display_target","physical")));
            assertRejected(remoteTool(session,8,"phone_act",new JSONObject()));
            String capabilities=remoteTool(session,9,"phone_capabilities",new JSONObject());
            JSONObject result=resultJson(capabilities).getJSONObject("result");
            assertFalse(capabilities,result.optBoolean("isError",false));
            assertFalse("Capabilities exposed account data",capabilities.contains("phone_accounts"));
            assertRejected(remoteTool(session,9,"phone_capabilities",new JSONObject()));
            String fresh=remoteTool(session,10,"phone_capabilities",new JSONObject());
            assertFalse(fresh,resultJson(fresh).getJSONObject("result").optBoolean("isError",false));
        } finally {bridge.getClass().getMethod("stop").invoke(bridge);}
    }
    @Test public void explicitWirelessControlStillRejectsPhysicalTargetAndRawShell() throws Exception {
        Assume.assumeTrue(BuildConfig.DEVELOPMENT_TOOLS);
        startAgent();
        Object bridge=controlledServer(TEST_TOKEN);
        try {
            String session=initializeRemote();
            java.util.Set<String> names=listNames(session);
            assertTrue(names.toString(),names.contains("phone_act"));
            assertTrue(names.toString(),names.contains("phone_open_app"));
            assertFalse(names.toString(),names.contains("debug_history"));
            assertRejected(remoteTool(session,2,"phone_act",new JSONObject().put("display_target","physical")));
            assertRejected(remoteTool(session,3,"phone_open_app",new JSONObject()
                .put("package_name","dev.pocket.agent").put("display_target","physical")));
            assertRejected(remoteTool(session,4,"phone_shell",new JSONObject().put("action","exec").put("command","echo synthetic")));
            assertRejected(remoteTool(session,5,"phone_open_app",new JSONObject().put("package_name","dev.pocket.agent")));
        } finally {bridge.getClass().getMethod("stop").invoke(bridge);}
    }
    @Test public void chunkFramingBudgetRejectsExcessiveTinyChunks() throws Exception {
        Assume.assumeTrue(BuildConfig.DEVELOPMENT_TOOLS);
        Object bridge=server();
        try(Socket socket=new Socket("127.0.0.1",8767)) {
            socket.setSoTimeout(9000);
            java.io.ByteArrayOutputStream wire=new java.io.ByteArrayOutputStream();
            wire.write(("POST /mcp HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"+
                "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            // The decoded body is only 4 KiB, but thousands of chunks waste CPU
            // and framing bytes unless a separate chunk-count limit is enforced.
            for(int i=0;i<4200;i++)wire.write("1\r\n \r\n".getBytes(StandardCharsets.US_ASCII));
            wire.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().write(wire.toByteArray());
            socket.getOutputStream().flush();
            String statusLine=new java.io.BufferedReader(new java.io.InputStreamReader(
                socket.getInputStream(),StandardCharsets.US_ASCII)).readLine();
            assertNotNull("No HTTP response",statusLine);
            assertTrue("Expected bounded chunk framing rejection: "+statusLine,
                statusLine.startsWith("HTTP/1.1 400"));
        } finally {bridge.getClass().getMethod("stop").invoke(bridge);}
    }
    @Test public void localLogSearchAndPaginationRejectInvalidBounds() throws Exception {
        Assume.assumeTrue(BuildConfig.DEVELOPMENT_TOOLS);
        try(StateStore store=new StateStore(context())) {
            String nonce="dev-bridge-test-"+System.nanoTime();
            store.record(new JSONObject().put("type","log").put("message",nonce));
            JSONObject found=store.queryEvents(nonce,0,10).getJSONObject(0);
            assertEquals(nonce,found.getString("message"));
            JSONObject history=new JSONObject().put("query","absent-synthetic-query").put("limit",5);
            assertEquals(0,history("query",StateStore.class,store,history).getJSONArray("messages").length());
            try {history("query",StateStore.class,store,new JSONObject().put("limit",101));fail("limit should reject");}
            catch(IllegalArgumentException expected) {}
            try {history("events",StateStore.class,store,new JSONObject().put("offset",-1));fail("offset should reject");}
            catch(IllegalArgumentException expected) {}
            JSONObject checkpoint=new JSONObject()
                .put("mainMessages",new JSONArray().put(new JSONObject().put("timestamp",100).put("role","user").put("content","main")))
                .put("workerMessages",new JSONObject().put("worker-1",new JSONArray().put(new JSONObject().put("timestamp",300).put("role","assistant").put("content","worker"))));
            JSONObject ordered=history("queryCheckpoint",JSONObject.class,checkpoint,new JSONObject().put("limit",1));
            assertEquals("worker-1",ordered.getJSONArray("messages").getJSONObject(0).getString("conversationId"));
            assertEquals(1,ordered.getInt("nextOffset"));
            JSONObject page=history("queryCheckpoint",JSONObject.class,checkpoint,new JSONObject().put("limit",1).put("offset",1));
            assertEquals("main",page.getJSONArray("messages").getJSONObject(0).getString("conversationId"));
        }
    }
}
