package com.phonebridge.agent;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Bundle;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.ByteArrayOutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

public class BridgeAccessibilityService extends AccessibilityService {
    private static volatile BridgeAccessibilityService instance;
    private volatile String activePackage = "";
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
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event != null && event.getPackageName() != null) {
            String pkg = event.getPackageName().toString();
            if (!pkg.isEmpty()) {
                activePackage = pkg;
            }
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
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
