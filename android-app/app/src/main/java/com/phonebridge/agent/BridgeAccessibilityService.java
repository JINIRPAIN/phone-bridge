package com.phonebridge.agent;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

public class BridgeAccessibilityService extends AccessibilityService {
    private static volatile BridgeAccessibilityService instance;
    private volatile String activePackage = "";
    // Auto-fill pairing watcher state (code itself is never stored/logged;
    // only its hash, for dedupe).
    private static final long AUTO_FILL_SCAN_THROTTLE_MS = 600;
    private static final long AUTO_FILL_RESCAN_MS = 900;
    /** Exact failed code is not retried for this long; a fresh code is. */
    private static final long AUTO_FILL_FAILED_DEDUPE_MS = 60_000;
    /**
     * Exact succeeded code is not re-paired for this long. Re-pairing with a
     * fresh code (reopening the pairing screen) is always allowed, even when
     * already paired — but the same code still on screen after success must
     * not loop.
     */
    private static final long AUTO_FILL_SUCCESS_DEDUPE_MS = 10 * 60_000;
    private static final int AUTO_FILL_MAX_NODES = 600;
    private static final int AUTO_FILL_MAX_DEPTH = 40;
    private static final int AUTO_FILL_MAX_TEXTS = 800;

    // scanAutoFill outcomes.
    private static final int SCAN_NO_SETTINGS = 0;
    private static final int SCAN_NO_CODE = 1;
    private static final int SCAN_DEDUPED = 2;
    private static final int SCAN_STARTED = 3;

    private volatile long lastAutoFillScanMs = 0;
    private volatile int lastAutoFillCodeHash = 0;
    private volatile long lastAutoFillAttemptMs = 0;
    private volatile boolean lastAutoFillSucceeded = false;
    private volatile boolean autoFillPairingInFlight = false;
    private final Handler autoFillHandler = new Handler(Looper.getMainLooper());
    private volatile boolean autoFillRescanScheduled = false;
    private volatile long lastScreenshotTimeMs = 0;
    private volatile JSONObject cachedScreenshot = null;

    public static BridgeAccessibilityService getInstance() {
        return instance;
    }

    public static boolean isRunning() {
        return instance != null;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        try {
            AdbManager manager = AdbManager.get(this);
            String state = manager.getAutoFillState();
            if (manager.isAutoFillEnabled()
                    && (state.isEmpty()
                            || AdbManager.AUTO_FILL_ACCESSIBILITY_OFF.equals(state)
                            || AdbManager.AUTO_FILL_DISABLED.equals(state))) {
                manager.setAutoFillState(AdbManager.AUTO_FILL_WAITING, "");
            }
        } catch (Exception ignored) {}
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        String pkg = event.getPackageName() != null
                ? event.getPackageName().toString() : "";
        String previousPackage = activePackage;
        if (!pkg.isEmpty()) {
            activePackage = pkg;
        }
        maybeAutoFillPairingCode(pkg, previousPackage, event);
    }

    /**
     * Toggle ON = watcher active whenever the pairing screen is detected in
     * Settings: no arming tap is required, and re-pairing while already
     * paired is legitimate. Guards: toggle enabled, this service running
     * (implicitly), no pairing already in progress, exact-code dedupe, and
     * Settings-like packages only. The code goes only to the local adbd
     * pairing connection: never logged, stored, or sent to the cloud server.
     * The notification inline reply remains as a manual fallback.
     */
    private void maybeAutoFillPairingCode(String pkg, String previousPackage,
                                          AccessibilityEvent event) {
        try {
            int type = event.getEventType();
            if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                    && type != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                    && type != AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
                return;
            }
            AdbManager manager = AdbManager.get(this);
            if (!manager.isAutoFillEnabled()) return;
            // A dialog from another package (e.g. SystemUI) can sit over the
            // Settings pairing screen: keep watching while either the new or
            // the previous foreground package is Settings. The scan itself
            // only reads Settings-like windows.
            if (!isSettingsPackage(pkg) && !isSettingsPackage(previousPackage)
                    && !isSettingsPackage(activePackage)) {
                if (AdbManager.AUTO_FILL_SCREEN_DETECTED.equals(
                        manager.getAutoFillState())) {
                    manager.setAutoFillState(AdbManager.AUTO_FILL_WAITING, "");
                }
                return;
            }
            if (manager.isPairingInProgress() || autoFillPairingInFlight) {
                scheduleAutoFillRescan(manager);
                return;
            }
            long now = System.currentTimeMillis();
            if (now - lastAutoFillScanMs < AUTO_FILL_SCAN_THROTTLE_MS) {
                scheduleAutoFillRescan(manager);
                return;
            }
            List<String> eventTexts = new ArrayList<>();
            if (isSettingsPackage(pkg)) {
                if (event.getText() != null) {
                    for (CharSequence t : event.getText()) {
                        if (t != null && t.toString().trim().length() > 0) {
                            eventTexts.add(t.toString());
                        }
                    }
                }
                CharSequence desc = event.getContentDescription();
                if (desc != null && desc.toString().trim().length() > 0) {
                    eventTexts.add(desc.toString());
                }
            }
            int outcome = scanAutoFill(manager, eventTexts, event);
            if (outcome != SCAN_NO_SETTINGS) {
                // The code may populate a moment after the window opens (or
                // a fresh code may replace a failed one) with no further
                // accessibility event: rescan periodically while a Settings
                // window stays in the foreground.
                scheduleAutoFillRescan(manager);
            }
        } catch (Exception ignored) {
            // Auto-fill is best-effort; notification reply remains as fallback.
        }
    }

    private synchronized void scheduleAutoFillRescan(AdbManager manager) {
        if (autoFillRescanScheduled) return;
        autoFillRescanScheduled = true;
        autoFillHandler.postDelayed(() -> {
            autoFillRescanScheduled = false;
            try {
                if (!manager.isAutoFillEnabled()) return;
                if (manager.isPairingInProgress() || autoFillPairingInFlight) {
                    scheduleAutoFillRescan(manager);
                    return;
                }
                if (scanAutoFill(manager, new ArrayList<>(), null)
                        != SCAN_NO_SETTINGS) {
                    scheduleAutoFillRescan(manager);
                }
            } catch (Exception ignored) {}
        }, AUTO_FILL_RESCAN_MS);
    }

    /**
     * One scan of every Settings-like window. Returns SCAN_NO_SETTINGS when
     * no Settings window is in the foreground (caller stops rescanning).
     */
    private int scanAutoFill(AdbManager manager, List<String> texts,
                             AccessibilityEvent event) {
        lastAutoFillScanMs = System.currentTimeMillis();
        boolean sawSettingsWindow = collectAllWindowTexts(texts, event);
        if (!sawSettingsWindow && texts.isEmpty()) {
            if (AdbManager.AUTO_FILL_SCREEN_DETECTED.equals(
                    manager.getAutoFillState())) {
                manager.setAutoFillState(AdbManager.AUTO_FILL_WAITING, "");
            }
            return SCAN_NO_SETTINGS;
        }
        AdbPairingCodeParser.Result result = AdbPairingCodeParser.parse(texts);
        if (result == null) {
            if (hasPairingScreenHint(texts)) {
                // Pairing screen/dialog is up but no code parsed yet.
                String state = manager.getAutoFillState();
                if (!AdbManager.AUTO_FILL_CAPTURED.equals(state)
                        && !AdbManager.AUTO_FILL_FAILED.equals(state)
                        && !AdbManager.AUTO_FILL_SUCCESS.equals(state)) {
                    manager.setAutoFillState(
                            AdbManager.AUTO_FILL_SCREEN_DETECTED, "");
                }
            } else if (AdbManager.AUTO_FILL_SCREEN_DETECTED.equals(
                    manager.getAutoFillState())) {
                manager.setAutoFillState(AdbManager.AUTO_FILL_WAITING, "");
            }
            return SCAN_NO_CODE;
        }

        long now = System.currentTimeMillis();
        int codeHash = result.code.hashCode();
        if (codeHash == lastAutoFillCodeHash) {
            long dedupeMs = lastAutoFillSucceeded
                    ? AUTO_FILL_SUCCESS_DEDUPE_MS : AUTO_FILL_FAILED_DEDUPE_MS;
            if (now - lastAutoFillAttemptMs < dedupeMs) {
                return SCAN_DEDUPED; // same code; wait for a fresh one
            }
        }
        lastAutoFillCodeHash = codeHash;
        lastAutoFillAttemptMs = now;
        lastAutoFillSucceeded = false;
        autoFillPairingInFlight = true;
        manager.setAutoFillState(AdbManager.AUTO_FILL_CAPTURED, "");
        final String code = result.code;
        manager.postPairingNotification("تم التقاط رمز الاقتران تلقائياً",
                "تم التقاط الرمز، جارٍ الاقتران…", false, false);
        manager.pairWithCodeAsync(code, result.port, result.host, true,
                (ok, message) -> {
                    autoFillPairingInFlight = false;
                    // AdbManager already persisted success / failed+reason.
                    // Keep the hash: a succeeded code must not re-pair while
                    // it stays on screen; a failed code is deduped ~60s
                    // while the watcher stays active for a fresh code.
                    lastAutoFillSucceeded = ok;
                    lastAutoFillAttemptMs = System.currentTimeMillis();
                    if (manager.isAutoFillEnabled()) {
                        scheduleAutoFillRescan(manager);
                    }
                });
        return SCAN_STARTED;
    }

    private static boolean isSettingsPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String p = pkg.toLowerCase();
        return p.equals("com.android.settings")
                || p.endsWith(".settings")
                || p.contains("settings");
    }

    /**
     * Pairing-screen hint for diagnostics when no code parsed yet: the
     * parser's own context check (pairing keywords or a valid IP:port
     * endpoint). A successful parse remains the primary signal.
     */
    private static boolean hasPairingScreenHint(List<String> texts) {
        return AdbPairingCodeParser.hasPairingContext(texts);
    }

    /**
     * Collects texts from ALL windows (the pairing UI on HyperOS and other
     * ROMs is often a dialog window, not the active window), plus the active
     * window root and the event source as fallbacks. Only Settings-like
     * window roots are read. Node text/contentDescription is included even
     * when the node is not visible to the user, as long as it is non-empty
     * (dialog windows report invisible nodes). Bounded nodes/depth/texts;
     * every obtained node/window is recycled.
     *
     * @return true when at least one Settings-like window was present
     */
    private boolean collectAllWindowTexts(List<String> out,
                                          AccessibilityEvent event) {
        boolean sawSettingsWindow = false;
        Set<Integer> scannedWindowIds = new HashSet<>();
        int[] nodeBudget = {AUTO_FILL_MAX_NODES};

        // Active window first: its texts lead, so single-digit code views
        // stay contiguous for the parser.
        AccessibilityNodeInfo activeRoot = null;
        try {
            activeRoot = getRootInActiveWindow();
        } catch (Exception ignored) {}
        if (activeRoot != null) {
            try {
                if (isSettingsRoot(activeRoot)) {
                    sawSettingsWindow = true;
                    scannedWindowIds.add(activeRoot.getWindowId());
                    collectNodeTexts(activeRoot, out, nodeBudget);
                }
            } finally {
                activeRoot.recycle();
            }
        }

        List<AccessibilityWindowInfo> windows = null;
        try {
            windows = getWindows();
        } catch (Exception ignored) {}
        if (windows != null) {
            for (AccessibilityWindowInfo window : windows) {
                if (window == null) continue;
                AccessibilityNodeInfo root = null;
                try {
                    root = window.getRoot();
                    if (root != null && isSettingsRoot(root)) {
                        sawSettingsWindow = true;
                        if (scannedWindowIds.add(root.getWindowId())
                                && nodeBudget[0] > 0) {
                            collectNodeTexts(root, out, nodeBudget);
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (root != null) root.recycle();
                    window.recycle();
                }
            }
        }

        // Event source subtree: last resort when window roots are missing.
        if (event != null && nodeBudget[0] > 0
                && isSettingsPackage(event.getPackageName() != null
                        ? event.getPackageName().toString() : "")) {
            AccessibilityNodeInfo source = null;
            try {
                source = event.getSource();
                if (source != null
                        && scannedWindowIds.add(source.getWindowId())) {
                    sawSettingsWindow = true;
                    collectNodeTexts(source, out, nodeBudget);
                }
            } catch (Exception ignored) {
            } finally {
                if (source != null) source.recycle();
            }
        }
        return sawSettingsWindow;
    }

    private boolean isSettingsRoot(AccessibilityNodeInfo root) {
        CharSequence pkg = root.getPackageName();
        if (pkg != null && pkg.length() > 0) {
            return isSettingsPackage(pkg.toString());
        }
        // Package unknown: only trust it while Settings is foreground.
        return isSettingsPackage(activePackage);
    }

    private static final class NodeFrame {
        final AccessibilityNodeInfo node;
        final int depth;
        /** True for frames we obtained via getChild and must recycle. */
        final boolean owned;
        NodeFrame(AccessibilityNodeInfo node, int depth, boolean owned) {
            this.node = node;
            this.depth = depth;
            this.owned = owned;
        }
    }

    /**
     * Iterative DFS pre-order (preserves on-screen order for the parser's
     * single-digit-run detection). The root itself is recycled by the
     * caller; children obtained here are recycled here.
     */
    private void collectNodeTexts(AccessibilityNodeInfo root, List<String> out,
                                  int[] nodeBudget) {
        ArrayDeque<NodeFrame> stack = new ArrayDeque<>();
        stack.push(new NodeFrame(root, 0, false));
        while (!stack.isEmpty()) {
            NodeFrame frame = stack.pop();
            AccessibilityNodeInfo node = frame.node;
            try {
                if (nodeBudget[0]-- <= 0
                        || out.size() >= AUTO_FILL_MAX_TEXTS) {
                    continue;
                }
                // Deliberately no isVisibleToUser() gate: pairing dialogs
                // on some ROMs expose their code through invisible nodes.
                addNodeText(out, node.getText());
                addNodeText(out, node.getContentDescription());
                addNodeText(out, node.getHintText());
                addNodeText(out, node.getStateDescription());
                if (frame.depth < AUTO_FILL_MAX_DEPTH) {
                    int count = node.getChildCount();
                    // Push reversed so children pop in original order.
                    List<AccessibilityNodeInfo> children = new ArrayList<>();
                    for (int i = 0; i < count
                            && children.size() < AUTO_FILL_MAX_NODES; i++) {
                        AccessibilityNodeInfo child = null;
                        try {
                            child = node.getChild(i);
                        } catch (Exception ignored) {}
                        if (child != null) children.add(child);
                    }
                    for (int i = children.size() - 1; i >= 0; i--) {
                        stack.push(new NodeFrame(
                                children.get(i), frame.depth + 1, true));
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (frame.owned) node.recycle();
            }
        }
    }

    private static void addNodeText(List<String> out, CharSequence text) {
        if (text != null && out.size() < AUTO_FILL_MAX_TEXTS
                && text.toString().trim().length() > 0) {
            out.add(text.toString());
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        instance = null;
        noteAccessibilityOff();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        instance = null;
        autoFillHandler.removeCallbacksAndMessages(null);
        autoFillRescanScheduled = false;
        noteAccessibilityOff();
        super.onDestroy();
    }

    private void noteAccessibilityOff() {
        try {
            AdbManager manager = AdbManager.get(this);
            if (manager.isAutoFillEnabled()) {
                manager.setAutoFillState(
                        AdbManager.AUTO_FILL_ACCESSIBILITY_OFF, "");
            }
        } catch (Exception ignored) {}
    }

    public String getActivePackage() {
        return activePackage;
    }

    public int[] getScreenSize() {
        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm != null && wm.getDefaultDisplay() != null) {
            wm.getDefaultDisplay().getRealMetrics(dm);
            return new int[]{dm.widthPixels, dm.heightPixels};
        }
        return new int[]{1080, 2400};
    }

    public JSONObject captureScreenshotSync(int maxWidth, int quality) throws Exception {
        long now = System.currentTimeMillis();
        // Android enforces ~1s rate limit on Accessibility takeScreenshot
        if (cachedScreenshot != null && (now - lastScreenshotTimeMs) < 950) {
            return cachedScreenshot;
        }

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<JSONObject> resultRef = new AtomicReference<>();
        final AtomicReference<Exception> errorRef = new AtomicReference<>();

        final int targetMaxW = (maxWidth <= 100 || maxWidth > 1440) ? 720 : maxWidth;
        final int jpegQuality = (quality < 20 || quality > 95) ? 72 : quality;

        takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
            @Override
            public void onSuccess(ScreenshotResult screenshot) {
                HardwareBuffer hb = screenshot.getHardwareBuffer();
                Bitmap hwBitmap = null;
                Bitmap swBitmap = null;
                Bitmap scaled = null;
                try {
                    hwBitmap = Bitmap.wrapHardwareBuffer(hb, screenshot.getColorSpace());
                    if (hwBitmap == null) {
                        throw new IllegalStateException("Failed to wrap screenshot HardwareBuffer");
                    }
                    int origW = hwBitmap.getWidth();
                    int origH = hwBitmap.getHeight();

                    swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false);
                    Bitmap finalBmp = swBitmap;
                    if (origW > targetMaxW) {
                        int newH = Math.max(1, Math.round(((float) origH * targetMaxW) / origW));
                        scaled = Bitmap.createScaledBitmap(swBitmap, targetMaxW, newH, true);
                        finalBmp = scaled;
                    }

                    ByteArrayOutputStream bos = new ByteArrayOutputStream(65536);
                    finalBmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, bos);
                    String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);

                    JSONObject obj = new JSONObject();
                    obj.put("mimeType", "image/jpeg");
                    obj.put("imageBase64", b64);
                    obj.put("deviceWidth", origW);
                    obj.put("deviceHeight", origH);
                    obj.put("imageWidth", finalBmp.getWidth());
                    obj.put("imageHeight", finalBmp.getHeight());
                    obj.put("activePackage", activePackage);
                    obj.put("capturedAt", System.currentTimeMillis());

                    lastScreenshotTimeMs = System.currentTimeMillis();
                    cachedScreenshot = obj;
                    resultRef.set(obj);
                } catch (Exception e) {
                    errorRef.set(e);
                } finally {
                    if (scaled != null) scaled.recycle();
                    if (swBitmap != null) swBitmap.recycle();
                    if (hwBitmap != null) hwBitmap.recycle();
                    if (hb != null) hb.close();
                    latch.countDown();
                }
            }

            @Override
            public void onFailure(int errorCode) {
                if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && cachedScreenshot != null) {
                    resultRef.set(cachedScreenshot);
                } else {
                    errorRef.set(new RuntimeException("فشل التقاط الشاشة (رمز الخطأ: " + errorCode + ")"));
                }
                latch.countDown();
            }
        });

        if (!latch.await(8, TimeUnit.SECONDS)) {
            throw new RuntimeException("انتهت مهلة التقاط الشاشة");
        }
        if (errorRef.get() != null) {
            throw errorRef.get();
        }
        return resultRef.get();
    }

    public JSONObject dumpUiTree() throws Exception {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        int[] screenSize = getScreenSize();
        JSONObject res = new JSONObject();
        res.put("screenWidth", screenSize[0]);
        res.put("screenHeight", screenSize[1]);
        res.put("activePackage", root != null && root.getPackageName() != null
                ? root.getPackageName().toString()
                : activePackage);

        JSONArray nodes = new JSONArray();
        if (root != null) {
            collectNodes(root, nodes, 0);
        }
        res.put("nodeCount", nodes.length());
        res.put("nodes", nodes);
        return res;
    }

    private void collectNodes(AccessibilityNodeInfo node, JSONArray out, int depth) {
        if (node == null || out.length() >= 220 || depth > 30) {
            return;
        }
        try {
            CharSequence textCs = node.getText();
            CharSequence descCs = node.getContentDescription();
            String text = textCs != null ? textCs.toString().trim() : "";
            String desc = descCs != null ? descCs.toString().trim() : "";
            boolean clickable = node.isClickable();
            boolean editable = node.isEditable();
            boolean scrollable = node.isScrollable();

            Rect bounds = new Rect();
            node.getBoundsInScreen(bounds);
            boolean visible = node.isVisibleToUser() && bounds.width() > 0 && bounds.height() > 0;

            if (visible && (!text.isEmpty() || !desc.isEmpty() || clickable || editable || scrollable)) {
                JSONObject item = new JSONObject();
                item.put("index", out.length());
                if (!text.isEmpty()) item.put("text", text.length() > 200 ? text.substring(0, 200) : text);
                if (!desc.isEmpty()) item.put("desc", desc.length() > 200 ? desc.substring(0, 200) : desc);
                if (node.getViewIdResourceName() != null) {
                    item.put("id", node.getViewIdResourceName());
                }
                if (node.getClassName() != null) {
                    String cls = node.getClassName().toString();
                    int dot = cls.lastIndexOf('.');
                    item.put("type", dot >= 0 ? cls.substring(dot + 1) : cls);
                }
                item.put("clickable", clickable);
                item.put("editable", editable);
                item.put("scrollable", scrollable);
                if (node.isFocused()) item.put("focused", true);

                JSONArray rectArr = new JSONArray();
                rectArr.put(bounds.left);
                rectArr.put(bounds.top);
                rectArr.put(bounds.right);
                rectArr.put(bounds.bottom);
                item.put("bounds", rectArr);
                item.put("centerX", bounds.centerX());
                item.put("centerY", bounds.centerY());
                out.put(item);
            }

            int count = node.getChildCount();
            for (int i = 0; i < count && out.length() < 220; i++) {
                collectNodes(node.getChild(i), out, depth + 1);
            }
        } catch (Exception ignored) {
        }
    }

    public boolean performTapSync(float x, float y, long durationMs) throws InterruptedException {
        Path path = new Path();
        path.moveTo(Math.max(0, x), Math.max(0, y));
        long dur = Math.max(40, Math.min(durationMs, 3000));
        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(path, 0, dur);
        return dispatchGestureSync(new GestureDescription.Builder().addStroke(stroke).build());
    }

    public boolean performSwipeSync(float x1, float y1, float x2, float y2, long durationMs) throws InterruptedException {
        Path path = new Path();
        path.moveTo(Math.max(0, x1), Math.max(0, y1));
        path.lineTo(Math.max(0, x2), Math.max(0, y2));
        long dur = Math.max(80, Math.min(durationMs, 4000));
        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(path, 0, dur);
        return dispatchGestureSync(new GestureDescription.Builder().addStroke(stroke).build());
    }

    private boolean dispatchGestureSync(GestureDescription gesture) throws InterruptedException {
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] ok = new boolean[]{false};
        boolean accepted = dispatchGesture(gesture, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                ok[0] = true;
                latch.countDown();
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                ok[0] = false;
                latch.countDown();
            }
        }, null);
        if (!accepted) {
            return false;
        }
        latch.await(5, TimeUnit.SECONDS);
        return ok[0];
    }

    public boolean performNamedGlobalAction(String name) {
        if (name == null) return false;
        switch (name.toLowerCase()) {
            case "back":
                return performGlobalAction(GLOBAL_ACTION_BACK);
            case "home":
                return performGlobalAction(GLOBAL_ACTION_HOME);
            case "recents":
                return performGlobalAction(GLOBAL_ACTION_RECENTS);
            case "notifications":
                return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS);
            case "quick_settings":
                return performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS);
            default:
                return false;
        }
    }

    public boolean inputText(String text, boolean append) {
        AccessibilityNodeInfo target = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (target == null || !target.isEditable()) {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            target = findFirstEditable(root);
        }
        if (target == null) {
            return false;
        }
        String finalValue = text != null ? text : "";
        if (append && target.getText() != null) {
            finalValue = target.getText().toString() + finalValue;
        }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalValue);
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
    }

    private AccessibilityNodeInfo findFirstEditable(AccessibilityNodeInfo node) {
        if (node == null) return null;
        if (node.isEditable() && node.isVisibleToUser()) {
            return node;
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo found = findFirstEditable(node.getChild(i));
            if (found != null) return found;
        }
        return null;
    }
}
