package com.phonebridge.agent;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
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
import android.widget.FrameLayout;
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

    private TextView adbStatusBadge;
    private TextView adbStatusSubtitle;
    private EditText adbManualCodeInput;
    private EditText adbManualPortInput;
    private Button adbManualPairBtn;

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
        getWindow().setStatusBarColor(Color.parseColor("#050914"));
        getWindow().setNavigationBarColor(Color.parseColor("#050914"));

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
        FrameLayout container = new FrameLayout(this);
        container.setBackgroundColor(Color.parseColor("#050914"));
        container.addView(new AuroraBackgroundView(this), new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.TRANSPARENT);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        int pad = dp(20);
        root.setPadding(pad, dp(32), pad, dp(36));

        // Header
        TextView title = new TextView(this);
        title.setText("جسر الهاتف الذكي");
        title.setTextColor(Color.parseColor("#F8FAFC"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        View accentBar = new View(this);
        GradientDrawable accentGradient = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{Color.parseColor("#14B8A6"), Color.parseColor("#22D3EE"),
                        Color.parseColor("#8B5CF6")});
        accentGradient.setCornerRadius(dp(99));
        accentBar.setBackground(accentGradient);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(dp(64), dp(5));
        barLp.topMargin = dp(12);
        root.addView(accentBar, barLp);

        TextView subtitle = new TextView(this);
        subtitle.setText("ربط مباشر وآلي للشاشة والملفات مع لوحة التحكم وتطبيقات الذكاء الاصطناعي عبر Wi-Fi و 4G/5G.");
        subtitle.setTextColor(Color.parseColor("#A9BCD4"));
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
        connectionSubtitle.setTextColor(Color.parseColor("#A9BCD4"));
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
        accDesc.setTextColor(Color.parseColor("#A9BCD4"));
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
        fileDesc.setTextColor(Color.parseColor("#A9BCD4"));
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
        pairingCodeInput.setHintTextColor(Color.parseColor("#7E90AC"));
        pairingCodeInput.setTextColor(Color.parseColor("#F8FAFC"));
        pairingCodeInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        pairingCodeInput.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        pairingCodeInput.setGravity(Gravity.CENTER);
        pairingCodeInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        pairingCodeInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        styleGlassInput(pairingCodeInput);
        pairingCodeInput.setPadding(dp(16), dp(14), dp(16), dp(14));
        pairingFormBox.addView(pairingCodeInput);

        TextView urlLabel = new TextView(this);
        urlLabel.setText("رابط الخادم السحابي:");
        urlLabel.setTextColor(Color.parseColor("#A9BCD4"));
        urlLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        pairingFormBox.addView(urlLabel, lblLp);

        serverUrlInput = new EditText(this);
        serverUrlInput.setText(savedUrl);
        serverUrlInput.setTextColor(Color.parseColor("#CBD5E1"));
        serverUrlInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        serverUrlInput.setSingleLine(true);
        serverUrlInput.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        serverUrlInput.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        styleGlassInput(serverUrlInput);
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

        // Step 3: Embedded ADB Wireless card
        root.addView(buildAdbCard(), cardMargin());

        scroll.addView(root);
        container.addView(scroll, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        return container;
    }

    private LinearLayout buildAdbCard() {
        LinearLayout card = createCard("#111827", "#134E4A");
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("الخطوة 3 — محرك ADB اللاسلكي المدمج (Shell)");
        title.setTextColor(Color.parseColor("#F1F5F9"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        top.addView(title, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        adbStatusBadge = createBadge("غير مقترن", "#334155", "#CBD5E1");
        top.addView(adbStatusBadge);
        card.addView(top);

        adbStatusSubtitle = new TextView(this);
        adbStatusSubtitle.setText(
                "صلاحية ADB Shell الكاملة (UID 2000) من داخل التطبيق نفسه — بدون Shizuku "
                        + "ولا Termux ولا كمبيوتر. للاقتران: اضغط الزر بالأسفل، فعّل «تصحيح Wi-Fi» "
                        + "في خيارات المطور، ثم «إقران الجهاز برمز الإقران»، واسحب شريط الإشعارات "
                        + "واكتب الرمز المكون من 6 أرقام في إشعار جسر الهاتف دون مغادرة الشاشة.");
        adbStatusSubtitle.setTextColor(Color.parseColor("#A9BCD4"));
        adbStatusSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(8);
        card.addView(adbStatusSubtitle, subLp);

        Button startPairingBtn = createButton(
                "بدء اقتران ADB عبر الإشعار وفتح إعدادات تصحيح Wi-Fi", "#0D9488", "#FFFFFF");
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = dp(14);
        startPairingBtn.setOnClickListener(v -> {
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                            != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(
                        new String[]{Manifest.permission.POST_NOTIFICATIONS}, 102);
                Toast.makeText(this,
                        "اسمح بالإشعارات أولاً ثم اضغط الزر من جديد", Toast.LENGTH_LONG).show();
                return;
            }
            AdbManager.get(this).startPairingFlow(this);
            Toast.makeText(this,
                    "تم إرسال إشعار الاقتران — أكمل من شاشة تصحيح Wi-Fi ثم اكتب الرمز في الإشعار",
                    Toast.LENGTH_LONG).show();
        });
        card.addView(startPairingBtn, btnLp);

        Button probeBtn = createButton("فحص اتصال ADB الآن", "#1E293B", "#E2E8F0");
        probeBtn.setOnClickListener(v -> {
            probeBtn.setEnabled(false);
            probeBtn.setText("جاري فحص اتصال adbd...");
            AdbManager.get(this).probeAsync((ok, message) -> runOnUiThread(() -> {
                probeBtn.setEnabled(true);
                probeBtn.setText("فحص اتصال ADB الآن");
                Toast.makeText(this, ok
                        ? "ADB متصل وجاهز ✓"
                        : "ADB غير متصل: " + message, Toast.LENGTH_LONG).show();
                refreshUiState();
            }));
        });
        card.addView(probeBtn, btnLp);

        TextView manualLabel = new TextView(this);
        manualLabel.setText("اقتران يدوي احتياطي (إذا تعذر الإشعار — لاحظ أن مغادرة شاشة الرمز تلغيه عادةً):");
        manualLabel.setTextColor(Color.parseColor("#A9BCD4"));
        manualLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams lblLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lblLp.topMargin = dp(16);
        lblLp.bottomMargin = dp(6);
        card.addView(manualLabel, lblLp);

        LinearLayout manualRow = new LinearLayout(this);
        manualRow.setOrientation(LinearLayout.HORIZONTAL);
        adbManualCodeInput = new EditText(this);
        adbManualCodeInput.setHint("رمز 6 أرقام");
        adbManualCodeInput.setHintTextColor(Color.parseColor("#7E90AC"));
        adbManualCodeInput.setTextColor(Color.parseColor("#F8FAFC"));
        adbManualCodeInput.setGravity(Gravity.CENTER);
        adbManualCodeInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        adbManualCodeInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        styleGlassInput(adbManualCodeInput);
        adbManualCodeInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        manualRow.addView(adbManualCodeInput, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        adbManualPortInput = new EditText(this);
        adbManualPortInput.setHint("منفذ الاقتران (اختياري)");
        adbManualPortInput.setHintTextColor(Color.parseColor("#7E90AC"));
        adbManualPortInput.setTextColor(Color.parseColor("#F8FAFC"));
        adbManualPortInput.setGravity(Gravity.CENTER);
        adbManualPortInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        adbManualPortInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(5)});
        styleGlassInput(adbManualPortInput);
        adbManualPortInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams portLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        portLp.setMarginStart(dp(8));
        manualRow.addView(adbManualPortInput, portLp);
        card.addView(manualRow);

        adbManualPairBtn = createButton("اقتران يدوي الآن", "#1E293B", "#E2E8F0");
        adbManualPairBtn.setOnClickListener(v -> {
            String code = adbManualCodeInput.getText().toString().trim();
            String portText = adbManualPortInput.getText().toString().trim();
            int manualPort = 0;
            try {
                if (!portText.isEmpty()) manualPort = Integer.parseInt(portText);
            } catch (Exception ignored) {}
            adbManualPairBtn.setEnabled(false);
            adbManualPairBtn.setText("جاري الاقتران...");
            AdbManager.get(this).pairWithCodeAsync(code, manualPort, (ok, message) ->
                    runOnUiThread(() -> {
                        adbManualPairBtn.setEnabled(true);
                        adbManualPairBtn.setText("اقتران يدوي الآن");
                        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                        refreshUiState();
                    }));
        });
        card.addView(adbManualPairBtn, btnLp);
        return card;
    }

    private void refreshAdbUiState() {
        if (adbStatusBadge == null) return;
        try {
            AdbManager manager = AdbManager.get(this);
            manager.startDiscoveryIfPaired();
            org.json.JSONObject adb = manager.cachedStatusJson();
            boolean paired = adb.optBoolean("adbPaired", false);
            boolean connected = adb.optBoolean("adbConnected", false);
            int connectPort = adb.optInt("adbConnectPort", 0);
            int pairingPort = adb.optInt("adbPairingPort", 0);
            String error = adb.optString("adbLastError", "");
            if (connected) {
                styleBadge(adbStatusBadge, "متصل ●", "#064E3B", "#6EE7B7");
                adbStatusSubtitle.setText(
                        "ADB Shell جاهز (UID 2000) عبر المنفذ " + connectPort
                                + " — جرّب من لوحة الويب: id أو pm list packages -3");
            } else if (paired) {
                styleBadge(adbStatusBadge, "مقترن — غير متصل", "#451A03", "#FDBA74");
                adbStatusSubtitle.setText(
                        "الاقتران محفوظ. فعّل «تصحيح Wi-Fi» في خيارات المطور واتصل بشبكة Wi-Fi "
                                + "وسيتصل المحرك تلقائياً عند ظهور منفذ الاتصال"
                                + (connectPort > 0 ? " (آخر منفذ معروف: " + connectPort + ")" : "")
                                + (error.isEmpty() ? "" : "\nآخر خطأ: " + error));
            } else {
                styleBadge(adbStatusBadge, "غير مقترن", "#334155", "#CBD5E1");
                adbStatusSubtitle.setText(
                        "صلاحية ADB Shell الكاملة (UID 2000) من داخل التطبيق نفسه — بدون Shizuku "
                                + "ولا Termux ولا كمبيوتر. اضغط زر الاقتران، فعّل «تصحيح Wi-Fi»، "
                                + "ثم «إقران الجهاز برمز الإقران»، واكتب الرمز في إشعار جسر الهاتف "
                                + "دون مغادرة الشاشة."
                                + (pairingPort > 0
                                        ? "\nتم اكتشاف منفذ الاقتران: " + pairingPort : ""));
            }
        } catch (Exception ignored) {}
    }

    private void refreshUiState() {
        boolean accOk = isAccessibilityServiceEnabled();
        if (accOk) {
            styleBadge(accStatusBadge, "مفعّل ✓", "#064E3B", "#6EE7B7");
            accActionBtn.setText("جاهز");
            accActionBtn.setBackground(glassButtonDrawable("#1E293B"));
        } else {
            styleBadge(accStatusBadge, "مطلوب التفعيل", "#451A03", "#FDBA74");
            accActionBtn.setText("تفعيل");
            accActionBtn.setBackground(glassButtonDrawable("#0D9488"));
        }

        boolean filesOk = FileBridge.hasStoragePermission();
        if (filesOk) {
            styleBadge(filesStatusBadge, "مفعّل ✓", "#064E3B", "#6EE7B7");
            filesActionBtn.setText("جاهز");
            filesActionBtn.setBackground(glassButtonDrawable("#1E293B"));
        } else {
            styleBadge(filesStatusBadge, "مطلوب التفعيل", "#451A03", "#FDBA74");
            filesActionBtn.setText("تفعيل");
            filesActionBtn.setBackground(glassButtonDrawable("#0D9488"));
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
        refreshAdbUiState();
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
        // Frosted glass: translucent white gradient, hairline light border,
        // large radius. The ADB card keeps a teal-tinted border.
        int stroke = "#134E4A".equals(borderHex) ? 0x662DD4BF : 0x33FFFFFF;
        card.setBackground(glassDrawable(
                new int[]{0x2BFFFFFF, 0x17FFFFFF, 0x0FFFFFFF}, dp(26), stroke));
        int p = dp(20);
        card.setPadding(p, p, p, p);
        card.setElevation(dp(12));
        return card;
    }

    private LinearLayout.LayoutParams cardMargin() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(18);
        return lp;
    }

    private LinearLayout createSubRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(glassDrawable(
                new int[]{0x1FFFFFFF, 0x0DFFFFFF}, dp(20), 0x2EFFFFFF));
        int p = dp(16);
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
        tv.setPadding(dp(11), dp(5), dp(11), dp(5));
        return tv;
    }

    private void styleBadge(TextView tv, String text, String bgHex, String fgHex) {
        tv.setText(text);
        int fg = Color.parseColor(fgHex);
        tv.setTextColor(fg);
        // Translucent tinted glass: blend the old solid bg toward its fg,
        // then drop alpha so the aurora shows through.
        int tint = mixColors(Color.parseColor(bgHex), fg, 0.42f);
        tv.setBackground(glassDrawable(
                new int[]{withAlpha(tint, 0x59), withAlpha(tint, 0x3D)},
                dp(999), withAlpha(tint, 0x8C)));
    }

    private Button createButton(String text, String bgHex, String fgHex) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextColor(Color.parseColor(fgHex));
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setBackground(glassButtonDrawable(bgHex));
        btn.setPadding(dp(16), dp(12), dp(16), dp(12));
        btn.setMinHeight(dp(52));
        btn.setElevation("#0D9488".equals(bgHex) ? dp(8) : dp(3));
        return btn;
    }

    /** Primary = teal→cyan gradient, danger = red glass, else white glass. */
    private StateListDrawable glassButtonDrawable(String bgHex) {
        GradientDrawable normal;
        GradientDrawable pressed;
        GradientDrawable disabled;
        if ("#0D9488".equals(bgHex)) {
            normal = glassDrawable(new int[]{Color.parseColor("#0D9488"),
                    Color.parseColor("#06B6D4"), Color.parseColor("#22D3EE")},
                    dp(16), 0x59FFFFFF, GradientDrawable.Orientation.LEFT_RIGHT);
            pressed = glassDrawable(new int[]{Color.parseColor("#0F766E"),
                    Color.parseColor("#0891B2")},
                    dp(16), 0x59FFFFFF, GradientDrawable.Orientation.LEFT_RIGHT);
            disabled = glassDrawable(new int[]{0x660D9488, 0x6606B6D4},
                    dp(16), 0x33FFFFFF, GradientDrawable.Orientation.LEFT_RIGHT);
        } else if ("#450A0A".equals(bgHex)) {
            normal = glassDrawable(new int[]{0x40EF4444, 0x26EF4444}, dp(16), 0x66F87171);
            pressed = glassDrawable(new int[]{0x59EF4444, 0x40EF4444}, dp(16), 0x80F87171);
            disabled = glassDrawable(new int[]{0x26EF4444, 0x1AEF4444}, dp(16), 0x40F87171);
        } else {
            normal = glassDrawable(new int[]{0x24FFFFFF, 0x14FFFFFF}, dp(16), 0x40FFFFFF);
            pressed = glassDrawable(new int[]{0x38FFFFFF, 0x24FFFFFF}, dp(16), 0x59FFFFFF);
            disabled = glassDrawable(new int[]{0x14FFFFFF, 0x0DFFFFFF}, dp(16), 0x26FFFFFF);
        }
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{-android.R.attr.state_enabled}, disabled);
        states.addState(new int[]{android.R.attr.state_pressed}, pressed);
        states.addState(new int[]{}, normal);
        return states;
    }

    private void styleGlassInput(EditText input) {
        input.setBackground(glassInputDrawable(false));
        input.setOnFocusChangeListener((v, hasFocus) -> {
            input.setBackground(glassInputDrawable(hasFocus));
            input.setElevation(hasFocus ? dp(6) : 0);
        });
    }

    private GradientDrawable glassInputDrawable(boolean focused) {
        GradientDrawable gd = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xB30B152C, 0x8C0A1328});
        gd.setCornerRadius(dp(16));
        gd.setStroke(dp(focused ? 2 : 1), focused ? 0xCC2DD4BF : 0x40FFFFFF);
        return gd;
    }

    private GradientDrawable glassDrawable(int[] colors, float radiusPx, int strokeColor) {
        return glassDrawable(colors, radiusPx, strokeColor,
                GradientDrawable.Orientation.TL_BR);
    }

    private GradientDrawable glassDrawable(int[] colors, float radiusPx, int strokeColor,
                                           GradientDrawable.Orientation orientation) {
        GradientDrawable gd = new GradientDrawable(orientation, colors);
        gd.setCornerRadius(radiusPx);
        gd.setStroke(dp(1), strokeColor);
        return gd;
    }

    private static int withAlpha(int color, int alpha) {
        return (alpha << 24) | (color & 0x00FFFFFF);
    }

    private static int mixColors(int from, int to, float fraction) {
        int r = Math.round(Color.red(from) + (Color.red(to) - Color.red(from)) * fraction);
        int g = Math.round(Color.green(from) + (Color.green(to) - Color.green(from)) * fraction);
        int b = Math.round(Color.blue(from) + (Color.blue(to) - Color.blue(from)) * fraction);
        return Color.rgb(r, g, b);
    }

    /**
     * Deep-navy aurora backdrop: soft teal/violet/blue radial orbs over a
     * navy gradient. On API 31+ a RenderEffect blur melts the orbs further;
     * on API 30 the radial gradients alone give the same soft glow.
     */
    private static class AuroraBackgroundView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        AuroraBackgroundView(Context context) {
            super(context);
            if (Build.VERSION.SDK_INT >= 31) {
                float blurPx = 48f * getResources().getDisplayMetrics().density;
                setRenderEffect(RenderEffect.createBlurEffect(
                        blurPx, blurPx, Shader.TileMode.CLAMP));
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) return;

            paint.setShader(new LinearGradient(0, 0, w, h,
                    new int[]{Color.parseColor("#071228"), Color.parseColor("#050914"),
                            Color.parseColor("#0B1030")},
                    null, Shader.TileMode.CLAMP));
            canvas.drawRect(0, 0, w, h, paint);

            drawOrb(canvas, w * 0.88f, h * 0.06f, w * 0.62f, 0x8C14B8A6);
            drawOrb(canvas, w * 0.02f, h * 0.94f, w * 0.68f, 0x7A7C3AED);
            drawOrb(canvas, w * 0.35f, h * 0.48f, w * 0.55f, 0x552563EB);
            drawOrb(canvas, w * 0.98f, h * 0.62f, w * 0.42f, 0x4522D3EE);
            paint.setShader(null);
        }

        private void drawOrb(Canvas canvas, float cx, float cy, float radius, int color) {
            paint.setShader(new RadialGradient(cx, cy, radius,
                    new int[]{color, Color.TRANSPARENT}, null, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, radius, paint);
        }
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }
}
