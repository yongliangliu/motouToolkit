package com.motou.remote;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.text.TextUtils;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;

/**
 * 壁纸共享状态：启动器（显示）与 HTTP 服务（遥控端设置）同进程共用。
 * 模式 bing=随机 Bing UHD；custom=遥控端上传/指定的多张图片随机轮播。
 * 设置变更后通过内部广播即时通知启动器刷新。
 */
class Wallpaper {

    private static final Random CUSTOM_RANDOM = new Random();

    static final String PREFS = "launcher";
    static final String K_MODE = "wp_mode";          // "bing" | "custom"
    static final String K_BING_DAY = "wp_bing_day";  // yyyyMMdd，元数据当日缓存标记
    static final String K_BING_URLS = "wp_bing_urls"; // 换行分隔的 urlbase 列表
    static final String K_CUSTOM_IDX = "wp_custom_idx"; // 多图轮播当前下标
    static final String K_HIDDEN = "hidden_pkgs";    // 逗号分隔：不在桌面托盘显示的包名
    static final String K_HOME_GUARD = "home_guard"; // 接管桌面：homeshell 前台时自动切回魔投桌面（默认开）

    static final String ACTION_CHANGED = "com.motou.remote.WALLPAPER_CHANGED";
    static final String ACTION_APPS_CHANGED = "com.motou.remote.APPS_CHANGED"; // 托盘隐藏项变更
    static final String EXTRA_OP = "op";             // "reload" | "next" | "select"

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
        File[] fs = customDir(c).listFiles(f -> f.isFile() && isCustomImageName(f.getName()));
        if (fs == null) fs = new File[0];
        java.util.Arrays.sort(fs, (a, b) -> a.getName().compareTo(b.getName()));
        return fs;
    }

    /** 分配一个新轮播图片文件（毫秒时间戳命名，列表按添加顺序展示）。 */
    static File newCustomFile(Context c) {
        return newCustomFile(c, "jpg");
    }

    /** 按原图格式分配文件名，同一时间戳在所有支持格式中保持唯一。 */
    private static synchronized File newCustomFile(Context c, String ext) {
        File d = customDir(c);
        long t = System.currentTimeMillis();
        while (true) {
            String base = "wp_" + t;
            if (!new File(d, base + ".jpg").exists()
                    && !new File(d, base + ".png").exists()
                    && !new File(d, base + ".webp").exists()) {
                return new File(d, base + "." + ext);
            }
            t++;
        }
    }

    static boolean isCustomImageName(String name) {
        return name != null && name.matches("wp_\\d+\\.(jpg|png|webp)");
    }

    static File bingFile(Context c, int i) {
        return new File(c.getFilesDir(), "bing_" + i + ".jpg");
    }

    /** 随机选择一张自定义图片并持久化下标；有多张时避免连续重复当前图。 */
    static synchronized File randomCustom(Context c) {
        File[] fs = listCustom(c);
        if (fs.length == 0) return null;
        int current = prefs(c).getInt(K_CUSTOM_IDX, -1);
        int i;
        if (fs.length == 1) {
            i = 0;
        } else if (current >= 0 && current < fs.length) {
            // 先在 n-1 个候选中取值，再跳过当前下标，保证不连续重复。
            i = CUSTOM_RANDOM.nextInt(fs.length - 1);
            if (i >= current) i++;
        } else {
            i = CUSTOM_RANDOM.nextInt(fs.length);
        }
        prefs(c).edit().putInt(K_CUSTOM_IDX, i).apply();
        return fs[i];
    }

    /** 按文件名选中指定轮播图并持久化下标；不存在时返回 null。 */
    static synchronized File selectCustom(Context c, String name) {
        File[] fs = listCustom(c);
        for (int i = 0; i < fs.length; i++) {
            if (fs[i].getName().equals(name)) {
                prefs(c).edit().putInt(K_CUSTOM_IDX, i).apply();
                return fs[i];
            }
        }
        return null;
    }

    /** 当前轮播位置的图片（不前进）；无图时返回 null。 */
    static File currentCustom(Context c) {
        File[] fs = listCustom(c);
        if (fs.length == 0) return null;
        int i = prefs(c).getInt(K_CUSTOM_IDX, 0);
        if (i < 0 || i >= fs.length) i = 0;
        return fs[i];
    }

    /** 通知启动器刷新壁纸（reload=重载，next=随机换图，select=手动选图）。 */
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

    /**
     * 校验图片后按原编码、原像素完整入库，不裁剪、不缩放、不二次压缩。
     * 桌面显示时再按屏幕分辨率降采样解码，避免高分辨率原图导致 OOM。
     */
    static File importOriginal(Context c, File src) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(src.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw new Exception("无法识别图片");

        String mime = bounds.outMimeType == null ? "" : bounds.outMimeType.toLowerCase();
        String ext;
        if (mime.contains("jpeg") || mime.contains("jpg")) ext = "jpg";
        else if (mime.contains("png")) ext = "png";
        else if (mime.contains("webp")) ext = "webp";
        else throw new Exception("仅支持 JPEG、PNG 和 WebP 图片");

        File dst = newCustomFile(c, ext);
        copyFile(src, dst);
        return dst;
    }

    /** 为遥控器预览生成独立的 480x270 缩略图，电视桌面始终读取原图。 */
    static synchronized File previewFile(Context c, File src) {
        File dir = new File(c.getCacheDir(), "wallpaper_thumbs");
        if (!dir.exists()) dir.mkdirs();
        File dst = new File(dir, src.getName() + ".jpg");
        if (dst.exists() && dst.length() > 0 && dst.lastModified() >= src.lastModified()) return dst;
        try {
            final int tw = 480, th = 270;
            BitmapFactory.Options bo = new BitmapFactory.Options();
            bo.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(src.getAbsolutePath(), bo);
            int sample = 1;
            while (bo.outWidth / (sample * 2) >= tw && bo.outHeight / (sample * 2) >= th) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeFile(src.getAbsolutePath(), opts);
            if (bmp == null) return src;

            int bw = bmp.getWidth(), bh = bmp.getHeight();
            float srcRatio = (float) bw / bh;
            float dstRatio = (float) tw / th;
            int cw = srcRatio > dstRatio ? Math.round(bh * dstRatio) : bw;
            int ch = srcRatio > dstRatio ? bh : Math.round(bw / dstRatio);
            Bitmap crop = Bitmap.createBitmap(bmp, (bw - cw) / 2, (bh - ch) / 2, cw, ch);
            Bitmap thumb = Bitmap.createScaledBitmap(crop, tw, th, true);
            FileOutputStream out = new FileOutputStream(dst);
            thumb.compress(Bitmap.CompressFormat.JPEG, 85, out);
            out.close();
            if (thumb != crop) thumb.recycle();
            if (crop != bmp) crop.recycle();
            bmp.recycle();
            return dst;
        } catch (Throwable ignore) {
            return src;
        }
    }

    static String mimeType(File f) {
        String n = f.getName().toLowerCase();
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".webp")) return "image/webp";
        return "image/jpeg";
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
