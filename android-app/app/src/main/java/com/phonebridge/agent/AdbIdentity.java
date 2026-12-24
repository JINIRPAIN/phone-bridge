package com.phonebridge.agent;

import android.content.Context;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

/**
 * Persistent ADB identity: RSA-2048 keypair + self-signed certificate stored
 * in app-private storage. The private key is wrapped with an Android
 * Keystore AES-GCM key when available. Also builds the TLS 1.3 client
 * context and exports TLS keying material for pairing.
 */
public final class AdbIdentity {

    private static final String PRIVATE_KEY_FILE = "adb_private_key.bin";
    private static final String PUBLIC_KEY_FILE = "adb_public_key.der";
    private static final String CERT_FILE = "adb_cert.der";
    private static final String WRAP_ALIAS = "phonebridge_adb_wrap";

    private final KeyPair keyPair;
    private final X509Certificate certificate;
    private final String adbPublicKeyBase64;
    private SSLContext sslContext;

    private AdbIdentity(KeyPair keyPair, X509Certificate certificate) {
        this.keyPair = keyPair;
        this.certificate = certificate;
        this.adbPublicKeyBase64 =
                AdbCrypto.androidPubkeyBase64((RSAPublicKey) keyPair.getPublic());
    }

    public static synchronized AdbIdentity loadOrCreate(Context context) throws Exception {
        File dir = context.getFilesDir();
        File privFile = new File(dir, PRIVATE_KEY_FILE);
        File pubFile = new File(dir, PUBLIC_KEY_FILE);
        File certFile = new File(dir, CERT_FILE);
        if (privFile.exists() && pubFile.exists() && certFile.exists()) {
            try {
                byte[] pkcs8 = unwrapPrivateKey(readFile(privFile));
                KeyFactory kf = KeyFactory.getInstance("RSA");
                PrivateKey privateKey =
                        kf.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
                java.security.PublicKey publicKey = kf.generatePublic(
                        new X509EncodedKeySpec(readFile(pubFile)));
                CertificateFactory cf = CertificateFactory.getInstance("X.509");
                X509Certificate cert = (X509Certificate) cf.generateCertificate(
                        new ByteArrayInputStream(readFile(certFile)));
                return new AdbIdentity(new KeyPair(publicKey, privateKey), cert);
            } catch (Exception e) {
                // Corrupt / unwrappable identity: regenerate. The phone will
                // need to pair again because adbd trusts the old key.
                privFile.delete();
                pubFile.delete();
                certFile.delete();
            }
        }
        KeyPair keyPair = AdbCrypto.generateRsaKeyPair();
        byte[] certDer = AdbCrypto.selfSignedCertificateDer(keyPair, "PhoneBridge");
        writeFile(privFile, wrapPrivateKey(keyPair.getPrivate().getEncoded()));
        writeFile(pubFile, keyPair.getPublic().getEncoded());
        writeFile(certFile, certDer);
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate cert = (X509Certificate) cf.generateCertificate(
                new ByteArrayInputStream(certDer));
        return new AdbIdentity(keyPair, cert);
    }

    /** ADB public key string as sent in PeerInfo / stored in adb_keys. */
    public String adbPublicKeyString() {
        return adbPublicKeyBase64 + " phonebridge@android";
    }

    public String fingerprint() {
        try {
            return AdbCrypto.sha256Hex(
                    adbPublicKeyBase64.getBytes(StandardCharsets.UTF_8)).substring(0, 32);
        } catch (Exception e) {
            return "";
        }
    }

    public synchronized SSLContext sslContext() throws Exception {
        if (sslContext != null) return sslContext;
        KeyManager keyManager = new X509ExtendedKeyManager() {
            @Override public String[] getClientAliases(String keyType, java.security.Principal[] issuers) {
                return new String[]{"phonebridge"};
            }
            @Override public String chooseClientAlias(String[] keyType, java.security.Principal[] issuers, Socket socket) {
                return "phonebridge";
            }
            @Override public String[] getServerAliases(String keyType, java.security.Principal[] issuers) {
                return null;
            }
            @Override public String chooseServerAlias(String keyType, java.security.Principal[] issuers, Socket socket) {
                return null;
            }
            @Override public X509Certificate[] getCertificateChain(String alias) {
                return new X509Certificate[]{certificate};
            }
            @Override public PrivateKey getPrivateKey(String alias) {
                return keyPair.getPrivate();
            }
        };
        // adbd presents a self-signed cert; trust comes from SPAKE2 pairing
        // (pairing) and from adbd verifying *our* key (connect). This matches
        // host adb behaviour for wireless debugging.
        TrustManager trustManager = new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
            @Override public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(new KeyManager[]{keyManager}, new TrustManager[]{trustManager}, null);
        sslContext = ctx;
        return ctx;
    }

    public SSLSocket wrapTls(Socket plain, String host, int port) throws Exception {
        SSLSocket socket = (SSLSocket) sslContext().getSocketFactory()
                .createSocket(plain, host, port, true);
        socket.setUseClientMode(true);
        socket.setEnabledProtocols(new String[]{"TLSv1.3"});
        return socket;
    }

    /**
     * Exports 64 bytes of TLS keying material with label "adb-label\0"
     * (AOSP tls_connection.cpp passes sizeof(label), including the NUL) and
     * no context, exactly as pairing_connection.cpp does.
     *
     * Public API android.net.ssl.SSLSockets.exportKeyingMaterial exists on
     * API 31+; on API 30 we fall back to Conscrypt internals via reflection.
     */
    public static byte[] exportPairingKeyMaterial(SSLSocket socket) throws Exception {
        String label = "adb-label\u0000";
        Exception lastError = null;
        // 1) Public API (API 31+), via reflection to avoid linkage issues on 30.
        try {
            Class<?> cls = Class.forName("android.net.ssl.SSLSockets");
            Method m = cls.getMethod("exportKeyingMaterial",
                    SSLSocket.class, String.class, byte[].class, int.class);
            byte[] result = (byte[]) m.invoke(null, socket, label, null, 64);
            if (result != null && result.length == 64) return result;
            lastError = new IllegalStateException("SSLSockets exporter returned null/short");
        } catch (Exception e) {
            lastError = unwrap(e);
        }
        // 2) Platform Conscrypt internals (API 30 fallback, may be blocked).
        for (String className : new String[]{
                "com.android.org.conscrypt.Conscrypt", "org.conscrypt.Conscrypt"}) {
            try {
                Class<?> cls = Class.forName(className);
                Method m = cls.getMethod("exportKeyingMaterial",
                        SSLSocket.class, String.class, byte[].class, int.class);
                byte[] result = (byte[]) m.invoke(null, socket, label, null, 64);
                if (result != null && result.length == 64) return result;
            } catch (Exception e) {
                lastError = unwrap(e);
            }
        }
        throw new IllegalStateException(
                "تعذر تصدير مادة مفاتيح TLS للاقتران (يلزم Android 12+ عادةً): "
                        + (lastError != null ? lastError.toString() : "unknown")
                        + " [sdk=" + Build.VERSION.SDK_INT + "]");
    }

    private static Exception unwrap(Exception e) {
        if (e instanceof java.lang.reflect.InvocationTargetException
                && ((java.lang.reflect.InvocationTargetException) e).getTargetException()
                        instanceof Exception) {
            return (Exception) ((java.lang.reflect.InvocationTargetException) e)
                    .getTargetException();
        }
        return e;
    }

    // ---- private-key wrapping with Android Keystore ----

    private static byte[] wrapPrivateKey(byte[] pkcs8) {
        try {
            SecretKey wrapKey = getOrCreateWrapKey();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, wrapKey);
            byte[] iv = cipher.getIV();
            byte[] ct = cipher.doFinal(pkcs8);
            byte[] out = new byte[1 + iv.length + ct.length];
            out[0] = 1; // wrapped format v1
            System.arraycopy(iv, 0, out, 1, iv.length);
            System.arraycopy(ct, 0, out, 1 + iv.length, ct.length);
            return out;
        } catch (Exception e) {
            // Fallback: app-private storage only (format v0).
            byte[] out = new byte[1 + pkcs8.length];
            out[0] = 0;
            System.arraycopy(pkcs8, 0, out, 1, pkcs8.length);
            return out;
        }
    }

    private static byte[] unwrapPrivateKey(byte[] stored) throws Exception {
        if (stored.length < 2) throw new IllegalStateException("identity file too short");
        if (stored[0] == 0) {
            byte[] out = new byte[stored.length - 1];
            System.arraycopy(stored, 1, out, 0, out.length);
            return out;
        }
        if (stored[0] == 1) {
            byte[] iv = new byte[12];
            System.arraycopy(stored, 1, iv, 0, 12);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateWrapKey(), new GCMParameterSpec(128, iv));
            return cipher.doFinal(stored, 13, stored.length - 13);
        }
        throw new IllegalStateException("unknown identity format " + stored[0]);
    }

    private static SecretKey getOrCreateWrapKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(WRAP_ALIAS)) {
            return ((KeyStore.SecretKeyEntry) ks.getEntry(WRAP_ALIAS, null)).getSecretKey();
        }
        KeyGenerator gen = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(WRAP_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }

    private static byte[] readFile(File file) throws Exception {
        try (FileInputStream in = new FileInputStream(file)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int read;
            while ((read = in.read(buf)) >= 0) out.write(buf, 0, read);
            return out.toByteArray();
        }
    }

    private static void writeFile(File file, byte[] data) throws Exception {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
        }
    }
}
