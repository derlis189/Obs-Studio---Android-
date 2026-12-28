// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * Shared RFC 6455 WebSocket handshake and frame codec used by both the embedded
 * OBS WebSocket v5 server ({@link ObsWebSocketV5}) and the PC Remote client
 * ({@link ObsPcRemoteClient}).
 */
final class Rfc6455Transport {
    static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    static final class WsFrame {
        final int opcode;
        final byte[] payload;
        final boolean fin;

        WsFrame(int opcode, byte[] payload) {
            this(opcode, payload, true);
        }

        WsFrame(int opcode, byte[] payload, boolean fin) {
            this.opcode = opcode;
            this.payload = payload;
            this.fin = fin;
        }
    }

    static String computeAccept(String wsKey) throws Exception {
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        byte[] acceptBytes = sha1.digest((wsKey.trim() + WS_GUID).getBytes(StandardCharsets.US_ASCII));
        return Base64.encodeToString(acceptBytes, Base64.NO_WRAP);
    }

    static boolean readFully(InputStream in, byte[] buf, int off, int count) throws IOException {
        int end = off + count;
        while (off < end) {
            int r = in.read(buf, off, end - off);
            if (r < 0) return false;
            off += r;
        }
        return true;
    }

    static int parseCloseCode(byte[] payload) {
        if (payload == null || payload.length < 2) return 0;
        return ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
    }

    /**
     * Reads a single RFC 6455 frame. When {@code socket != null}, an idle timeout
     * on the first byte returns a sentinel frame with {@code opcode == -1} and
     * mid-frame reads enforce a 5 s completion timeout.
     */
    static WsFrame readFrame(Socket socket, InputStream in, int maxFrameBytes,
                             boolean requireMask, int idleTimeoutMs) throws IOException {
        int b0;
        if (socket != null) {
            try {
                b0 = in.read();
            } catch (SocketTimeoutException idle) {
                return new WsFrame(-1, new byte[0]);
            }
            socket.setSoTimeout(5000);
        } else {
            b0 = in.read();
        }
        if (b0 < 0) return null;
        int b1 = in.read();
        if (b1 < 0) return null;
        int shortLen = b1 & 0x7F;
        boolean masked = (b1 & 0x80) != 0;
        int extBytes = (shortLen == 126) ? 2 : (shortLen == 127 ? 8 : 0);
        int hdrTotal = 2 + extBytes + (masked ? 4 : 0);
        byte[] hdr = new byte[hdrTotal];
        hdr[0] = (byte) b0;
        hdr[1] = (byte) b1;
        if (hdrTotal > 2 && !readFully(in, hdr, 2, hdrTotal - 2)) return null;

        int opcode;
        boolean fin;
        long len;
        int maskLe = 0;
        long[] info = new long[5];
        int st = -2;
        try {
            st = NativeBridge.rustWsParseHeader(hdr, hdrTotal, maxFrameBytes, requireMask, info);
        } catch (LinkageError ignored) {}
        if (st == -1) {
            throw new IOException("Invalid or unsupported WebSocket frame");
        } else if (st == 1) {
            opcode = (int) info[0];
            fin = info[1] != 0;
            len = info[3];
            maskLe = (int) info[4];
        } else {
            opcode = b0 & 0x0F;
            fin = (b0 & 0x80) != 0;
            int pos = 2;
            if (shortLen == 126) {
                len = ((hdr[2] & 0xFF) << 8) | (hdr[3] & 0xFF);
                pos = 4;
            } else if (shortLen == 127) {
                len = 0;
                for (int i = 0; i < 8; ++i) len = (len << 8) | (hdr[2 + i] & 0xFFL);
                pos = 10;
            } else {
                len = shortLen;
            }
            if ((b0 & 0x70) != 0 || (requireMask && !masked) || len < 0 || len > maxFrameBytes
                    || (opcode >= 8 && (len > 125 || !fin))) {
                throw new IOException("Invalid or unsupported WebSocket frame");
            }
            if (masked) {
                maskLe = (hdr[pos] & 0xFF) | ((hdr[pos + 1] & 0xFF) << 8)
                        | ((hdr[pos + 2] & 0xFF) << 16) | ((hdr[pos + 3] & 0xFF) << 24);
            }
        }
        byte[] payload = len == 0 ? new byte[0] : new byte[(int) len];
        if (len > 0 && !readFully(in, payload, 0, (int) len)) return null;
        if (masked && payload.length > 0) {
            boolean unmasked = false;
            if (payload.length >= 64) {
                try {
                    unmasked = NativeBridge.rustWsMaskInplace(payload, payload.length, maskLe);
                } catch (LinkageError fallback) {
                    unmasked = false;
                }
            }
            if (!unmasked) {
                byte m0 = (byte) (maskLe & 0xFF), m1 = (byte) ((maskLe >>> 8) & 0xFF),
                     m2 = (byte) ((maskLe >>> 16) & 0xFF), m3 = (byte) ((maskLe >>> 24) & 0xFF);
                for (int i = 0; i < payload.length; ++i) {
                    switch (i & 3) {
                        case 0: payload[i] ^= m0; break;
                        case 1: payload[i] ^= m1; break;
                        case 2: payload[i] ^= m2; break;
                        default: payload[i] ^= m3; break;
                    }
                }
            }
        }
        if (socket != null) {
            socket.setSoTimeout(idleTimeoutMs);
        }
        return new WsFrame(opcode, payload, fin);
    }

    /** Reads a potentially fragmented client-side message (unmasked server frames). */
    static WsFrame readMessage(InputStream in, int maxFrameBytes) throws IOException {
        WsFrame first = readFrame(null, in, maxFrameBytes, false, 0);
        if (first == null) return null;
        if (first.fin || first.opcode >= 0x8) return first;
        ByteArrayOutputStream assembled = new ByteArrayOutputStream();
        assembled.write(first.payload);
        while (true) {
            WsFrame next = readFrame(null, in, maxFrameBytes, false, 0);
            if (next == null) return null;
            if (next.opcode >= 0x8) continue;
            if (assembled.size() + next.payload.length > maxFrameBytes) {
                throw new IOException("Mensaje WebSocket excede límite de " + maxFrameBytes + " bytes");
            }
            assembled.write(next.payload);
            if (next.fin) {
                return new WsFrame(first.opcode, assembled.toByteArray(), true);
            }
        }
    }

    /** Sends an unmasked RFC 6455 server-to-client frame. */
    static void sendServerFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
        int len = payload.length;
        int hdrLen = (len < 126) ? 2 : (len <= 65535 ? 4 : 10);
        byte[] packet = new byte[hdrLen + len];
        packet[0] = (byte) (0x80 | (opcode & 0x0F));
        if (len < 126) {
            packet[1] = (byte) len;
        } else if (len <= 65535) {
            packet[1] = 126;
            packet[2] = (byte) ((len >> 8) & 0xFF);
            packet[3] = (byte) (len & 0xFF);
        } else {
            packet[1] = 127;
            for (int i = 0; i < 8; ++i) {
                packet[2 + i] = (byte) (((long) len >>> ((7 - i) * 8)) & 0xFF);
            }
        }
        if (len > 0) System.arraycopy(payload, 0, packet, hdrLen, len);
        out.write(packet);
        out.flush();
    }

    /** Sends a masked RFC 6455 client-to-server frame. */
    static void sendClientFrame(OutputStream out, int opcode, byte[] payload, SecureRandom rng) throws IOException {
        int len = payload.length;
        int hdrLen = (len < 126) ? 2 : (len <= 0xFFFF ? 4 : 10);
        byte[] packet = new byte[hdrLen + 4 + len];
        packet[0] = (byte) (0x80 | (opcode & 0x0F));
        if (len < 126) {
            packet[1] = (byte) (0x80 | len);
        } else if (len <= 0xFFFF) {
            packet[1] = (byte) (0x80 | 126);
            packet[2] = (byte) ((len >> 8) & 0xFF);
            packet[3] = (byte) (len & 0xFF);
        } else {
            packet[1] = (byte) (0x80 | 127);
            long llen = len;
            for (int i = 0; i < 8; ++i) {
                packet[2 + i] = (byte) ((llen >>> ((7 - i) * 8)) & 0xFF);
            }
        }
        byte[] mask = new byte[4];
        rng.nextBytes(mask);
        System.arraycopy(mask, 0, packet, hdrLen, 4);
        int payloadOff = hdrLen + 4;
        for (int i = 0; i < len; ++i) {
            packet[payloadOff + i] = (byte) (payload[i] ^ mask[i & 3]);
        }
        out.write(packet);
        out.flush();
    }

    static void sendServerClose(OutputStream out, int code, String reason) throws IOException {
        byte[] msg = reason != null ? reason.getBytes(StandardCharsets.UTF_8) : new byte[0];
        byte[] payload = new byte[2 + msg.length];
        payload[0] = (byte) ((code >> 8) & 0xFF);
        payload[1] = (byte) (code & 0xFF);
        System.arraycopy(msg, 0, payload, 2, msg.length);
        sendServerFrame(out, 0x8, payload);
    }

    private Rfc6455Transport() {}
}
