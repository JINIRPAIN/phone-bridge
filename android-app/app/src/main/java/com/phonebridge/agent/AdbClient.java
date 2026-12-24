package com.phonebridge.agent;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Queue;
import javax.net.ssl.SSLSocket;

/**
 * ADB TLS connect client for the wireless-debugging connect port:
 * plaintext CNXN -> STLS -> TLS 1.3 upgrade with the paired certificate ->
 * device CNXN, then OPEN "shell,v2,raw:<command>" and shell-protocol-v2
 * framing (id byte + uint32 LE length; 0=stdin 1=stdout 2=stderr 3=exit
 * 4=close-stdin), per AOSP transport.cpp / shell_protocol.h.
 *
 * One connection per command: loopback TLS handshakes are cheap and this
 * avoids stale multiplexed state when adbd restarts or the port changes.
 */
public final class AdbClient {

    private static final int LOCAL_ID = 1;
    private static final String HOST_BANNER = "host::features=shell_v2,cmd";

    public static final class ShellResult {
        public byte[] stdout = new byte[0];
        public byte[] stderr = new byte[0];
        public Integer exitCode = null;
        public boolean truncated = false;
        public boolean timedOut = false;
        public long durationMs = 0;
        public String banner = "";
    }

    public static final class ProbeResult {
        public String banner = "";
        public int maxPayload = 0;
    }

    private final AdbIdentity identity;

    public AdbClient(AdbIdentity identity) {
        this.identity = identity;
    }

    private static final class Connection implements AutoCloseable {
        Socket plain;
        SSLSocket tls;
        InputStream in;
        OutputStream out;
        int peerMaxPayload = AdbPacket.MAX_PAYLOAD;
        String banner = "";

        @Override public void close() {
            try { if (tls != null) tls.close(); } catch (Exception ignored) {}
            try { if (plain != null) plain.close(); } catch (Exception ignored) {}
        }
    }

    private Connection connect(String host, int port, int timeoutMs) throws Exception {
        Connection conn = new Connection();
        try {
            conn.plain = new Socket();
            conn.plain.connect(new InetSocketAddress(host, port), timeoutMs);
            conn.plain.setSoTimeout(timeoutMs);
            conn.plain.setTcpNoDelay(true);
            InputStream plainIn = conn.plain.getInputStream();
            OutputStream plainOut = conn.plain.getOutputStream();

            new AdbPacket(AdbPacket.A_CNXN, AdbPacket.A_VERSION,
                    AdbPacket.MAX_PAYLOAD,
                    (HOST_BANNER + "\u0000").getBytes(StandardCharsets.UTF_8))
                    .writeTo(plainOut);

            AdbPacket first = AdbPacket.readFrom(plainIn);
            if (first.command == AdbPacket.A_AUTH) {
                throw new IllegalStateException(
                        "طلب adbd مصادقة AUTH قديمة بدل TLS — تأكد أن تصحيح Wi-Fi "
                                + "(Wireless debugging) مفعّل وليس adb tcpip");
            }
            if (first.command != AdbPacket.A_STLS) {
                throw new IllegalStateException("رد ADB غير متوقع قبل TLS: "
                        + AdbPacket.commandName(first.command));
            }
            new AdbPacket(AdbPacket.A_STLS, AdbPacket.A_STLS_VERSION, 0, null)
                    .writeTo(plainOut);

            conn.tls = identity.wrapTls(conn.plain, host, port);
            conn.tls.setSoTimeout(timeoutMs);
            conn.tls.startHandshake();
            conn.in = conn.tls.getInputStream();
            conn.out = conn.tls.getOutputStream();

            AdbPacket cnxn = AdbPacket.readFrom(conn.in);
            if (cnxn.command != AdbPacket.A_CNXN) {
                throw new IllegalStateException("رد ADB غير متوقع بعد TLS: "
                        + AdbPacket.commandName(cnxn.command)
                        + " (هل المفتاح مقترن؟)");
            }
            if (cnxn.arg1 > 0) conn.peerMaxPayload = Math.min(cnxn.arg1, AdbPacket.MAX_PAYLOAD);
            conn.banner = new String(cnxn.data, StandardCharsets.UTF_8)
                    .replace("\u0000", "").trim();
            return conn;
        } catch (Exception e) {
            conn.close();
            throw e;
        }
    }

    public ProbeResult probe(String host, int port, int timeoutMs) throws Exception {
        try (Connection conn = connect(host, port, timeoutMs)) {
            ProbeResult result = new ProbeResult();
            result.banner = conn.banner;
            result.maxPayload = conn.peerMaxPayload;
            return result;
        }
    }

    public ShellResult shell(String host, int port, String command, byte[] stdin,
                             int timeoutMs, int maxOutputBytes) throws Exception {
        long start = System.currentTimeMillis();
        long deadline = start + timeoutMs;
        ShellResult result = new ShellResult();
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();

        try (Connection conn = connect(host, port, Math.min(timeoutMs, 15000))) {
            result.banner = conn.banner;
            String destination = "shell,v2,raw:" + command + "\u0000";
            new AdbPacket(AdbPacket.A_OPEN, LOCAL_ID, 0,
                    destination.getBytes(StandardCharsets.UTF_8)).writeTo(conn.out);

            Queue<byte[]> pendingWrites = new ArrayDeque<>();
            if (stdin != null && stdin.length > 0) {
                int chunk = Math.max(1024, Math.min(conn.peerMaxPayload - 5, 64 * 1024));
                for (int off = 0; off < stdin.length; off += chunk) {
                    int len = Math.min(chunk, stdin.length - off);
                    pendingWrites.add(shellFrame(0, stdin, off, len));
                }
            }
            pendingWrites.add(shellFrame(4, new byte[0], 0, 0)); // close stdin

            int remoteId = 0;
            boolean writeInFlight = false;
            boolean closed = false;
            ShellFrameParser parser = new ShellFrameParser();

            while (!closed) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    result.timedOut = true;
                    break;
                }
                conn.tls.setSoTimeout((int) Math.max(1, remaining));
                AdbPacket packet;
                try {
                    packet = AdbPacket.readFrom(conn.in);
                } catch (SocketTimeoutException e) {
                    result.timedOut = true;
                    break;
                }
                switch (packet.command) {
                    case AdbPacket.A_OKAY: {
                        if (remoteId == 0) remoteId = packet.arg0;
                        writeInFlight = false;
                        if (!pendingWrites.isEmpty() && remoteId != 0) {
                            byte[] frame = pendingWrites.poll();
                            new AdbPacket(AdbPacket.A_WRTE, LOCAL_ID, remoteId, frame)
                                    .writeTo(conn.out);
                            writeInFlight = true;
                        }
                        break;
                    }
                    case AdbPacket.A_WRTE: {
                        if (remoteId == 0) remoteId = packet.arg0;
                        // Acknowledge before processing to keep flow control open.
                        new AdbPacket(AdbPacket.A_OKAY, LOCAL_ID, remoteId, null)
                                .writeTo(conn.out);
                        parser.feed(packet.data, (id, payload) -> {
                            if (id == 1) {
                                appendCapped(stdout, payload, maxOutputBytes, result);
                            } else if (id == 2) {
                                appendCapped(stderr, payload, maxOutputBytes, result);
                            } else if (id == 3 && payload.length >= 1) {
                                result.exitCode = payload[0] & 0xff;
                            }
                        });
                        break;
                    }
                    case AdbPacket.A_CLSE: {
                        // Per ADB protocol, CLSE is not replied to.
                        closed = true;
                        break;
                    }
                    default:
                        // Ignore unexpected packets (e.g. delayed CNXN) and keep reading.
                        break;
                }
                if (result.exitCode != null && pendingWrites.isEmpty() && !writeInFlight) {
                    // Exit packet received; adbd will CLSE next, but don't hang
                    // if it doesn't: give it a short grace period via deadline.
                    deadline = Math.min(deadline, System.currentTimeMillis() + 2000);
                }
            }
        }
        result.stdout = stdout.toByteArray();
        result.stderr = stderr.toByteArray();
        result.durationMs = System.currentTimeMillis() - start;
        return result;
    }

    private static void appendCapped(ByteArrayOutputStream out, byte[] payload,
                                     int maxOutputBytes, ShellResult result) {
        int room = maxOutputBytes - out.size();
        if (room <= 0) {
            if (payload.length > 0) result.truncated = true;
            return;
        }
        if (payload.length > room) result.truncated = true;
        out.write(payload, 0, Math.min(room, payload.length));
    }

    static byte[] shellFrame(int id, byte[] data, int offset, int length) {
        byte[] frame = new byte[5 + length];
        frame[0] = (byte) id;
        AdbPacket.putLe32(frame, 1, length);
        System.arraycopy(data, offset, frame, 5, length);
        return frame;
    }

    interface FrameListener {
        void onFrame(int id, byte[] payload);
    }

    /** Incremental shell-v2 frame parser (frames may split across WRTEs). */
    static final class ShellFrameParser {
        private byte[] buffer = new byte[0];

        void feed(byte[] data, FrameListener listener) {
            byte[] merged = new byte[buffer.length + data.length];
            System.arraycopy(buffer, 0, merged, 0, buffer.length);
            System.arraycopy(data, 0, merged, buffer.length, data.length);
            buffer = merged;
            while (buffer.length >= 5) {
                int id = buffer[0] & 0xff;
                int length = AdbPacket.getLe32(buffer, 1);
                if (length < 0 || length > AdbPacket.MAX_PAYLOAD) {
                    // Corrupt stream; drop buffer to avoid wedging.
                    buffer = new byte[0];
                    return;
                }
                if (buffer.length < 5 + length) break;
                byte[] payload = new byte[length];
                System.arraycopy(buffer, 5, payload, 0, length);
                byte[] rest = new byte[buffer.length - 5 - length];
                System.arraycopy(buffer, 5 + length, rest, 0, rest.length);
                buffer = rest;
                listener.onFrame(id, payload);
            }
        }
    }
}
