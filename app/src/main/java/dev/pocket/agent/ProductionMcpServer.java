package dev.pocket.agent;

import android.content.Context;
import android.os.SystemClock;
import android.view.ViewConfiguration;
import fi.iki.elonen.NanoHTTPD;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

final class ProductionMcpServer extends NanoHTTPD {
    private static final int BODY_LIMIT = 16_384;
    private static final Set<String> ALLOWED_TOOLS = Set.of("phone_capabilities", "phone_open_app", "phone_observe", "phone_act");
    private static final Set<String> ACTIONS = Set.of("tap", "swipe");
    private final NativeTools nativeTools;
    private final String approvedPackage;
    private final String owner = "scoped-mcp-" + UUID.randomUUID();
    private final byte[] authorization;
    private final McpShareLease lease;
    private final BoundedRunner runner = new BoundedRunner();
    private int display = -1;
    private String snapshot = "";
    private long snapshotTime;
    private int snapshotWidth, snapshotHeight;

    ProductionMcpServer(Context context, String pkg, String token, int port, McpShareLease lease) throws Exception {
        super("127.0.0.1", port);
        this.lease = lease;
        if (token.length() < 43) throw new IllegalArgumentException("Session token required");
        authorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        approvedPackage = pkg;
        nativeTools = new NativeTools(context);
        setAsyncRunner(runner);
    }
    private static final class BoundedRunner extends DefaultAsyncRunner {
        private final ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4));
        private final Set<ClientHandler> clients = java.util.concurrent.ConcurrentHashMap.newKeySet();

        @Override public void exec(ClientHandler client) {
            clients.add(client);
            try { pool.execute(() -> { try { client.run(); } finally { clients.remove(client); } }); }
            catch (RejectedExecutionException full) { clients.remove(client); client.close(); }
        }
        @Override public void closed(ClientHandler client) { clients.remove(client); }
        @Override public void closeAll() {
            pool.shutdownNow();
            for (ClientHandler client : clients) client.close();
            clients.clear();
        }
    }
    void revoke() { lease.revoke(); }
    private boolean live() { return lease.active(); }
    private void requireLive() {
        if (!live()) throw new IllegalStateException("Sharing ended");
    }
    @Override public void stop() {
        revoke();
        super.stop();
        // Serialize cleanup with any already-dispatched action.
        synchronized (this) { nativeTools.close(); }
    }
    private static Response response(Response.Status status, JSONObject json) {
        Response r = newFixedLengthResponse(status, "application/json; charset=utf-8", json == null ? "" : json.toString());
        r.addHeader("Cache-Control", "no-store");
        r.addHeader("X-Content-Type-Options", "nosniff");
        r.closeConnection(true);
        return r;
    }
    private static Response error(Response.Status status, Object id, int code, String message) {
        return response(status, Json.obj("jsonrpc","2.0","id",id,"error",Json.obj("code",code,"message",message)));
    }
    private static boolean protocol(String s) {
        return "2025-11-25".equals(s) || "2025-06-18".equals(s) || "2025-03-26".equals(s);
    }
    @Override public Response serve(IHTTPSession req) {
        if (req.getHeaders().containsKey("origin") || !"127.0.0.1".equals(req.getRemoteIpAddress()))
            return error(Response.Status.FORBIDDEN,null,-32000,"Native MCP clients only");
        String header = req.getHeaders().getOrDefault("authorization", "");
        if (!live() || !MessageDigest.isEqual(authorization, header.getBytes(StandardCharsets.UTF_8))) {
            Response no = error(Response.Status.UNAUTHORIZED,null,-32001,"Active session bearer required");
            no.addHeader("WWW-Authenticate","Bearer");
            return no;
        }
        if (!"/mcp".equals(req.getUri()) || req.getMethod() != Method.POST)
            return error(Response.Status.METHOD_NOT_ALLOWED,null,-32600,"POST /mcp only");
        String version = req.getHeaders().get("mcp-protocol-version");
        if (version != null && !protocol(version))
            return error(Response.Status.BAD_REQUEST,null,-32600,"Unsupported protocol version");
        if (!"application/json".equalsIgnoreCase(req.getHeaders().getOrDefault("content-type","").split(";",2)[0].trim())
                || req.getHeaders().containsKey("transfer-encoding"))
            return error(Response.Status.BAD_REQUEST,null,-32600,"Use JSON with explicit Content-Length");
        Object id = null;
        try {
            int n = Integer.parseInt(req.getHeaders().getOrDefault("content-length","0"));
            if (n < 1 || n > BODY_LIMIT) return error(Response.Status.BAD_REQUEST,null,-32600,"Invalid request size");
            InputStream stream = req.getInputStream();
            byte[] bytes = new byte[n];
            for (int offset = 0; offset < n;) {
                int read = stream.read(bytes, offset, n - offset);
                if (read <= 0) throw new IllegalArgumentException();
                offset += read;
            }
            JSONObject request = new JSONObject(new String(bytes,StandardCharsets.UTF_8));
            id = request.opt("id");
            if (id != null && !(id instanceof String || id instanceof Integer || id instanceof Long)) throw new IllegalArgumentException();
            if (!"2.0".equals(request.optString("jsonrpc"))) throw new IllegalArgumentException();
            String method = request.getString("method");
            if (id == null) {
                if ("notifications/initialized".equals(method)) return response(Response.Status.ACCEPTED,null);
                return error(Response.Status.BAD_REQUEST,null,-32600,"Request ID required");
            }
            JSONObject params = request.optJSONObject("params");
            if (params == null) params = new JSONObject();
            JSONObject result;
            switch (method) {
                case "initialize" -> {
                    String offered = params.optString("protocolVersion");
                    result = Json.obj("serverInfo",Json.obj("name","pocket-agent-app-sharing","version",BuildConfig.VERSION_NAME),
                        "protocolVersion",protocol(offered)?offered:"2025-11-25",
                        "capabilities",Json.obj("tools",Json.obj("listChanged",false)));
                }
                case "ping" -> result = new JSONObject();
                case "tools/list" -> result = Json.obj("tools",catalogue());
                case "tools/call" -> {
                    String name = params.getString("name");
                    JSONObject args = params.optJSONObject("arguments");
                    result = call(name, args == null ? new JSONObject() : args);
                    // Handshakes, pings, discovery and failed tool calls do not keep the tunnel open.
                    if (!"phone_capabilities".equals(name) && !result.optBoolean("isError")) lease.used();
                }
                default -> {return error(Response.Status.OK,id,-32601,"Method not found");}
            }
            if (!live()) return error(Response.Status.UNAUTHORIZED,id,-32001,"Sharing ended");
            return response(Response.Status.OK,Json.obj("jsonrpc","2.0","id",id,"result",result));
        } catch (Exception failure) {
            return error(Response.Status.BAD_REQUEST,id,-32602,"Invalid request or sharing ended");
        }
    }
    private static JSONObject field(String type) { return Json.obj("type",type); }
    private static JSONObject tool(String name, String description, JSONObject properties, String... required) {
        return Json.obj("name",name,"description",description,"inputSchema",
            Json.obj("type","object","properties",properties,"required",Json.arr((Object[]) required),"additionalProperties",false));
    }
    private static JSONArray catalogue() {
        return Json.arr(
            tool("phone_capabilities","Get the locally approved app and operation prefix",new JSONObject()),
            tool("phone_open_app","Open the locally approved app on its separate virtual display",
                Json.obj("package_name",field("string"),"operation_id",field("string")),"package_name","operation_id"),
            tool("phone_observe","Read text from the approved app on its separate display; no images",
                Json.obj("max_nodes",Json.obj("type","integer","minimum",0,"maximum",100))),
            tool("phone_act","Tap or swipe on a fresh approved-app observation",
                Json.obj("kind",Json.obj("type","string","enum",Json.arr("tap","swipe")),
                    "snapshot_id",field("string"),"operation_id",field("string"),"x",field("integer"),"y",field("integer"),
                    "end_x",field("integer"),"end_y",field("integer")),"kind","snapshot_id","operation_id")
        );
    }
    private static boolean keys(JSONObject a, String... allowed) {
        Set<String> fields = Set.of(allowed);
        java.util.Iterator<String> it = a.keys();
        while (it.hasNext()) if (!fields.contains(it.next())) return false;
        return true;
    }
    private synchronized JSONObject call(String name, JSONObject args) throws Exception {
        requireLive();
        if (!ALLOWED_TOOLS.contains(name)) return rejected("Tool is not shared");
        switch (name) {
            case "phone_capabilities":
                if (args.length() == 0) return wrap(Json.obj("approved_package",approvedPackage,
                    "operation_prefix",nativeTools.operationPrefix(),"virtual_only",true));
                break;
            case "phone_open_app":
                snapshot = "";
                if (!keys(args,"package_name","operation_id") || !approvedPackage.equals(args.optString("package_name"))
                        || !args.optString("operation_id").matches(java.util.regex.Pattern.quote(nativeTools.operationPrefix()) + "_[A-Za-z0-9_-]{8,48}")) break;
                requireLive();
                JSONObject lease = nativeTools.scopedExecute("phone_screen",Json.obj("action","acquire"),owner,this::live);
                display = lease.optInt("display_id",-1);
                if (display <= 0) return rejected("Separate virtual display is unavailable");
                requireLive();
                JSONObject opened = nativeTools.scopedExecute(name,args.put("display_target","virtual"),owner,this::live);
                if (opened.optInt("display_id",-1) != display) return rejected("Virtual display changed");
                return wrap(opened);
            case "phone_observe":
                snapshot = "";
                if (!keys(args,"max_nodes") || display <= 0) break;
                Object count = args.opt("max_nodes");
                if (count != null && !(count instanceof Integer)) break;
                int nodes = args.optInt("max_nodes",40);
                if (nodes < 0 || nodes > 100) break;
                JSONObject observed = nativeTools.scopedObservation(owner,approvedPackage,nodes);
                if (observed.optInt("display_id",-1) != display || !approvedPackage.equals(observed.optString("package_name")))
                    return rejected("Approved app is not visible on its virtual display");
                snapshot = observed.optString("snapshot_id");
                snapshotTime = SystemClock.elapsedRealtime();
                snapshotWidth = observed.optInt("coordinate_width");
                snapshotHeight = observed.optInt("coordinate_height");
                observed.remove("images");
                return wrap(observed);
            case "phone_act":
                if (!keys(args,"kind","snapshot_id","operation_id","x","y","end_x","end_y")
                        || !ACTIONS.contains(args.optString("kind")) || snapshot.isEmpty()
                        || !snapshot.equals(args.optString("snapshot_id"))
                        || SystemClock.elapsedRealtime()-snapshotTime > 15_000 || display <= 0
                        || !point(args,"x","y")) break;
                if ("swipe".equals(args.optString("kind"))) {
                    if (!point(args,"end_x","end_y")
                            || Math.hypot(args.getInt("end_x")-args.getInt("x"),args.getInt("end_y")-args.getInt("y")) < 36
                            || ViewConfiguration.getLongPressTimeout() <= 150) break;
                    args.put("duration_ms",150);
                } else if (args.has("end_x") || args.has("end_y")) break;
                // The native backend checks the same snapshot's package, Android window,
                // geometry, interaction revision and display immediately before dispatch.
                snapshot = "";
                requireLive();
                JSONObject performed = nativeTools.scopedExecute(name,args.put("display_target","virtual"),owner,this::live);
                return wrap(performed);
        }
        return rejected("Request outside the approved app or invalid/stale observation");
    }
    private boolean point(JSONObject args,String x,String y) {
        Object px = args.opt(x), py = args.opt(y);
        return px instanceof Integer ix && py instanceof Integer iy
            && ix >= 0 && iy >= 0 && ix < snapshotWidth && iy < snapshotHeight;
    }
    private static JSONObject rejected(String message) { return wrap(Json.failure("OUT_OF_SCOPE",message)); }
    private static JSONObject wrap(JSONObject data) {
        return Json.obj("structuredContent",data,"content",Json.arr(Json.obj("type","text","text",data.toString())),
            "isError",data.optBoolean("isError"));
    }
}
