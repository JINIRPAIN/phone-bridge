package com.phonebridge.agent;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Base64;

/**
 * Offline JVM tests for the pure-Java ADB engine pieces. Run with:
 *   javac -cp <android.jar> -d /tmp/adb-test \
 *     android-app/app/src/main/java/com/phonebridge/agent/{Spake25519,AdbCrypto,AdbPacket,AdbClient,AdbIdentity}.java \
 *     android-app/tests/AdbOfflineTest.java
 *   java -cp /tmp/adb-test:<android.jar> com.phonebridge.agent.AdbOfflineTest
 * (android.jar is only needed to compile AdbClient/AdbIdentity references;
 * no Android APIs are executed.)
 */
public final class AdbOfflineTest {

    private static int passed = 0;

    private static void check(String name, boolean condition) {
        if (!condition) throw new AssertionError("FAIL: " + name);
        passed++;
        System.out.println("ok - " + name);
    }

    public static void main(String[] args) throws Exception {
        // --- Edwards25519 point encode/decode ---
        byte[] base = Spake25519.encodeBasePointForTest();
        check("base point encode(decode) round-trip",
                Spake25519.toHex(base).equals(
                        "5866666666666666666666666666666666666666666666666666666666666666"));

        // --- SPAKE2 Alice/Bob agreement (ADB names incl. NUL) ---
        byte[] password = "123456".getBytes(StandardCharsets.UTF_8);
        byte[] exporter = new byte[64];
        Arrays.fill(exporter, (byte) 0x42);
        byte[] fullPassword = new byte[password.length + exporter.length];
        System.arraycopy(password, 0, fullPassword, 0, password.length);
        System.arraycopy(exporter, 0, fullPassword, password.length, exporter.length);

        Spake25519 alice = Spake25519.forAdbPairingClient();
        Spake25519 bob = new Spake25519(Spake25519.Role.BOB,
                "adb pair server\u0000".getBytes(StandardCharsets.UTF_8),
                "adb pair client\u0000".getBytes(StandardCharsets.UTF_8));
        byte[] aliceMsg = alice.generateMessage(fullPassword);
        byte[] bobMsg = bob.generateMessage(fullPassword);
        check("SPAKE2 messages are 32 bytes", aliceMsg.length == 32 && bobMsg.length == 32);
        byte[] aliceKey = alice.processMessage(bobMsg);
        byte[] bobKey = bob.processMessage(aliceMsg);
        check("SPAKE2 shared key material agrees (64 bytes)",
                aliceKey.length == 64 && Arrays.equals(aliceKey, bobKey));

        // Wrong password -> different key -> GCM decrypt must fail.
        Spake25519 alice2 = Spake25519.forAdbPairingClient();
        Spake25519 bob2 = new Spake25519(Spake25519.Role.BOB,
                "adb pair server\u0000".getBytes(StandardCharsets.UTF_8),
                "adb pair client\u0000".getBytes(StandardCharsets.UTF_8));
        byte[] a2 = alice2.generateMessage("654321".getBytes(StandardCharsets.UTF_8));
        byte[] b2 = bob2.generateMessage("123456".getBytes(StandardCharsets.UTF_8));
        byte[] wrongKey = alice2.processMessage(b2);
        byte[] rightKey = bob2.processMessage(a2);
        check("SPAKE2 wrong password yields different key",
                !Arrays.equals(wrongKey, rightKey));

        // --- Pairing cipher (HKDF + AES-128-GCM, counter nonces) ---
        AdbCrypto.PairingCipher cipherA = new AdbCrypto.PairingCipher(aliceKey);
        AdbCrypto.PairingCipher cipherB = new AdbCrypto.PairingCipher(bobKey);
        byte[] peerInfo = new byte[8192];
        peerInfo[0] = 0;
        byte[] ct = cipherA.encrypt(peerInfo);
        check("PeerInfo ciphertext is plaintext + 16-byte GCM tag", ct.length == 8192 + 16);
        check("PeerInfo GCM round-trip", Arrays.equals(cipherB.decrypt(ct), peerInfo));

        AdbCrypto.PairingCipher cipherWrong = new AdbCrypto.PairingCipher(wrongKey);
        boolean decryptFailed = false;
        try {
            cipherWrong.decrypt(ct);
        } catch (Exception e) {
            decryptFailed = true;
        }
        check("GCM decrypt with wrong-password key fails", decryptFailed);

        // --- HKDF-SHA256 RFC 5869 test case 1 ---
        byte[] ikm = new byte[22];
        Arrays.fill(ikm, (byte) 0x0b);
        byte[] salt = Spake25519.hex("000102030405060708090a0b0c");
        byte[] info = Spake25519.hex("f0f1f2f3f4f5f6f7f8f9");
        byte[] okm = AdbCrypto.hkdfSha256(ikm, salt, info, 42);
        check("HKDF-SHA256 RFC5869 case 1", Spake25519.toHex(okm).equals(
                "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf"
                        + "34007208d5b887185865"));

        // --- ADB packet codec ---
        AdbPacket packet = new AdbPacket(AdbPacket.A_OPEN, 1, 0,
                "shell,v2,raw:id\u0000".getBytes(StandardCharsets.UTF_8));
        byte[] encoded = packet.encode();
        AdbPacket decoded = AdbPacket.readFrom(new ByteArrayInputStream(encoded));
        check("ADB packet round-trip",
                decoded.command == AdbPacket.A_OPEN && decoded.arg0 == 1
                        && Arrays.equals(decoded.data, packet.data));
        byte[] corrupted = encoded.clone();
        corrupted[20] ^= 1;
        boolean magicRejected = false;
        try {
            AdbPacket.readFrom(new ByteArrayInputStream(corrupted));
        } catch (Exception e) {
            magicRejected = true;
        }
        check("ADB packet bad magic rejected", magicRejected);

        // --- Shell v2 frame parser with split feeds ---
        AdbClient.ShellFrameParser parser = new AdbClient.ShellFrameParser();
        StringBuilder seen = new StringBuilder();
        byte[] frame1 = AdbClient.shellFrame(1,
                "hello ".getBytes(StandardCharsets.UTF_8), 0, 6);
        byte[] frame2 = AdbClient.shellFrame(3, new byte[]{7}, 0, 1);
        byte[] both = new byte[frame1.length + frame2.length];
        System.arraycopy(frame1, 0, both, 0, frame1.length);
        System.arraycopy(frame2, 0, both, frame1.length, frame2.length);
        AdbClient.FrameListener listener = (id, payload) ->
                seen.append(id).append(':')
                        .append(new String(payload, StandardCharsets.UTF_8)).append(';');
        parser.feed(Arrays.copyOfRange(both, 0, 4), listener);
        parser.feed(Arrays.copyOfRange(both, 4, both.length), listener);
        check("shell-v2 frames parse across split WRTE payloads",
                seen.toString().equals("1:hello ;3:\u0007;"));

        // --- Android RSA public key encoding ---
        KeyPair keyPair = AdbCrypto.generateRsaKeyPair();
        RSAPublicKey rsa = (RSAPublicKey) keyPair.getPublic();
        String b64 = AdbCrypto.androidPubkeyBase64(rsa);
        byte[] struct = Base64.getDecoder().decode(b64);
        check("RSAPublicKey struct is 524 bytes", struct.length == 524);
        check("modulus_size_words == 64", AdbPacket.getLe32(struct, 0) == 64);
        BigInteger two32 = BigInteger.ONE.shiftLeft(32);
        long n0inv = AdbPacket.getLe32(struct, 4) & 0xffffffffL;
        BigInteger expectedN0inv = two32
                .subtract(rsa.getModulus().mod(two32).modInverse(two32)).mod(two32);
        check("n0inv == -1/n mod 2^32",
                BigInteger.valueOf(n0inv).equals(expectedN0inv));
        BigInteger modulusLe = Spake25519.littleEndianToBigInteger(
                Arrays.copyOfRange(struct, 8, 264));
        check("modulus stored little-endian", modulusLe.equals(rsa.getModulus()));
        BigInteger rrLe = Spake25519.littleEndianToBigInteger(
                Arrays.copyOfRange(struct, 264, 520));
        BigInteger expectedRr = BigInteger.ONE.shiftLeft(4096).mod(rsa.getModulus());
        check("rr == 2^4096 mod n", rrLe.equals(expectedRr));
        check("exponent stored little-endian",
                AdbPacket.getLe32(struct, 520) == rsa.getPublicExponent().intValue());

        // --- Self-signed certificate ---
        byte[] certDer = AdbCrypto.selfSignedCertificateDer(keyPair, "PhoneBridge");
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate cert = (X509Certificate) cf.generateCertificate(
                new ByteArrayInputStream(certDer));
        cert.verify(keyPair.getPublic());
        check("self-signed cert parses and signature verifies",
                cert.getSubjectX500Principal().getName().contains("CN=PhoneBridge"));
        check("cert public key matches identity key",
                Arrays.equals(cert.getPublicKey().getEncoded(),
                        keyPair.getPublic().getEncoded()));

        System.out.println("ALL " + passed + " OFFLINE TESTS PASSED");
    }
}
