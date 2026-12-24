package com.phonebridge.agent;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * BoringSSL-compatible SPAKE2 over Edwards25519, as used by the Android
 * wireless-debugging pairing protocol (AOSP pairing_auth.cpp, which calls
 * BoringSSL SPAKE2_generate_msg / SPAKE2_process_msg).
 *
 * This is an independent implementation written from the BoringSSL
 * spake25519.cc algorithm description (Apache-2.0):
 *  - ephemeral scalar = sc_reduce(random64) * 8
 *  - password scalar  = sc_reduce(SHA-512(password)), then the BoringSSL
 *    "password scalar hack" adds multiples of the group order l so the low
 *    three bits become zero
 *  - Alice masks with point M, Bob masks with point N
 *  - shared key = SHA-512 over length-prefixed (uint64 LE) transcript:
 *    alice_name || bob_name || alice_msg || bob_msg || dh_point ||
 *    SHA-512(password)
 *
 * Point arithmetic uses extended twisted-Edwards coordinates (a = -1).
 * Not constant-time; the pairing code is short-lived and rate-limited by
 * adbd, and this matches the threat model of other on-device clients.
 */
public final class Spake25519 {

    public enum Role { ALICE, BOB }

    private static final BigInteger P =
            BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger L = new BigInteger(
            "1000000000000000000000000000000014def9dea2f79cd65812631a5cf5d3ed", 16);
    private static final BigInteger D = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
    private static final BigInteger D2 = D.shiftLeft(1).mod(P);
    private static final BigInteger SQRT_M1 =
            BigInteger.TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P);

    // Encoded mask points from BoringSSL spake25519.cc (generated from the
    // seeds "edwards25519 point generation seed (M/N)").
    private static final String M_ENCODED =
            "5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e";
    private static final String N_ENCODED =
            "10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778";
    private static final String BASE_ENCODED =
            "5866666666666666666666666666666666666666666666666666666666666666";

    private final Role role;
    private final byte[] myName;
    private final byte[] theirName;
    private BigInteger privateScalar;
    private BigInteger passwordScalar;
    private byte[] passwordHash;
    private byte[] myMsg;
    private boolean generated;
    private boolean processed;

    public Spake25519(Role role, byte[] myName, byte[] theirName) {
        this.role = role;
        this.myName = myName.clone();
        this.theirName = theirName.clone();
    }

    /** Convenience for ADB pairing: client is Alice, server is Bob. */
    public static Spake25519 forAdbPairingClient() {
        // AOSP passes sizeof("adb pair client") / sizeof("adb pair server"),
        // i.e. including the trailing NUL byte.
        return new Spake25519(Role.ALICE,
                "adb pair client\u0000".getBytes(StandardCharsets.UTF_8),
                "adb pair server\u0000".getBytes(StandardCharsets.UTF_8));
    }

    public byte[] generateMessage(byte[] password) throws Exception {
        if (generated) throw new IllegalStateException("SPAKE2 message already generated");
        generated = true;

        byte[] random = new byte[64];
        new SecureRandom().nextBytes(random);
        privateScalar = scReduce(random).shiftLeft(3);

        passwordHash = sha512(password);
        passwordScalar = passwordScalarFromHash(passwordHash);

        Point p = scalarMult(decode(hex(BASE_ENCODED)), privateScalar);
        Point maskPoint = decode(hex(role == Role.ALICE ? M_ENCODED : N_ENCODED));
        Point mask = scalarMult(maskPoint, passwordScalar);
        myMsg = encode(add(p, mask));
        return myMsg.clone();
    }

    public byte[] processMessage(byte[] theirMsg) throws Exception {
        if (!generated || processed) throw new IllegalStateException("SPAKE2 state error");
        if (theirMsg == null || theirMsg.length != 32) {
            throw new IllegalArgumentException("SPAKE2 peer message must be 32 bytes");
        }
        processed = true;

        Point qStar = decode(theirMsg);
        Point peerMaskPoint = decode(hex(role == Role.ALICE ? N_ENCODED : M_ENCODED));
        Point peerMask = scalarMult(peerMaskPoint, passwordScalar);
        Point q = add(qStar, negate(peerMask));
        Point dh = scalarMult(q, privateScalar);
        byte[] dhEncoded = encode(dh);

        MessageDigest sha = MessageDigest.getInstance("SHA-512");
        if (role == Role.ALICE) {
            updateLengthPrefixed(sha, myName);
            updateLengthPrefixed(sha, theirName);
            updateLengthPrefixed(sha, myMsg);
            updateLengthPrefixed(sha, theirMsg);
        } else {
            updateLengthPrefixed(sha, theirName);
            updateLengthPrefixed(sha, myName);
            updateLengthPrefixed(sha, theirMsg);
            updateLengthPrefixed(sha, myMsg);
        }
        updateLengthPrefixed(sha, dhEncoded);
        updateLengthPrefixed(sha, passwordHash);
        return sha.digest();
    }

    static BigInteger scReduce(byte[] in64) {
        if (in64.length != 64) throw new IllegalArgumentException("sc_reduce needs 64 bytes");
        return littleEndianToBigInteger(in64).mod(L);
    }

    static BigInteger passwordScalarFromHash(byte[] passwordHash64) {
        BigInteger scalar = scReduce(passwordHash64);
        // BoringSSL password-scalar hack, applied sequentially exactly as in
        // spake25519.cc: conditionally add l, then 2l, then 4l.
        if (scalar.testBit(0)) scalar = scalar.add(L);
        if (scalar.testBit(1)) scalar = scalar.add(L.shiftLeft(1));
        if (scalar.testBit(2)) scalar = scalar.add(L.shiftLeft(2));
        return scalar;
    }

    private static void updateLengthPrefixed(MessageDigest sha, byte[] data) {
        long len = data.length;
        byte[] lenLe = new byte[8];
        for (int i = 0; i < 8; i++) {
            lenLe[i] = (byte) (len & 0xff);
            len >>>= 8;
        }
        sha.update(lenLe);
        sha.update(data);
    }

    private static byte[] sha512(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-512").digest(data);
    }

    // ---- Edwards25519 point arithmetic (extended coordinates) ----

    static final class Point {
        final BigInteger x, y, z, t;
        Point(BigInteger x, BigInteger y, BigInteger z, BigInteger t) {
            this.x = x; this.y = y; this.z = z; this.t = t;
        }
    }

    private static BigInteger mod(BigInteger v) {
        BigInteger r = v.mod(P);
        return r;
    }

    static Point identity() {
        return new Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO);
    }

    static Point add(Point p1, Point p2) {
        BigInteger a = mod(p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)));
        BigInteger b = mod(p1.y.add(p1.x).multiply(p2.y.add(p2.x)));
        BigInteger c = mod(D2.multiply(p1.t).multiply(p2.t));
        BigInteger d = mod(p1.z.shiftLeft(1).multiply(p2.z));
        BigInteger e = mod(b.subtract(a));
        BigInteger f = mod(d.subtract(c));
        BigInteger g = mod(d.add(c));
        BigInteger h = mod(b.add(a));
        return new Point(mod(e.multiply(f)), mod(g.multiply(h)),
                mod(f.multiply(g)), mod(e.multiply(h)));
    }

    static Point doublePoint(Point p1) {
        BigInteger a = mod(p1.x.multiply(p1.x));
        BigInteger b = mod(p1.y.multiply(p1.y));
        BigInteger c = mod(p1.z.multiply(p1.z).shiftLeft(1));
        BigInteger d = mod(a.negate());
        BigInteger e = mod(p1.x.add(p1.y).multiply(p1.x.add(p1.y)).subtract(a).subtract(b));
        BigInteger g = mod(d.add(b));
        BigInteger f = mod(g.subtract(c));
        BigInteger h = mod(d.subtract(b));
        return new Point(mod(e.multiply(f)), mod(g.multiply(h)),
                mod(f.multiply(g)), mod(e.multiply(h)));
    }

    static Point negate(Point p) {
        return new Point(mod(p.x.negate()), p.y, p.z, mod(p.t.negate()));
    }

    static Point scalarMult(Point point, BigInteger scalar) {
        Point result = identity();
        Point addend = point;
        int bits = scalar.bitLength();
        for (int i = 0; i < bits; i++) {
            if (scalar.testBit(i)) result = add(result, addend);
            addend = doublePoint(addend);
        }
        return result;
    }

    static byte[] encode(Point p) {
        BigInteger zInv = p.z.modInverse(P);
        BigInteger x = mod(p.x.multiply(zInv));
        BigInteger y = mod(p.y.multiply(zInv));
        byte[] out = bigIntegerToLittleEndian(y, 32);
        if (x.testBit(0)) out[31] |= (byte) 0x80;
        return out;
    }

    static Point decode(byte[] encoded) {
        if (encoded.length != 32) throw new IllegalArgumentException("encoded point must be 32 bytes");
        byte[] yBytes = encoded.clone();
        boolean xSign = (yBytes[31] & 0x80) != 0;
        yBytes[31] &= 0x7f;
        BigInteger y = littleEndianToBigInteger(yBytes);
        if (y.compareTo(P) >= 0) throw new IllegalArgumentException("point y out of range");
        BigInteger y2 = mod(y.multiply(y));
        BigInteger xx = mod(y2.subtract(BigInteger.ONE)
                .multiply(mod(D.multiply(y2).add(BigInteger.ONE)).modInverse(P)));
        BigInteger x = xx.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P);
        if (!mod(x.multiply(x)).equals(xx)) {
            x = mod(x.multiply(SQRT_M1));
        }
        if (!mod(x.multiply(x)).equals(xx)) {
            throw new IllegalArgumentException("point is not on Edwards25519 curve");
        }
        if (x.signum() == 0 && xSign) {
            throw new IllegalArgumentException("invalid point encoding (x=0, sign=1)");
        }
        if (x.testBit(0) != xSign) x = P.subtract(x);
        return new Point(x, y, BigInteger.ONE, mod(x.multiply(y)));
    }

    // ---- helpers ----

    static BigInteger littleEndianToBigInteger(byte[] le) {
        byte[] be = new byte[le.length];
        for (int i = 0; i < le.length; i++) be[i] = le[le.length - 1 - i];
        return new BigInteger(1, be);
    }

    static byte[] bigIntegerToLittleEndian(BigInteger value, int length) {
        byte[] be = value.toByteArray();
        byte[] out = new byte[length];
        int copy = Math.min(be.length, length);
        for (int i = 0; i < copy; i++) {
            out[i] = be[be.length - 1 - i];
        }
        return out;
    }

    static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    static String toHex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    // Package-private hooks for offline tests.
    static byte[] encodeBasePointForTest() {
        return encode(decode(hex(BASE_ENCODED)));
    }

    static boolean pointsEqualForTest(byte[] a, byte[] b) {
        return Arrays.equals(a, b);
    }
}
