package com.agent2api.local;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 把文件保存到手机「下载」目录的通用工具（三层回退，抄自 DiagnosticsPack.export 的成熟做法，
 * 但 MIME 作为参数、支持重名加 (1)/(2)）：
 * <ol>
 *   <li>API 29+：MediaStore.Downloads —— 零权限，文件管理器直接可见</li>
 *   <li>/sdcard/Download 直写 —— Android 9 及以下（targetSdk 28 有写权限）</li>
 *   <li>应用私有目录 getExternalFilesDir/Download —— 永远成功，兜底</li>
 * </ol>
 * 注意：不改 DiagnosticsPack，它有自己一套，避免回归。
 */
final class ExportUtil {

    private ExportUtil() {
    }

    /**
     * 把 src 文件保存到「下载」目录。
     *
     * @return 实际落地的 File（可能落在私有目录兜底；拿不到真实路径时返回 /sdcard/Download/&lt;name&gt;）
     */
    static File saveToDownload(Activity act, File src, String displayName, String mime) throws IOException {
        if (src == null || !src.isFile()) {
            throw new IOException("源文件不存在");
        }
        String name = (displayName == null || displayName.trim().isEmpty())
                ? src.getName() : displayName.trim();
        String type = (mime == null || mime.trim().isEmpty())
                ? "application/octet-stream" : mime.trim();

        // ① API 29+：MediaStore.Downloads（系统自己处理重名）
        if (Build.VERSION.SDK_INT >= 29) {
            File pub = mediaStoreSave(act, src, name, type);
            if (pub != null) {
                return pub;
            }
        }
        // ② 老系统直写 /sdcard/Download（重名加 (1)/(2)…）
        File sdDir = new File("/sdcard/Download");
        if (canWrite(sdDir)) {
            File dst = unique(new File(sdDir, name));
            try {
                copyFile(src, dst);
                return dst;
            } catch (Throwable ignored) {
                // 落到下一层兜底
            }
        }
        // ③ 兜底：应用私有外部目录 Download（永远可写）
        File privDir = new File(act.getExternalFilesDir(null), "Download");
        if (privDir == null) {
            privDir = act.getCacheDir();
        }
        if (!privDir.isDirectory() && !privDir.mkdirs()) {
            throw new IOException("无法创建下载目录");
        }
        File dst = unique(new File(privDir, name));
        copyFile(src, dst);
        return dst;
    }

    /** 同名已存在就追加 (1)/(2)…（保留扩展名）。 */
    private static File unique(File f) {
        if (!f.exists()) {
            return f;
        }
        String n = f.getName();
        String base = n;
        String ext = "";
        int dot = n.lastIndexOf('.');
        if (dot > 0) {
            base = n.substring(0, dot);
            ext = n.substring(dot);
        }
        for (int i = 1; i < 1000; i++) {
            File c = new File(f.getParentFile(), base + " (" + i + ")" + ext);
            if (!c.exists()) {
                return c;
            }
        }
        return f;
    }

    /** 目录是否可写（实际建一个探测文件再删掉）。 */
    private static boolean canWrite(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return false;
        }
        try {
            File probe = new File(dir, ".magpie-export-probe");
            if (probe.createNewFile()) {
                probe.delete();
                return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /** 流式拷贝（不依赖 java.nio.file.Files，minSdk 24 可用）。 */
    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
    }

    /** MediaStore.Downloads 保存（API 29+，MIME 由参数决定）；成功返回公共路径文件，失败 null。 */
    private static File mediaStoreSave(Activity act, File src, String name, String mime) {
        try {
            ContentResolver cr = act.getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.Downloads.DISPLAY_NAME, name);
            v.put(MediaStore.Downloads.MIME_TYPE, mime);
            Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) {
                return null;
            }
            try (InputStream in = new FileInputStream(src);
                 OutputStream os = cr.openOutputStream(uri)) {
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) {
                    os.write(b, 0, n);
                }
            }
            android.database.Cursor c = cr.query(uri,
                    new String[]{MediaStore.MediaColumns.DATA}, null, null, null);
            String path = null;
            if (c != null) {
                if (c.moveToFirst()) {
                    path = c.getString(0);
                }
                c.close();
            }
            return path != null ? new File(path) : new File("/sdcard/Download/" + name);
        } catch (Throwable t) {
            return null;
        }
    }
}
