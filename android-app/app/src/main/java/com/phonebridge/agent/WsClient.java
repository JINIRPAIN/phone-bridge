package com.phonebridge.agent;

import android.util.Base64;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

public class WsClient {
    public interface Listener {
        void onOpen();
        void onMessage(String text);
        void onClose(int code, String reason);
        void onError(Exception e);
    }

    private final URI uri;
    private final Listener listener;
    private final Object writeLock = new Object();
    private final SecureRandom random = new SecureRandom();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean open = new AtomicBoolean(false);

    private volatile Socket socket;
    private volatile BufferedOutputStream out;
    private ScheduledExecutorService pingScheduler;

    public WsClient(String url, Listener listener) {
        this.uri = URI.create(url);
        this.listener = listener;
    }

    public boolean isOpen() {
        return open.get() && !closed.get();
    }

    public void connectAsync() {
        Thread t = new Thread(this::runLoop, "PhoneBridge-WS");
        t.setDaemon(true);
        t.start();
    }

    private void runLoop() {
        try {
            String scheme = uri.getScheme();
            boolean secure = "wss".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
            String host = uri.getHost();
            int port = uri.getPort();
            if (port == -1) {
                port = secure ? 443 : 80;
            }
            String rawPath = uri.getRawPath();
            if (rawPath == null || rawPath.isEmpty()) {
                rawPath = "/";
            }
            String query = uri.getRawQuery();
            String fullPath = (query != null && !query.isEmpty()) ? rawPath + "?" + query : rawPath;

            if (secure) {
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ssl = (SSLSocket) factory.createSocket(host, port);
                ssl.setTcpNoDelay(true);
                ssl.setSoTimeout(65000);
                ssl.startHandshake();
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.getSession())) {
                    throw new SSLHandshakeException("Hostname verification failed for " + host);
                }
                socket = ssl;
            } else {
                Socket plain = new Socket();
                plain.connect(new InetSocketAddress(host, port), 15000);
                plain.setTcpNoDelay(true);
                plain.setSoTimeout(65000);
                socket = plain;
            }

            BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), 32768);
            out = new BufferedOutputStream(socket.getOutputStream(), 32768);

            byte[] keyBytes = new byte[16];
            random.nextBytes(keyBytes);
            String wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP);
            String hostHeader = ((secure && port == 443) || (!secure && port == 80))
                    ? host
                    : (host + ":" + port);

            String handshake = "GET " + fullPath + " HTTP/1.1\r\n"
                    + "Host: " + hostHeader + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "User-Agent: PhoneBridgeAndroid/1.0\r\n\r\n";

            synchronized (writeLock) {
                out.write(handshake.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }

            String responseHeaders = readHttpHeaders(in);
            if (!responseHeaders.startsWith("HTTP/1.1 101") && !responseHeaders.contains(" 101 ")) {
                String firstLine = responseHeaders.split("\r\n")[0];
                throw new IOException("WebSocket upgrade rejected: " + firstLine);
            }

            open.set(true);
            startPingTimer();
            listener.onOpen();

            readFrames(in);
        } catch (Exception e) {
            if (!closed.get()) {
                listener.onError(e);
            }
        } finally {
            open.set(false);
            stopPingTimer();
            closeSocketQuietly();
            if (!closed.getAndSet(true)) {
                listener.onClose(1006, "Disconnected");
            }
        }
    }

    private String readHttpHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(512);
        int state = 0;
        while (true) {
            int b = in.read();
            if (b == -1) {
                throw new EOFException("EOF while reading WebSocket handshake");
            }
            buf.write(b);
            if (buf.size() > 16384) {
                throw new IOException("Handshake header too large");
            }
            if ((state == 0 || state == 2) && b == '\r') {
                state++;
            } else if ((state == 1 || state == 3) && b == '\n') {
                state++;
                if (state == 4) {
                    break;
                }
            } else {
                state = 0;
            }
        }
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    private void readFrames(InputStream in) throws IOException {
        ByteArrayOutputStream fragBuffer = new ByteArrayOutputStream();
        int fragOpcode = 0;

        while (!closed.get()) {
            int b0 = in.read();
            if (b0 == -1) {
                break;
            }
            int b1 = readByte(in);

            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;

            if (len == 126) {
                len = ((readByte(in) & 0xFF) << 8) | (readByte(in) & 0xFF);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    len = (len << 8) | (readByte(in) & 0xFF);
                }
            }

            if (len < 0 || len > 16 * 1024 * 1024) {
                throw new IOException("Invalid frame length: " + len);
            }

            byte[] maskKey = null;
            if (masked) {
                maskKey = new byte[4];
                readFully(in, maskKey);
            }

            byte[] payload = new byte[(int) len];
            readFully(in, payload);

            if (masked && maskKey != null) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] ^= maskKey[i & 3];
                }
            }

            if (opcode == 0x8) { // Close
                int code = 1000;
                String reason = "";
                if (payload.length >= 2) {
                    code = ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
                    if (payload.length > 2) {
                        reason = new String(payload, 2, payload.length - 2, StandardCharsets.UTF_8);
                    }
                }
                closed.set(true);
                open.set(false);
                listener.onClose(code, reason);
                break;
            } else if (opcode == 0x9) { // Ping -> reply Pong
                sendFrame(0xA, payload);
            } else if (opcode == 0xA) { // Pong
                // keepalive ok
            } else if (opcode == 0x1 || opcode == 0x2) {
                if (fin) {
                    if (opcode == 0x1) {
                        listener.onMessage(new String(payload, StandardCharsets.UTF_8));
                    }
                } else {
                    fragOpcode = opcode;
                    fragBuffer.reset();
                    fragBuffer.write(payload);
                }
            } else if (opcode == 0x0) { // Continuation
                fragBuffer.write(payload);
                if (fin) {
                    if (fragOpcode == 0x1) {
                        listener.onMessage(new String(fragBuffer.toByteArray(), StandardCharsets.UTF_8));
                    }
                    fragBuffer.reset();
                    fragOpcode = 0;
                }
            }
        }
    }

    private int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b == -1) {
            throw new EOFException("Unexpected EOF in WebSocket frame");
        }
        return b;
    }

    private void readFully(InputStream in, byte[] dst) throws IOException {
        int off = 0;
        while (off < dst.length) {
            int r = in.read(dst, off, dst.length - off);
            if (r == -1) {
                throw new EOFException("Unexpected EOF reading payload");
            }
            off += r;
        }
    }

    public void sendText(String text) throws IOException {
        sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        if (closed.get() || out == null) {
            throw new IOException("WebSocket is closed");
        }
        byte[] mask = new byte[4];
        random.nextBytes(mask);

        synchronized (writeLock) {
            OutputStream o = out;
            if (o == null) {
                throw new IOException("Output stream closed");
            }
            o.write(0x80 | (opcode & 0x0F));
            int len = payload.length;
            if (len < 126) {
                o.write(0x80 | len);
            } else if (len <= 65535) {
                o.write(0x80 | 126);
                o.write((len >> 8) & 0xFF);
                o.write(len & 0xFF);
            } else {
                o.write(0x80 | 127);
                long l = len;
                for (int i = 7; i >= 0; i--) {
                    o.write((int) ((l >> (8 * i)) & 0xFF));
                }
            }
            o.write(mask);

            byte[] masked = new byte[len];
            for (int i = 0; i < len; i++) {
                masked[i] = (byte) (payload[i] ^ mask[i & 3]);
            }
            o.write(masked);
            o.flush();
        }
    }

    private void startPingTimer() {
        stopPingTimer();
        pingScheduler = Executors.newSingleThreadScheduledExecutor();
        pingScheduler.scheduleAtFixedRate(() -> {
            if (isOpen()) {
                try {
                    sendFrame(0x9, "hb".getBytes(StandardCharsets.UTF_8));
                } catch (Exception ignored) {
                    close();
                }
            }
        }, 20, 20, TimeUnit.SECONDS);
    }

    private void stopPingTimer() {
        if (pingScheduler != null) {
            pingScheduler.shutdownNow();
            pingScheduler = null;
        }
    }

    public void close() {
        if (closed.compareAndSet(false, true)) {
            open.set(false);
            stopPingTimer();
            try {
                if (out != null) {
                    // Best-effort close frame
                    byte[] mask = new byte[4];
                    synchronized (writeLock) {
                        out.write(0x88);
                        out.write(0x80);
                        out.write(mask);
                        out.flush();
                    }
                }
            } catch (Exception ignored) {
            }
            closeSocketQuietly();
        }
    }

    private void closeSocketQuietly() {
        try {
            if (socket != null) {
                socket.close();
            }
        } catch (Exception ignored) {
        }
    }
}
