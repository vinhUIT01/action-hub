package app.actionhub;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal RFC 6455 websocket client over SSLSocket. No third-party libs.
 *
 * Lifecycle: {@link #connect()} performs TCP+TLS+HTTP upgrade, then
 * {@link #readLoop(Listener)} blocks dispatching messages until close/error.
 * {@link #sendText}, {@link #sendPing}, {@link #sendPong} are thread-safe.
 * {@link #close(String)} may be called from another thread to unblock the
 * reader (used for pong-timeout and shutdown).
 */
public final class WsClient {
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    // Read timeout: a silent half-open socket must surface as an error
    // instead of blocking the reader forever. HubService pings every
    // 50-120s and expects pong within 15s, so 180s only fires when both
    // the ping path and the peer are truly dead.
    static final int READ_TIMEOUT_MS = 180_000;
    private static final int MAX_HEADER_BYTES = 16 * 1024;

    public interface Listener {
        void onText(String message);
        /** Server sent a ping; the client has already replied with pong. */
        default void onPing() {}
        void onPong();
        /** Server sent a close frame (code -1 if none). readLoop returns after this. */
        void onCloseFrame(int code, String reason);
    }

    private final HubUrl url;
    private final String token;
    private final SSLSocketFactory socketFactory;
    private final SecureRandom random = new SecureRandom();
    private final Object writeLock = new Object();

    private volatile SSLSocket socket;
    private volatile InputStream in;
    private volatile OutputStream out;
    private volatile boolean closed;

    public WsClient(HubUrl url, String token) {
        this(url, token, (SSLSocketFactory) SSLSocketFactory.getDefault());
    }

    /** Factory is injectable so JVM tests can use a self-signed test server. */
    public WsClient(HubUrl url, String token, SSLSocketFactory socketFactory) {
        this.url = url;
        this.token = token;
        this.socketFactory = socketFactory;
    }

    public boolean isOpen() {
        SSLSocket s = socket;
        return !closed && s != null && s.isConnected() && !s.isClosed();
    }

    public void connect() throws IOException {
        SSLSocket s = (SSLSocket) socketFactory.createSocket();
        socket = s;
        if (closed) {
            closeSocketQuietly();
            throw new IOException("websocket đã đóng");
        }
        s.connect(new InetSocketAddress(url.host, url.port), CONNECT_TIMEOUT_MS);
        // Hostname verification + SNI (SSLSocket does SNI from the host when
        // created via createSocket(host, port); here set params explicitly).
        SSLParameters params = s.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");
        try {
            params.setServerNames(java.util.Collections.singletonList(
                    new javax.net.ssl.SNIHostName(url.host)));
        } catch (IllegalArgumentException ignored) {
            // IP-literal host: no SNI (hostname verification still applies).
        }
        s.setSSLParameters(params);
        s.setKeepAlive(true);
        s.setTcpNoDelay(true);
        s.setSoTimeout(READ_TIMEOUT_MS);
        s.startHandshake();

        in = new BufferedInputStream(s.getInputStream(), 8192);
        out = s.getOutputStream();

        byte[] keyBytes = new byte[16];
        random.nextBytes(keyBytes);
        String key = Base64.getEncoder().encodeToString(keyBytes);
        StringBuilder req = new StringBuilder();
        req.append("GET ").append(url.wsPath()).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(url.hostHeader()).append("\r\n");
        req.append("Upgrade: websocket\r\n");
        req.append("Connection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        req.append("Authorization: Bearer ").append(token).append("\r\n");
        req.append("\r\n");
        if (closed) throw new IOException("websocket đã đóng");
        out.write(req.toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();

        String headers = readHeaders(in);
        int status = parseStatus(headers);
        if (status != 101) {
            closeSocketQuietly();
            throw new IOException("hub trả HTTP " + status + " khi nâng cấp websocket"
                    + (status == 401 || status == 403 ? " (sai token?)" : ""));
        }
        Map<String, String> h = parseHeaders(headers);
        String accept = h.get("sec-websocket-accept");
        if (accept == null || !accept.equals(computeAccept(key))) {
            closeSocketQuietly();
            throw new IOException("Sec-WebSocket-Accept không khớp");
        }
        String upgrade = h.getOrDefault("upgrade", "");
        if (!upgrade.toLowerCase(Locale.US).contains("websocket")) {
            closeSocketQuietly();
            throw new IOException("thiếu header Upgrade: websocket");
        }
    }

    /** Blocks until the connection ends. Throws on I/O or protocol error. */
    public void readLoop(Listener listener) throws IOException {
        WsFrame.Reassembler reassembler = new WsFrame.Reassembler();
        while (!closed) {
            WsFrame.Frame f = WsFrame.decode(in);
            if (f.masked) {
                // RFC 6455 §5.1: a server MUST NOT mask its frames.
                throw new WsFrame.ProtocolException("server gửi frame có mask");
            }
            switch (f.opcode) {
                case WsFrame.OP_PING:
                    sendFrame(WsFrame.OP_PONG, f.payload);
                    listener.onPing();
                    break;
                case WsFrame.OP_PONG:
                    listener.onPong();
                    break;
                case WsFrame.OP_CLOSE: {
                    int code = WsFrame.closeCode(f.payload);
                    String reason = f.payload.length > 2
                            ? new String(f.payload, 2, f.payload.length - 2, StandardCharsets.UTF_8)
                            : "";
                    // Echo close (best effort), then end the loop.
                    try { sendFrame(WsFrame.OP_CLOSE, WsFrame.closePayload(
                            code >= 0 ? code : 1000, "")); } catch (IOException ignored) {}
                    listener.onCloseFrame(code, reason);
                    return;
                }
                case WsFrame.OP_TEXT:
                case WsFrame.OP_BINARY:
                case WsFrame.OP_CONTINUATION: {
                    byte[] message = reassembler.add(f);
                    if (message != null) {
                        listener.onText(new String(message, StandardCharsets.UTF_8));
                    }
                    break;
                }
                default:
                    throw new WsFrame.ProtocolException("opcode lạ " + f.opcode);
            }
        }
    }

    public void sendText(String text) throws IOException {
        sendFrame(WsFrame.OP_TEXT, text.getBytes(StandardCharsets.UTF_8));
    }

    public void sendPing() throws IOException {
        sendFrame(WsFrame.OP_PING, new byte[0]);
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        OutputStream o = out;
        if (closed || o == null) throw new IOException("websocket đã đóng");
        byte[] maskKey = new byte[4];
        random.nextBytes(maskKey);
        byte[] frame = WsFrame.encode(opcode, payload, true, maskKey);
        synchronized (writeLock) {
            if (closed) throw new IOException("websocket đã đóng");
            o.write(frame);
            o.flush();
        }
    }

    /** Invalidate writes immediately. TLS shutdown must never block a lifecycle callback. */
    public void cancel() {
        if (closed) return;
        closed = true;
        if (socket != null) {
            Thread t = new Thread(this::closeSocketQuietly, "hub-close");
            t.setDaemon(true);
            t.start();
        }
    }

    /** Idempotent; safe from any thread. Unblocks readLoop via socket close. */
    public void close(String reason) {
        if (closed) return;
        closed = true;
        try {
            OutputStream o = out;
            if (o != null) {
                byte[] maskKey = new byte[4];
                random.nextBytes(maskKey);
                byte[] frame = WsFrame.encode(WsFrame.OP_CLOSE,
                        WsFrame.closePayload(1000, reason), true, maskKey);
                synchronized (writeLock) {
                    o.write(frame);
                    o.flush();
                }
            }
        } catch (IOException ignored) {
            // Peer may already be gone; closing the socket below is what matters.
        }
        closeSocketQuietly();
    }

    private void closeSocketQuietly() {
        SSLSocket s = socket;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    // --- handshake helpers (pure, unit-tested) -----------------------------

    static String computeAccept(String secWebSocketKey) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest(
                    (secWebSocketKey + WS_GUID).getBytes(StandardCharsets.US_ASCII));
            return Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 unavailable", e);
        }
    }

    static int parseStatus(String headers) throws IOException {
        int eol = headers.indexOf("\r\n");
        String line = eol >= 0 ? headers.substring(0, eol) : headers;
        String[] parts = line.split(" ", 3);
        if (parts.length < 2 || !parts[0].startsWith("HTTP/")) {
            throw new IOException("phản hồi HTTP không hợp lệ: " + line);
        }
        try {
            return Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            throw new IOException("status HTTP không hợp lệ: " + line);
        }
    }

    static Map<String, String> parseHeaders(String headers) {
        Map<String, String> map = new HashMap<>();
        String[] lines = headers.split("\r\n");
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon <= 0) continue;
            map.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.US),
                    lines[i].substring(colon + 1).trim());
        }
        return map;
    }

    /**
     * Read until CRLFCRLF byte-by-byte from the (buffered) stream so no
     * frame bytes are consumed past the header block.
     */
    private static String readHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(1024);
        int matched = 0; // progress matching "\r\n\r\n"
        final int[] terminator = {'\r', '\n', '\r', '\n'};
        while (buf.size() < MAX_HEADER_BYTES) {
            int b = in.read();
            if (b < 0) throw new IOException("hub đóng kết nối giữa handshake");
            buf.write(b);
            if (b == terminator[matched]) {
                matched++;
                if (matched == 4) {
                    return buf.toString(StandardCharsets.US_ASCII.name());
                }
            } else {
                matched = b == '\r' ? 1 : 0;
            }
        }
        throw new IOException("header handshake quá lớn");
    }
}
