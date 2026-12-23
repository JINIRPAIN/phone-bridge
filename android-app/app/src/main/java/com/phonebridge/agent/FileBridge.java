package com.phonebridge.agent;

import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

public class FileBridge {
    private static final long MAX_READ_BYTES = 5 * 1024 * 1024; // 5 MB

    public static boolean hasStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return true;
    }

    public static File getRootDir() {
        return Environment.getExternalStorageDirectory();
    }

    public static File resolveSafeFile(String requestedPath) throws IOException {
        File root = getRootDir();
        String rootCanon = root.getCanonicalPath();

        String clean = requestedPath == null ? "" : requestedPath.trim();
        if (clean.equals("/sdcard") || clean.equals("/sdcard/")) {
            clean = "";
        } else if (clean.startsWith("/sdcard/")) {
            clean = clean.substring("/sdcard/".length());
        } else if (clean.equals(rootCanon) || clean.equals(rootCanon + "/")) {
            clean = "";
        } else if (clean.startsWith(rootCanon + "/")) {
            clean = clean.substring((rootCanon + "/").length());
        }
        while (clean.startsWith("/")) {
            clean = clean.substring(1);
        }

        File target = clean.isEmpty() ? root : new File(root, clean);
        String targetCanon = target.getCanonicalPath();
        if (!targetCanon.equals(rootCanon) && !targetCanon.startsWith(rootCanon + File.separator)) {
            throw new IOException("المسار خارج نطاق وحدة التخزين المشتركة المسموح بها");
        }
        return target;
    }

    public static String toRelativePath(File file) throws IOException {
        String rootCanon = getRootDir().getCanonicalPath();
        String fileCanon = file.getCanonicalPath();
        if (fileCanon.equals(rootCanon)) {
            return "/";
        }
        if (fileCanon.startsWith(rootCanon + "/")) {
            return fileCanon.substring(rootCanon.length());
        }
        return fileCanon;
    }

    public static JSONObject listFiles(String path) throws Exception {
        if (!hasStoragePermission()) {
            throw new IOException("صلاحية الوصول للملفات (All Files Access) غير مفعلة على الهاتف بعد.");
        }
        File dir = resolveSafeFile(path);
        if (!dir.exists()) {
            throw new IOException("المجلد غير موجود: " + toRelativePath(dir));
        }
        if (!dir.isDirectory()) {
            throw new IOException("المسار المحدد هو ملف وليس مجلداً: " + toRelativePath(dir));
        }

        File[] children = dir.listFiles();
        if (children == null) {
            throw new IOException("تعذر قراءة محتويات المجلد (تحقق من الصلاحيات)");
        }

        Arrays.sort(children, (a, b) -> {
            if (a.isDirectory() != b.isDirectory()) {
                return a.isDirectory() ? -1 : 1;
            }
            return a.getName().compareToIgnoreCase(b.getName());
        });

        JSONArray items = new JSONArray();
        int limit = Math.min(children.length, 400);
        for (int i = 0; i < limit; i++) {
            File f = children[i];
            JSONObject item = new JSONObject();
            item.put("name", f.getName());
            item.put("path", toRelativePath(f));
            item.put("isDir", f.isDirectory());
            item.put("size", f.isDirectory() ? 0 : f.length());
            item.put("lastModified", f.lastModified());
            item.put("canWrite", f.canWrite());
            items.put(item);
        }

        JSONObject res = new JSONObject();
        res.put("path", toRelativePath(dir));
        res.put("totalCount", children.length);
        res.put("items", items);
        return res;
    }

    public static JSONObject readFile(String path, String encoding) throws Exception {
        if (!hasStoragePermission()) {
            throw new IOException("صلاحية الوصول للملفات (All Files Access) غير مفعلة على الهاتف بعد.");
        }
        File file = resolveSafeFile(path);
        if (!file.exists() || !file.isFile()) {
            throw new IOException("الملف غير موجود: " + path);
        }
        if (file.length() > MAX_READ_BYTES) {
            throw new IOException("حجم الملف أكبر من الحد المسموح للقراءة المباشرة (5MB): " + file.length() + " bytes");
        }

        byte[] data = readAllBytes(file);
        String enc = (encoding == null || encoding.isEmpty()) ? "utf8" : encoding.toLowerCase();

        JSONObject res = new JSONObject();
        res.put("path", toRelativePath(file));
        res.put("name", file.getName());
        res.put("size", data.length);
        res.put("lastModified", file.lastModified());

        if ("base64".equals(enc)) {
            res.put("encoding", "base64");
            res.put("content", Base64.encodeToString(data, Base64.NO_WRAP));
        } else {
            res.put("encoding", "utf8");
            res.put("content", new String(data, StandardCharsets.UTF_8));
        }
        return res;
    }

    public static JSONObject writeFile(String path, String content, String encoding, boolean append) throws Exception {
        if (!hasStoragePermission()) {
            throw new IOException("صلاحية الوصول للملفات (All Files Access) غير مفعلة على الهاتف بعد.");
        }
        if (path == null || path.trim().isEmpty() || "/".equals(path.trim())) {
            throw new IOException("يرجى تحديد مسار ملف صالح للكتابة");
        }
        File file = resolveSafeFile(path);
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("تعذر إنشاء المجلد الأب: " + parent.getAbsolutePath());
        }

        String enc = (encoding == null || encoding.isEmpty()) ? "utf8" : encoding.toLowerCase();
        byte[] bytes;
        if ("base64".equals(enc)) {
            bytes = Base64.decode(content != null ? content : "", Base64.DEFAULT);
        } else {
            bytes = (content != null ? content : "").getBytes(StandardCharsets.UTF_8);
        }

        try (FileOutputStream fos = new FileOutputStream(file, append)) {
            fos.write(bytes);
            fos.flush();
        }

        JSONObject res = new JSONObject();
        res.put("path", toRelativePath(file));
        res.put("name", file.getName());
        res.put("size", file.length());
        res.put("lastModified", file.lastModified());
        res.put("writtenBytes", bytes.length);
        return res;
    }

    public static JSONObject makeDirectory(String path) throws Exception {
        if (!hasStoragePermission()) {
            throw new IOException("صلاحية الوصول للملفات (All Files Access) غير مفعلة على الهاتف بعد.");
        }
        File dir = resolveSafeFile(path);
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("تعذر إنشاء المجلد: " + path);
        }
        JSONObject res = new JSONObject();
        res.put("path", toRelativePath(dir));
        res.put("created", true);
        return res;
    }

    public static JSONObject deleteFile(String path) throws Exception {
        if (!hasStoragePermission()) {
            throw new IOException("صلاحية الوصول للملفات (All Files Access) غير مفعلة على الهاتف بعد.");
        }
        File target = resolveSafeFile(path);
        if (target.getCanonicalPath().equals(getRootDir().getCanonicalPath())) {
            throw new IOException("لا يمكن حذف المجلد الجذري لوحدة التخزين");
        }
        if (!target.exists()) {
            throw new IOException("العنصر غير موجود: " + path);
        }
        boolean deleted = deleteRecursively(target);
        if (!deleted) {
            throw new IOException("تعذر حذف العنصر: " + path);
        }
        JSONObject res = new JSONObject();
        res.put("path", path);
        res.put("deleted", true);
        return res;
    }

    public static JSONObject renameFile(String fromPath, String toPath) throws Exception {
        if (!hasStoragePermission()) {
            throw new IOException("صلاحية الوصول للملفات (All Files Access) غير مفعلة على الهاتف بعد.");
        }
        File src = resolveSafeFile(fromPath);
        File dst = resolveSafeFile(toPath);
        if (!src.exists()) {
            throw new IOException("الملف المصدر غير موجود: " + fromPath);
        }
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        if (!src.renameTo(dst)) {
            throw new IOException("تعذر نقل أو إعادة تسمية الملف");
        }
        JSONObject res = new JSONObject();
        res.put("from", toRelativePath(src));
        res.put("to", toRelativePath(dst));
        res.put("renamed", true);
        return res;
    }

    public static JSONObject getStorageStats() {
        JSONObject stats = new JSONObject();
        try {
            StatFs statFs = new StatFs(getRootDir().getAbsolutePath());
            stats.put("totalBytes", statFs.getTotalBytes());
            stats.put("freeBytes", statFs.getAvailableBytes());
        } catch (Exception ignored) {
        }
        return stats;
    }

    private static boolean deleteRecursively(File f) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursively(c);
                }
            }
        }
        return f.delete();
    }

    private static byte[] readAllBytes(File file) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.min(file.length(), MAX_READ_BYTES));
        byte[] buf = new byte[16384];
        try (FileInputStream fis = new FileInputStream(file)) {
            int r;
            while ((r = fis.read(buf)) != -1) {
                bos.write(buf, 0, r);
            }
        }
        return bos.toByteArray();
    }
}
