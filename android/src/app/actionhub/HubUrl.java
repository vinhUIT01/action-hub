package app.actionhub;

import java.net.URI;
import java.net.URISyntaxException;

/**
 * Parses the user-entered hub base URL (https only: the app token travels
 * in the Authorization header, so cleartext is refused) and derives the
 * websocket path and the HTTP ACK fallback URL. Pure logic, JVM-testable.
 */
public final class HubUrl {
    public final String host;
    public final int port;        // effective port (443 default)
    public final boolean explicitPort;
    public final String basePath; // "" or "/something" without trailing slash

    private HubUrl(String host, int port, boolean explicitPort, String basePath) {
        this.host = host;
        this.port = port;
        this.explicitPort = explicitPort;
        this.basePath = basePath;
    }

    public static HubUrl parse(String raw) throws IllegalArgumentException {
        if (raw == null) throw new IllegalArgumentException("URL trống");
        String s = raw.trim();
        if (s.isEmpty()) throw new IllegalArgumentException("URL trống");
        URI uri;
        try {
            uri = new URI(s);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("URL không hợp lệ: " + e.getReason());
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("Chỉ chấp nhận https:// (token không đi qua cleartext)");
        }
        if (uri.getUserInfo() != null) throw new IllegalArgumentException("URL không được chứa userinfo");
        if (uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("URL không được chứa query/fragment");
        }
        String host = uri.getHost();
        if (host == null || host.isEmpty()) throw new IllegalArgumentException("Thiếu host");
        int port = uri.getPort();
        boolean explicit = port > 0;
        if (explicit && (port < 1 || port > 65535)) throw new IllegalArgumentException("Port sai");
        if (!explicit) port = 443;
        String path = uri.getPath() == null ? "" : uri.getPath();
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        return new HubUrl(host, port, explicit, path);
    }

    public String hostHeader() {
        String h = host.contains(":") ? "[" + host + "]" : host; // IPv6 literal
        return explicitPort ? h + ":" + port : h;
    }

    /** Path for the websocket upgrade request, e.g. "/ws". */
    public String wsPath() { return basePath + "/ws"; }

    /** Display form, e.g. "wss://hub.example.com/ws". */
    public String wsDisplay() { return "wss://" + hostHeader() + wsPath(); }

    /** HTTP ACK fallback endpoint. */
    public String ackUrl() { return "https://" + hostHeader() + basePath + "/ack"; }

    /** Canonical base to store back into prefs. */
    public String baseDisplay() { return "https://" + hostHeader() + basePath; }
}
