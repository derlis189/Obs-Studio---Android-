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
    static boolean rustWsMaskInplace(byte[] payload, int len, int maskLe) { return false; }
    static byte[] rustExtractJsonImageB64(byte[] jsonBytes) { return null; }
    static int rustParseVmcOsc(byte[] data, int len, int[] metaOut, float[] floatsOut) { return -1; }
    static boolean rustConstTimeEq(byte[] a, byte[] b) {
        return a != null && b != null && java.security.MessageDigest.isEqual(a, b);
    }
    static int rustWsParseHeader(byte[] hdr, int len, long maxPayload, boolean requireMasked, long[] outInfo) { return -2; }
    static byte[] rustPtzPelcoD(int addr, int cmd1, int cmd2, int d1, int d2) { return null; }
    static byte[] rustPtzPelcoDMove(int addr, float pan, float tilt, float zoom) { return null; }
    static byte[] rustPtzViscaWrapUdp(int seq, byte[] payload) { return null; }
    static boolean rustParseTwitchIrc(byte[] line, int len, int[] outMeta) { return false; }
    static int rustParseHexColor(byte[] hexBytes, int fallbackArgb) { return fallbackArgb; }
    static boolean ensureVlcLoaded() { return false; }
}
