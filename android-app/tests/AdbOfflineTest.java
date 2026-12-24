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
import java.util.List;

/**
 * Offline JVM tests for the pure-Java ADB engine pieces. Run with:
 *   javac -encoding UTF-8 -cp <android.jar> -d /tmp/adb-test \
 *     android-app/app/src/main/java/com/phonebridge/agent/{Spake25519,AdbCrypto,AdbPacket,AdbClient,AdbIdentity,AdbPairingCodeParser,McpConfigHelper}.java \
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

        // --- Pairing-code auto-fill parser ---
        AdbPairingCodeParser.Result en = AdbPairingCodeParser.parse(List.of(
                "Pair device with pairing code",
                "Wi-Fi pairing code",
                "482913",
                "IP address & Port",
                "192.168.1.42:37123"));
        check("parser: English pairing screen code",
                en != null && en.code.equals("482913"));
        check("parser: English pairing screen endpoint",
                en != null && en.host.equals("192.168.1.42") && en.port == 37123);

        AdbPairingCodeParser.Result ar = AdbPairingCodeParser.parse(List.of(
                "إقران الجهاز باستخدام رمز الإقران",
                "رمز إقران Wi-Fi",
                "731205",
                "عنوان IP والمنفذ",
                "192.168.0.9:40211"));
        check("parser: Arabic pairing screen code + endpoint",
                ar != null && ar.code.equals("731205")
                        && ar.host.equals("192.168.0.9") && ar.port == 40211);

        AdbPairingCodeParser.Result arabicDigits = AdbPairingCodeParser.parse(List.of(
                "رمز الإقران", "\u0664\u0668\u0662\u0669\u0661\u0663"));
        check("parser: Arabic-Indic digits normalized",
                arabicDigits != null && arabicDigits.code.equals("482913"));

        AdbPairingCodeParser.Result easternDigits = AdbPairingCodeParser.parse(List.of(
                "Pairing code", "\u06F7\u06F3\u06F1\u06F2\u06F0\u06F5"));
        check("parser: Eastern Arabic digits normalized",
                easternDigits != null && easternDigits.code.equals("731205"));

        AdbPairingCodeParser.Result spaced = AdbPairingCodeParser.parse(List.of(
                "Wireless debugging", "Pairing code", "4 8 2 9 1 3"));
        check("parser: spaced digits",
                spaced != null && spaced.code.equals("482913"));

        AdbPairingCodeParser.Result grouped = AdbPairingCodeParser.parse(List.of(
                "Pairing code", "482 913"));
        check("parser: grouped digits 3+3",
                grouped != null && grouped.code.equals("482913"));

        AdbPairingCodeParser.Result splitViews = AdbPairingCodeParser.parse(List.of(
                "Pair device with pairing code", "4", "8", "2", "9", "1", "3"));
        check("parser: six single-digit views",
                splitViews != null && splitViews.code.equals("482913"));

        check("parser: rejected without pairing context",
                AdbPairingCodeParser.parse(List.of(
                        "Settings", "482913", "Battery")) == null);
        check("parser: 5-digit rejected",
                AdbPairingCodeParser.parse(List.of(
                        "Pairing code", "48291")) == null);
        check("parser: 7-digit rejected",
                AdbPairingCodeParser.parse(List.of(
                        "Pairing code", "4829137")) == null);
        check("parser: embedded in longer number rejected",
                AdbPairingCodeParser.parse(List.of(
                        "Pairing code", "ID 14829137")) == null);
        check("parser: ambiguous two codes rejected",
                AdbPairingCodeParser.parse(List.of(
                        "Pairing code", "482913", "731205")) == null);
        AdbPairingCodeParser.Result badEndpoint = AdbPairingCodeParser.parse(List.of(
                "Pairing code", "482913", "999.168.1.42:37123"));
        check("parser: invalid IP ignored but code kept",
                badEndpoint != null && badEndpoint.code.equals("482913")
                        && badEndpoint.port == 0);
        check("parser: digitsOnly normalizes Arabic digits",
                AdbPairingCodeParser.digitsOnly(
                        "\u0664\u0668\u0662-\u0669\u0661\u0663").equals("482913"));

        // HyperOS-style Arabic screen (POCO): إقران جهاز / كود الإقران /
        // تصحيح الأخطاء عبر Wi-Fi wording.
        AdbPairingCodeParser.Result hyperOs = AdbPairingCodeParser.parse(List.of(
                "تصحيح الأخطاء عبر Wi-Fi",
                "إقران جهاز باستخدام كود الإقران",
                "كود الإقران",
                "604217",
                "عنوان IP والمنفذ",
                "192.168.1.77:41563"));
        check("parser: HyperOS Arabic pairing screen code + endpoint",
                hyperOs != null && hyperOs.code.equals("604217")
                        && hyperOs.host.equals("192.168.1.77") && hyperOs.port == 41563
                        && hyperOs.pairingContext);
        check("parser: hasPairingContext detects HyperOS Arabic screen",
                AdbPairingCodeParser.hasPairingContext(List.of(
                        "تصحيح الأخطاء عبر واي فاي", "604217")));
        AdbPairingCodeParser.Result weakArabic = AdbPairingCodeParser.parse(List.of(
                "تصحيح الأخطاء عبر واي فاي", "604217"));
        check("parser: weak Arabic context (واي فاي) accepts code",
                weakArabic != null && weakArabic.code.equals("604217"));
        check("parser: hasPairingContext false on unrelated screen",
                !AdbPairingCodeParser.hasPairingContext(List.of(
                        "Settings", "482913", "Battery")));

        // A valid endpoint alone is pairing context, no keywords needed.
        AdbPairingCodeParser.Result endpointOnly = AdbPairingCodeParser.parse(List.of(
                "192.168.1.42:37123", "482913"));
        check("parser: endpoint without keywords accepts code",
                endpointOnly != null && endpointOnly.code.equals("482913")
                        && endpointOnly.host.equals("192.168.1.42")
                        && endpointOnly.port == 37123);
        check("parser: hasPairingContext/hasEndpoint true for bare endpoint",
                AdbPairingCodeParser.hasPairingContext(List.of("192.168.1.42:37123"))
                        && AdbPairingCodeParser.hasEndpoint(List.of("192.168.1.42:37123"))
                        && !AdbPairingCodeParser.hasEndpoint(List.of("Pairing code")));
        check("parser: endpoint-only screen with two codes still ambiguous",
                AdbPairingCodeParser.parse(List.of(
                        "192.168.1.42:37123", "482913", "731205")) == null);

        // Dash/dot-separated digit groups.
        AdbPairingCodeParser.Result dash = AdbPairingCodeParser.parse(List.of(
                "Wi-Fi pairing code", "482-913"));
        check("parser: dash-separated digits 3-3",
                dash != null && dash.code.equals("482913"));
        AdbPairingCodeParser.Result dashSingles = AdbPairingCodeParser.parse(List.of(
                "Pair with device", "4-8-2-9-1-3"));
        check("parser: dash-separated single digits",
                dashSingles != null && dashSingles.code.equals("482913"));
        AdbPairingCodeParser.Result dot = AdbPairingCodeParser.parse(List.of(
                "رمز إقران", "48.29.13"));
        check("parser: dot-separated digits 2.2.2",
                dot != null && dot.code.equals("482913"));
        AdbPairingCodeParser.Result dotHalves = AdbPairingCodeParser.parse(List.of(
                "Pairing code", "482.913", "192.168.1.42:37123"));
        check("parser: dot-separated digits 3.3 next to endpoint",
                dotHalves != null && dotHalves.code.equals("482913")
                        && dotHalves.port == 37123);
        check("parser: longer dash sequence rejected, no sub-match",
                AdbPairingCodeParser.parse(List.of(
                        "Pairing code", "482-913-7")) == null);

        // Port / IP-octet digits must neither be chosen nor cause rejection.
        AdbPairingCodeParser.Result portDigits = AdbPairingCodeParser.parse(List.of(
                "Pairing code", "482913", "037123", "192.168.1.42:37123"));
        check("parser: zero-padded port digits excluded, real code kept",
                portDigits != null && portDigits.code.equals("482913")
                        && portDigits.port == 37123);
        AdbPairingCodeParser.Result octetDigits = AdbPairingCodeParser.parse(List.of(
                "Pairing code", "192168", "482913", "192.168.1.42:37123"));
        check("parser: IP-octet composition excluded, real code kept",
                octetDigits != null && octetDigits.code.equals("482913"));

        // Time-like candidates are excluded.
        check("parser: time-like text alone rejected",
                AdbPairingCodeParser.parse(List.of(
                        "Pairing code", "12:34:56")) == null);
        AdbPairingCodeParser.Result withClock = AdbPairingCodeParser.parse(List.of(
                "Pairing code", "12:34:56", "482913"));
        check("parser: clock does not make real code ambiguous",
                withClock != null && withClock.code.equals("482913"));

        // Re-pair screen: already-paired device, pairing again.
        AdbPairingCodeParser.Result repair = AdbPairingCodeParser.parse(List.of(
                "الاقتران",
                "جهاز مقترن مسبقاً — إعادة الإقران",
                "كود الإقران الجديد",
                "918273",
                "192.168.1.42:37123"));
        check("parser: re-pair context screen code + endpoint",
                repair != null && repair.code.equals("918273")
                        && repair.host.equals("192.168.1.42") && repair.port == 37123);

        // Strong-phrase text wins over an unrelated candidate; weighted
        // texts can break an otherwise equal tie.
        AdbPairingCodeParser.Result strongWins = AdbPairingCodeParser.parse(List.of(
                "Pairing code: 482913", "731205"));
        check("parser: strong-keyword candidate preferred",
                strongWins != null && strongWins.code.equals("482913"));
        AdbPairingCodeParser.Result weighted = AdbPairingCodeParser.parseWeighted(List.of(
                new AdbPairingCodeParser.WeightedText("Pairing code", 0),
                new AdbPairingCodeParser.WeightedText("482913", 2),
                new AdbPairingCodeParser.WeightedText("731205", 0)));
        check("parser: weighted text breaks tie",
                weighted != null && weighted.code.equals("482913"));

        // --- Permanent MCP config helper (Step 4 card) ---
        String serverBase = "https://phone-bridge-1049224351255.europe-west3.run.app";
        check("mcp config: dashboard url unchanged",
                McpConfigHelper.dashboardUrl(serverBase).equals(serverBase));
        check("mcp config: mcp url appends /mcp",
                McpConfigHelper.mcpUrl(serverBase).equals(serverBase + "/mcp"));
        check("mcp config: trailing slashes normalized",
                McpConfigHelper.mcpUrl(serverBase + "///").equals(serverBase + "/mcp")
                        && McpConfigHelper.dashboardUrl("  " + serverBase + "/  ")
                                .equals(serverBase));
        check("mcp config: existing /mcp not duplicated",
                McpConfigHelper.mcpUrl(serverBase + "/mcp/").equals(serverBase + "/mcp"));

        String withKey = McpConfigHelper.buildMcpConfigJson(serverBase, "pb_secret123");
        check("mcp config: real key embedded",
                withKey.contains("\"serverUrl\": \"" + serverBase + "/mcp\"")
                        && withKey.contains("\"Authorization\": \"Bearer pb_secret123\"")
                        && McpConfigHelper.hasRealKey("pb_secret123"));

        String placeholder = McpConfigHelper.buildMcpConfigJson(serverBase + "/", "  ");
        check("mcp config: blank key falls back to placeholder",
                placeholder.contains("\"Authorization\": \"Bearer pb_YOUR_KEY\"")
                        && !McpConfigHelper.hasRealKey("")
                        && !McpConfigHelper.hasRealKey("pb_YOUR_KEY"));

        String escaped = McpConfigHelper.buildMcpConfigJson(
                serverBase, "pb_a\"b\\c\nd");
        check("mcp config: quotes/backslash/newline in key escaped",
                escaped.contains("Bearer pb_a\\\"b\\\\c\\nd")
                        && !escaped.contains("pb_a\"b"));

        System.out.println("ALL " + passed + " OFFLINE TESTS PASSED");
    }
}
