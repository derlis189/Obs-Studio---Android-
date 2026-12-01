// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.util.Base64;
import android.util.Log;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Lightweight OBS WebSocket v5 (RPC v1) server over RFC 6455 on WebRemoteServer's TCP port 4455.
 * Enables Stream Deck, Bitfocus Companion, Touch Portal, and SAMMI over LAN/loopback using the
 * ephemeral session token as the OBS WebSocket password.
 */
final class ObsWebSocketV5 {
    private static final String TAG = "ObsWebSocketV5";
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_FRAME_BYTES = 131072;

    static void handleSession(Socket sock, InputStream in, OutputStream out,
                              String wsKey, String sessionPassword) {
        try {
            if (wsKey == null || wsKey.trim().isEmpty()) return;
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] acceptBytes = sha1.digest((wsKey.trim() + WS_GUID).getBytes(StandardCharsets.US_ASCII));
            String accept = Base64.encodeToString(acceptBytes, Base64.NO_WRAP);

            StringBuilder resp = new StringBuilder();
            resp.append("HTTP/1.1 101 Switching Protocols\r\n");
            resp.append("Upgrade: websocket\r\n");
            resp.append("Connection: Upgrade\r\n");
            resp.append("Sec-WebSocket-Accept: ").append(accept).append("\r\n");
            resp.append("Sec-WebSocket-Protocol: obswebsocket.json\r\n\r\n");
            out.write(resp.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();

            sock.setSoTimeout(30000);

            String salt = randomBase64(32);
            String challenge = randomBase64(32);
            JSONObject helloD = new JSONObject();
            helloD.put("obsWebSocketVersion", "5.5.0");
            helloD.put("rpcVersion", 1);
            if (sessionPassword != null && !sessionPassword.isEmpty()) {
                JSONObject auth = new JSONObject();
                auth.put("challenge", challenge);
                auth.put("salt", salt);
                helloD.put("authentication", auth);
            }
            sendText(out, envelope(0, helloD).toString());

            boolean identified = false;
            while (!sock.isClosed()) {
                WsFrame frame = readFrame(in);
                if (frame == null) break;
                if (frame.opcode == 0x8) { // Close
                    sendFrame(out, 0x8, new byte[0]);
                    break;
                }
                if (frame.opcode == 0x9) { // Ping -> Pong
                    sendFrame(out, 0xA, frame.payload);
                    continue;
                }
                if (frame.opcode != 0x1) continue; // Text only

                String text = new String(frame.payload, StandardCharsets.UTF_8);
                JSONObject msg = new JSONObject(text);
                int op = msg.optInt("op", -1);
                JSONObject d = msg.optJSONObject("d");
                if (d == null) d = new JSONObject();

                if (op == 1) { // Identify
                    if (sessionPassword != null && !sessionPassword.isEmpty()) {
                        String supplied = d.optString("authentication", "");
                        String expected = computeAuthResponse(sessionPassword, salt, challenge);
                        if (!MessageDigest.isEqual(
                                expected.getBytes(StandardCharsets.UTF_8),
                                supplied.getBytes(StandardCharsets.UTF_8))) {
                            sendClose(out, 4009, "Authentication failed");
                            break;
                        }
                    }
                    identified = true;
                    JSONObject idResp = new JSONObject();
                    idResp.put("negotiatedRpcVersion", 1);
                    sendText(out, envelope(2, idResp).toString());
                    continue;
                }

                if (!identified) {
                    sendClose(out, 4007, "Not identified");
                    break;
                }

                if (op == 6) { // Request
                    String reqType = d.optString("requestType", "");
                    String reqId = d.optString("requestId", "");
                    JSONObject reqData = d.optJSONObject("requestData");
                    if (reqData == null) reqData = new JSONObject();
                    JSONObject response = handleRequest(reqType, reqId, reqData);
                    sendText(out, envelope(7, response).toString());
                } else if (op == 8) { // RequestBatch
                    String reqId = d.optString("requestId", "");
                    JSONArray reqs = d.optJSONArray("requests");
                    JSONArray results = new JSONArray();
                    if (reqs != null) {
                        for (int i = 0; i < reqs.length(); ++i) {
                            JSONObject sub = reqs.optJSONObject(i);
                            if (sub == null) continue;
                            results.put(handleRequest(
                                sub.optString("requestType", ""),
                                sub.optString("requestId", ""),
                                sub.optJSONObject("requestData") != null ? sub.optJSONObject("requestData") : new JSONObject()));
                        }
                    }
                    JSONObject batchResp = new JSONObject();
                    batchResp.put("requestId", reqId);
                    batchResp.put("results", results);
                    sendText(out, envelope(9, batchResp).toString());
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "WebSocket v5 session ended: " + t.getMessage());
        }
    }

    private static JSONObject handleRequest(String type, String reqId, JSONObject data) throws Exception {
        JSONObject state = getObsState();
        JSONObject respData = new JSONObject();
        boolean ok = true;
        int code = 100;
        String comment = null;

        switch (type) {
            case "GetVersion": {
                respData.put("obsVersion", "31.0.0-android");
                respData.put("obsWebSocketVersion", "5.5.0");
                respData.put("rpcVersion", 1);
                respData.put("platform", "android");
                respData.put("platformDescription", "OBS Studio Android ARM64");
                break;
            }
            case "GetStats": {
                respData.put("activeFps", state.optDouble("fps", 0.0));
                respData.put("cpuUsage", state.optDouble("cpu", 0.0));
                respData.put("memoryUsage", 0.0);
                break;
            }
            case "GetSceneList": {
                String program = state.optString("programScene", "");
                String preview = state.optString("previewScene", "");
                respData.put("currentProgramSceneName", program);
                respData.put("currentPreviewSceneName", state.optBoolean("studioMode", false) ? preview : JSONObject.NULL);
                JSONArray rawScenes = state.optJSONArray("scenes");
                JSONArray scenesOut = new JSONArray();
                if (rawScenes != null) {
                    for (int i = 0; i < rawScenes.length(); ++i) {
                        JSONObject item = new JSONObject();
                        item.put("sceneName", rawScenes.optString(i, ""));
                        item.put("sceneIndex", i);
                        scenesOut.put(item);
                    }
                }
                respData.put("scenes", scenesOut);
                break;
            }
            case "GetCurrentProgramScene": {
                respData.put("currentProgramSceneName", state.optString("programScene", ""));
                break;
            }
            case "SetCurrentProgramScene": {
                String scene = data.optString("sceneName", "");
                if (scene.isEmpty()) { ok = false; code = 300; comment = "Missing sceneName"; }
                else ok = execAction(new JSONObject().put("action", "switch_scene").put("scene", scene));
                break;
            }
            case "GetStudioModeEnabled": {
                respData.put("studioModeEnabled", state.optBoolean("studioMode", false));
                break;
            }
            case "SetStudioModeEnabled": {
                boolean want = data.optBoolean("studioModeEnabled", false);
                if (want != state.optBoolean("studioMode", false)) {
                    ok = execAction(new JSONObject().put("action", "toggle_studio"));
                }
                break;
            }
            case "TriggerStudioModeTransition": {
                ok = execAction(new JSONObject().put("action", "transition"));
                break;
            }
            case "GetStreamStatus": {
                respData.put("outputActive", state.optBoolean("streaming", false));
                respData.put("outputReconnecting", false);
                break;
            }
            case "ToggleStream": {
                boolean was = state.optBoolean("streaming", false);
                ok = execAction(new JSONObject().put("action", "toggle_stream"));
                respData.put("outputActive", !was);
                break;
            }
            case "StartStream": {
                if (!state.optBoolean("streaming", false)) {
                    ok = execAction(new JSONObject().put("action", "toggle_stream"));
                }
                break;
            }
            case "StopStream": {
                if (state.optBoolean("streaming", false)) {
                    ok = execAction(new JSONObject().put("action", "toggle_stream"));
                }
                break;
            }
            case "GetRecordStatus": {
                respData.put("outputActive", state.optBoolean("recording", false));
                respData.put("outputPaused", false);
                break;
            }
            case "ToggleRecord": {
                boolean was = state.optBoolean("recording", false);
                ok = execAction(new JSONObject().put("action", "toggle_record"));
                respData.put("outputActive", !was);
                break;
            }
            case "StartRecord": {
                if (!state.optBoolean("recording", false)) {
                    ok = execAction(new JSONObject().put("action", "toggle_record"));
                }
                break;
            }
            case "StopRecord": {
                if (state.optBoolean("recording", false)) {
                    ok = execAction(new JSONObject().put("action", "toggle_record"));
                }
                break;
            }
            case "GetInputList": {
                JSONArray audio = state.optJSONArray("audio");
                JSONArray inputs = new JSONArray();
                if (audio != null) {
                    for (int i = 0; i < audio.length(); ++i) {
                        JSONObject a = audio.optJSONObject(i);
                        if (a == null) continue;
                        JSONObject item = new JSONObject();
                        item.put("inputName", a.optString("name", ""));
                        item.put("inputKind", "android_audio");
                        inputs.put(item);
                    }
                }
                respData.put("inputs", inputs);
                break;
            }
            case "GetInputMute": {
                String name = data.optString("inputName", "");
                Boolean muted = findAudioMute(state, name);
                if (muted == null) { ok = false; code = 600; comment = "Input not found"; }
                else respData.put("inputMuted", muted.booleanValue());
                break;
            }
            case "ToggleInputMute": {
                String name = data.optString("inputName", "");
                Boolean muted = findAudioMute(state, name);
                if (muted == null) { ok = false; code = 600; comment = "Input not found"; }
                else {
                    ok = execAction(new JSONObject().put("action", "toggle_mute").put("name", name));
                    respData.put("inputMuted", !muted.booleanValue());
                }
                break;
            }
            case "SetInputMute": {
                String name = data.optString("inputName", "");
                boolean wantMuted = data.optBoolean("inputMuted", false);
                Boolean muted = findAudioMute(state, name);
                if (muted == null) { ok = false; code = 600; comment = "Input not found"; }
                else if (muted.booleanValue() != wantMuted) {
                    ok = execAction(new JSONObject().put("action", "toggle_mute").put("name", name));
                }
                break;
            }
            default: {
                ok = false;
                code = 204;
                comment = "Unsupported requestType: " + type;
                break;
            }
        }

        JSONObject status = new JSONObject();
        status.put("result", ok);
        status.put("code", ok ? 100 : (code == 100 ? 500 : code));
        if (comment != null) status.put("comment", comment);

        JSONObject out = new JSONObject();
        out.put("requestType", type);
        out.put("requestId", reqId);
        out.put("requestStatus", status);
        if (respData.length() > 0) out.put("responseData", respData);
        return out;
    }

    private static Boolean findAudioMute(JSONObject state, String name) {
        if (name == null || name.isEmpty()) return null;
        JSONArray audio = state.optJSONArray("audio");
        if (audio == null) return null;
        for (int i = 0; i < audio.length(); ++i) {
            JSONObject a = audio.optJSONObject(i);
            if (a != null && name.equals(a.optString("name", ""))) {
                return a.optBoolean("muted", false);
            }
        }
        return null;
    }

    private static JSONObject getObsState() {
        try {
            String raw = NativeBridge.remoteGetState();
            if (raw != null && !raw.isEmpty()) return new JSONObject(raw);
        } catch (Throwable ignored) {}
        return new JSONObject();
    }

    private static boolean execAction(JSONObject payload) {
        try {
            String res = NativeBridge.remoteExecuteAction(payload.toString());
            if (res == null || res.isEmpty()) return false;
            return new JSONObject(res).optBoolean("ok", true);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static JSONObject envelope(int op, JSONObject d) throws Exception {
        JSONObject obj = new JSONObject();
        obj.put("op", op);
        obj.put("d", d);
        return obj;
    }

    private static String computeAuthResponse(String password, String salt, String challenge) throws Exception {
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        byte[] secretHash = sha256.digest((password + salt).getBytes(StandardCharsets.UTF_8));
        String base64Secret = Base64.encodeToString(secretHash, Base64.NO_WRAP);
        sha256.reset();
        byte[] authHash = sha256.digest((base64Secret + challenge).getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(authHash, Base64.NO_WRAP);
    }

    private static String randomBase64(int bytes) {
        byte[] raw = new byte[bytes];
        new SecureRandom().nextBytes(raw);
        return Base64.encodeToString(raw, Base64.NO_WRAP);
    }

    private static final class WsFrame {
        final int opcode;
        final byte[] payload;
        WsFrame(int opcode, byte[] payload) {
            this.opcode = opcode;
            this.payload = payload;
        }
    }

    private static WsFrame readFrame(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 < 0) return null;
        int b1 = in.read();
        if (b1 < 0) return null;
        int opcode = b0 & 0x0F;
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7F;
        if (len == 126) {
            int h = in.read(), l = in.read();
            if (h < 0 || l < 0) return null;
            len = ((h & 0xFF) << 8) | (l & 0xFF);
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; ++i) {
                int x = in.read();
                if (x < 0) return null;
                len = (len << 8) | (x & 0xFF);
            }
        }
        if (len < 0 || len > MAX_FRAME_BYTES) return null;
        byte[] mask = new byte[4];
        if (masked && !readFully(in, mask, 4)) return null;
        byte[] payload = new byte[(int) len];
        if (len > 0 && !readFully(in, payload, (int) len)) return null;
        if (masked) {
            for (int i = 0; i < payload.length; ++i) {
                payload[i] ^= mask[i & 3];
            }
        }
        return new WsFrame(opcode, payload);
    }

    private static boolean readFully(InputStream in, byte[] buf, int count) throws IOException {
        int off = 0;
        while (off < count) {
            int r = in.read(buf, off, count - off);
            if (r < 0) return false;
            off += r;
        }
        return true;
    }

    private static void sendText(OutputStream out, String text) throws IOException {
        sendFrame(out, 0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendClose(OutputStream out, int code, String reason) throws IOException {
        byte[] msg = reason != null ? reason.getBytes(StandardCharsets.UTF_8) : new byte[0];
        byte[] payload = new byte[2 + msg.length];
        payload[0] = (byte) ((code >> 8) & 0xFF);
        payload[1] = (byte) (code & 0xFF);
        System.arraycopy(msg, 0, payload, 2, msg.length);
        sendFrame(out, 0x8, payload);
    }

    private static void sendFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
        out.write(0x80 | (opcode & 0x0F));
        int len = payload.length;
        if (len < 126) {
            out.write(len);
        } else if (len <= 65535) {
            out.write(126);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
        } else {
            out.write(127);
            for (int i = 7; i >= 0; --i) {
                out.write((int) ((len >>> (i * 8)) & 0xFF));
            }
        }
        if (len > 0) out.write(payload);
        out.flush();
    }

    private ObsWebSocketV5() {}
}
