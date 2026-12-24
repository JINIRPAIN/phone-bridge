package com.phonebridge.agent;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java crypto helpers for the ADB wireless pairing protocol:
 * HKDF-SHA256 + AES-128-GCM PeerInfo cipher (AOSP aes_128_gcm.cpp),
 * Android RSAPublicKey encoding (libcrypto_utils/android_pubkey.cpp) and a
 * minimal self-signed X.509 certificate builder (DER) so no BouncyCastle
 * dependency is needed.
 */
public final class AdbCrypto {

    private AdbCrypto() {}

    // ---- HKDF-SHA256 (RFC 5869) ----

    public static byte[] hkdfSha256(byte[] ikm, byte[] salt, byte[] info, int length)
            throws Exception {
        if (salt == null) salt = new byte[32];
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] t = new byte[0];
        int counter = 1;
        while (out.size() < length) {
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(t);
            if (info != null) mac.update(info);
            mac.update((byte) counter++);
            t = mac.doFinal();
            out.write(t, 0, Math.min(t.length, length - out.size()));
        }
        return out.toByteArray();
    }

    /**
     * AES-128-GCM cipher exactly as AOSP pairing_auth: key =
     * HKDF-SHA256(key_material, salt=null, info=
     * "adb pairing_auth aes-128-gcm key", 16). Nonce is a 12-byte buffer
     * whose first 8 bytes are a little-endian per-direction sequence number
     * starting at 0 (both directions start at 0, matching AOSP).
     */
    public static final class PairingCipher {
        private final SecretKeySpec key;
        private long encSequence = 0;
        private long decSequence = 0;

        public PairingCipher(byte[] keyMaterial) throws Exception {
            byte[] keyBytes = hkdfSha256(keyMaterial, null,
                    "adb pairing_auth aes-128-gcm key".getBytes(StandardCharsets.UTF_8), 16);
            this.key = new SecretKeySpec(keyBytes, "AES");
        }

        public byte[] encrypt(byte[] plaintext) throws Exception {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce(encSequence++)));
            return cipher.doFinal(plaintext);
        }

        public byte[] decrypt(byte[] ciphertext) throws Exception {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce(decSequence++)));
            return cipher.doFinal(ciphertext);
        }

        private static byte[] nonce(long sequence) {
            byte[] nonce = new byte[12];
            for (int i = 0; i < 8; i++) {
                nonce[i] = (byte) (sequence & 0xff);
                sequence >>>= 8;
            }
            return nonce;
        }
    }

    // ---- Android ADB public key encoding ----

    /**
     * Encodes an RSA-2048 public key in Android's RSAPublicKey struct
     * (524 bytes): modulus_size_words(64), n0inv, modulus (LE), rr (LE),
     * exponent — all little-endian uint32 words. Returns Base64.
     */
    public static String androidPubkeyBase64(RSAPublicKey publicKey) {
        BigInteger n = publicKey.getModulus();
        BigInteger e = publicKey.getPublicExponent();
        if (n.bitLength() > 2048) {
            throw new IllegalArgumentException("ADB requires an RSA-2048 key");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(524);
        writeLe32(out, 64);
        BigInteger two32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = two32.subtract(n.mod(two32).modInverse(two32)).mod(two32);
        writeLe32(out, n0inv.longValue());
        writeLePadded(out, n, 256);
        BigInteger rr = BigInteger.ONE.shiftLeft(2048).modPow(BigInteger.TWO, n);
        writeLePadded(out, rr, 256);
        writeLe32(out, e.longValue());
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }

    private static void writeLe32(ByteArrayOutputStream out, long value) {
        out.write((int) (value & 0xff));
        out.write((int) ((value >>> 8) & 0xff));
        out.write((int) ((value >>> 16) & 0xff));
        out.write((int) ((value >>> 24) & 0xff));
    }

    private static void writeLePadded(ByteArrayOutputStream out, BigInteger value, int length) {
        byte[] le = Spake25519.bigIntegerToLittleEndian(value, length);
        out.write(le, 0, le.length);
    }

    // ---- RSA identity + self-signed certificate ----

    public static KeyPair generateRsaKeyPair() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048, new SecureRandom());
        return gen.generateKeyPair();
    }

    /**
     * Builds a self-signed X.509 v1 certificate (DER) for the given keypair,
     * signed with SHA256withRSA. adbd only extracts the RSA public key and
     * checks it against the paired key, so no extensions are needed.
     */
    public static byte[] selfSignedCertificateDer(KeyPair keyPair, String commonName)
            throws Exception {
        byte[] algId = derSequence(concat(
                derOid(new int[]{1, 2, 840, 113549, 1, 1, 11}), // sha256WithRSAEncryption
                new byte[]{0x05, 0x00}));                        // NULL
        byte[] name = derSequence(derSet(derSequence(concat(
                derOid(new int[]{2, 5, 4, 3}),                   // CN
                derUtf8(commonName)))));
        byte[] serialBytes = new byte[16];
        new SecureRandom().nextBytes(serialBytes);
        serialBytes[0] &= 0x7f;
        if (serialBytes[0] == 0) serialBytes[0] = 1;
        byte[] validity = derSequence(concat(
                derUtcTime("200101000000Z"),
                derUtcTime("491231235959Z")));
        byte[] tbs = derSequence(concat(
                derInteger(serialBytes),
                algId,
                name,
                validity,
                name,
                keyPair.getPublic().getEncoded())); // SubjectPublicKeyInfo, already DER

        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(keyPair.getPrivate());
        signer.update(tbs);
        byte[] signature = signer.sign();
        byte[] signatureBits = derBitString(signature);
        return derSequence(concat(tbs, algId, signatureBits));
    }

    public static String sha256Hex(byte[] data) throws Exception {
        return Spake25519.toHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    // ---- minimal DER encoding ----

    private static byte[] concat(byte[]... parts) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p);
        return out.toByteArray();
    }

    private static byte[] derLength(int length) {
        if (length < 128) return new byte[]{(byte) length};
        int bytes = 0;
        int tmp = length;
        while (tmp > 0) { bytes++; tmp >>>= 8; }
        byte[] out = new byte[bytes + 1];
        out[0] = (byte) (0x80 | bytes);
        for (int i = bytes; i >= 1; i--) {
            out[i] = (byte) (length & 0xff);
            length >>>= 8;
        }
        return out;
    }

    private static byte[] derTlv(int tag, byte[] content) throws Exception {
        return concat(new byte[]{(byte) tag}, derLength(content.length), content);
    }

    private static byte[] derSequence(byte[] content) throws Exception {
        return derTlv(0x30, content);
    }

    private static byte[] derSet(byte[] content) throws Exception {
        return derTlv(0x31, content);
    }

    private static byte[] derInteger(byte[] bigEndianPositive) throws Exception {
        return derTlv(0x02, bigEndianPositive);
    }

    private static byte[] derUtf8(String s) throws Exception {
        return derTlv(0x0c, s.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] derUtcTime(String s) throws Exception {
        return derTlv(0x17, s.getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] derBitString(byte[] data) throws Exception {
        return derTlv(0x03, concat(new byte[]{0x00}, data));
    }

    private static byte[] derOid(int[] arcs) throws Exception {
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        content.write(arcs[0] * 40 + arcs[1]);
        for (int i = 2; i < arcs.length; i++) {
            int arc = arcs[i];
            if (arc == 0) {
                content.write(0);
                continue;
            }
            int groups = 0;
            int tmp = arc;
            while (tmp > 0) { groups++; tmp >>>= 7; }
            for (int g = groups - 1; g >= 0; g--) {
                int b = (arc >>> (7 * g)) & 0x7f;
                if (g > 0) b |= 0x80;
                content.write(b);
            }
        }
        return derTlv(0x06, content.toByteArray());
    }
}
