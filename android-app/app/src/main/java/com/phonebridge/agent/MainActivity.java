package com.phonebridge.agent;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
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
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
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
import android.widget.Switch;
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

/**
 * Home screen, organized as: compact header -> status hero (cloud + ADB
 * together) -> four numbered steps. Completed steps collapse to a slim
 * summary row (tap «عرض» to expand); the next incomplete step is expanded.
 * Long explanations and rarely-used controls live behind expanders.
 * Refresh only mutates existing views, so typed input (pairing code,
 * manual ADB code, pb_ key) survives state broadcasts.
 */
public class MainActivity extends Activity {

    /** One numbered step card: header row + collapsible body. */
    private static class StepSection {
        final int number;
        final String title;
        LinearLayout body;
        TextView circle;
        TextView summary;
        TextView chevron; // null when the body is always visible (Step 4)
        boolean done;
        boolean current;
        boolean autoExpand;
        Boolean userExpanded; // null = follow autoExpand

        StepSection(int number, String title) {
            this.number = number;
            this.title = title;
        }
    }

    /** A «التفاصيل»-style disclosure row + collapsible body. */
    private static class Expander {
        LinearLayout header;
        LinearLayout body;
        TextView chevron;
        boolean expanded;
    }

    private static class PermRow {
        LinearLayout row;
        TextView badge;
        Button button;
    }

    // Hero
    private TextView heroHeadline;
    private TextView connectionBadge;
    private TextView connectionSubtitle;
    private TextView deviceIdLabel;

    // Step 1
    private final StepSection step1 = new StepSection(1, "الصلاحيات");
    private TextView accStatusBadge;
    private TextView filesStatusBadge;
    private Button accActionBtn;
    private Button filesActionBtn;

    // Step 2
    private final StepSection step2 = new StepSection(2, "الربط السحابي");
    private EditText serverUrlInput;
    private EditText pairingCodeInput;
    private Button pairButton;
    private LinearLayout pairedActionsRow;
    private LinearLayout pairingFormBox;

    // Step 3
    private final StepSection step3 = new StepSection(3, "ADB اللاسلكي (Shell)");
    private TextView adbStatusBadge;
    private TextView adbStatusSubtitle;
    private EditText adbManualCodeInput;
    private EditText adbManualPortInput;
    private Button adbManualPairBtn;
    private Switch adbAutoFillSwitch;
    private TextView adbAutoFillStatus;

    // Step 4
    private final StepSection step4 = new StepSection(4, "الروابط وMCP");
    private TextView linksDashboardUrl;
    private TextView linksMcpUrl;
    private EditText mcpApiKeyInput;

    // Last known state, shared by the hero/step computation.
    private boolean stateAccOk;
    private boolean stateFilesOk;
    private boolean statePaired;
    private boolean stateCloudConnected;
    private boolean stateCloudConnecting;
    private boolean stateAdbConnected;
    private boolean stateAdbPaired;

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
        // The pb_ key in the Step 4 card is memory-only: never persisted,
        // and cleared whenever the app leaves the foreground.
        if (mcpApiKeyInput != null) {
            mcpApiKeyInput.setText("");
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

    // ------------------------------------------------------------------ UI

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
        root.setPadding(dp(16), dp(24), dp(16), dp(28));

        // Compact header: title + version, one-line subtitle.
        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("جسر الهاتف الذكي", 23, "#F8FAFC", true);
        headerRow.addView(title, weightLp(1f));
        headerRow.addView(createBadge("1.5.1", "#1E293B", "#A9BCD4"));
        root.addView(headerRow);

        View accentBar = new View(this);
        GradientDrawable accentGradient = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{Color.parseColor("#14B8A6"), Color.parseColor("#22D3EE"),
                        Color.parseColor("#8B5CF6")});
        accentGradient.setCornerRadius(dp(99));
        accentBar.setBackground(accentGradient);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(dp(48), dp(4));
        barLp.topMargin = dp(8);
        root.addView(accentBar, barLp);

        TextView subtitle = text(
                "تحكم بالهاتف من لوحة الويب ووكلاء الذكاء الاصطناعي", 13, "#A9BCD4", false);
        LinearLayout.LayoutParams subLp = matchWrap();
        subLp.topMargin = dp(8);
        subLp.bottomMargin = dp(16);
        root.addView(subtitle, subLp);

        root.addView(buildHeroCard(), cardMargin());
        root.addView(buildPermissionsCard(), cardMargin());
        root.addView(buildPairingCard(), cardMargin());
        root.addView(buildAdbCard(), cardMargin());
        root.addView(buildLinksCard(), cardMargin());

        scroll.addView(root);
        container.addView(scroll, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        return container;
    }

    /** Big status hero: overall state + cloud and ADB rows together. */
    private LinearLayout buildHeroCard() {
        LinearLayout card = createCard("#111827", "#134E4A");

        heroHeadline = text("غير متصل", 21, "#CBD5E1", true);
        card.addView(heroHeadline);

        connectionSubtitle = text("جارٍ التحقق من الحالة…", 13, "#A9BCD4", false);
        LinearLayout.LayoutParams csLp = matchWrap();
        csLp.topMargin = dp(4);
        card.addView(connectionSubtitle, csLp);

        View divider = new View(this);
        divider.setBackgroundColor(0x26FFFFFF);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        divLp.topMargin = dp(14);
        divLp.bottomMargin = dp(12);
        card.addView(divider, divLp);

        connectionBadge = createBadge("غير مربوط", "#334155", "#CBD5E1");
        card.addView(heroStatusRow("الجسر السحابي", connectionBadge));

        adbStatusBadge = createBadge("غير مقترن", "#334155", "#CBD5E1");
        LinearLayout adbRow = heroStatusRow("ADB اللاسلكي (Shell)", adbStatusBadge);
        LinearLayout.LayoutParams adbRowLp = matchWrap();
        adbRowLp.topMargin = dp(8);
        card.addView(adbRow, adbRowLp);

        deviceIdLabel = text("", 11, "#5EEAD4", false);
        deviceIdLabel.setVisibility(View.GONE);
        LinearLayout.LayoutParams idLp = matchWrap();
        idLp.topMargin = dp(10);
        card.addView(deviceIdLabel, idLp);
        return card;
    }

    private LinearLayout heroStatusRow(String label, TextView badge) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(text(label, 14, "#E2E8F0", true), weightLp(1f));
        row.addView(badge);
        return row;
    }

    // Step 1: one-time permissions.
    private LinearLayout buildPermissionsCard() {
        LinearLayout card = createStepCard(step1, "لمرة واحدة فقط", false);

        PermRow acc = createPermissionRow(
                "رؤية الشاشة والتحكم",
                "فعّل «جسر الهاتف الذكي» في تسهيل الاستخدام",
                v -> openAccessibilitySettings());
        accStatusBadge = acc.badge;
        accActionBtn = acc.button;
        step1.body.addView(acc.row);

        PermRow files = createPermissionRow(
                "جميع الملفات",
                "تصفح وتعديل ورفع الملفات مباشرة",
                v -> openAllFilesSettings());
        filesStatusBadge = files.badge;
        filesActionBtn = files.button;
        step1.body.addView(files.row);
        return card;
    }

    private PermRow createPermissionRow(String title, String desc,
                                        View.OnClickListener onAction) {
        PermRow perm = new PermRow();
        perm.row = createSubRow();

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(text(title, 14, "#E2E8F0", true), weightLp(1f));
        perm.badge = createBadge("مطلوب", "#451A03", "#FDBA74");
        titleRow.addView(perm.badge);
        col.addView(titleRow);
        TextView descView = text(desc, 12, "#A9BCD4", false);
        LinearLayout.LayoutParams descLp = matchWrap();
        descLp.topMargin = dp(2);
        col.addView(descView, descLp);
        perm.row.addView(col, weightLp(1f));

        perm.button = createButton("تفعيل", "#0D9488", "#FFFFFF");
        perm.button.setMinWidth(dp(84));
        perm.button.setOnClickListener(onAction);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        btnLp.setMarginStart(dp(10));
        perm.row.addView(perm.button, btnLp);
        return perm;
    }

    // Step 2: cloud pairing (form) / paired actions.
    private LinearLayout buildPairingCard() {
        LinearLayout card = createStepCard(step2, "غير مربوط بعد", false);

        SharedPreferences prefs = getSharedPreferences(BridgeForegroundService.PREFS_NAME, MODE_PRIVATE);
        String defaultUrl = getString(R.string.default_server_url);
        String savedUrl = prefs.getString("serverUrl", defaultUrl);
        if (savedUrl.isEmpty() || savedUrl.contains("localhost")) {
            savedUrl = defaultUrl;
        }

        pairingFormBox = new LinearLayout(this);
        pairingFormBox.setOrientation(LinearLayout.VERTICAL);

        TextView codeLabel = text("رمز الربط من لوحة الويب (6 أرقام)", 13, "#CBD5E1", false);
        LinearLayout.LayoutParams lblLp = matchWrap();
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
        pairingCodeInput.setAutofillHints("oneTimeCode", "smsOTP");
        pairingCodeInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_YES);
        styleGlassInput(pairingCodeInput);
        pairingCodeInput.setPadding(dp(16), dp(12), dp(16), dp(12));
        pairingFormBox.addView(pairingCodeInput);

        // Server URL is advanced/rarely changed: behind an expander.
        Expander serverExpander = createExpander("رابط الخادم (متقدم)", false);
        pairingFormBox.addView(serverExpander.header);
        serverUrlInput = new EditText(this);
        serverUrlInput.setText(savedUrl);
        serverUrlInput.setTextColor(Color.parseColor("#CBD5E1"));
        serverUrlInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        serverUrlInput.setSingleLine(true);
        serverUrlInput.setMinHeight(dp(48));
        serverUrlInput.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        serverUrlInput.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        styleGlassInput(serverUrlInput);
        serverUrlInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        // Keep the Step 4 links/config in sync with the server URL above.
        serverUrlInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                refreshLinksUiState();
            }
        });
        serverExpander.body.addView(serverUrlInput);
        pairingFormBox.addView(serverExpander.body);

        pairButton = createButton("ربط الهاتف", "#0D9488", "#FFFFFF");
        LinearLayout.LayoutParams pairBtnLp = matchWrap();
        pairBtnLp.topMargin = dp(12);
        pairButton.setOnClickListener(v -> claimPairingCode());
        pairingFormBox.addView(pairButton, pairBtnLp);

        step2.body.addView(pairingFormBox);

        // Paired controls: one primary + a quiet secondary/danger row.
        pairedActionsRow = new LinearLayout(this);
        pairedActionsRow.setOrientation(LinearLayout.VERTICAL);
        pairedActionsRow.setVisibility(View.GONE);

        Button reconnectBtn = createButton("إعادة الاتصال", "#0D9488", "#FFFFFF");
        LinearLayout.LayoutParams actionLp = matchWrap();
        actionLp.topMargin = dp(12);
        reconnectBtn.setOnClickListener(v -> startBridgeService());
        pairedActionsRow.addView(reconnectBtn, actionLp);

        LinearLayout quietRow = new LinearLayout(this);
        quietRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams quietRowLp = matchWrap();
        quietRowLp.topMargin = dp(8);
        Button stopBtn = createButton("إيقاف مؤقت", "#1E293B", "#E2E8F0");
        stopBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        stopBtn.setOnClickListener(v -> stopBridgeService());
        quietRow.addView(stopBtn, weightLp(1f));
        Button unpairBtn = createButton("إلغاء الربط", "#450A0A", "#FCA5A5");
        unpairBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        unpairBtn.setContentDescription("إلغاء ربط الجهاز وإدخال رمز جديد");
        unpairBtn.setOnClickListener(v -> unpairDevice());
        LinearLayout.LayoutParams unpairLp = weightLp(1f);
        unpairLp.setMarginStart(dp(8));
        quietRow.addView(unpairBtn, unpairLp);
        pairedActionsRow.addView(quietRow, quietRowLp);

        step2.body.addView(pairedActionsRow);
        return card;
    }

    // Step 3: embedded ADB wireless.
    private LinearLayout buildAdbCard() {
        LinearLayout card = createStepCard(step3, "غير مقترن بعد", false);

        adbStatusSubtitle = text("", 13, "#A9BCD4", false);
        LinearLayout.LayoutParams subLp = matchWrap();
        subLp.topMargin = dp(10);
        step3.body.addView(adbStatusSubtitle, subLp);

        // Auto-fill pairing code toggle: ON = accessibility watcher active
        // whenever the pairing screen is detected in Settings (no arming).
        LinearLayout autoFillRow = new LinearLayout(this);
        autoFillRow.setOrientation(LinearLayout.HORIZONTAL);
        autoFillRow.setGravity(Gravity.CENTER_VERTICAL);
        autoFillRow.setMinimumHeight(dp(48));
        LinearLayout.LayoutParams autoFillLp = matchWrap();
        autoFillLp.topMargin = dp(6);
        autoFillRow.addView(text("التعبئة التلقائية للرمز", 14, "#E2E8F0", true),
                weightLp(1f));
        adbAutoFillSwitch = new Switch(this);
        adbAutoFillSwitch.setChecked(AdbManager.get(this).isAutoFillEnabled());
        adbAutoFillSwitch.setOnCheckedChangeListener((button, checked) -> {
            AdbManager.get(this).setAutoFillEnabled(checked);
            refreshAdbUiState();
        });
        autoFillRow.addView(adbAutoFillSwitch);
        step3.body.addView(autoFillRow, autoFillLp);

        TextView autoFillNote = text(
                "يعمل تلقائياً عند فتح شاشة رمز الإقران في الإعدادات — "
                        + "دون الحاجة لضغط «بدء الاقتران» أولاً.",
                12, "#A9BCD4", false);
        step3.body.addView(autoFillNote, matchWrap());

        // Live diagnostics: waiting / screen detected / captured / success /
        // failed+reason / accessibility off (persisted state + timestamp).
        adbAutoFillStatus = text("", 12, "#5EEAD4", false);
        step3.body.addView(adbAutoFillStatus, matchWrap());

        Button startPairingBtn = createButton("بدء الاقتران عبر الإشعار", "#0D9488", "#FFFFFF");
        LinearLayout.LayoutParams btnLp = matchWrap();
        btnLp.topMargin = dp(12);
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
            boolean autoFillReady = AdbManager.get(this).isAutoFillEnabled()
                    && BridgeAccessibilityService.isRunning();
            Toast.makeText(this, autoFillReady
                            ? "يعمل تلقائياً عند فتح شاشة رمز الإقران — افتحها وسيتم الاقتران دون كتابة"
                            : "تم إرسال إشعار الاقتران — أكمل من شاشة تصحيح Wi-Fi ثم اكتب الرمز في الإشعار",
                    Toast.LENGTH_LONG).show();
            refreshAdbUiState();
        });
        step3.body.addView(startPairingBtn, btnLp);

        Button probeBtn = createButton("فحص الاتصال", "#1E293B", "#E2E8F0");
        LinearLayout.LayoutParams probeLp = matchWrap();
        probeLp.topMargin = dp(8);
        probeBtn.setOnClickListener(v -> {
            probeBtn.setEnabled(false);
            probeBtn.setText("جاري الفحص…");
            AdbManager.get(this).probeAsync((ok, message) -> runOnUiThread(() -> {
                probeBtn.setEnabled(true);
                probeBtn.setText("فحص الاتصال");
                Toast.makeText(this, ok
                        ? "ADB متصل وجاهز ✓"
                        : "ADB غير متصل: " + message, Toast.LENGTH_LONG).show();
                refreshUiState();
            }));
        });
        step3.body.addView(probeBtn, probeLp);

        // Manual fallback, behind an expander.
        Expander manual = createExpander("اقتران يدوي احتياطي", false);
        step3.body.addView(manual.header);
        TextView manualNote = text(
                "إذا تعذر الإشعار — لاحظ أن مغادرة شاشة الرمز تلغيه عادةً.",
                12, "#A9BCD4", false);
        LinearLayout.LayoutParams noteLp = matchWrap();
        noteLp.bottomMargin = dp(8);
        manual.body.addView(manualNote, noteLp);

        LinearLayout manualRow = new LinearLayout(this);
        manualRow.setOrientation(LinearLayout.HORIZONTAL);
        adbManualCodeInput = new EditText(this);
        adbManualCodeInput.setHint("رمز 6 أرقام");
        adbManualCodeInput.setHintTextColor(Color.parseColor("#7E90AC"));
        adbManualCodeInput.setTextColor(Color.parseColor("#F8FAFC"));
        adbManualCodeInput.setGravity(Gravity.CENTER);
        adbManualCodeInput.setMinHeight(dp(48));
        adbManualCodeInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        adbManualCodeInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        adbManualCodeInput.setAutofillHints("oneTimeCode", "smsOTP");
        adbManualCodeInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_YES);
        styleGlassInput(adbManualCodeInput);
        adbManualCodeInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        manualRow.addView(adbManualCodeInput, weightLp(1f));

        adbManualPortInput = new EditText(this);
        adbManualPortInput.setHint("المنفذ (اختياري)");
        adbManualPortInput.setHintTextColor(Color.parseColor("#7E90AC"));
        adbManualPortInput.setTextColor(Color.parseColor("#F8FAFC"));
        adbManualPortInput.setGravity(Gravity.CENTER);
        adbManualPortInput.setMinHeight(dp(48));
        adbManualPortInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        adbManualPortInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(5)});
        styleGlassInput(adbManualPortInput);
        adbManualPortInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams portLp = weightLp(1f);
        portLp.setMarginStart(dp(8));
        manualRow.addView(adbManualPortInput, portLp);
        manual.body.addView(manualRow);

        adbManualPairBtn = createButton("اقتران يدوي", "#1E293B", "#E2E8F0");
        LinearLayout.LayoutParams manualBtnLp = matchWrap();
        manualBtnLp.topMargin = dp(8);
        adbManualPairBtn.setOnClickListener(v -> {
            String code = adbManualCodeInput.getText().toString().trim();
            String portText = adbManualPortInput.getText().toString().trim();
            int manualPort = 0;
            try {
                if (!portText.isEmpty()) manualPort = Integer.parseInt(portText);
            } catch (Exception ignored) {}
            adbManualPairBtn.setEnabled(false);
            adbManualPairBtn.setText("جاري الاقتران…");
            AdbManager.get(this).pairWithCodeAsync(code, manualPort, (ok, message) ->
                    runOnUiThread(() -> {
                        adbManualPairBtn.setEnabled(true);
                        adbManualPairBtn.setText("اقتران يدوي");
                        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                        refreshUiState();
                    }));
        });
        manual.body.addView(adbManualPairBtn, manualBtnLp);
        step3.body.addView(manual.body);

        // Long explanation, behind «التفاصيل».
        Expander details = createExpander("التفاصيل", false);
        step3.body.addView(details.header);
        TextView detailsText = text(
                "صلاحية ADB Shell الكاملة (UID 2000) من داخل التطبيق نفسه — بدون Shizuku "
                        + "ولا Termux ولا كمبيوتر.\n"
                        + "للاقتران: اضغط «بدء الاقتران عبر الإشعار»، فعّل «تصحيح Wi-Fi» "
                        + "في خيارات المطور، ثم «إقران الجهاز برمز الإقران»، واسحب شريط "
                        + "الإشعارات واكتب الرمز المكون من 6 أرقام في إشعار جسر الهاتف "
                        + "دون مغادرة الشاشة.\n"
                        + "التعبئة التلقائية: ما دام المفتاح مفعّلاً يعمل تلقائياً عند فتح "
                        + "شاشة رمز الإقران في الإعدادات — يُقرأ الرمز عبر خدمة تسهيل "
                        + "الاستخدام ويُتم الاقتران دون كتابة ودون ضغط «بدء الاقتران» "
                        + "أولاً، ولا يُرسل الرمز إلى الخادم أبداً. سطر الحالة أسفل "
                        + "المفتاح يعرض آخر حالة: بانتظار الشاشة، تم رصدها، تم التقاط "
                        + "الرمز، نجح، أو فشل مع السبب. عند الفشل يبقى المراقب نشطاً "
                        + "لالتقاط رمز جديد.",
                12, "#A9BCD4", false);
        detailsText.setLineSpacing(dp(3), 1f);
        details.body.addView(detailsText);
        step3.body.addView(details.body);
        return card;
    }

    /**
     * Step 4: direct tappable bridge links (always visible) + the permanent
     * MCP connection helper behind an expander. Adding phone-bridge once to
     * the agent's GLOBAL mcp_config.json (instead of per conversation) is
     * what keeps the phone reachable in every new chat/session.
     */
    private LinearLayout buildLinksCard() {
        LinearLayout card = createStepCard(step4, "روابط مباشرة + ربط دائم", true);

        // Dashboard: open (primary) + copy, URL tappable below.
        LinearLayout dashRow = new LinearLayout(this);
        dashRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams dashRowLp = matchWrap();
        dashRowLp.topMargin = dp(12);
        Button openDashboardBtn = createButton("فتح لوحة الجسر", "#0D9488", "#FFFFFF");
        openDashboardBtn.setOnClickListener(v ->
                openUrl(McpConfigHelper.dashboardUrl(effectiveServerUrl())));
        dashRow.addView(openDashboardBtn, weightLp(2f));
        Button copyDashboardBtn = createButton("نسخ", "#1E293B", "#E2E8F0");
        copyDashboardBtn.setContentDescription("نسخ رابط اللوحة");
        copyDashboardBtn.setOnClickListener(v -> copyToClipboard(
                "رابط لوحة PhoneBridge",
                McpConfigHelper.dashboardUrl(effectiveServerUrl()),
                "تم نسخ رابط اللوحة ✓"));
        LinearLayout.LayoutParams copyDashLp = weightLp(1f);
        copyDashLp.setMarginStart(dp(8));
        dashRow.addView(copyDashboardBtn, copyDashLp);
        step4.body.addView(dashRow, dashRowLp);

        linksDashboardUrl = createTappableUrlText();
        linksDashboardUrl.setOnClickListener(v ->
                openUrl(McpConfigHelper.dashboardUrl(effectiveServerUrl())));
        step4.body.addView(linksDashboardUrl);

        // MCP link: open + copy, URL tappable below.
        LinearLayout mcpRow = new LinearLayout(this);
        mcpRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams mcpRowLp = matchWrap();
        mcpRowLp.topMargin = dp(4);
        Button openMcpBtn = createButton("فتح رابط MCP", "#1E293B", "#E2E8F0");
        openMcpBtn.setOnClickListener(v ->
                openUrl(McpConfigHelper.mcpUrl(effectiveServerUrl())));
        mcpRow.addView(openMcpBtn, weightLp(2f));
        Button copyMcpBtn = createButton("نسخ", "#1E293B", "#E2E8F0");
        copyMcpBtn.setContentDescription("نسخ رابط MCP");
        copyMcpBtn.setOnClickListener(v -> copyToClipboard(
                "رابط MCP PhoneBridge",
                McpConfigHelper.mcpUrl(effectiveServerUrl()),
                "تم نسخ رابط MCP ✓"));
        LinearLayout.LayoutParams copyMcpLp = weightLp(1f);
        copyMcpLp.setMarginStart(dp(8));
        mcpRow.addView(copyMcpBtn, copyMcpLp);
        step4.body.addView(mcpRow, mcpRowLp);

        linksMcpUrl = createTappableUrlText();
        linksMcpUrl.setOnClickListener(v ->
                openUrl(McpConfigHelper.mcpUrl(effectiveServerUrl())));
        step4.body.addView(linksMcpUrl);

        // Permanent MCP setup: steps + key + config generator, one tap away.
        Expander mcp = createExpander("إعداد الربط الدائم MCP", true);
        step4.body.addView(mcp.header);

        TextView intro = text(
                "إذا قال وكيل في محادثة جديدة إنه غير متصل بهاتفك، أضف الجسر مرة واحدة "
                        + "في إعدادات MCP العامة عنده فيظهر في كل محادثة:",
                13, "#A9BCD4", false);
        mcp.body.addView(intro);

        TextView steps = text(
                "1) افتح لوحة الجسر بالزر أعلاه وسجّل الدخول، ثم ولّد مفتاح "
                        + "ربط pb_ من قسم مفاتيح API.\n"
                        + "2) الصق المفتاح في الحقل بالأسفل (اختياري — يبقى في الذاكرة فقط "
                        + "ولا يُحفظ في التطبيق).\n"
                        + "3) اضغط «نسخ mcp_config.json».\n"
                        + "4) الصقها مرة واحدة في ملف الإعدادات العام عند الوكيل: "
                        + "~/.gemini/config/mcp_config.json "
                        + "(في Antigravity: قائمة ⋮ ← MCP Servers ← View raw config، "
                        + "ولجلسات Remote/مساحة العمل: .agents/mcp_config.json).\n"
                        + "5) أعد تشغيل الوكيل أو حدّث قائمة MCP — بعدها يظهر phone-bridge "
                        + "في كل محادثة جديدة بدون إعادة ربط.",
                13, "#A9BCD4", false);
        steps.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams stepsLp = matchWrap();
        stepsLp.topMargin = dp(8);
        mcp.body.addView(steps, stepsLp);

        TextView warning = text(
                "⚠️ المفتاح pb_ يعني تحكماً كاملاً بهاتفك: لا تلصقه في أي محادثة، "
                        + "ولا ترفعه على GitHub، وعامله ككلمة مرور.",
                12, "#FDBA74", true);
        LinearLayout.LayoutParams warnLp = matchWrap();
        warnLp.topMargin = dp(10);
        mcp.body.addView(warning, warnLp);

        mcpApiKeyInput = new EditText(this);
        mcpApiKeyInput.setHint("الصق مفتاح pb_ هنا (اختياري)");
        mcpApiKeyInput.setHintTextColor(Color.parseColor("#7E90AC"));
        mcpApiKeyInput.setTextColor(Color.parseColor("#F8FAFC"));
        mcpApiKeyInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mcpApiKeyInput.setSingleLine(true);
        mcpApiKeyInput.setMinHeight(dp(48));
        mcpApiKeyInput.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        mcpApiKeyInput.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        mcpApiKeyInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        mcpApiKeyInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        styleGlassInput(mcpApiKeyInput);
        mcpApiKeyInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams keyLp = matchWrap();
        keyLp.topMargin = dp(12);
        mcp.body.addView(mcpApiKeyInput, keyLp);

        LinearLayout configRow = new LinearLayout(this);
        configRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams configRowLp = matchWrap();
        configRowLp.topMargin = dp(10);
        Button copyConfigBtn = createButton("نسخ mcp_config.json", "#0D9488", "#FFFFFF");
        copyConfigBtn.setOnClickListener(v -> {
            String key = mcpApiKeyInput.getText().toString();
            copyToClipboard(
                    "إعدادات MCP PhoneBridge",
                    McpConfigHelper.buildMcpConfigJson(effectiveServerUrl(), key),
                    McpConfigHelper.hasRealKey(key)
                            ? "تم نسخ الإعدادات مع مفتاحك — الصقها في mcp_config.json العام فقط"
                            : "تم نسخ الإعدادات — استبدل pb_YOUR_KEY بمفتاحك الحقيقي");
        });
        configRow.addView(copyConfigBtn, weightLp(2f));
        Button shareConfigBtn = createButton("مشاركة", "#1E293B", "#E2E8F0");
        shareConfigBtn.setContentDescription("مشاركة إعدادات MCP");
        shareConfigBtn.setOnClickListener(v -> {
            String key = mcpApiKeyInput.getText().toString();
            Intent share = new Intent(Intent.ACTION_SEND);
            share.setType("text/plain");
            share.putExtra(Intent.EXTRA_SUBJECT, "إعدادات MCP PhoneBridge");
            share.putExtra(Intent.EXTRA_TEXT,
                    McpConfigHelper.buildMcpConfigJson(effectiveServerUrl(), key));
            try {
                startActivity(Intent.createChooser(share, "مشاركة إعدادات MCP"));
            } catch (Exception e) {
                Toast.makeText(this, "تعذرت المشاركة على هذا الجهاز",
                        Toast.LENGTH_LONG).show();
            }
        });
        LinearLayout.LayoutParams shareLp = weightLp(1f);
        shareLp.setMarginStart(dp(8));
        configRow.addView(shareConfigBtn, shareLp);
        mcp.body.addView(configRow, configRowLp);

        step4.body.addView(mcp.body);
        refreshLinksUiState();
        return card;
    }

    /**
     * Step card shell: numbered circle (✓ when done) + title + one-line
     * summary + «عرض/إخفاء» chevron, then the collapsible body. When
     * alwaysVisible, there is no chevron and the body never collapses.
     */
    private LinearLayout createStepCard(StepSection section, String summaryText,
                                        boolean alwaysVisible) {
        LinearLayout card = createCard("#111827", "#1E293B");

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setMinimumHeight(dp(48));

        section.circle = text(String.valueOf(section.number), 14, "#CBD5E1", true);
        section.circle.setGravity(Gravity.CENTER);
        header.addView(section.circle, new LinearLayout.LayoutParams(dp(32), dp(32)));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.addView(text(section.title, 15, "#F1F5F9", true));
        section.summary = text(summaryText, 12, "#A9BCD4", false);
        titleCol.addView(section.summary);
        LinearLayout.LayoutParams titleLp = weightLp(1f);
        titleLp.setMarginStart(dp(10));
        header.addView(titleCol, titleLp);

        section.body = new LinearLayout(this);
        section.body.setOrientation(LinearLayout.VERTICAL);

        if (!alwaysVisible) {
            section.chevron = text("عرض ▾", 12, "#5EEAD4", true);
            section.chevron.setBackground(glassDrawable(
                    new int[]{0x24FFFFFF, 0x14FFFFFF}, dp(999), 0x40FFFFFF));
            section.chevron.setPadding(dp(10), dp(6), dp(10), dp(6));
            header.addView(section.chevron);
            header.setOnClickListener(v -> {
                boolean visible = section.body.getVisibility() == View.VISIBLE;
                section.userExpanded = !visible;
                applyStep(section);
            });
            section.body.setVisibility(View.GONE);
        }
        card.addView(header);
        card.addView(section.body);
        applyStep(section);
        return card;
    }

    /** Apply done/current styling + expand/collapse to one step. */
    private void applyStep(StepSection section) {
        if (section.circle == null) return;
        GradientDrawable circleBg;
        if (section.done) {
            section.circle.setText("✓");
            section.circle.setTextColor(Color.parseColor("#6EE7B7"));
            circleBg = glassDrawable(new int[]{0x596EE7B7, 0x336EE7B7}, dp(999), 0x806EE7B7);
        } else if (section.current) {
            section.circle.setText(String.valueOf(section.number));
            section.circle.setTextColor(Color.WHITE);
            circleBg = glassDrawable(
                    new int[]{Color.parseColor("#0D9488"), Color.parseColor("#22D3EE")},
                    dp(999), 0x59FFFFFF, GradientDrawable.Orientation.LEFT_RIGHT);
        } else {
            section.circle.setText(String.valueOf(section.number));
            section.circle.setTextColor(Color.parseColor("#A9BCD4"));
            circleBg = glassDrawable(new int[]{0x24FFFFFF, 0x14FFFFFF}, dp(999), 0x40FFFFFF);
        }
        circleBg.setShape(GradientDrawable.OVAL);
        section.circle.setBackground(circleBg);
        if (section.summary != null) {
            section.summary.setTextColor(Color.parseColor(
                    section.done ? "#5EEAD4" : "#A9BCD4"));
        }
        if (section.chevron != null && section.body != null) {
            boolean visible = section.userExpanded != null
                    ? section.userExpanded : section.autoExpand;
            section.body.setVisibility(visible ? View.VISIBLE : View.GONE);
            section.chevron.setText(visible ? "إخفاء ▴" : "عرض ▾");
        }
    }

    /** Disclosure row («التفاصيل» etc.), collapsed by default. */
    private Expander createExpander(String title, boolean prominent) {
        Expander expander = new Expander();
        expander.header = new LinearLayout(this);
        expander.header.setOrientation(LinearLayout.HORIZONTAL);
        expander.header.setGravity(Gravity.CENTER_VERTICAL);
        expander.header.setMinimumHeight(dp(48));
        LinearLayout.LayoutParams headerLp = matchWrap();
        headerLp.topMargin = dp(10);
        expander.header.setLayoutParams(headerLp);
        if (prominent) {
            expander.header.setBackground(glassDrawable(
                    new int[]{0x24FFFFFF, 0x14FFFFFF}, dp(16), 0x40FFFFFF));
            expander.header.setPadding(dp(14), dp(8), dp(14), dp(8));
        }
        expander.header.addView(
                text(title, prominent ? 14 : 13,
                        prominent ? "#E2E8F0" : "#A9BCD4", true),
                weightLp(1f));
        expander.chevron = text("▾", 14, "#5EEAD4", true);
        expander.header.addView(expander.chevron);

        expander.body = new LinearLayout(this);
        expander.body.setOrientation(LinearLayout.VERTICAL);
        expander.body.setPadding(0, dp(8), 0, 0);
        expander.body.setVisibility(View.GONE);

        expander.header.setOnClickListener(v -> {
            expander.expanded = !expander.expanded;
            expander.body.setVisibility(expander.expanded ? View.VISIBLE : View.GONE);
            expander.chevron.setText(expander.expanded ? "▴" : "▾");
        });
        return expander;
    }

    private TextView createTappableUrlText() {
        TextView tv = new TextView(this);
        tv.setTextColor(Color.parseColor("#5EEAD4"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        tv.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        tv.setMinHeight(dp(48));
        tv.setPaintFlags(tv.getPaintFlags() | Paint.UNDERLINE_TEXT_FLAG);
        tv.setPadding(dp(4), dp(4), dp(4), dp(4));
        return tv;
    }

    // ------------------------------------------------------------- refresh

    /** Saved/default server URL, honoring a live edit in the Step 2 field. */
    private String effectiveServerUrl() {
        String defaultUrl = getString(R.string.default_server_url);
        String candidate = "";
        if (serverUrlInput != null) {
            candidate = serverUrlInput.getText().toString().trim();
        }
        if (candidate.isEmpty()) {
            SharedPreferences prefs =
                    getSharedPreferences(BridgeForegroundService.PREFS_NAME, MODE_PRIVATE);
            candidate = prefs.getString("serverUrl", defaultUrl).trim();
        }
        if (candidate.isEmpty() || candidate.contains("localhost")) {
            candidate = defaultUrl;
        }
        return McpConfigHelper.normalizeServerUrl(candidate);
    }

    private void refreshLinksUiState() {
        if (linksDashboardUrl == null || linksMcpUrl == null) return;
        String serverUrl = effectiveServerUrl();
        linksDashboardUrl.setText(McpConfigHelper.dashboardUrl(serverUrl));
        linksMcpUrl.setText(McpConfigHelper.mcpUrl(serverUrl));
    }

    private void openUrl(String url) {
        if (url == null || url.isEmpty()) {
            Toast.makeText(this, "رابط الخادم فارغ — تحقق من الخطوة 2",
                    Toast.LENGTH_LONG).show();
            return;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            Toast.makeText(this, "تعذر فتح الرابط: " + url, Toast.LENGTH_LONG).show();
        }
    }

    private void copyToClipboard(String label, String text, String toastMessage) {
        ClipboardManager clipboard =
                (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) {
            Toast.makeText(this, "الحافظة غير متاحة على هذا الجهاز",
                    Toast.LENGTH_LONG).show();
            return;
        }
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text));
        Toast.makeText(this, toastMessage, Toast.LENGTH_LONG).show();
    }

    /** Simple relative time for the auto-fill diagnostics line. */
    private static String relativeTimeLabel(long atMs) {
        long seconds = Math.max(0, (System.currentTimeMillis() - atMs) / 1000);
        if (seconds < 5) return "الآن";
        if (seconds < 60) return "قبل " + seconds + " ثانية";
        long minutes = seconds / 60;
        if (minutes < 60) return "قبل " + minutes + " دقيقة";
        return new java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
                .format(new java.util.Date(atMs));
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
            stateAdbPaired = paired;
            stateAdbConnected = connected;
            if (connected) {
                styleBadge(adbStatusBadge, "متصل ●", "#064E3B", "#6EE7B7");
                step3.summary.setText("متصل — Shell جاهز");
                adbStatusSubtitle.setText(
                        "Shell جاهز (UID 2000) عبر المنفذ " + connectPort
                                + " — جرّب من اللوحة: id");
            } else if (paired) {
                styleBadge(adbStatusBadge, "مقترن — غير متصل", "#451A03", "#FDBA74");
                step3.summary.setText("مقترن — غير متصل");
                adbStatusSubtitle.setText(
                        "الاقتران محفوظ — فعّل «تصحيح Wi-Fi» وسيتصل تلقائياً"
                                + (connectPort > 0 ? " (آخر منفذ: " + connectPort + ")" : "")
                                + (error.isEmpty() ? "" : "\nآخر خطأ: " + error));
            } else {
                styleBadge(adbStatusBadge, "غير مقترن", "#334155", "#CBD5E1");
                step3.summary.setText("غير مقترن بعد");
                adbStatusSubtitle.setText(
                        "Shell كامل (UID 2000) بدون كمبيوتر — اضغط «بدء الاقتران» واتبع الإشعار."
                                + (pairingPort > 0
                                        ? "\nتم اكتشاف منفذ الاقتران: " + pairingPort : ""));
            }
            if (adbAutoFillSwitch != null
                    && adbAutoFillSwitch.isChecked() != manager.isAutoFillEnabled()) {
                adbAutoFillSwitch.setChecked(manager.isAutoFillEnabled());
            }
            if (adbAutoFillStatus != null) {
                if (!manager.isAutoFillEnabled()) {
                    adbAutoFillStatus.setText("متوقفة — اكتب الرمز في الإشعار يدوياً.");
                    adbAutoFillStatus.setTextColor(Color.parseColor("#A9BCD4"));
                } else if (!BridgeAccessibilityService.isRunning()) {
                    // Persist it too (write-on-change only, so no broadcast
                    // loop), and point at the Step 1 enable button.
                    manager.setAutoFillState(
                            AdbManager.AUTO_FILL_ACCESSIBILITY_OFF, "");
                    adbAutoFillStatus.setText(
                            "خدمة تسهيل الاستخدام غير مفعّلة — فعّلها من الخطوة 1 "
                                    + "لتعمل التعبئة التلقائية (الرد من الإشعار يعمل بدونها).");
                    adbAutoFillStatus.setTextColor(Color.parseColor("#FDBA74"));
                } else {
                    String state = manager.getAutoFillState();
                    if (state.isEmpty()
                            || AdbManager.AUTO_FILL_ACCESSIBILITY_OFF.equals(state)
                            || AdbManager.AUTO_FILL_DISABLED.equals(state)) {
                        manager.setAutoFillState(AdbManager.AUTO_FILL_WAITING, "");
                        state = AdbManager.AUTO_FILL_WAITING;
                    }
                    String label = manager.getAutoFillStateLabel();
                    long at = manager.getAutoFillStateAt();
                    if (at > 0 && !AdbManager.AUTO_FILL_WAITING.equals(state)) {
                        label += " • " + relativeTimeLabel(at);
                    }
                    adbAutoFillStatus.setText(label);
                    adbAutoFillStatus.setTextColor(Color.parseColor(
                            AdbManager.AUTO_FILL_FAILED.equals(state) ? "#FCA5A5"
                                    : AdbManager.AUTO_FILL_SUCCESS.equals(state)
                                            ? "#6EE7B7" : "#5EEAD4"));
                }
            }
        } catch (Exception ignored) {}
        updateHeroAndSteps();
    }

    private void refreshUiState() {
        stateAccOk = isAccessibilityServiceEnabled();
        if (stateAccOk) {
            styleBadge(accStatusBadge, "مفعّل ✓", "#064E3B", "#6EE7B7");
            accActionBtn.setText("جاهز");
            accActionBtn.setBackground(glassButtonDrawable("#1E293B"));
        } else {
            styleBadge(accStatusBadge, "مطلوب", "#451A03", "#FDBA74");
            accActionBtn.setText("تفعيل");
            accActionBtn.setBackground(glassButtonDrawable("#0D9488"));
        }

        stateFilesOk = FileBridge.hasStoragePermission();
        if (stateFilesOk) {
            styleBadge(filesStatusBadge, "مفعّل ✓", "#064E3B", "#6EE7B7");
            filesActionBtn.setText("جاهز");
            filesActionBtn.setBackground(glassButtonDrawable("#1E293B"));
        } else {
            styleBadge(filesStatusBadge, "مطلوب", "#451A03", "#FDBA74");
            filesActionBtn.setText("تفعيل");
            filesActionBtn.setBackground(glassButtonDrawable("#0D9488"));
        }
        if (stateAccOk && stateFilesOk) {
            step1.summary.setText("الشاشة ✓ • الملفات ✓");
        } else if (!stateAccOk && !stateFilesOk) {
            step1.summary.setText("ينقص: الشاشة والملفات");
        } else {
            step1.summary.setText(stateAccOk
                    ? "الشاشة ✓ • ينقص: الملفات" : "ينقص: الشاشة • الملفات ✓");
        }

        SharedPreferences prefs = getSharedPreferences(BridgeForegroundService.PREFS_NAME, MODE_PRIVATE);
        String deviceId = prefs.getString("deviceId", "");
        statePaired = !deviceId.isEmpty();
        stateCloudConnected = false;
        stateCloudConnecting = false;

        if (statePaired) {
            pairingFormBox.setVisibility(View.GONE);
            pairedActionsRow.setVisibility(View.VISIBLE);
            deviceIdLabel.setVisibility(View.VISIBLE);
            deviceIdLabel.setText("معرّف الجهاز: " + deviceId + " • الأوامر المنفذة: " + BridgeForegroundService.getCommandCount());

            String st = BridgeForegroundService.getConnectionState();
            if ("connected".equals(st)) {
                stateCloudConnected = true;
                styleBadge(connectionBadge, "متصل ●", "#064E3B", "#6EE7B7");
                step2.summary.setText("مربوط ومتصل");
            } else if ("connecting".equals(st) || "reconnecting".equals(st)) {
                stateCloudConnecting = true;
                styleBadge(connectionBadge, "جاري الاتصال…", "#451A03", "#FDBA74");
                step2.summary.setText("مربوط — جاري الاتصال");
            } else {
                styleBadge(connectionBadge, "متوقف", "#334155", "#CBD5E1");
                step2.summary.setText("مربوط — متوقف");
            }
        } else {
            pairingFormBox.setVisibility(View.VISIBLE);
            pairedActionsRow.setVisibility(View.GONE);
            deviceIdLabel.setVisibility(View.GONE);
            styleBadge(connectionBadge, "غير مربوط", "#334155", "#CBD5E1");
            step2.summary.setText("غير مربوط بعد");
        }
        refreshAdbUiState(); // also updates hero + step states
        refreshLinksUiState();
    }

    /**
     * Hero headline/subtitle + step done/current/auto-expand, from the last
     * known state. The first incomplete step is "current" and auto-expands;
     * completed steps collapse unless the user manually toggled them.
     */
    private void updateHeroAndSteps() {
        if (heroHeadline == null) return;
        boolean permOk = stateAccOk && stateFilesOk;

        step1.done = permOk;
        step2.done = statePaired;
        step3.done = stateAdbConnected;
        step4.done = statePaired;
        step1.current = !permOk;
        step2.current = permOk && !statePaired;
        step3.current = permOk && statePaired && !stateAdbConnected;
        step4.current = false;
        step1.autoExpand = step1.current;
        step2.autoExpand = step2.current;
        step3.autoExpand = step3.current;
        applyStep(step1);
        applyStep(step2);
        applyStep(step3);
        applyStep(step4);

        String headline;
        String headlineColor;
        String subtitle;
        if (!permOk) {
            headline = "يحتاج إجراء";
            headlineColor = "#FDBA74";
            subtitle = "الخطوة 1: فعّل الصلاحيات الناقصة";
        } else if (!statePaired) {
            headline = "غير متصل";
            headlineColor = "#CBD5E1";
            subtitle = "الخطوة 2: أدخل رمز الربط من لوحة الويب";
        } else if (stateCloudConnecting) {
            headline = "جاري الاتصال…";
            headlineColor = "#FDBA74";
            subtitle = "الاتصال بالخادم السحابي قيد التقدم";
        } else if (stateCloudConnected && stateAdbConnected) {
            headline = "متصل وجاهز ✓";
            headlineColor = "#6EE7B7";
            subtitle = BridgeForegroundService.getLastActivitySummary();
            if (subtitle == null || subtitle.isEmpty()) subtitle = "كل شيء يعمل";
        } else if (stateCloudConnected) {
            headline = "متصل";
            headlineColor = "#6EE7B7";
            subtitle = stateAdbPaired
                    ? "الجسر يعمل — ADB مقترن لكن غير متصل (الخطوة 3)"
                    : "الجسر يعمل — ADB غير مقترن بعد (الخطوة 3)";
        } else {
            headline = "يحتاج إجراء";
            headlineColor = "#FDBA74";
            subtitle = "مربوط لكن متوقف — وسّع الخطوة 2 واضغط «إعادة الاتصال»";
        }
        heroHeadline.setText(headline);
        heroHeadline.setTextColor(Color.parseColor(headlineColor));
        connectionSubtitle.setText(subtitle);
    }

    // ------------------------------------------------------------- actions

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
        pairButton.setText("جاري الربط…");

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
                    pairButton.setText("ربط الهاتف");
                    pairingCodeInput.setText("");
                    Toast.makeText(this, "تم ربط الهاتف بنجاح! يعمل الجسر الآن تلقائياً.", Toast.LENGTH_LONG).show();
                    startBridgeService();
                    refreshUiState();
                });
            } catch (Exception e) {
                final String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                runOnUiThread(() -> {
                    pairButton.setEnabled(true);
                    pairButton.setText("ربط الهاتف");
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

    // ------------------------------------------------------- view factories

    private TextView text(String value, int sp, String colorHex, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(value);
        tv.setTextColor(Color.parseColor(colorHex));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams weightLp(float weight) {
        return new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, weight);
    }

    private LinearLayout createCard(String bgHex, String borderHex) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        // Frosted glass: translucent white gradient, hairline light border,
        // large radius. The hero card keeps a teal-tinted border.
        int stroke = "#134E4A".equals(borderHex) ? 0x662DD4BF : 0x33FFFFFF;
        card.setBackground(glassDrawable(
                new int[]{0x2BFFFFFF, 0x17FFFFFF, 0x0FFFFFFF}, dp(22), stroke));
        int p = dp(16);
        card.setPadding(p, p, p, p);
        card.setElevation(dp(12));
        return card;
    }

    private LinearLayout.LayoutParams cardMargin() {
        LinearLayout.LayoutParams lp = matchWrap();
        lp.bottomMargin = dp(12);
        return lp;
    }

    private LinearLayout createSubRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(glassDrawable(
                new int[]{0x1FFFFFFF, 0x0DFFFFFF}, dp(16), 0x2EFFFFFF));
        int p = dp(12);
        row.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = dp(10);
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
        btn.setPadding(dp(14), dp(10), dp(14), dp(10));
        btn.setMinHeight(dp(48));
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
                    dp(14), 0x59FFFFFF, GradientDrawable.Orientation.LEFT_RIGHT);
            pressed = glassDrawable(new int[]{Color.parseColor("#0F766E"),
                    Color.parseColor("#0891B2")},
                    dp(14), 0x59FFFFFF, GradientDrawable.Orientation.LEFT_RIGHT);
            disabled = glassDrawable(new int[]{0x660D9488, 0x6606B6D4},
                    dp(14), 0x33FFFFFF, GradientDrawable.Orientation.LEFT_RIGHT);
        } else if ("#450A0A".equals(bgHex)) {
            normal = glassDrawable(new int[]{0x40EF4444, 0x26EF4444}, dp(14), 0x66F87171);
            pressed = glassDrawable(new int[]{0x59EF4444, 0x40EF4444}, dp(14), 0x80F87171);
            disabled = glassDrawable(new int[]{0x26EF4444, 0x1AEF4444}, dp(14), 0x40F87171);
        } else {
            normal = glassDrawable(new int[]{0x24FFFFFF, 0x14FFFFFF}, dp(14), 0x40FFFFFF);
            pressed = glassDrawable(new int[]{0x38FFFFFF, 0x24FFFFFF}, dp(14), 0x59FFFFFF);
            disabled = glassDrawable(new int[]{0x14FFFFFF, 0x0DFFFFFF}, dp(14), 0x26FFFFFF);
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
        gd.setCornerRadius(dp(14));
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
