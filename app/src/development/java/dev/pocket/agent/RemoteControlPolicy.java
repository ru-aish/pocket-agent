package dev.pocket.agent;

import android.content.Context;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Wireless bridge deliberately does not inherit the privileged local debugging grant. */
final class RemoteControlPolicy {
    private static final Set<String> READ = Set.of(
        "phone_capabilities", "phone_apps", "phone_observe", "phone_screen", "phone_shell");
    private static final Set<String> CONTROL = Set.of("phone_open_app", "phone_act");
    private static final Set<String> ACT_KEYS = Set.of("kind","snapshot_id","x","y","end_x","end_y",
        "duration_ms","text","replace","input_method","key","direction","selector","operation_id","display_target");
    private static final Set<String> CAPABILITY_KEYS = Set.of("version","operation_prefix",
        "operation_nonce_min_length","operation_nonce_max_length","accessibility_connected","interactive","locked");
    private RemoteControlPolicy() {}

    private static JSONObject obj(Object... pairs) throws Exception {
        JSONObject object = new JSONObject();
        for (int i=0; i<pairs.length; i+=2) object.put((String)pairs[i],pairs[i+1]);
        return object;
    }

    static JSONArray definitions(Context context, boolean control) throws Exception {
        JSONArray source;
        try (InputStream input=context.getAssets().open("tools.json")) {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] buffer=new byte[4096];int n;
            while((n=input.read(buffer))!=-1)bytes.write(buffer,0,n);
            source=new JSONArray(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
        }
        JSONArray list=new JSONArray();
        for(int i=0;i<source.length();i++) {
            JSONObject tool=source.getJSONObject(i);
            String name=tool.getString("name");
            if(!READ.contains(name) && !(control&&CONTROL.contains(name))) continue;
            if(name.equals("phone_shell")) {
                // A shell-UID process is not a sandbox. Only the existing
                // private display lease/capture primitives cross the network.
                tool=obj("name",name,"description",
                    "Manage and capture this remote session's private display. Only acquire, capture and release are accepted; shell commands, files and other display IDs are not accessible.",
                    "inputSchema",obj("type","object","additionalProperties",false,"required",new JSONArray().put("action"),
                        "properties",obj("action",obj("type","string","enum",new JSONArray().put("acquire").put("capture").put("release")),
                            "max_image_dimension",obj("type","integer","minimum",256,"maximum",1600))),
                    "annotations",obj("readOnlyHint",false,"destructiveHint",false));
            } else if(name.equals("phone_capabilities")) {
                tool.put("description","Get limited readiness, lock status, and operation ID prefix for remote screen work. Does not return accounts, notifications, phone numbers or other private capability details.");
            } else if(name.equals("phone_observe")||CONTROL.contains(name)) {
                JSONObject target=tool.getJSONObject("inputSchema").getJSONObject("properties").getJSONObject("display_target");
                target.put("enum",new JSONArray().put("virtual"));
                target.put("description","Only the remote session's own private virtual display is permitted.");
                if(name.equals("phone_observe"))tool.put("description","Observe this session's private display, including optional screenshot. Obtain a fresh snapshot before each action.");
                if(name.equals("phone_open_app"))tool.put("description","Launch a visible launcher app on this session's private display only. Verify with phone_observe. Use the operation ID prefix and a unique nonce.");
                if(name.equals("phone_act"))tool.put("description","Use a fresh snapshot to perform touch, gesture or keyboard input on this session's private display only. Use a unique operation_id; verify results before any retry.");
            }
            list.put(tool);
        }
        return list;
    }

    private static void only(JSONObject args, Set<String> allowed) {
        Iterator<String> iterator=args.keys();
        while(iterator.hasNext()) if(!allowed.contains(iterator.next()))throw new IllegalArgumentException("Unexpected argument");
    }

    static void validate(String name, JSONObject args, boolean control) {
        if(!READ.contains(name) && !(control&&CONTROL.contains(name)))
            throw new IllegalArgumentException("Not granted");
        if(args.has("display_target") && !"virtual".equals(args.opt("display_target")))
            throw new IllegalArgumentException("Private virtual display only");
        switch(name) {
            case "phone_capabilities", "phone_apps" -> only(args,Set.of());
            case "phone_observe" -> only(args,Set.of("include_image","max_image_dimension","max_nodes","display_target"));
            case "phone_screen" -> {
                only(args,Set.of("action"));
                if(!"release".equals(args.opt("action")))throw new IllegalArgumentException("Release only");
            }
            case "phone_shell" -> {
                if(!Set.of("acquire","capture","release").contains(args.optString("action","")))
                    throw new IllegalArgumentException("No raw shell");
                only(args,"capture".equals(args.opt("action"))?Set.of("action","max_image_dimension"):Set.of("action"));
            }
            case "phone_open_app" -> {
                only(args,Set.of("package_name","operation_id","display_target"));
                if("dev.pocket.agent".equals(args.optString("package_name")))
                    throw new IllegalArgumentException("Remote bridge configuration is local-only");
            }
            case "phone_act" -> {
                only(args,ACT_KEYS);
                if(args.has("selector")) {
                    JSONObject selector=args.optJSONObject("selector");
                    if(selector==null)throw new IllegalArgumentException("Object selector required");
                    only(selector,Set.of("resource_id","text","description"));
                }
            }
            default -> throw new IllegalArgumentException("Not granted");
        }
    }

    static JSONObject capabilities(JSONObject result) throws Exception {
        JSONObject details=result.optJSONObject("details");
        if(details==null || result.optBoolean("isError"))
            return obj("isError",true,"content",new JSONArray().put(obj("type","text","text","Remote phone capabilities unavailable")));
        JSONObject filtered=new JSONObject();
        for(String key:CAPABILITY_KEYS)if(details.has(key))filtered.put(key,details.get(key));
        filtered.put("remote_scope","private_virtual_display_only");
        return obj("isError",false,"content",new JSONArray().put(obj("type","text","text",filtered.toString())),
            "structuredContent",filtered);
    }
}
