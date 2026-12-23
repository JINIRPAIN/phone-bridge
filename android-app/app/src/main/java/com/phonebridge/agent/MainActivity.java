package com.phonebridge.agent;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

public class MainActivity extends Activity {

    private TextView accStatusBadge;
    private TextView filesStatusBadge;
    private Button accActionBtn;
    private Button filesActionBtn;

    private TextView connectionBadge;
    private TextView connectionSubtitle;
    private EditText serverUrlInput;
    private EditText pairingCodeInput;
    private Button pairButton;
    private LinearLayout pairedActionsRow;
    private LinearLayout pairingFormBox;
    private TextView deviceIdLabel;

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshUiState();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setStatusBarColor(Color.parseColor("#0B1120"));
        getWindow().setNavigationBarColor(Color.parseColor("#0B1120"));

        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 101);
            }
        }

        setContentView(buildRootLayout());
        autoStartIfPaired();
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter filter = new IntentFilter(BridgeForegroundService.ACTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(stateReceiver, filter);
        }
        refreshUiState();
    }

    @Override
    protected void onPause() {
        try {
            unregisterReceiver(stateReceiver);
        } catch (Exception ignored) {
        }
        super.onPause();
    }

    private void autoStartIfPaired() {
        SharedPreferences prefs = getSharedPreferences(BridgeForegroundService.PREFS_NAME, MODE_PRIVATE);
        String deviceId = prefs.getString("deviceId", "");
        String secret = prefs.getString("deviceSecret", "");
        if (!deviceId.isEmpty() && !secret.isEmpty()) {
            startBridgeService();
        }
    }

    private View buildRootLayout() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#0B1120"));
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        int pad = dp(20);
        root.setPadding(pad, dp(28), pad, dp(32));

        // Header
        TextView title = new TextView(this);
        title.setText("جسر الهاتف الذكي");
        title.setTextColor(Color.parseColor("#F8FAFC"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("ربط مباشر وآلي للشاشة والملفات مع لوحة التحكم وتطبيقات الذكاء الاصطناعي عبر Wi-Fi و 4G/5G.");
        subtitle.setTextColor(Color.parseColor("#94A3B8"));
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(6);
        subLp.bottomMargin = dp(20);
        root.addView(subtitle, subLp);

        // Connection Status Card
        LinearLayout statusCard = createCard("#111827", "#1E293B");
        LinearLayout statusTop = new LinearLayout(this);
        statusTop.setOrientation(LinearLayout.HORIZONTAL);
        statusTop.setGravity(Gravity.CENTER_VERTICAL);

        TextView statusHeading = new TextView(this);
        statusHeading.setText("حالة الجسر السحابي");
        statusHeading.setTextColor(Color.parseColor("#E2E8F0"));
        statusHeading.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        statusHeading.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams shLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        statusTop.addView(statusHeading, shLp);

        connectionBadge = createBadge("غير مربوط", "#334155", "#CBD5E1");
        statusTop.addView(connectionBadge);
        statusCard.addView(statusTop);

        connectionSubtitle = new TextView(this);
        connectionSubtitle.setText("أكمل خطوتي التفعيل لمرة واحدة ثم أدخل رمز الربط من لوحة الويب.");
        connectionSubtitle.setTextColor(Color.parseColor("#94A3B8"));
        connectionSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams csLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        csLp.topMargin = dp(8);
        statusCard.addView(connectionSubtitle, csLp);

        deviceIdLabel = new TextView(this);
        deviceIdLabel.setTextColor(Color.parseColor("#2DD4BF"));
        deviceIdLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        deviceIdLabel.setVisibility(View.GONE);
        LinearLayout.LayoutParams idLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        idLp.topMargin = dp(6);
        statusCard.addView(deviceIdLabel, idLp);

        root.addView(statusCard, cardMargin());

        // Step 1: One-Time Permissions Card
        LinearLayout permCard = createCard("#111827", "#1E293B");
        TextView step1Title = new TextView(this);
        step1Title.setText("الخطوة 1 — تفعيل الصلاحيات (لمرة واحدة فقط)");
        step1Title.setTextColor(Color.parseColor("#F1F5F9"));
        step1Title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        step1Title.setTypeface(Typeface.DEFAULT_BOLD);
        permCard.addView(step1Title);

        // Permission 1: Accessibility
        LinearLayout accBox = createSubRow();
        LinearLayout accTextCol = new LinearLayout(this);
        accTextCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);

        TextView accTitle = new TextView(this);
        accTitle.setText("رؤية الشاشة والتحكم التلقائي");
        accTitle.setTextColor(Color.parseColor("#E2E8F0"));
        accTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        accTitle.setTypeface(Typeface.DEFAULT_BOLD);
        accTextCol.addView(accTitle);

        TextView accDesc = new TextView(this);
        accDesc.setText("فعّل «جسر الهاتف الذكي» داخل خدمات تسهيل الاستخدام");
        accDesc.setTextColor(Color.parseColor("#94A3B8"));
        accDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        accTextCol.addView(accDesc);

        accStatusBadge = createBadge("مطلوب", "#451A03", "#FDBA74");
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bLp.topMargin = dp(6);
        accTextCol.addView(accStatusBadge, bLp);

        accBox.addView(accTextCol, colLp);
        accActionBtn = createButton("تفعيل", "#0D9488", "#FFFFFF");
        accActionBtn.setOnClickListener(v -> openAccessibilitySettings());
        accBox.addView(accActionBtn);
        permCard.addView(accBox);

        // Permission 2: All Files Access
        LinearLayout fileBox = createSubRow();
        LinearLayout fileTextCol = new LinearLayout(this);
        fileTextCol.setOrientation(LinearLayout.VERTICAL);

        TextView fileTitle = new TextView(this);
        fileTitle.setText("قراءة وكتابة جميع الملفات");
        fileTitle.setTextColor(Color.parseColor("#E2E8F0"));
        fileTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        fileTitle.setTypeface(Typeface.DEFAULT_BOLD);
        fileTextCol.addView(fileTitle);

        TextView fileDesc = new TextView(this);
        fileDesc.setText("يسمح بتصفح وتعديل ورفع الملفات والمجلدات مباشرة");
        fileDesc.setTextColor(Color.parseColor("#94A3B8"));
        fileDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        fileTextCol.addView(fileDesc);

        filesStatusBadge = createBadge("مطلوب", "#451A03", "#FDBA74");
        fileTextCol.addView(filesStatusBadge, bLp);

        fileBox.addView(fileTextCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        filesActionBtn = createButton("تفعيل", "#0D9488", "#FFFFFF");
        filesActionBtn.setOnClickListener(v -> openAllFilesSettings());
        fileBox.addView(filesActionBtn);
        permCard.addView(fileBox);

        root.addView(permCard, cardMargin());

        // Step 2: Cloud Pairing Card
        LinearLayout pairCard = createCard("#111827", "#1E293B");
        TextView step2Title = new TextView(this);
        step2Title.setText("الخطوة 2 — الربط التلقائي بالخدمة السحابية");
        step2Title.setTextColor(Color.parseColor("#F1F5F9"));
        step2Title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        step2Title.setTypeface(Typeface.DEFAULT_BOLD);
        pairCard.addView(step2Title);

        SharedPreferences prefs = getSharedPreferences(BridgeForegroundService.PREFS_NAME, MODE_PRIVATE);
        String defaultUrl = getString(R.string.default_server_url);
        String savedUrl = prefs.getString("serverUrl", defaultUrl);
        if (savedUrl.isEmpty() || savedUrl.contains("localhost")) {
            savedUrl = defaultUrl;
        }

        pairingFormBox = new LinearLayout(this);
        pairingFormBox.setOrientation(LinearLayout.VERTICAL);

        TextView codeLabel = new TextView(this);
        codeLabel.setText("رمز الربط المكون من 6 أرقام (من لوحة الويب):");
        codeLabel.setTextColor(Color.parseColor("#CBD5E1"));
        codeLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams lblLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lblLp.topMargin = dp(12);
        lblLp.bottomMargin = dp(6);
        pairingFormBox.addView(codeLabel, lblLp);

        pairingCodeInput = new EditText(this);
        pairingCodeInput.setHint("000000");
        pairingCodeInput.setHintTextColor(Color.parseColor("#475569"));
        pairingCodeInput.setTextColor(Color.parseColor("#F8FAFC"));
        pairingCodeInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        pairingCodeInput.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        pairingCodeInput.setGravity(Gravity.CENTER);
        pairingCodeInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        pairingCodeInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        pairingCodeInput.setBackground(roundedBg("#0F172A", "#334155", dp(12)));
        pairingCodeInput.setPadding(dp(16), dp(14), dp(16), dp(14));
        pairingFormBox.addView(pairingCodeInput);

        TextView urlLabel = new TextView(this);
        urlLabel.setText("رابط الخادم السحابي:");
        urlLabel.setTextColor(Color.parseColor("#94A3B8"));
        urlLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        pairingFormBox.addView(urlLabel, lblLp);

        serverUrlInput = new EditText(this);
        serverUrlInput.setText(savedUrl);
        serverUrlInput.setTextColor(Color.parseColor("#CBD5E1"));
        serverUrlInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        serverUrlInput.setSingleLine(true);
        serverUrlInput.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        serverUrlInput.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        serverUrlInput.setBackground(roundedBg("#0F172A", "#1E293B", dp(10)));
        serverUrlInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        pairingFormBox.addView(serverUrlInput);

        pairButton = createButton("ربط الهاتف وتشغيل الجسر التلقائي", "#0D9488", "#FFFFFF");
        LinearLayout.LayoutParams pairBtnLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pairBtnLp.topMargin = dp(16);
        pairButton.setOnClickListener(v -> claimPairingCode());
        pairingFormBox.addView(pairButton, pairBtnLp);

        pairCard.addView(pairingFormBox);

        // Paired controls row
        pairedActionsRow = new LinearLayout(this);
        pairedActionsRow.setOrientation(LinearLayout.VERTICAL);
        pairedActionsRow.setVisibility(View.GONE);

        Button reconnectBtn = createButton("إعادة الاتصال / تنشيط الجسر الآن", "#0D9488", "#FFFFFF");
        LinearLayout.LayoutParams actionLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actionLp.topMargin = dp(14);
        reconnectBtn.setOnClickListener(v -> startBridgeService());
        pairedActionsRow.addView(reconnectBtn, actionLp);

        Button stopBtn = createButton("إيقاف الاتصال المؤقت", "#1E293B", "#E2E8F0");
        stopBtn.setOnClickListener(v -> stopBridgeService());
        pairedActionsRow.addView(stopBtn, actionLp);

        Button unpairBtn = createButton("إلغاء ربط الجهاز وإدخال رمز جديد", "#450A0A", "#FCA5A5");
        unpairBtn.setOnClickListener(v -> unpairDevice());
        pairedActionsRow.addView(unpairBtn, actionLp);

        pairCard.addView(pairedActionsRow);
        root.addView(pairCard, cardMargin());

        scroll.addView(root);
        return scroll;
    }

    private void refreshUiState() {
        boolean accOk = isAccessibilityServiceEnabled();
        if (accOk) {
            styleBadge(accStatusBadge, "مفعّل ✓", "#064E3B", "#6EE7B7");
            accActionBtn.setText("جاهز");
            accActionBtn.setBackground(roundedBg("#1E293B", "#334155", dp(10)));
        } else {
            styleBadge(accStatusBadge, "مطلوب التفعيل", "#451A03", "#FDBA74");
            accActionBtn.setText("تفعيل");
            accActionBtn.setBackground(roundedBg("#0D9488", "#0D9488", dp(10)));
        }

        boolean filesOk = FileBridge.hasStoragePermission();
        if (filesOk) {
            styleBadge(filesStatusBadge, "مفعّل ✓", "#064E3B", "#6EE7B7");
            filesActionBtn.setText("جاهز");
            filesActionBtn.setBackground(roundedBg("#1E293B", "#334155", dp(10)));
        } else {
            styleBadge(filesStatusBadge, "مطلوب التفعيل", "#451A03", "#FDBA74");
            filesActionBtn.setText("تفعيل");
            filesActionBtn.setBackground(roundedBg("#0D9488", "#0D9488", dp(10)));
        }

        SharedPreferences prefs = getSharedPreferences(BridgeForegroundService.PREFS_NAME, MODE_PRIVATE);
        String deviceId = prefs.getString("deviceId", "");
        boolean isPaired = !deviceId.isEmpty();

        if (isPaired) {
            pairingFormBox.setVisibility(View.GONE);
            pairedActionsRow.setVisibility(View.VISIBLE);
            deviceIdLabel.setVisibility(View.VISIBLE);
            deviceIdLabel.setText("معرّف الجهاز: " + deviceId + " • الأوامر المنفذة: " + BridgeForegroundService.getCommandCount());

            String st = BridgeForegroundService.getConnectionState();
            if ("connected".equals(st)) {
                styleBadge(connectionBadge, "متصل الآن ●", "#064E3B", "#6EE7B7");
            } else if ("connecting".equals(st) || "reconnecting".equals(st)) {
                styleBadge(connectionBadge, "جاري الاتصال...", "#451A03", "#FDBA74");
            } else {
                styleBadge(connectionBadge, "متوقف مؤقتاً", "#334155", "#CBD5E1");
            }
            connectionSubtitle.setText(BridgeForegroundService.getLastActivitySummary());
        } else {
            pairingFormBox.setVisibility(View.VISIBLE);
            pairedActionsRow.setVisibility(View.GONE);
            deviceIdLabel.setVisibility(View.GONE);
            styleBadge(connectionBadge, "غير مربوط", "#334155", "#CBD5E1");
            connectionSubtitle.setText("أدخل رمز الربط المكون من 6 أرقام من لوحة الويب لبدء الاتصال التلقائي.");
        }
    }

    private void claimPairingCode() {
        final String code = pairingCodeInput.getText().toString().trim();
        String rawUrl = serverUrlInput.getText().toString().trim();
        while (rawUrl.endsWith("/")) {
            rawUrl = rawUrl.substring(0, rawUrl.length() - 1);
        }
        final String serverUrl = rawUrl;

        if (code.length() != 6) {
            Toast.makeText(this, "يرجى إدخال رمز الربط المكون من 6 أرقام", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!serverUrl.startsWith("http://") && !serverUrl.startsWith("https://")) {
            Toast.makeText(this, "يرجى إدخال رابط خادم يبدأ بـ https://", Toast.LENGTH_SHORT).show();
            return;
        }

        pairButton.setEnabled(false);
        pairButton.setText("جاري الربط بالخدمة السحابية...");

        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(serverUrl + "/api/pair/claim");
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(15000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");

                JSONObject payload = new JSONObject();
                payload.put("code", code);
                payload.put("deviceName", Build.MANUFACTURER + " " + Build.MODEL);
                payload.put("manufacturer", Build.MANUFACTURER);
                payload.put("model", Build.MODEL);
                payload.put("androidVersion", Build.VERSION.RELEASE);
                payload.put("sdkInt", Build.VERSION.SDK_INT);
                payload.put("accessibilityEnabled", isAccessibilityServiceEnabled());
                payload.put("storageEnabled", FileBridge.hasStoragePermission());

                byte[] bodyBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bodyBytes);
                }

                int status = conn.getResponseCode();
                InputStream is = (status >= 200 && status < 300) ? conn.getInputStream() : conn.getErrorStream();
                String respText = readStream(is);
                JSONObject resp = new JSONObject(respText);

                if (status < 200 || status >= 300 || !resp.optBoolean("ok", false)) {
                    String errMsg = resp.optString("error", "فشل رمز الربط (رمز HTTP " + status + ")");
                    throw new RuntimeException(errMsg);
                }

                String deviceId = resp.getString("deviceId");
                String deviceSecret = resp.getString("deviceSecret");

                SharedPreferences prefs = getSharedPreferences(BridgeForegroundService.PREFS_NAME, MODE_PRIVATE);
                prefs.edit()
                        .putString("serverUrl", serverUrl)
                        .putString("deviceId", deviceId)
                        .putString("deviceSecret", deviceSecret)
                        .putBoolean("autoStart", true)
                        .apply();

                runOnUiThread(() -> {
                    pairButton.setEnabled(true);
                    pairButton.setText("ربط الهاتف وتشغيل الجسر التلقائي");
                    pairingCodeInput.setText("");
                    Toast.makeText(this, "تم ربط الهاتف بنجاح! يعمل الجسر الآن تلقائياً.", Toast.LENGTH_LONG).show();
                    startBridgeService();
                    refreshUiState();
                });
            } catch (Exception e) {
                final String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                runOnUiThread(() -> {
                    pairButton.setEnabled(true);
                    pairButton.setText("ربط الهاتف وتشغيل الجسر التلقائي");
                    Toast.makeText(this, "تعذر الربط: " + msg, Toast.LENGTH_LONG).show();
                });
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

    private void startBridgeService() {
        Intent svc = new Intent(this, BridgeForegroundService.class);
        svc.setAction(BridgeForegroundService.ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }
    }

    private void stopBridgeService() {
        Intent svc = new Intent(this, BridgeForegroundService.class);
        svc.setAction(BridgeForegroundService.ACTION_STOP);
        startService(svc);
    }

    private void unpairDevice() {
        stopBridgeService();
        SharedPreferences prefs = getSharedPreferences(BridgeForegroundService.PREFS_NAME, MODE_PRIVATE);
        prefs.edit().remove("deviceId").remove("deviceSecret").apply();
        refreshUiState();
    }

    private boolean isAccessibilityServiceEnabled() {
        if (BridgeAccessibilityService.isRunning()) {
            return true;
        }
        try {
            String enabled = Settings.Secure.getString(
                    getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled != null) {
                String expected = getPackageName() + "/" + BridgeAccessibilityService.class.getName();
                String shortExpected = getPackageName() + "/.BridgeAccessibilityService";
                return enabled.contains(expected) || enabled.contains(shortExpected);
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private void openAccessibilitySettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            startActivity(intent);
            Toast.makeText(this, "اختر «جسر الهاتف الذكي» وفعّل المفتاح", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "افتح الإعدادات > تسهيل الاستخدام يدوياً", Toast.LENGTH_LONG).show();
        }
    }

    private void openAllFilesSettings() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
                return;
            }
        } catch (Exception ignored) {
        }
        try {
            Intent fallback = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
            startActivity(fallback);
        } catch (Exception e) {
            Toast.makeText(this, "افتح إعدادات التطبيق وامنح صلاحية الملفات", Toast.LENGTH_LONG).show();
        }
    }

    private String readStream(InputStream is) throws Exception {
        if (is == null) return "{}";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line);
            }
        }
        return sb.toString();
    }

    private LinearLayout createCard(String bgHex, String borderHex) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundedBg(bgHex, borderHex, dp(16)));
        int p = dp(18);
        card.setPadding(p, p, p, p);
        return card;
    }

    private LinearLayout.LayoutParams cardMargin() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(16);
        return lp;
    }

    private LinearLayout createSubRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(roundedBg("#0F172A", "#1E293B", dp(12)));
        int p = dp(14);
        row.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        row.setLayoutParams(lp);
        return row;
    }

    private TextView createBadge(String text, String bgHex, String fgHex) {
        TextView tv = new TextView(this);
        styleBadge(tv, text, bgHex, fgHex);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(10), dp(4), dp(10), dp(4));
        return tv;
    }

    private void styleBadge(TextView tv, String text, String bgHex, String fgHex) {
        tv.setText(text);
        tv.setTextColor(Color.parseColor(fgHex));
        tv.setBackground(roundedBg(bgHex, bgHex, dp(999)));
    }

    private Button createButton(String text, String bgHex, String fgHex) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextColor(Color.parseColor(fgHex));
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setBackground(roundedBg(bgHex, bgHex, dp(10)));
        btn.setPadding(dp(16), dp(10), dp(16), dp(10));
        return btn;
    }

    private GradientDrawable roundedBg(String fillHex, String strokeHex, float radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(fillHex));
        gd.setCornerRadius(radiusPx);
        gd.setStroke(dp(1), Color.parseColor(strokeHex));
        return gd;
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }
}
