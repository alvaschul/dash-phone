package cloud.alvaschul.dashphone;

import android.util.Base64;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Map;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal RFC 6455 WebSocket client over a plain or TLS socket.
 * Text frames (with fragmentation reassembly), ping/pong, close.
 * Client frames are masked as required. No third-party code.
 */
final class WsClient {
    // push_file carries a <=25 MiB file as base64 JSON (~33 MiB message).
    private static final long MAX_MESSAGE_BYTES = 40L * 1024 * 1024;

    interface Listener {
        void onText(String text);
        void onClosed(String reason);
    }

    private final String url;
    private final Map<String, String> headers;
    private final Listener listener;
    private final SecureRandom random = new SecureRandom();
    private volatile Socket socket;
    private volatile OutputStream out;
    private volatile boolean closed;

    WsClient(String url, Map<String, String> headers, Listener listener) {
        this.url = url;
        this.headers = headers;
        this.listener = listener;
    }

    /** Connects, performs the HTTP upgrade, then blocks reading frames until close/error. */
    void run() throws Exception {
        URI uri = new URI(url);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        boolean tls = "wss".equals(scheme);
        if (!tls && !"ws".equals(scheme)) throw new IOException("URL must start with wss:// (or ws://)");
        String host = uri.getHost();
        if (host == null) throw new IOException("Bad relay URL: no host");
        int port = uri.getPort() > 0 ? uri.getPort() : (tls ? 443 : 80);
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        if (uri.getRawQuery() != null) path = path + "?" + uri.getRawQuery();

        Socket s;
        if (tls) {
            SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket ssl = (SSLSocket) f.createSocket();
            ssl.connect(new InetSocketAddress(host, port), 15000);
            ssl.setSoTimeout(0);
            // Hostname verification + SNI via the platform parameters.
            javax.net.ssl.SSLParameters params = ssl.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            params.setServerNames(java.util.Collections.singletonList(
                    new javax.net.ssl.SNIHostName(host)));
            ssl.setSSLParameters(params);
            ssl.startHandshake();
            s = ssl;
        } else {
            s = new Socket();
            s.connect(new InetSocketAddress(host, port), 15000);
        }
        s.setTcpNoDelay(true);
        socket = s;
        InputStream in = new BufferedInputStream(s.getInputStream());
        out = s.getOutputStream();

        byte[] keyBytes = new byte[16];
        random.nextBytes(keyBytes);
        String key = Base64.encodeToString(keyBytes, Base64.NO_WRAP);

        StringBuilder req = new StringBuilder();
        req.append("GET ").append(path).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(host);
        if ((tls && port != 443) || (!tls && port != 80)) req.append(':').append(port);
        req.append("\r\n");
        req.append("Upgrade: websocket\r\n");
        req.append("Connection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                req.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        req.append("\r\n");
        out.write(req.toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();

        String statusLine = readLine(in);
        if (statusLine == null) throw new EOFException("Relay closed during handshake");
        // Drain response headers.
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            // headers ignored; 101 is what matters
        }
        if (!statusLine.contains(" 101")) {
            throw new IOException("Relay refused upgrade: " + statusLine.trim());
        }

        readFrames(in);
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
            if (buf.size() > 16384) throw new IOException("Handshake line too long");
        }
        if (!any && buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.US_ASCII);
    }

    private void readFrames(InputStream in) throws IOException {
        ByteArrayOutputStream fragment = null;
        int fragmentOpcode = -1;
        while (!closed) {
            int b0 = in.read();
            if (b0 == -1) throw new EOFException("Relay closed connection");
            int b1 = in.read();
            if (b1 == -1) throw new EOFException("Relay closed connection");
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126) {
                len = ((long) readByte(in) << 8) | readByte(in);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) len = (len << 8) | readByte(in);
            }
            if (len < 0 || len > MAX_MESSAGE_BYTES) throw new IOException("Frame too large: " + len);
            byte[] mask = null;
            if (masked) {
                mask = new byte[4];
                readFully(in, mask);
            }
            byte[] payload = new byte[(int) len];
            readFully(in, payload);
            if (masked) {
                for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
            }

            switch (opcode) {
                case 0x9: // ping -> pong with same payload
                    sendFrame(0xA, payload);
                    break;
                case 0xA: // pong: ignore
                    break;
                case 0x8: // close
                    try { sendFrame(0x8, new byte[0]); } catch (Exception ignored) {}
                    closed = true;
                    listener.onClosed("relay sent close");
                    return;
                case 0x1: // text
                case 0x2: // binary (treated as text; protocol is JSON text)
                    if (fin) {
                        listener.onText(new String(payload, StandardCharsets.UTF_8));
                    } else {
                        fragment = new ByteArrayOutputStream();
                        fragment.write(payload);
                        fragmentOpcode = opcode;
                    }
                    break;
                case 0x0: // continuation
                    if (fragment == null) throw new IOException("Continuation without start frame");
                    fragment.write(payload);
                    if (fragment.size() > MAX_MESSAGE_BYTES) throw new IOException("Message too large");
                    if (fin) {
                        String text = new String(fragment.toByteArray(), StandardCharsets.UTF_8);
                        fragment = null;
                        fragmentOpcode = -1;
                        listener.onText(text);
                    }
                    break;
                default:
                    throw new IOException("Unknown opcode " + opcode);
            }
        }
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b == -1) throw new EOFException("Relay closed connection");
        return b;
    }

    private static void readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n == -1) throw new EOFException("Relay closed connection");
            off += n;
        }
    }

    void sendText(String text) throws IOException {
        sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    private synchronized void sendFrame(int opcode, byte[] payload) throws IOException {
        OutputStream o = out;
        if (o == null || closed) throw new IOException("Not connected");
        ByteArrayOutputStream frame = new ByteArrayOutputStream(payload.length + 14);
        frame.write(0x80 | opcode);
        if (payload.length < 126) {
            frame.write(0x80 | payload.length);
        } else if (payload.length <= 0xFFFF) {
            frame.write(0x80 | 126);
            frame.write((payload.length >> 8) & 0xFF);
            frame.write(payload.length & 0xFF);
        } else {
            frame.write(0x80 | 127);
            long l = payload.length;
            for (int i = 7; i >= 0; i--) frame.write((int) ((l >> (8 * i)) & 0xFF));
        }
        byte[] mask = new byte[4];
        random.nextBytes(mask);
        frame.write(mask);
        for (int i = 0; i < payload.length; i++) {
            frame.write(payload[i] ^ mask[i % 4]);
        }
        o.write(frame.toByteArray());
        o.flush();
    }

    void close() {
        closed = true;
        Socket s = socket;
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }
}
