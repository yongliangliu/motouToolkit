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
 * 模式 bing=随机 Bing UHD 每 10 分钟刷新；custom=遥控端上传/指定的多张图片按序轮播。
 * 设置变更后通过内部广播即时通知启动器刷新。
 */
class Wallpaper {

    static final String PREFS = "launcher";
    static final String K_MODE = "wp_mode";          // "bing" | "custom"
    static final String K_BING_DAY = "wp_bing_day";  // yyyyMMdd，元数据当日缓存标记
    static final String K_BING_URLS = "wp_bing_urls"; // 换行分隔的 urlbase 列表
    static final String K_CUSTOM_IDX = "wp_custom_idx"; // 多图轮播当前下标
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

    /** 旧版单张自定义壁纸文件（仅用于向多图目录迁移）。 */
    static File customFile(Context c) {
        return new File(c.getFilesDir(), "wp_custom.jpg");
    }

    /** 多图轮播壁纸目录（filesDir/wallpapers）。 */
    static File customDir(Context c) {
        File d = new File(c.getFilesDir(), "wallpapers");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** 列出全部轮播图片（按文件名即添加顺序）；顺带把旧版单张 wp_custom.jpg 迁移进目录。 */
    static File[] listCustom(Context c) {
        File legacy = customFile(c);
        if (legacy.exists() && legacy.length() > 0) legacy.renameTo(newCustomFile(c));
        File[] fs = customDir(c).listFiles(f -> f.isFile() && f.getName().endsWith(".jpg"));
        if (fs == null) fs = new File[0];
        java.util.Arrays.sort(fs, (a, b) -> a.getName().compareTo(b.getName()));
        return fs;
    }

    /** 分配一个新轮播图片文件（毫秒时间戳命名，按名排序即按添加顺序轮播）。 */
    static File newCustomFile(Context c) {
        File d = customDir(c);
        long t = System.currentTimeMillis();
        File f = new File(d, "wp_" + t + ".jpg");
        while (f.exists()) f = new File(d, "wp_" + (++t) + ".jpg");
        return f;
    }

    static File bingFile(Context c, int i) {
        return new File(c.getFilesDir(), "bing_" + i + ".jpg");
    }

    /** 轮播前进一步：返回下一张自定义图片并持久化下标；无图时返回 null。 */
    static File nextCustom(Context c) {
        File[] fs = listCustom(c);
        if (fs.length == 0) return null;
        int i = (prefs(c).getInt(K_CUSTOM_IDX, -1) + 1) % fs.length;
        prefs(c).edit().putInt(K_CUSTOM_IDX, i).apply();
        return fs[i];
    }

    /** 当前轮播位置的图片（不前进）；无图时返回 null。 */
    static File currentCustom(Context c) {
        File[] fs = listCustom(c);
        if (fs.length == 0) return null;
        int i = prefs(c).getInt(K_CUSTOM_IDX, 0);
        if (i < 0 || i >= fs.length) i = 0;
        return fs[i];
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
