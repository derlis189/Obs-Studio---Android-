package org.obsandroid.port;

import android.net.Uri;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/** Exercises the real loopback server on a separate test port, without authorizing a plugin. */
final class VtsApiRegression {
    private static void require(boolean ok, String message) {
        if (!ok) throw new IllegalStateException(message);
    }

    private static String upgrade(Socket socket, String origin) throws Exception {
        socket.setSoTimeout(2000);
        socket.getOutputStream().write(("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\n"
            + "Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
            + "Sec-WebSocket-Version: 13\r\n" + origin + "\r\n").getBytes(StandardCharsets.UTF_8));
        StringBuilder response = new StringBuilder();
        int ch;
        while (response.length() < 8192 && (ch = socket.getInputStream().read()) >= 0) {
            response.append((char)ch);
            if (response.toString().endsWith("\r\n\r\n")) break;
        }
        return response.toString();
    }

    private static JSONObject request(Socket socket, String type, String data) throws Exception {
        byte[] payload = ("{\"messageType\":\"" + type + "\",\"data\":" + data + "}").getBytes(StandardCharsets.UTF_8);
        require(payload.length < 126, "test frame too large");
        OutputStream out = socket.getOutputStream();
        out.write(0x81); out.write(0x80 | payload.length); out.write(new byte[]{1, 2, 3, 4});
        for (int i = 0; i < payload.length; i++) out.write(payload[i] ^ ((i % 4) + 1));
        out.flush();
        InputStream in = socket.getInputStream();
        require(in.read() == 0x81, "missing WebSocket response");
        int size = in.read();
        if (size == 126) size = (in.read() << 8) | in.read();
        require(size > 0 && size < 4096, "bad response size");
        byte[] body = new byte[size]; int offset = 0;
        while (offset < size) { int count = in.read(body, offset, size - offset); require(count > 0, "short response"); offset += count; }
        return new JSONObject(new String(body, StandardCharsets.UTF_8));
    }

    static void run(JSONObject report) throws Exception {
        require(!BrowserSourceManager.sameOrigin(Uri.parse("https://vdo.ninja"), Uri.parse("https://overlay.example")), "cross-origin iframe allowed");
        require(!BrowserSourceManager.sameOrigin(Uri.parse("http://vdo.ninja"), Uri.parse("http://vdo.ninja")), "insecure web origin allowed");
        require(!BrowserSourceManager.sameOrigin(Uri.parse("http://localhost:8000"), Uri.parse("http://localhost:9000")), "different local ports treated as one origin");
        require(BrowserSourceManager.sameOrigin(Uri.parse("https://vdo.ninja:443"), Uri.parse("https://vdo.ninja/room")), "same HTTPS origin rejected");
        report.put("browser_permission_origin_checks", true);
        int port = VtsApiServer.ensureStarted(0);
        require(port > 0, "test server could not bind an ephemeral loopback port");
        try {
            for (String origin : new String[]{"https://overlay.example", "null", "http://localhost:4455"}) {
                try (Socket socket = new Socket("127.0.0.1", port)) {
                    require(upgrade(socket, "Origin: " + origin + "\r\n").startsWith("HTTP/1.1 403"), "web Origin accepted");
                }
            }
            try (Socket socket = new Socket("127.0.0.1", port)) {
                require(upgrade(socket, "").startsWith("HTTP/1.1 101"), "native client upgrade failed");
                require(!request(socket, "AuthenticationRequest", "{\"authenticationToken\":\"invalid\"}").getJSONObject("data").getBoolean("authenticated"), "invalid token authenticated");
                require("APIError".equals(request(socket, "AuthenticationTokenRequest", "{}").getString("messageType")), "anonymous plugin received a token");
            }
            report.put("vts_origin_and_authentication_checks", true);
            List<Socket> held = new ArrayList<>();
            try {
                // Occupy every worker with an incomplete handshake. The fifth connection must close.
                Thread.sleep(50);
                for (int i = 0; i < 4; i++) held.add(new Socket("127.0.0.1", port));
                Thread.sleep(50);
                try (Socket excess = new Socket("127.0.0.1", port)) {
                    excess.setSoTimeout(2000);
                    require(excess.getInputStream().read() == -1, "worker limit did not reject excess client");
                }
            } finally { for (Socket socket : held) socket.close(); }
            report.put("vts_worker_limit", true);
        } finally { VtsApiServer.stop(); }
    }
}
