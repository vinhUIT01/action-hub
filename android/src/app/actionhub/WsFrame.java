package app.actionhub;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * RFC 6455 frame codec, pure Java (no Android deps) so it is JVM-testable.
 *
 * Client frames MUST be masked (RFC 6455 §5.3); server frames MUST NOT be.
 * The decoder accepts either and exposes {@link Frame#masked} so the caller
 * (WsClient) can enforce the server rule, while tests can decode the masked
 * frames this app produces.
 */
public final class WsFrame {
    public static final int OP_CONTINUATION = 0x0;
    public static final int OP_TEXT = 0x1;
    public static final int OP_BINARY = 0x2;
    public static final int OP_CLOSE = 0x8;
    public static final int OP_PING = 0x9;
    public static final int OP_PONG = 0xA;

    /** Hard cap on one frame / reassembled message: alerts are tiny. */
    public static final int MAX_PAYLOAD = 1 << 20; // 1 MiB

    private WsFrame() {}

    public static final class Frame {
        public final boolean fin;
        public final int opcode;
        public final boolean masked;
        public final byte[] payload;

        Frame(boolean fin, int opcode, boolean masked, byte[] payload) {
            this.fin = fin;
            this.opcode = opcode;
            this.masked = masked;
            this.payload = payload;
        }

        public boolean isControl() { return opcode >= 0x8; }

        public String text() { return new String(payload, StandardCharsets.UTF_8); }
    }

    public static final class ProtocolException extends IOException {
        private static final long serialVersionUID = 1L;
        public ProtocolException(String msg) { super(msg); }
    }

    /**
     * Encode one frame. {@code maskKey} must be exactly 4 bytes for client
     * frames, or null to send unmasked (only valid server-side / in tests).
     */
    public static byte[] encode(int opcode, byte[] payload, boolean fin, byte[] maskKey) {
        if (payload == null) payload = new byte[0];
        if (opcode >= 0x8) {
            if (!fin) throw new IllegalArgumentException("control frame must not be fragmented");
            if (payload.length > 125) throw new IllegalArgumentException("control payload > 125");
        }
        if (maskKey != null && maskKey.length != 4) {
            throw new IllegalArgumentException("mask key must be 4 bytes");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(payload.length + 14);
        out.write((fin ? 0x80 : 0x00) | (opcode & 0x0F));
        int maskBit = maskKey != null ? 0x80 : 0x00;
        long len = payload.length;
        if (len < 126) {
            out.write(maskBit | (int) len);
        } else if (len <= 0xFFFF) {
            out.write(maskBit | 126);
            out.write((int) (len >>> 8) & 0xFF);
            out.write((int) len & 0xFF);
        } else {
            out.write(maskBit | 127);
            for (int i = 7; i >= 0; i--) out.write((int) (len >>> (8 * i)) & 0xFF);
        }
        if (maskKey != null) {
            out.write(maskKey, 0, 4);
            for (int i = 0; i < payload.length; i++) {
                out.write(payload[i] ^ maskKey[i & 3]);
            }
        } else {
            out.write(payload, 0, payload.length);
        }
        return out.toByteArray();
    }

    /** Decode one frame. Throws EOFException on clean end before a frame. */
    public static Frame decode(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 < 0) throw new EOFException("end of stream");
        int b1 = readOrEof(in);
        boolean fin = (b0 & 0x80) != 0;
        if ((b0 & 0x70) != 0) throw new ProtocolException("RSV bits set without extension");
        int opcode = b0 & 0x0F;
        if (opcode != OP_CONTINUATION && opcode != OP_TEXT && opcode != OP_BINARY
                && opcode != OP_CLOSE && opcode != OP_PING && opcode != OP_PONG) {
            throw new ProtocolException("unknown opcode " + opcode);
        }
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7F;
        if (len == 126) {
            len = ((long) readOrEof(in) << 8) | readOrEof(in);
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; i++) len = (len << 8) | readOrEof(in);
            if (len < 0) throw new ProtocolException("64-bit length MSB set");
        }
        if (opcode >= 0x8) {
            if (!fin) throw new ProtocolException("fragmented control frame");
            if (len > 125) throw new ProtocolException("control payload > 125");
        }
        if (len > MAX_PAYLOAD) throw new ProtocolException("payload too large: " + len);
        byte[] maskKey = null;
        if (masked) {
            maskKey = readFully(in, 4);
        }
        byte[] payload = readFully(in, (int) len);
        if (maskKey != null) {
            for (int i = 0; i < payload.length; i++) payload[i] ^= maskKey[i & 3];
        }
        return new Frame(fin, opcode, masked, payload);
    }

    private static int readOrEof(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException("truncated frame");
        return b;
    }

    private static byte[] readFully(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new EOFException("truncated payload");
            off += r;
        }
        return buf;
    }

    /**
     * Reassembles fragmented data messages (RFC 6455 §5.4). Control frames
     * may arrive between fragments; the caller handles those itself and must
     * not feed them here.
     */
    public static final class Reassembler {
        private int messageOpcode = -1;
        private ByteArrayOutputStream buffer;

        /** Returns the complete message payload, or null if more fragments needed. */
        public byte[] add(Frame f) throws ProtocolException {
            if (f.isControl()) throw new ProtocolException("control frame fed to reassembler");
            if (f.opcode == OP_CONTINUATION) {
                if (messageOpcode < 0) throw new ProtocolException("continuation without start");
                buffer.write(f.payload, 0, f.payload.length);
                if (buffer.size() > MAX_PAYLOAD) {
                    reset();
                    throw new ProtocolException("reassembled message too large");
                }
                if (!f.fin) return null;
                byte[] done = buffer.toByteArray();
                reset();
                return done;
            }
            // TEXT or BINARY
            if (messageOpcode >= 0) {
                throw new ProtocolException("new data frame during fragmented message");
            }
            if (f.fin) return f.payload;
            messageOpcode = f.opcode;
            buffer = new ByteArrayOutputStream();
            buffer.write(f.payload, 0, f.payload.length);
            return null;
        }

        /** Opcode of the message currently being reassembled, or -1. */
        public int pendingOpcode() { return messageOpcode; }

        public void reset() {
            messageOpcode = -1;
            buffer = null;
        }
    }

    /** Close-frame status code, or -1 when the payload carries none. */
    public static int closeCode(byte[] payload) {
        if (payload == null || payload.length < 2) return -1;
        return ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
    }

    public static byte[] closePayload(int code, String reason) {
        byte[] r = reason == null ? new byte[0] : reason.getBytes(StandardCharsets.UTF_8);
        if (r.length > 123) { // keep total <= 125
            byte[] trimmed = new byte[123];
            System.arraycopy(r, 0, trimmed, 0, 123);
            r = trimmed;
        }
        byte[] out = new byte[2 + r.length];
        out[0] = (byte) (code >>> 8);
        out[1] = (byte) code;
        System.arraycopy(r, 0, out, 2, r.length);
        return out;
    }
}
