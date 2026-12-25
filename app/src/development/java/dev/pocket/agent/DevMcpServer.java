package dev.pocket.agent;

import fi.iki.elonen.NanoHTTPD;
import java.nio.charset.StandardCharsets;
import java.io.InputStream;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import android.os.SystemClock;
import java.util.concurrent.*;
import org.json.JSONArray;
import org.json.JSONObject;

final class DevMcpServer extends NanoHTTPD {
    private static final int MAX_BODY = 1_048_576;
    private static final int MAX_CHUNKS = 4096;
    private static final int MAX_FRAMING_BYTES = 64 * 1024;
    private final byte[] auth;
    private final android.content.Context context;
    private final ThreadPoolExecutor workers;
    private final ScheduledExecutorService remoteExpiry = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean closing;
    private final boolean allowControl;
    private final Object remoteLock = new Object();
    private RemoteSession remoteSession;
    private static final int MAX_REMOTE_CALLS = 4096;
    private static final long REMOTE_IDLE_MS = 30 * 60 * 1000L;

    private static final class RemoteSession {
        final String id = UUID.randomUUID().toString();
        // Never put the wire session credential in runtime owner IDs or activity logs.
        final String runtimeId = UUID.randomUUID().toString();
        final Set<String> requestIds = new HashSet<>();
        final AtomicInteger inFlight = new AtomicInteger();
        long lastActivity = SystemClock.elapsedRealtime();
        RuntimeHost host;
    }

    DevMcpServer(android.content.Context context, String token) {
        this(context, token, false);
    }

    DevMcpServer(android.content.Context context, String token, boolean allowControl) {
        this(context,token,allowControl,8767);
    }

    DevMcpServer(android.content.Context context, String token, boolean allowControl, int port) {
        super("127.0.0.1", port);
        this.context = context.getApplicationContext();
        this.auth = token == null || token.isEmpty()
            ? null
            : ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        this.allowControl = allowControl;
        int concurrency=remote()?1:2;
        workers=new ThreadPoolExecutor(concurrency,concurrency,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(12));
        if (remote()) remoteExpiry.scheduleWithFixedDelay(()->{
            synchronized(remoteLock) {expireRemoteSessionLocked();}
        },30,30,TimeUnit.SECONDS);
    }

    private boolean remote() { return auth != null; }

    boolean hasRemoteSession() {
        synchronized(remoteLock) { return remoteSession != null && !closing; }
    }

    int remoteCallsInFlight() {
        synchronized(remoteLock) { return remoteSession == null ? 0 : remoteSession.inFlight.get(); }
    }

    /** Called with remoteLock held. The runtime revocation closes admission immediately. */
    private void endRemoteSessionLocked(RemoteSession session) {
        if (remoteSession != session) return;
        remoteSession = null;
        if (session.host != null) session.host.revokeRemoteSession(session.runtimeId);
    }

    private void expireRemoteSessionLocked() {
        if (remoteSession != null && remoteSession.inFlight.get() == 0 &&
            SystemClock.elapsedRealtime() - remoteSession.lastActivity >= REMOTE_IDLE_MS)
            endRemoteSessionLocked(remoteSession);
    }

    private RemoteSession remoteSession(String id) {
        synchronized(remoteLock) {
            expireRemoteSessionLocked();
            if (closing || remoteSession == null || !remoteSession.id.equals(id)) return null;
            remoteSession.lastActivity = SystemClock.elapsedRealtime();
            return remoteSession;
        }
    }

    private RemoteSession beginRemoteSession() {
        synchronized(remoteLock) {
            expireRemoteSessionLocked();
            if (closing || remoteSession != null) return null;
            return remoteSession = new RemoteSession();
        }
    }

    private boolean reserveRequest(RemoteSession session, Object id) {
        synchronized(remoteLock) {
            if (closing || remoteSession != session || session.requestIds.size() >= MAX_REMOTE_CALLS) return false;
            // JSON-RPC number and string IDs are distinct. Never evict accepted
            // IDs while the session remains active, which would allow replay.
            return session.requestIds.add((id instanceof String ? "s:" : "n:") + id);
        }
    }

    private JSONObject executeRemote(RemoteSession session, String name, JSONObject args) throws Exception {
        CompletableFuture<JSONObject> pending;
        synchronized(remoteLock) {
            if (closing || remoteSession != session) throw new IllegalStateException("Remote session ended");
            RuntimeHost host=AgentService.peekHost();
            if (host == null) throw new IllegalStateException("Agent service unavailable");
            if (session.host != host) {
                if (session.host != null) {
                    endRemoteSessionLocked(session);
                    throw new IllegalStateException("Agent restarted; reconnect");
                }
                if (!host.beginRemoteSession(session.runtimeId)) throw new IllegalStateException("Agent unavailable");
                session.host=host;
            }
            pending=host.remoteToolCall(session.runtimeId,name,args);
        }
        JSONObject result=pending.get(40,TimeUnit.SECONDS);
        synchronized(remoteLock) {
            if (closing || remoteSession != session) throw new IllegalStateException("Remote session ended");
        }
        return name.equals("phone_capabilities") ? RemoteControlPolicy.capabilities(result) : result;
    }

    private Response respond(Response.IStatus status, String body) {
        Response result = newFixedLengthResponse(status, "application/json; charset=utf-8", body);
        result.addHeader("Cache-Control", "no-store");
        result.addHeader("X-Content-Type-Options", "nosniff");
        return result;
    }
    private Response error(Response.IStatus status, int code, String message, Object id) {
        return respond(status, object("jsonrpc","2.0","id",id,"error",object("code",code,"message",message)).toString());
    }
    private static JSONObject object(Object... fields) {
        JSONObject result = new JSONObject();
        try { for (int i=0;i<fields.length;i+=2) result.put((String)fields[i],fields[i+1]); }
        catch(Exception e) { throw new IllegalStateException(e); }
        return result;
    }
    private static JSONObject definition(String name, String description, JSONObject schema) {
        return object("name",name,"description",description,"inputSchema",schema);
    }
    private static JSONObject schema(Object... pairs) {
        JSONObject properties = new JSONObject();
        try { for(int i=0;i<pairs.length;i+=2) properties.put((String)pairs[i],pairs[i+1]); }
        catch(Exception e) { throw new IllegalStateException(e); }
        return object("type","object","properties",properties,"additionalProperties",false);
    }
    private static JSONObject field(String type) { return object("type",type); }
    private JSONObject diagnostics(String name) throws Exception {
        try (StateStore store = new StateStore(context)) {
            return switch(name) {
                case "debug_history" -> definition(name, "Search saved main and worker messages and tool-call transcripts; optional conversationId, query, limit (1..100), offset.", schema(
                    "query",field("string"),"conversationId",field("string"),"limit",field("integer"),"offset",field("integer")));
                case "debug_events" -> definition(name, "Search recent locally persisted runtime tool activity, errors and readiness events.", schema(
                    "query",field("string"),"limit",field("integer"),"offset",field("integer")));
                case "debug_state" -> definition(name, "Inspect the last rendered runtime state, without credentials or provider token fields.", schema());
                default -> throw new IllegalArgumentException("Unknown diagnostic");
            };
        }
    }
    private JSONObject execute(String name, JSONObject args) throws Exception {
        if(name.startsWith("debug_")) {
            try(StateStore store=new StateStore(context)) {
                JSONObject payload=switch(name) {
                    case "debug_history" -> DevHistory.query(store,args);
                    case "debug_events" -> DevHistory.events(store,args);
                    case "debug_state" -> object("state",store.load());
                    default -> throw new IllegalArgumentException("Unknown diagnostic");
                };
                return object("content",new JSONArray().put(object("type","text","text",payload.toString())),"structuredContent",payload,"isError",false);
            }
        }
        RuntimeHost host = AgentService.peekHost();
        if (host == null) return object("isError",true,"content",new JSONArray().put(object("type","text","text","Agent service not running")));
        return host.developmentToolCall(name,args).get(40,TimeUnit.SECONDS);
    }
    private static boolean supported(String v) {
        return v.equals("2025-11-25") || v.equals("2025-06-18") || v.equals("2025-03-26");
    }
    private static String readHeaderLine(InputStream input) throws IOException {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        for (int c; (c=input.read())!=-1;) {
            if (c=='\n') {
                byte[] line=bytes.toByteArray();
                int end=line.length>0 && line[line.length-1]=='\r'?line.length-1:line.length;
                return new String(line,0,end,StandardCharsets.US_ASCII);
            }
            if (bytes.size()>=8192) throw new IOException("Chunk header too large");
            bytes.write(c);
        }
        throw new IOException("Incomplete chunked request");
    }
    private static byte[] readRequestBody(IHTTPSession request) throws IOException {
        String encoding=request.getHeaders().getOrDefault("transfer-encoding","");
        boolean chunked=encoding.equalsIgnoreCase("chunked");
        String length=request.getHeaders().get("content-length");
        if (!encoding.isEmpty() && !chunked) throw new IOException("Unsupported transfer encoding");
        if (chunked && length!=null) throw new IOException("Conflicting request framing");
        InputStream input=request.getInputStream();
        if (!chunked) {
            int size;
            try {size=Integer.parseInt(length==null?"-1":length);}
            catch(NumberFormatException error){throw new IOException("Invalid Content-Length",error);}
            if (size<1||size>MAX_BODY) throw new IOException("Invalid body length");
            return readFully(input,size);
        }
        ByteArrayOutputStream result=new ByteArrayOutputStream();
        long framingBytes=0;
        int chunks=0;
        while (true) {
            if (++chunks>MAX_CHUNKS) throw new IOException("Too many chunks");
            String header=readHeaderLine(input);
            framingBytes+=header.length()+2L;
            if (framingBytes>MAX_FRAMING_BYTES) throw new IOException("Chunk framing too large");
            String sizeHex=header.split(";",2)[0].trim();
            if (sizeHex.isEmpty() || sizeHex.length()>8) throw new IOException("Invalid chunk length");
            long size;
            try {size=Long.parseLong(sizeHex,16);}
            catch(NumberFormatException error){throw new IOException("Invalid chunk length",error);}
            if (size<0||size>MAX_BODY-result.size()) throw new IOException("Body too large");
            if (size==0) {
                // Trailer headers must be finite, and never influence authorization.
                while (true) {
                    String trailer=readHeaderLine(input);
                    framingBytes+=trailer.length()+2L;
                    if (framingBytes>MAX_FRAMING_BYTES) throw new IOException("Chunk framing too large");
                    if (trailer.isEmpty()) return result.toByteArray();
                }
            }
            framingBytes+=2; // Required CRLF after each payload.
            if (framingBytes>MAX_FRAMING_BYTES) throw new IOException("Chunk framing too large");
            result.write(readFully(input,(int)size));
            if (input.read()!='\r'||input.read()!='\n') throw new IOException("Invalid chunk terminator");
        }
    }
    private static byte[] readFully(InputStream input,int size) throws IOException {
        byte[] bytes=new byte[size];int done=0;
        while (done<size) {
            int n=input.read(bytes,done,size-done);
            if (n<0) throw new IOException("Truncated body");
            if (n==0) continue;
            done+=n;
        }
        return bytes;
    }
    @Override public Response serve(IHTTPSession request) {
        String authorization=request.getHeaders().get("authorization");
        if(auth!=null && (authorization==null || !MessageDigest.isEqual(auth,authorization.getBytes(StandardCharsets.UTF_8))))
            return error(Response.Status.UNAUTHORIZED,-32001,"Bearer authorization required",null);
        if(request.getHeaders().containsKey("origin"))
            return error(Response.Status.FORBIDDEN,-32002,"Browser access disabled",null);
        if(!"/mcp".equals(request.getUri()))
            return error(Response.Status.NOT_FOUND,-32601,"Unknown endpoint",null);
        if(closing)return error(Response.Status.SERVICE_UNAVAILABLE,-32000,"Server stopping",null);
        String sessionHeader=request.getHeaders().get("mcp-session-id");
        if(remote() && request.getMethod()==Method.DELETE) {
            RemoteSession session=remoteSession(sessionHeader);
            if(session==null)return error(Response.Status.NOT_FOUND,-32003,"Remote session not found",null);
            synchronized(remoteLock) {endRemoteSessionLocked(session);}
            return respond(Response.Status.OK,"");
        }
        if(request.getMethod()!=Method.POST)
            return error(Response.Status.METHOD_NOT_ALLOWED,-32600,"POST only, or DELETE to end a remote session",null);
        String protocol=request.getHeaders().get("mcp-protocol-version");
        if(protocol!=null && !supported(protocol))
            return error(Response.Status.BAD_REQUEST,-32600,"Unsupported MCP protocol",null);
        String type=request.getHeaders().get("content-type");
        if(type==null || !type.split(";",2)[0].trim().equalsIgnoreCase("application/json"))
            return error(Response.Status.UNSUPPORTED_MEDIA_TYPE,-32600,"JSON required",null);
        JSONObject input;Object id=null;
        try {
            byte[] content=readRequestBody(request);
            if(content.length==0)throw new IllegalArgumentException("Empty body");
            input=new JSONObject(new String(content,StandardCharsets.UTF_8));
            if(!"2.0".equals(input.optString("jsonrpc"))) throw new IllegalArgumentException();
            id=input.opt("id");
            if(id!=null && !(id instanceof String || id instanceof Integer || id instanceof Long)) throw new IllegalArgumentException();
            if(id instanceof String && ((String)id).length()>256)throw new IllegalArgumentException();
        } catch(Exception error) {
            return error(Response.Status.BAD_REQUEST,-32700,"Invalid JSON-RPC request",id);
        }
        String method=input.optString("method");
        RemoteSession remoteCall=null;
        if(remote() && !method.equals("initialize")) {
            remoteCall=remoteSession(sessionHeader);
            if(remoteCall==null)return error(Response.Status.NOT_FOUND,-32003,"Initialize a fresh authenticated MCP session",id);
        }
        if(!input.has("id")) {
            if(method.startsWith("notifications/")) return respond(Response.Status.ACCEPTED,"");
            return error(Response.Status.BAD_REQUEST,-32600,"Request id required",null);
        }
        JSONObject params=input.optJSONObject("params");
        if(params==null)params=new JSONObject();
        JSONObject result;
        try {
            switch(method) {
                case "initialize" -> {
                    if(remote()) {
                        if(sessionHeader!=null)return error(Response.Status.BAD_REQUEST,-32600,"Initialize must not reuse a session header",id);
                        RemoteSession session=beginRemoteSession();
                        if(session==null)return error(Response.Status.BAD_REQUEST,-32004,"Remote session already active; disconnect it or stop the bridge first",id);
                        result=object("protocolVersion",supported(params.optString("protocolVersion","2025-11-25"))?params.optString("protocolVersion","2025-11-25"):"2025-11-25",
                            "capabilities",object("tools",object("listChanged",false)),"serverInfo",object("name","pocket-agent-remote","version",BuildConfig.VERSION_NAME),
                            "instructions","Owner-authorized "+(allowControl?"control":"view-only")+" session for its private virtual display only. No arbitrary shell, direct private-history/contacts/SMS APIs, or physical-display access. Other app screens may contain personal data. Use phone_capabilities and unique operation_id for permitted UI mutations; inspect screen before retrying uncertain outcomes. Release display and DELETE this MCP session when finished. Never bypass a secure lock screen.");
                        Response initialized=respond(Response.Status.OK,object("jsonrpc","2.0","id",id,"result",result).toString());
                        initialized.addHeader("Mcp-Session-Id",session.id);
                        return initialized;
                    }
                    result=object("protocolVersion",supported(params.optString("protocolVersion","2025-11-25"))?params.optString("protocolVersion","2025-11-25"):"2025-11-25",
                        "capabilities",object("tools",object("listChanged",false)),"serverInfo",object("name","pocket-agent-development","version",BuildConfig.VERSION_NAME),
                        "instructions","Development-only privileged bridge. All phone tools can affect the real device. Use phone_capabilities and operation_id for mutations; never blindly retry unknown outcomes. debug_history and debug_events inspect saved local evidence. Release virtual displays when finished.");
                }
                case "ping" -> result=new JSONObject();
                case "tools/list" -> {
                    if(remote()) {
                        result=object("tools",RemoteControlPolicy.definitions(context,allowControl));
                        break;
                    }
                    JSONArray tools=new JSONArray();
                    RuntimeHost host=AgentService.peekHost();
                    if(host==null) return error(Response.Status.SERVICE_UNAVAILABLE,-32000,"Agent initializing; retry tools/list",id);
                    JSONArray original;
                    try {original=host.developmentToolList().get(8,TimeUnit.SECONDS);}
                    catch(Exception notReady) {return error(Response.Status.SERVICE_UNAVAILABLE,-32000,"Agent initializing; retry tools/list",id);}
                    for(int i=0;i<original.length();i++)tools.put(original.get(i));
                    tools.put(diagnostics("debug_history"));
                    tools.put(diagnostics("debug_events"));
                    tools.put(diagnostics("debug_state"));
                    result=object("tools",tools);
                }
                case "tools/call" -> {
                    String name=params.getString("name");
                    JSONObject args=params.optJSONObject("arguments");
                    if(args==null) {
                        if(params.has("arguments"))return error(Response.Status.OK,-32602,"Object arguments required",id);
                        args=new JSONObject();
                    }
                    if(closing)return error(Response.Status.SERVICE_UNAVAILABLE,-32000,"Server stopping",id);
                    RemoteSession scoped=remoteCall;
                    if(scoped!=null) {
                        try { RemoteControlPolicy.validate(name,args,allowControl); }
                        catch(IllegalArgumentException denied) {return error(Response.Status.OK,-32602,"Tool or arguments outside remote scope",id);}
                        if(!reserveRequest(scoped,id))return error(Response.Status.OK,-32005,"Duplicate or exhausted remote request ID; do not replay",id);
                        scoped.inFlight.incrementAndGet();
                    }
                    JSONObject copied=args;Future<JSONObject> future;
                    try {future=workers.submit(()->scoped==null?execute(name,copied):executeRemote(scoped,name,copied));}
                    catch(RejectedExecutionException full) {
                        if(scoped!=null)scoped.inFlight.decrementAndGet();
                        result=object("isError",true,"content",new JSONArray().put(object("type","text","text","Device action queue full")));break;
                    }
                    try {result=future.get(42,TimeUnit.SECONDS);}
                    catch(TimeoutException timeout) {
                        future.cancel(true);
                        if(scoped!=null) synchronized(remoteLock) {endRemoteSessionLocked(scoped);}
                        result=object("isError",true,"content",new JSONArray().put(object("type","text","text","Operation outcome unknown; inspect device state before retrying")));
                    }
                    catch(ExecutionException failure) {
                        if(scoped!=null) synchronized(remoteLock) {endRemoteSessionLocked(scoped);}
                        result=object("isError",true,"content",new JSONArray().put(object("type","text","text",scoped==null?"Tool rejected or unavailable; inspect debug_events":"Remote session ended: tool unavailable or device locked; inspect phone state before reconnecting")));
                    }
                    finally {if(scoped!=null)scoped.inFlight.decrementAndGet();}
                    break;
                }
                case "resources/list" -> result=object("resources",new JSONArray());
                case "prompts/list" -> result=object("prompts",new JSONArray());
                default -> {return error(Response.Status.OK,-32601,"Method not found",id);}
            }
        } catch(Exception error) {return error(Response.Status.OK,-32602,"Invalid parameters or runtime unavailable",id);}
        return respond(Response.Status.OK,object("jsonrpc","2.0","id",id,"result",result).toString());
    }
    @Override public void stop() {
        synchronized(remoteLock) {
            closing=true;
            if(remoteSession!=null)endRemoteSessionLocked(remoteSession);
        }
        remoteExpiry.shutdownNow();
        for(Runnable queued:workers.shutdownNow())if(queued instanceof Future<?> future)future.cancel(true);
        super.stop();
    }
}
