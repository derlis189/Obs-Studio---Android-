package org.obsandroid.port;
import org.json.JSONObject;
final class NativeBridge {
    static volatile String state = "{\"programScene\":\"A\",\"previewScene\":\"A\",\"scenes\":[\"A\",\"B\"],\"studioMode\":true}";
    static String remoteGetState() { return state; }
    static String remoteExecuteAction(String raw) {
        JSONObject action = new JSONObject(raw), current = new JSONObject(state);
        if ("set_program_scene".equals(action.optString("action"))) current.put("programScene", action.getString("scene"));
        state = current.toString(); return "{\"ok\":true}";
    }
}
