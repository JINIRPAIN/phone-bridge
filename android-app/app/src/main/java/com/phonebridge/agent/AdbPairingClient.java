package com.phonebridge.agent;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import javax.net.ssl.SSLSocket;

/**
 * Android 11+ wireless-debugging pairing client (AOSP pairing_connection.cpp):
 * TLS 1.3 with our self-signed cert, password = pairing code bytes followed
 * by 64 bytes of TLS exported keying material, SPAKE2 (Alice) exchange, then
 * AES-128-GCM encrypted 8192-byte PeerInfo exchange. We send our ADB RSA
 * public key; adbd replies with its device GUID on success.
 *
 * Wire framing: 6-byte header {version=1, type, payload_size BE32};
 * type 0 = SPAKE2_MSG, type 1 = PEER_INFO.
 */
public final class AdbPairingClient {

    private static final int TYPE_SPAKE2_MSG = 0;
    private static final int TYPE_PEER_INFO = 1;
    private static final int PEER_INFO_SIZE = 8192;
    private static final int PEER_TYPE_RSA_PUB_KEY = 0;
    private static final int PEER_TYPE_DEVICE_GUID = 1;

    private AdbPairingClient() {}

    /** Returns the device GUID reported by adbd. Throws on failure. */
    public static String pair(String host, int port, String pairingCode,
                              AdbIdentity identity, int timeoutMs) throws Exception {
        Socket plain = new Socket();
        SSLSocket tls = null;
        try {
            plain.connect(new InetSocketAddress(host, port), timeoutMs);
            plain.setSoTimeout(timeoutMs);
            plain.setTcpNoDelay(true);
            tls = identity.wrapTls(plain, host, port);
            tls.setSoTimeout(timeoutMs);
            tls.startHandshake();

            byte[] exported = AdbIdentity.exportPairingKeyMaterial(tls);
            byte[] codeBytes = pairingCode.trim().getBytes(StandardCharsets.UTF_8);
            byte[] password = new byte[codeBytes.length + exported.length];
            System.arraycopy(codeBytes, 0, password, 0, codeBytes.length);
            System.arraycopy(exported, 0, password, codeBytes.length, exported.length);

            Spake25519 spake = Spake25519.forAdbPairingClient();
            byte[] ourMsg = spake.generateMessage(password);

            InputStream in = tls.getInputStream();
            OutputStream out = tls.getOutputStream();

            writePacket(out, TYPE_SPAKE2_MSG, ourMsg);
            Packet theirSpake = readPacket(in);
            if (theirSpake.type != TYPE_SPAKE2_MSG) {
                throw new IllegalStateException(
                        "رد اقتران غير متوقع (type=" + theirSpake.type + ")");
            }
            byte[] keyMaterial = spake.processMessage(theirSpake.payload);
            AdbCrypto.PairingCipher cipher = new AdbCrypto.PairingCipher(keyMaterial);

            byte[] peerInfo = new byte[PEER_INFO_SIZE];
            peerInfo[0] = PEER_TYPE_RSA_PUB_KEY;
            byte[] pubKey = identity.adbPublicKeyString().getBytes(StandardCharsets.UTF_8);
            if (pubKey.length > PEER_INFO_SIZE - 2) {
                throw new IllegalStateException("ADB public key too large for PeerInfo");
            }
            System.arraycopy(pubKey, 0, peerInfo, 1, pubKey.length);
            writePacket(out, TYPE_PEER_INFO, cipher.encrypt(peerInfo));

            Packet theirInfoPacket = readPacket(in);
            if (theirInfoPacket.type != TYPE_PEER_INFO) {
                throw new IllegalStateException(
                        "رد PeerInfo غير متوقع (type=" + theirInfoPacket.type + ")");
            }
            byte[] theirInfo;
            try {
                theirInfo = cipher.decrypt(theirInfoPacket.payload);
            } catch (Exception e) {
                throw new IllegalStateException(
                        "فشل فك تشفير رد الاقتران — رمز الاقتران غير صحيح على الأرجح", e);
            }
            if (theirInfo.length != PEER_INFO_SIZE) {
                throw new IllegalStateException(
                        "حجم PeerInfo غير متوقع: " + theirInfo.length);
            }
            if (theirInfo[0] != PEER_TYPE_DEVICE_GUID) {
                throw new IllegalStateException(
                        "نوع PeerInfo غير متوقع من adbd: " + theirInfo[0]);
            }
            int end = 1;
            while (end < theirInfo.length && theirInfo[end] != 0) end++;
            return new String(theirInfo, 1, end - 1, StandardCharsets.UTF_8);
        } finally {
            try { if (tls != null) tls.close(); } catch (Exception ignored) {}
            try { plain.close(); } catch (Exception ignored) {}
            Arrays.fill(new byte[0], (byte) 0); // no-op, keeps structure clear
        }
    }

    private static final class Packet {
        final int type;
        final byte[] payload;
        Packet(int type, byte[] payload) { this.type = type; this.payload = payload; }
    }

    private static void writePacket(OutputStream out, int type, byte[] payload)
            throws Exception {
        byte[] header = new byte[6];
        header[0] = 1; // version
        header[1] = (byte) type;
        header[2] = (byte) ((payload.length >>> 24) & 0xff);
        header[3] = (byte) ((payload.length >>> 16) & 0xff);
        header[4] = (byte) ((payload.length >>> 8) & 0xff);
        header[5] = (byte) (payload.length & 0xff);
        out.write(header);
        out.write(payload);
        out.flush();
    }

    private static Packet readPacket(InputStream in) throws Exception {
        byte[] header = AdbPacket.readFully(in, 6);
        int version = header[0] & 0xff;
        int type = header[1] & 0xff;
        int length = ((header[2] & 0xff) << 24) | ((header[3] & 0xff) << 16)
                | ((header[4] & 0xff) << 8) | (header[5] & 0xff);
        if (version != 1) {
            throw new IllegalStateException("إصدار حزمة اقتران غير مدعوم: " + version);
        }
        if (length <= 0 || length > PEER_INFO_SIZE * 2) {
            throw new IllegalStateException("حجم حزمة اقتران غير صالح: " + length);
        }
        return new Packet(type, AdbPacket.readFully(in, length));
    }
}
