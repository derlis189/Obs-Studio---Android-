// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import org.json.*;

public final class WebSocketRegression {
    static void require(boolean result, String error) { if (!result) throw new AssertionError(error); }
    static final class Frame {
        int opcode; byte[] data;
        JSONObject json() { return new JSONObject(new String(data, StandardCharsets.UTF_8)); }
    }
    static Frame read(InputStream input) throws Exception {
        int first = input.read(); if (first < 0) throw new EOFException();
        int second = input.read(); if (second < 0) throw new EOFException();
        long length = second & 127;
        if (length == 126) length = (input.read() << 8) | input.read();
        else if (length == 127) { length = 0; for (int i = 0; i < 8; ++i) length = (length << 8) | input.read(); }
        require(length >= 0 && length <= 256000, "Bad outbound 64-bit length");
        Frame frame = new Frame(); frame.opcode = first & 15; frame.data = input.readNBytes((int) length);
        require(frame.data.length == length, "Truncated outbound payload"); return frame;
    }
    static void send(OutputStream output, int opcode, boolean fin, byte[] payload) throws Exception {
        output.write((fin ? 128 : 0) | opcode);
        if (payload.length < 126) output.write(128 | payload.length);
        else { output.write(128 | 126); output.write(payload.length >> 8); output.write(payload.length); }
        byte[] mask = {3, 7, 11, 13}; output.write(mask);
        for (int i = 0; i < payload.length; ++i) output.write(payload[i] ^ mask[i & 3]); output.flush();
    }
    static void send(OutputStream output, JSONObject value) throws Exception { send(output, 1, true, value.toString().getBytes(StandardCharsets.UTF_8)); }
    static JSONObject request(String type, JSONObject data) { return new JSONObject().put("op", 6).put("d", new JSONObject().put("requestType", type).put("requestId", type).put("requestData", data)); }
    static String hash(String value) throws Exception { return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
    public static void main(String[] args) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread service = new Thread(() -> {
                try (Socket socket = server.accept()) { ObsWebSocketV5.handleSession(socket, socket.getInputStream(), socket.getOutputStream(), "dGhlIHNhbXBsZSBub25jZQ==", "test-password", false); }
                catch (Exception error) { throw new RuntimeException(error); }
            }); service.start();
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort())) {
                socket.setSoTimeout(5000); InputStream input = socket.getInputStream(); OutputStream output = socket.getOutputStream();
                ByteArrayOutputStream header = new ByteArrayOutputStream();
                while (!header.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) { int next = input.read(); if (next < 0) throw new EOFException(); header.write(next); }
                require(!header.toString(StandardCharsets.US_ASCII).contains("Sec-WebSocket-Protocol"), "Unrequested subprotocol was selected");
                JSONObject auth = read(input).json().getJSONObject("d").getJSONObject("authentication");
                String response = hash(hash("test-password" + auth.getString("salt")) + auth.getString("challenge"));
                send(output, new JSONObject().put("op", 1).put("d", new JSONObject().put("rpcVersion", 1).put("authentication", response).put("eventSubscriptions", 4)));
                require(read(input).json().getInt("op") == 2, "Authentication failed");
                send(output, request("SetCurrentProgramScene", new JSONObject().put("sceneName", "B")));
                require(read(input).json().getJSONObject("d").getJSONObject("requestStatus").getBoolean("result"), "Scene action failed");
                JSONObject event = read(input).json();
                require(event.getInt("op") == 5 && event.getJSONObject("d").getString("eventType").equals("CurrentProgramSceneChanged"), "Scene event missing");
                send(output, new JSONObject().put("op", 3).put("d", new JSONObject().put("eventSubscriptions", 0)));
                require(read(input).json().getInt("op") == 2, "Reidentify response missing");
                byte[] fragmented = request("GetVersion", new JSONObject()).toString().getBytes(StandardCharsets.UTF_8);
                send(output, 1, false, java.util.Arrays.copyOfRange(fragmented, 0, 20));
                send(output, 0, true, java.util.Arrays.copyOfRange(fragmented, 20, fragmented.length));
                require(read(input).json().getJSONObject("d").getString("requestType").equals("GetVersion"), "Fragmented request failed");
                JSONArray scenes = new JSONArray();
                for (int i = 0; i < 1200; ++i) scenes.put("Scene_" + i + "_" + "x".repeat(60));
                NativeBridge.state = new JSONObject(NativeBridge.state).put("scenes", scenes).toString();
                send(output, request("GetSceneList", new JSONObject()));
                Frame large = read(input); require(large.data.length > 65535, "Large frame fixture is too small");
                require(large.json().getJSONObject("d").getJSONObject("responseData").getJSONArray("scenes").length() == 1200, "Large response is corrupt");
                long deadline = System.nanoTime() + 35_000_000_000L; int pings = 0;
                socket.setSoTimeout(1000);
                while (System.nanoTime() < deadline) {
                    try { Frame frame = read(input); require(frame.opcode == 9, "Unexpected event with subscriptions=0"); send(output, 10, true, frame.data); ++pings; }
                    catch (SocketTimeoutException idle) { }
                }
                require(pings >= 2, "Heartbeat did not run");
                socket.setSoTimeout(5000); send(output, request("GetVersion", new JSONObject()));
                require(read(input).json().getInt("op") == 7, "Idle connection expired after 30 seconds");
                send(output, 8, true, new byte[0]); require(read(input).opcode == 8, "Close handshake failed");
            }
            service.join(3000); require(!service.isAlive(), "Session leaked after close");
        }
        System.out.println("WEBSOCKET_V5_PASS authentication, subscriptions, op5, reidentify, fragmentation, 64-bit lengths and 35-second idle heartbeat");
    }
}
