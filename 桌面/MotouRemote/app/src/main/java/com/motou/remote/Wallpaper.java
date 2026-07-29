package com.motou.remote;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.text.TextUtils;
import android.util.DisplayMetrics;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.HashSet;
import java.util.Set;

/**
 * 壁纸共享状态：启动器（显示）与 HTTP 服务（遥控端设置）同进程共用。
 * 模式 bing=随机 Bing UHD 每 10 分钟刷新；custom=遥控端手动上传/指定的图片。
 * 设置变更后通过内部广播即时通知启动器刷新。
 */
class Wallpaper {

    static final String PREFS = "launcher";
    static final String K_MODE = "wp_mode";          // "bing" | "custom"
    static final String K_BING_DAY = "wp_bing_day";  // yyyyMMdd，元数据当日缓存标记
    static final String K_BING_URLS = "wp_bing_urls"; // 换行分隔的 urlbase 列表
    static final String K_HIDDEN = "hidden_pkgs";    // 逗号分隔：不在桌面托盘显示的包名
    static final String K_HOME_GUARD = "home_guard"; // 接管桌面：homeshell 前台时自动切回魔投桌面（默认开）

    static final String ACTION_CHANGED = "com.motou.remote.WALLPAPER_CHANGED";
    static final String ACTION_APPS_CHANGED = "com.motou.remote.APPS_CHANGED"; // 托盘隐藏项变更
    static final String EXTRA_OP = "op";             // "reload" | "next"

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String mode(Context c) {
        return prefs(c).getString(K_MODE, "bing");
    }

    static void setMode(Context c, String m) {
        prefs(c).edit().putString(K_MODE, m).apply();
    }

    /** 是否接管桌面：homeshell 抢到前台时自动切回魔投桌面（默认开）。 */
    static boolean homeGuard(Context c) {
        return prefs(c).getBoolean(K_HOME_GUARD, true);
    }

    static void setHomeGuard(Context c, boolean on) {
        prefs(c).edit().putBoolean(K_HOME_GUARD, on).apply();
    }

    static File customFile(Context c) {
        return new File(c.getFilesDir(), "wp_custom.jpg");
    }

    static File bingFile(Context c, int i) {
        return new File(c.getFilesDir(), "bing_" + i + ".jpg");
    }

    /** 通知启动器刷新壁纸（op=reload 重载当前模式，op=next 换下一张随机 Bing）。 */
    static void notifyChanged(Context c, String op) {
        Intent i = new Intent(ACTION_CHANGED);
        i.setPackage(c.getPackageName());
        i.putExtra(EXTRA_OP, op);
        c.sendBroadcast(i);
    }

    /** 当前在桌面托盘中被隐藏的包名集合。 */
    static Set<String> hiddenPkgs(Context c) {
        Set<String> s = new HashSet<>();
        for (String p : prefs(c).getString(K_HIDDEN, "").split(",")) {
            p = p.trim();
            if (!p.isEmpty()) s.add(p);
        }
        return s;
    }

    /** 设置某包名是否在桌面托盘隐藏。 */
    static void setHidden(Context c, String pkg, boolean hide) {
        Set<String> s = hiddenPkgs(c);
        if (hide) s.add(pkg); else s.remove(pkg);
        prefs(c).edit().putString(K_HIDDEN, TextUtils.join(",", s)).apply();
    }

    /** 通知启动器托盘应用集合变更（重新加载磁贴）。 */
    static void notifyApps(Context c) {
        Intent i = new Intent(ACTION_APPS_CHANGED);
        i.setPackage(c.getPackageName());
        c.sendBroadcast(i);
    }

    /** 屏幕分辨率（强制横向，TV 恒为 1920x1080 之类）。 */
    static int[] screenSize(Context c) {
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        int w = dm.widthPixels > 0 ? dm.widthPixels : 1920;
        int h = dm.heightPixels > 0 ? dm.heightPixels : 1080;
        if (w < h) { int t = w; w = h; h = t; }
        return new int[]{w, h};
    }

    /**
     * 把源图按屏幕比例居中裁剪（cover，不拉伸），缩放到屏幕分辨率后保存为自定义壁纸。
     * 上传/URL 图片先落到 src 临时文件，再由本方法裁剪写入 customFile。
     * 解码或裁剪失败时回退为直接复制源文件。返回最终文件字节数。
     */
    static long cropToScreen(Context c, File src, File dst) {
        try {
            int[] wh = screenSize(c);
            int sw = wh[0], sh = wh[1];

            BitmapFactory.Options bo = new BitmapFactory.Options();
            bo.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(src.getAbsolutePath(), bo);
            if (bo.outWidth <= 0 || bo.outHeight <= 0) throw new Exception("not an image");

            int s = 1;
            while (bo.outWidth / (s * 2) >= sw && bo.outHeight / (s * 2) >= sh) s *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = s;
            Bitmap bmp = BitmapFactory.decodeFile(src.getAbsolutePath(), o2);
            if (bmp == null) throw new Exception("decode failed");

            int bw = bmp.getWidth(), bh = bmp.getHeight();
            float srcRatio = (float) bw / bh;
            float dstRatio = (float) sw / sh;
            int cropW, cropH;
            if (srcRatio > dstRatio) {   // 源图更宽：裁掉左右
                cropH = bh;
                cropW = Math.round(bh * dstRatio);
            } else {                     // 源图更高：裁掉上下
                cropW = bw;
                cropH = Math.round(bw / dstRatio);
            }
            if (cropW <= 0) cropW = bw;
            if (cropH <= 0) cropH = bh;
            int cx = (bw - cropW) / 2;
            int cy = (bh - cropH) / 2;
            Bitmap cropped = Bitmap.createBitmap(bmp, cx, cy, cropW, cropH);

            Bitmap scaled = cropped;
            if (cropW > sw || cropH > sh) {
                scaled = Bitmap.createScaledBitmap(cropped, sw, sh, true);
            }
            FileOutputStream fos = new FileOutputStream(dst);
            scaled.compress(Bitmap.CompressFormat.JPEG, 92, fos);
            fos.close();

            if (scaled != cropped) scaled.recycle();
            if (cropped != bmp) cropped.recycle();
            bmp.recycle();
            return dst.length();
        } catch (Throwable e) {
            try {
                if (!src.getCanonicalPath().equals(dst.getCanonicalPath())) copyFile(src, dst);
            } catch (Exception ignore) {}
            return dst.length();
        }
    }

    private static void copyFile(File src, File dst) throws Exception {
        FileInputStream in = new FileInputStream(src);
        FileOutputStream out = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        } finally {
            try { in.close(); } catch (Exception ignore) {}
            try { out.close(); } catch (Exception ignore) {}
        }
    }
}
