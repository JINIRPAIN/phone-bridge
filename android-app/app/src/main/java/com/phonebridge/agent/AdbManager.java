package com.phonebridge.agent;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.provider.Settings;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/**
 * Orchestrates embedded ADB Wireless: NSD discovery of the pairing/connect
 * services, notification inline-reply pairing, persistent paired state and
 * shell execution through AdbClient. Singleton; all blocking work runs on a
 * background executor.
 */
public final class AdbManager {

    public static final String SERVICE_PAIRING = "_adb-tls-pairing._tcp";
    public static final String SERVICE_CONNECT = "_adb-tls-connect._tcp";

    static final String CHANNEL_ID = "adb_pairing";
    static final int NOTIF_ID = 4103;
    static final String REMOTE_INPUT_KEY = "adb_pairing_code";

    private static AdbManager instance;

    private final Context appContext;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Object lock = new Object();

    private volatile AdbIdentity identity;
    private boolean pairingDiscoveryStarted;
    private boolean connectDiscoveryStarted;
    private boolean resolveInFlight;
    private final List<NsdServiceInfo> pendingResolves = new ArrayList<>();

    private volatile Endpoint pairingEndpoint;
    private volatile Endpoint connectEndpoint;
    private volatile boolean pairingInProgress;
    private volatile boolean lastProbeConnected;
    private volatile long lastProbeAt;
    private volatile String lastError = "";
    private volatile String deviceGuid = "";

    static final class Endpoint {
        final String host;
        final int port;
        final String serviceName;
        final long seenAt;
        Endpoint(String host, int port, String serviceName) {
            this.host = host;
            this.port = port;
            this.serviceName = serviceName;
            this.seenAt = System.currentTimeMillis();
        }
    }

    public interface Callback {
        void onResult(boolean ok, String message);
    }

    private AdbManager(Context context) {
        this.appContext = context.getApplicationContext();
        SharedPreferences prefs = prefs();
        deviceGuid = prefs.getString("adbDeviceGuid", "");
        int savedConnectPort = prefs.getInt("adbConnectPort", 0);
        if (savedConnectPort > 0) {
            connectEndpoint = new Endpoint(
                    prefs.getString("adbConnectHost", "127.0.0.1"),
                    savedConnectPort, "saved");
        }
    }

    public static synchronized AdbManager get(Context context) {
        if (instance == null) instance = new AdbManager(context);
        return instance;
    }

    private SharedPreferences prefs() {
        return appContext.getSharedPreferences(
                BridgeForegroundService.PREFS_NAME, Context.MODE_PRIVATE);
    }

    public boolean isPaired() {
        return prefs().getBoolean("adbPaired", false);
    }

    public boolean isPairingInProgress() {
        return pairingInProgress;
    }

    public String getLastError() {
        return lastError;
    }

    public synchronized AdbIdentity identity() throws Exception {
        if (identity == null) identity = AdbIdentity.loadOrCreate(appContext);
        return identity;
    }

    // ---- NSD discovery ----

    public void startDiscoveryIfPaired() {
        if (isPaired()) startConnectDiscovery();
    }

    public void startPairingDiscovery() {
        synchronized (lock) {
            if (pairingDiscoveryStarted) return;
            pairingDiscoveryStarted = true;
        }
        discover(SERVICE_PAIRING, true);
    }

    public void startConnectDiscovery() {
        synchronized (lock) {
            if (connectDiscoveryStarted) return;
            connectDiscoveryStarted = true;
        }
        discover(SERVICE_CONNECT, false);
    }

    private void discover(String serviceType, boolean isPairing) {
        try {
            NsdManager nsd = (NsdManager) appContext.getSystemService(Context.NSD_SERVICE);
            if (nsd == null) return;
            nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD,
                    new NsdManager.DiscoveryListener() {
                        @Override public void onDiscoveryStarted(String type) {}
                        @Override public void onDiscoveryStopped(String type) {
                            synchronized (lock) {
                                if (isPairing) pairingDiscoveryStarted = false;
                                else connectDiscoveryStarted = false;
                            }
                        }
                        @Override public void onStartDiscoveryFailed(String type, int error) {
                            synchronized (lock) {
                                if (isPairing) pairingDiscoveryStarted = false;
                                else connectDiscoveryStarted = false;
                            }
                            lastError = "فشل بدء اكتشاف mDNS (" + type + ", " + error + ")";
                        }
                        @Override public void onStopDiscoveryFailed(String type, int error) {}
                        @Override public void onServiceFound(NsdServiceInfo info) {
                            queueResolve(info, isPairing);
                        }
                        @Override public void onServiceLost(NsdServiceInfo info) {
                            Endpoint current = isPairing ? pairingEndpoint : connectEndpoint;
                            if (current != null
                                    && current.serviceName.equals(info.getServiceName())) {
                                if (isPairing) pairingEndpoint = null;
                                else {
                                    connectEndpoint = null;
                                    lastProbeConnected = false;
                                }
                                broadcastState();
                            }
                        }
                    });
        } catch (Exception e) {
            synchronized (lock) {
                if (isPairing) pairingDiscoveryStarted = false;
                else connectDiscoveryStarted = false;
            }
            lastError = "تعذر بدء اكتشاف mDNS: " + e.getMessage();
        }
    }

    private void queueResolve(NsdServiceInfo info, boolean isPairing) {
        synchronized (lock) {
            // Tag pairing vs connect via service type check at resolve time.
            pendingResolves.add(info);
            if (resolveInFlight) return;
            resolveInFlight = true;
        }
        resolveNext();
    }

    private void resolveNext() {
        final NsdServiceInfo info;
        synchronized (lock) {
            if (pendingResolves.isEmpty()) {
                resolveInFlight = false;
                return;
            }
            info = pendingResolves.remove(0);
        }
        try {
            NsdManager nsd = (NsdManager) appContext.getSystemService(Context.NSD_SERVICE);
            nsd.resolveService(info, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo serviceInfo, int error) {
                    resolveNext();
                }
                @Override public void onServiceResolved(NsdServiceInfo resolved) {
                    try {
                        handleResolved(resolved);
                    } finally {
                        resolveNext();
                    }
                }
            });
        } catch (Exception e) {
            resolveNext();
        }
    }

    private void handleResolved(NsdServiceInfo resolved) {
        String type = resolved.getServiceType() == null ? "" : resolved.getServiceType();
        boolean isPairing = type.contains("adb-tls-pairing");
        boolean isConnect = type.contains("adb-tls-connect");
        if (!isPairing && !isConnect) return;
        InetAddress host = resolved.getHost();
        int port = resolved.getPort();
        if (host == null || port <= 0) return;
        String hostAddress = host.getHostAddress();
        if (!isOwnAddress(hostAddress)) {
            // Another device on the LAN advertising wireless debugging.
            return;
        }
        Endpoint endpoint = new Endpoint(hostAddress, port, resolved.getServiceName());
        if (isPairing) {
            pairingEndpoint = endpoint;
        } else {
            Endpoint previous = connectEndpoint;
            connectEndpoint = endpoint;
            prefs().edit()
                    .putString("adbConnectHost", hostAddress)
                    .putInt("adbConnectPort", port)
                    .apply();
            if (previous == null || previous.port != port) {
                // Port changed / service reappeared: verify reachability.
                executor.execute(() -> probeQuietly());
            }
        }
        broadcastState();
    }

    private boolean isOwnAddress(String hostAddress) {
        if (hostAddress == null) return false;
        if (hostAddress.startsWith("127.") || "::1".equals(hostAddress)) return true;
        try {
            Enumeration<NetworkInterface> interfaces =
                    NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                Enumeration<InetAddress> addresses =
                        interfaces.nextElement().getInetAddresses();
                while (addresses.hasMoreElements()) {
                    if (hostAddress.equals(addresses.nextElement().getHostAddress())) {
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private Endpoint waitForEndpoint(boolean pairing, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Endpoint endpoint = pairing ? pairingEndpoint : connectEndpoint;
            if (endpoint != null) return endpoint;
            try { Thread.sleep(250); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return pairing ? pairingEndpoint : connectEndpoint;
    }

    /** Candidate hosts to try: loopback first, then the discovered address. */
    private static List<String> candidateHosts(Endpoint endpoint) {
        List<String> hosts = new ArrayList<>();
        hosts.add("127.0.0.1");
        if (endpoint != null && endpoint.host != null
                && !hosts.contains(endpoint.host)) {
            hosts.add(endpoint.host);
        }
        return hosts;
    }

    // ---- Pairing flow ----

    /**
     * Posts the inline-reply notification, starts pairing discovery and opens
     * wireless-debugging / developer settings. Call from the UI thread.
     */
    public void startPairingFlow(Context uiContext) {
        startPairingDiscovery();
        startConnectDiscovery();
        executor.execute(() -> {
            try { identity(); } catch (Exception ignored) {}
        });
        postPairingNotification(
                "اقتران ADB اللاسلكي",
                "افتح: خيارات المطور ← تصحيح Wi-Fi ← إقران الجهاز برمز الإقران، "
                        + "ثم اسحب الإشعارات واكتب الرمز المكون من 6 أرقام هنا دون مغادرة الشاشة.",
                true, false);
        openWirelessDebuggingSettings(uiContext);
    }

    private void openWirelessDebuggingSettings(Context context) {
        String[] actions = {
                "android.settings.WIRELESS_DEBUGGING_SETTINGS",
                Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
                Settings.ACTION_SETTINGS,
        };
        for (String action : actions) {
            try {
                Intent intent = new Intent(action);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(intent);
                return;
            } catch (Exception ignored) {}
        }
        // Component fallback used by AOSP Settings.
        try {
            Intent intent = new Intent();
            intent.setClassName("com.android.settings",
                    "com.android.settings.Settings$AdbWirelessDebuggingActivity");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Exception ignored) {}
    }

    public void pairWithCodeAsync(String code, int manualPort, Callback callback) {
        executor.execute(() -> {
            String message;
            boolean ok;
            try {
                message = pairWithCode(code, manualPort);
                ok = true;
            } catch (Exception e) {
                ok = false;
                message = e.getMessage() != null ? e.getMessage() : e.toString();
                lastError = message;
            }
            if (ok) {
                postPairingNotification("تم اقتران ADB بنجاح ✓", message, false, true);
            } else {
                postPairingNotification("فشل اقتران ADB",
                        message + " — افتح شاشة رمز الإقران من جديد واكتب الرمز الجديد هنا.",
                        true, false);
            }
            broadcastState();
            if (callback != null) callback.onResult(ok, message);
        });
    }

    /** Blocking pairing; call off the UI thread. Returns a success message. */
    public String pairWithCode(String code, int manualPort) throws Exception {
        String trimmed = code == null ? "" : code.replaceAll("\\D", "");
        if (trimmed.length() != 6) {
            throw new IllegalArgumentException("رمز الاقتران يجب أن يكون 6 أرقام");
        }
        if (pairingInProgress) {
            throw new IllegalStateException("هناك محاولة اقتران جارية بالفعل");
        }
        pairingInProgress = true;
        try {
            startPairingDiscovery();
            startConnectDiscovery();
            AdbIdentity id = identity();
            List<Endpoint> attempts = new ArrayList<>();
            if (manualPort > 0) {
                attempts.add(new Endpoint("127.0.0.1", manualPort, "manual"));
            } else {
                Endpoint endpoint = waitForEndpoint(true, 25000);
                if (endpoint == null) {
                    throw new IllegalStateException(
                            "لم يتم اكتشاف خدمة الاقتران (_adb-tls-pairing) — تأكد أن "
                                    + "تصحيح Wi-Fi مفعّل وأن شاشة «إقران الجهاز برمز الإقران» مفتوحة");
                }
                attempts.add(endpoint);
            }
            Exception lastFailure = null;
            for (Endpoint endpoint : attempts) {
                for (String host : candidateHosts(endpoint)) {
                    try {
                        String guid = AdbPairingClient.pair(
                                host, endpoint.port, trimmed, id, 15000);
                        deviceGuid = guid;
                        prefs().edit()
                                .putBoolean("adbPaired", true)
                                .putString("adbDeviceGuid", guid)
                                .putLong("adbPairedAt", System.currentTimeMillis())
                                .apply();
                        lastError = "";
                        startConnectDiscovery();
                        // Give the connect service a moment to appear, then probe.
                        waitForEndpoint(false, 8000);
                        probeQuietly();
                        return "تم الاقتران مع adbd بنجاح"
                                + (guid.isEmpty() ? "" : " (guid=" + guid + ")")
                                + (lastProbeConnected
                                        ? " — اتصال ADB Shell جاهز الآن."
                                        : " — فعّل تصحيح Wi-Fi ليظهر منفذ الاتصال.");
                    } catch (Exception e) {
                        lastFailure = e;
                    }
                }
            }
            throw lastFailure != null ? lastFailure
                    : new IllegalStateException("فشل الاقتران لسبب غير معروف");
        } finally {
            pairingInProgress = false;
        }
    }

    // ---- Shell / status ----

    public JSONObject shell(JSONObject params) throws Exception {
        String command = params.optString("command", "").trim();
        if (command.isEmpty()) {
            throw new IllegalArgumentException("يرجى تمرير command لتنفيذه عبر ADB shell");
        }
        if (!isPaired()) {
            throw new IllegalStateException(
                    "ADB غير مقترن بعد — افتح تطبيق جسر الهاتف وابدأ اقتران ADB اللاسلكي من الإشعار");
        }
        int timeoutMs = params.optInt("timeoutMs", 30000);
        timeoutMs = Math.max(1000, Math.min(timeoutMs, 120000));
        boolean binary = params.optBoolean("binary", false);
        byte[] stdin = null;
        if (params.has("stdin") && !params.isNull("stdin")) {
            stdin = params.optString("stdin", "").getBytes(StandardCharsets.UTF_8);
        }

        startConnectDiscovery();
        Endpoint endpoint = waitForEndpoint(false, 8000);
        if (endpoint == null) {
            throw new IllegalStateException(
                    "لم يتم اكتشاف منفذ اتصال ADB (_adb-tls-connect) — تأكد أن تصحيح "
                            + "Wi-Fi مفعّل ومتصل بشبكة Wi-Fi");
        }
        AdbClient client = new AdbClient(identity());
        Exception lastFailure = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            for (String host : candidateHosts(endpoint)) {
                try {
                    AdbClient.ShellResult r = client.shell(
                            host, endpoint.port, command, stdin, timeoutMs, 256 * 1024);
                    lastProbeConnected = true;
                    lastProbeAt = System.currentTimeMillis();
                    lastError = "";
                    return shellResultJson(r, binary, endpoint);
                } catch (Exception e) {
                    lastFailure = e;
                }
            }
            // Endpoint may be stale (port rotated): wait for rediscovery once.
            Endpoint refreshed = waitForEndpoint(false, 3000);
            if (refreshed != null && refreshed.port != endpoint.port) {
                endpoint = refreshed;
            } else {
                break;
            }
        }
        lastProbeConnected = false;
        lastError = lastFailure != null ? String.valueOf(lastFailure.getMessage()) : "";
        throw new IllegalStateException("تعذر تنفيذ أمر ADB shell: " + lastError
                + " (تأكد أن تصحيح Wi-Fi مفعّل وأن الاقتران ما زال صالحاً)");
    }

    private JSONObject shellResultJson(AdbClient.ShellResult r, boolean binary,
                                       Endpoint endpoint) throws Exception {
        JSONObject out = new JSONObject();
        if (binary) {
            out.put("encoding", "base64");
            out.put("stdout", Base64.getEncoder().encodeToString(r.stdout));
            out.put("stderr", Base64.getEncoder().encodeToString(r.stderr));
            out.put("output", Base64.getEncoder().encodeToString(r.stdout));
        } else {
            String stdout = new String(r.stdout, StandardCharsets.UTF_8);
            String stderr = new String(r.stderr, StandardCharsets.UTF_8);
            out.put("encoding", "utf8");
            out.put("stdout", stdout);
            out.put("stderr", stderr);
            out.put("output", stderr.isEmpty() ? stdout : stdout + stderr);
        }
        out.put("exitCode", r.exitCode == null ? JSONObject.NULL : r.exitCode);
        out.put("truncated", r.truncated);
        out.put("timedOut", r.timedOut);
        out.put("durationMs", r.durationMs);
        out.put("adbConnected", true);
        out.put("adbConnectPort", endpoint.port);
        return out;
    }

    /** Live status probe (blocking, short). */
    public JSONObject statusJson(boolean probe) throws Exception {
        if (probe && isPaired()) {
            startConnectDiscovery();
            waitForEndpoint(false, 5000);
            probeQuietly();
        }
        return cachedStatusJson();
    }

    public JSONObject cachedStatusJson() throws Exception {
        JSONObject out = new JSONObject();
        Endpoint connect = connectEndpoint;
        Endpoint pairing = pairingEndpoint;
        out.put("adbPaired", isPaired());
        out.put("adbConnected", lastProbeConnected && connect != null);
        out.put("adbPairingInProgress", pairingInProgress);
        out.put("adbConnectPort", connect != null ? connect.port : 0);
        out.put("adbPairingPort", pairing != null ? pairing.port : 0);
        out.put("adbHost", connect != null ? connect.host : "");
        out.put("adbDeviceGuid", deviceGuid);
        out.put("adbLastError", lastError);
        out.put("adbLastProbeAt", lastProbeAt);
        // Do not create the identity here: cachedStatusJson() is called from
        // the UI thread, and RSA key generation must stay off it.
        AdbIdentity loaded = identity;
        out.put("adbKeyFingerprint", loaded != null ? loaded.fingerprint() : "");
        return out;
    }

    private void probeQuietly() {
        Endpoint endpoint = connectEndpoint;
        if (endpoint == null || !isPaired()) {
            lastProbeConnected = false;
            return;
        }
        try {
            AdbClient client = new AdbClient(identity());
            Exception lastFailure = null;
            for (String host : candidateHosts(endpoint)) {
                try {
                    client.probe(host, endpoint.port, 6000);
                    lastProbeConnected = true;
                    lastProbeAt = System.currentTimeMillis();
                    lastError = "";
                    broadcastState();
                    return;
                } catch (Exception e) {
                    lastFailure = e;
                }
            }
            lastProbeConnected = false;
            lastProbeAt = System.currentTimeMillis();
            if (lastFailure != null) {
                lastError = String.valueOf(lastFailure.getMessage());
            }
        } catch (Exception e) {
            lastProbeConnected = false;
            lastError = String.valueOf(e.getMessage());
        }
        broadcastState();
    }

    public void probeAsync(Callback callback) {
        executor.execute(() -> {
            startConnectDiscovery();
            waitForEndpoint(false, 5000);
            probeQuietly();
            if (callback != null) {
                callback.onResult(lastProbeConnected,
                        lastProbeConnected ? "متصل بـ adbd" : lastError);
            }
        });
    }

    // ---- Notification ----

    public void postPairingNotification(String title, String text,
                                        boolean withRemoteInput, boolean autoCancel) {
        try {
            NotificationManager nm = (NotificationManager)
                    appContext.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID, "اقتران ADB اللاسلكي",
                        NotificationManager.IMPORTANCE_HIGH);
                channel.setDescription(
                        "إدخال رمز اقتران تصحيح Wi-Fi دون مغادرة شاشة الإعدادات");
                nm.createNotificationChannel(channel);
            }
            Intent openIntent = new Intent(appContext, MainActivity.class);
            PendingIntent contentPi = PendingIntent.getActivity(appContext, 10,
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder builder = new Notification.Builder(appContext, CHANNEL_ID)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .setContentIntent(contentPi)
                    .setOngoing(withRemoteInput)
                    .setAutoCancel(autoCancel);
            if (withRemoteInput) {
                RemoteInput remoteInput = new RemoteInput.Builder(REMOTE_INPUT_KEY)
                        .setLabel("رمز الاقتران (6 أرقام)")
                        .build();
                Intent replyIntent = new Intent(appContext, AdbPairingReceiver.class);
                replyIntent.setAction(AdbPairingReceiver.ACTION_PAIRING_REPLY);
                PendingIntent replyPi = PendingIntent.getBroadcast(appContext, 11,
                        replyIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
                Notification.Action action = new Notification.Action.Builder(
                        null, "اقتران الآن", replyPi)
                        .addRemoteInput(remoteInput)
                        .build();
                builder.addAction(action);
            }
            nm.notify(NOTIF_ID, builder.build());
        } catch (Exception ignored) {}
    }

    private void broadcastState() {
        try {
            Intent bcast = new Intent(BridgeForegroundService.ACTION_STATE_CHANGED);
            bcast.setPackage(appContext.getPackageName());
            appContext.sendBroadcast(bcast);
        } catch (Exception ignored) {}
    }

    /** Own interface addresses, for tests/diagnostics. */
    static Set<String> ownAddresses() {
        Set<String> out = new HashSet<>();
        try {
            Enumeration<NetworkInterface> interfaces =
                    NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                Enumeration<InetAddress> addresses =
                        interfaces.nextElement().getInetAddresses();
                while (addresses.hasMoreElements()) {
                    out.add(addresses.nextElement().getHostAddress());
                }
            }
        } catch (Exception ignored) {}
        return out;
    }
}
