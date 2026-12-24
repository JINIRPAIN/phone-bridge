package com.phonebridge.agent;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import java.net.URLEncoder;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

public class BridgeForegroundService extends Service {
    public static final String PREFS_NAME = "phone_bridge_prefs";
    public static final String ACTION_START = "com.phonebridge.agent.START";
    public static final String ACTION_STOP = "com.phonebridge.agent.STOP";
    public static final String ACTION_STATE_CHANGED = "com.phonebridge.agent.STATE_CHANGED";

    private static final String CHANNEL_ID = "phone_bridge_channel";
    private static final int NOTIF_ID = 4102;

    private static volatile String connectionState = "disconnected";
    private static volatile String lastActivitySummary = "في انتظار الأوامر";
    private static volatile int commandCount = 0;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService commandExecutor = Executors.newCachedThreadPool();

    private volatile boolean shouldRun = false;
    private volatile WsClient wsClient;
    private int reconnectAttempt = 0;

    private final Runnable reconnectRunnable = this::connectWebSocket;

    public static String getConnectionState() {
        return connectionState;
    }

    public static String getLastActivitySummary() {
        return lastActivitySummary;
    }

    public static int getCommandCount() {
        return commandCount;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            shouldRun = false;
            mainHandler.removeCallbacks(reconnectRunnable);
            if (wsClient != null) {
                wsClient.close();
                wsClient = null;
            }
            updateState("disconnected", "تم إيقاف الجسر يدوياً");
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        Notification notif = buildNotification("جاري الاتصال بالجسر السحابي...");
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, notif);
        }

        shouldRun = true;
        try {
            AdbManager.get(this).startDiscoveryIfPaired();
        } catch (Exception ignored) {
        }
        if (wsClient == null || !wsClient.isOpen()) {
            connectWebSocket();
        }
        return START_STICKY;
    }

    private void connectWebSocket() {
        mainHandler.removeCallbacks(reconnectRunnable);
        if (!shouldRun) return;

        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String serverUrl = prefs.getString("serverUrl", "").trim();
        String deviceId = prefs.getString("deviceId", "").trim();
        String deviceSecret = prefs.getString("deviceSecret", "").trim();

        if (serverUrl.isEmpty() || deviceId.isEmpty() || deviceSecret.isEmpty()) {
            updateState("unpaired", "الجهاز غير مربوط بعد");
            return;
        }

        if (wsClient != null) {
            wsClient.close();
        }

        updateState("connecting", "جاري الاتصال بالخدمة السحابية...");
        try {
            String wsBase = serverUrl;
            if (wsBase.startsWith("https://")) {
                wsBase = "wss://" + wsBase.substring("https://".length());
            } else if (wsBase.startsWith("http://")) {
                wsBase = "ws://" + wsBase.substring("http://".length());
            }
            while (wsBase.endsWith("/")) {
                wsBase = wsBase.substring(0, wsBase.length() - 1);
            }

            String wsUrl = wsBase + "/ws/device?deviceId="
                    + URLEncoder.encode(deviceId, "UTF-8")
                    + "&secret=" + URLEncoder.encode(deviceSecret, "UTF-8");

            wsClient = new WsClient(wsUrl, new WsClient.Listener() {
                @Override
                public void onOpen() {
                    reconnectAttempt = 0;
                    updateState("connected", "متصل ونشط تلقائياً");
                    sendStatusHello();
                }

                @Override
                public void onMessage(String text) {
                    commandExecutor.execute(() -> handleIncomingMessage(text));
                }

                @Override
                public void onClose(int code, String reason) {
                    if (code == 4001 || code == 4003) {
                        // Unpaired or revoked token
                        shouldRun = false;
                        updateState("auth_error", "انتهت صلاحية الربط — أعد إدخال رمز جديد");
                        return;
                    }
                    scheduleReconnect("انقطع الاتصال — ستتم إعادة المحاولة تلقائياً");
                }

                @Override
                public void onError(Exception e) {
                    scheduleReconnect("تعذر الوصول للخادم — إعادة المحاولة تلقائياً");
                }
            });
            wsClient.connectAsync();
        } catch (Exception e) {
            scheduleReconnect("خطأ في رابط الاتصال: " + e.getMessage());
        }
    }

    private void scheduleReconnect(String reason) {
        if (!shouldRun) return;
        reconnectAttempt++;
        long delayMs = Math.min(15000L, 2000L * Math.min(reconnectAttempt, 8));
        updateState("reconnecting", reason);
        mainHandler.postDelayed(reconnectRunnable, delayMs);
    }

    private void sendStatusHello() {
        commandExecutor.execute(() -> {
            try {
                JSONObject hello = new JSONObject();
                hello.put("type", "device_status");
                hello.put("info", collectDeviceInfo());
                WsClient client = wsClient;
                if (client != null && client.isOpen()) {
                    client.sendText(hello.toString());
                }
            } catch (Exception ignored) {
            }
        });
    }

    private void handleIncomingMessage(String raw) {
        String reqId = null;
        String action = "";
        try {
            JSONObject msg = new JSONObject(raw);
            if ("ping_status".equals(msg.optString("type"))) {
                sendStatusHello();
                return;
            }
            reqId = msg.optString("id", null);
            action = msg.optString("action", "");
            JSONObject params = msg.optJSONObject("params");
            if (params == null) {
                params = new JSONObject();
            }
            if (reqId == null || reqId.isEmpty()) {
                return;
            }

            commandCount++;
            updateState("connected", "تنفيذ أمر: " + action);

            JSONObject result = executeAction(action, params);

            JSONObject reply = new JSONObject();
            reply.put("type", "command_result");
            reply.put("id", reqId);
            reply.put("ok", true);
            reply.put("result", result);

            WsClient client = wsClient;
            if (client != null && client.isOpen()) {
                client.sendText(reply.toString());
            }
        } catch (Exception e) {
            if (reqId != null) {
                try {
                    JSONObject errReply = new JSONObject();
                    errReply.put("type", "command_result");
                    errReply.put("id", reqId);
                    errReply.put("ok", false);
                    errReply.put("error", e.getMessage() != null ? e.getMessage() : e.toString());
                    WsClient client = wsClient;
                    if (client != null && client.isOpen()) {
                        client.sendText(errReply.toString());
                    }
                } catch (Exception ignored) {
                }
            }
        }
    }

    private JSONObject executeAction(String action, JSONObject params) throws Exception {
        switch (action) {
            case "get_device_info":
                return collectDeviceInfo();

            case "take_screenshot": {
                BridgeAccessibilityService acc = ensureAccessibility();
                int maxW = params.optInt("maxWidth", 720);
                int quality = params.optInt("quality", 72);
                return acc.captureScreenshotSync(maxW, quality);
            }

            case "get_ui_tree": {
                BridgeAccessibilityService acc = ensureAccessibility();
                return acc.dumpUiTree();
            }

            case "tap": {
                BridgeAccessibilityService acc = ensureAccessibility();
                float x = (float) params.getDouble("x");
                float y = (float) params.getDouble("y");
                boolean ok = acc.performTapSync(x, y, 65);
                return new JSONObject().put("performed", ok).put("x", x).put("y", y);
            }

            case "long_press": {
                BridgeAccessibilityService acc = ensureAccessibility();
                float x = (float) params.getDouble("x");
                float y = (float) params.getDouble("y");
                long dur = params.optLong("durationMs", 700);
                boolean ok = acc.performTapSync(x, y, dur);
                return new JSONObject().put("performed", ok).put("x", x).put("y", y);
            }

            case "swipe": {
                BridgeAccessibilityService acc = ensureAccessibility();
                float x1 = (float) params.getDouble("x1");
                float y1 = (float) params.getDouble("y1");
                float x2 = (float) params.getDouble("x2");
                float y2 = (float) params.getDouble("y2");
                long dur = params.optLong("durationMs", 320);
                boolean ok = acc.performSwipeSync(x1, y1, x2, y2, dur);
                return new JSONObject().put("performed", ok);
            }

            case "global_action": {
                BridgeAccessibilityService acc = ensureAccessibility();
                String key = params.optString("key", "home");
                boolean ok = acc.performNamedGlobalAction(key);
                return new JSONObject().put("performed", ok).put("key", key);
            }

            case "input_text": {
                BridgeAccessibilityService acc = ensureAccessibility();
                String text = params.optString("text", "");
                boolean append = params.optBoolean("append", false);
                boolean ok = acc.inputText(text, append);
                if (!ok) {
                    throw new RuntimeException("لم يتم العثور على حقل إدخال نصي نشط على الشاشة (انقر على حقل النص أولاً)");
                }
                return new JSONObject().put("performed", true).put("length", text.length());
            }

            case "list_apps":
                return listLaunchableApps();

            case "open_app": {
                String pkg = params.optString("packageName", "").trim();
                if (pkg.isEmpty()) {
                    throw new IllegalArgumentException("يرجى تمرير packageName");
                }
                Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
                if (launch == null) {
                    throw new RuntimeException("التطبيق غير مثبت أو لا يملك واجهة تشغيل: " + pkg);
                }
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(launch);
                return new JSONObject().put("opened", true).put("packageName", pkg);
            }

            case "list_files":
                return FileBridge.listFiles(params.optString("path", "/"));

            case "read_file":
                return FileBridge.readFile(
                        params.optString("path", ""),
                        params.optString("encoding", "utf8")
                );

            case "write_file":
                return FileBridge.writeFile(
                        params.optString("path", ""),
                        params.optString("content", ""),
                        params.optString("encoding", "utf8"),
                        params.optBoolean("append", false)
                );

            case "mkdir":
                return FileBridge.makeDirectory(params.optString("path", ""));

            case "delete_file":
                return FileBridge.deleteFile(params.optString("path", ""));

            case "rename_file":
                return FileBridge.renameFile(
                        params.optString("from", ""),
                        params.optString("to", "")
                );

            case "adb_shell":
                return AdbManager.get(this).shell(params);

            case "adb_status":
                return AdbManager.get(this).statusJson(true);

            default:
                throw new IllegalArgumentException("أمر غير معروف: " + action);
        }
    }

    private BridgeAccessibilityService ensureAccessibility() {
        BridgeAccessibilityService acc = BridgeAccessibilityService.getInstance();
        if (acc == null) {
            throw new IllegalStateException("خدمة الشاشة والتحكم (Accessibility Service) غير مفعلة على الهاتف بعد. افتح تطبيق جسر الهاتف وفعلها لمرة واحدة.");
        }
        return acc;
    }

    private JSONObject collectDeviceInfo() throws Exception {
        JSONObject info = new JSONObject();
        info.put("manufacturer", Build.MANUFACTURER);
        info.put("model", Build.MODEL);
        info.put("deviceName", Build.MANUFACTURER + " " + Build.MODEL);
        info.put("androidVersion", Build.VERSION.RELEASE);
        info.put("sdkInt", Build.VERSION.SDK_INT);
        info.put("batteryLevel", getBatteryPercentage());
        info.put("accessibilityEnabled", BridgeAccessibilityService.isRunning());
        info.put("storageEnabled", FileBridge.hasStoragePermission());

        BridgeAccessibilityService acc = BridgeAccessibilityService.getInstance();
        if (acc != null) {
            int[] sz = acc.getScreenSize();
            info.put("screenWidth", sz[0]);
            info.put("screenHeight", sz[1]);
            info.put("activePackage", acc.getActivePackage());
        } else {
            info.put("screenWidth", 1080);
            info.put("screenHeight", 2400);
            info.put("activePackage", "");
        }
        info.put("storage", FileBridge.getStorageStats());
        try {
            JSONObject adb = AdbManager.get(this).cachedStatusJson();
            info.put("adbPaired", adb.optBoolean("adbPaired", false));
            info.put("adbConnected", adb.optBoolean("adbConnected", false));
            info.put("adbConnectPort", adb.optInt("adbConnectPort", 0));
            info.put("adbPairingPort", adb.optInt("adbPairingPort", 0));
        } catch (Exception ignored) {
            info.put("adbPaired", false);
            info.put("adbConnected", false);
        }
        return info;
    }

    private JSONObject listLaunchableApps() throws Exception {
        PackageManager pm = getPackageManager();
        Intent mainIntent = new Intent(Intent.ACTION_MAIN, null);
        mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolved = pm.queryIntentActivities(mainIntent, 0);

        JSONArray apps = new JSONArray();
        for (ResolveInfo ri : resolved) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            CharSequence labelCs = ri.loadLabel(pm);
            String label = labelCs != null ? labelCs.toString() : pkg;
            boolean isSystem = (ri.activityInfo.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;

            JSONObject app = new JSONObject();
            app.put("name", label);
            app.put("packageName", pkg);
            app.put("isSystem", isSystem);
            apps.put(app);
        }
        JSONObject res = new JSONObject();
        res.put("count", apps.length());
        res.put("apps", apps);
        return res;
    }

    private int getBatteryPercentage() {
        try {
            Intent batteryStatus = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (batteryStatus != null) {
                int level = batteryStatus.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = batteryStatus.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                if (level >= 0 && scale > 0) {
                    return Math.round((level * 100f) / scale);
                }
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    private void updateState(String state, String summary) {
        connectionState = state;
        lastActivitySummary = summary;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && shouldRun) {
                nm.notify(NOTIF_ID, buildNotification(summary));
            }
        } catch (Exception ignored) {
        }
        Intent bcast = new Intent(ACTION_STATE_CHANGED);
        bcast.setPackage(getPackageName());
        sendBroadcast(bcast);
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "حالة الاتصال بالجسر السحابي",
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setDescription("يحافظ على الاتصال المباشر بلوحة التحكم والذكاء الاصطناعي");
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Intent stopIntent = new Intent(this, BridgeForegroundService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, 1, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("جسر الهاتف الذكي")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(pi)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        null, "إيقاف مؤقت", stopPi).build())
                .build();
    }

    @Override
    public void onDestroy() {
        shouldRun = false;
        mainHandler.removeCallbacks(reconnectRunnable);
        if (wsClient != null) {
            wsClient.close();
            wsClient = null;
        }
        commandExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
