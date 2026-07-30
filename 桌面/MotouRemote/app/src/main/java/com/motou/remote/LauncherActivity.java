package com.motou.remote;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.content.pm.PackageManager;
import android.text.TextUtils;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TV 桌面启动器（HOME）：注册为系统桌面，开机必被拉起，从而顺带保活常驻遥控服务。
 * 界面：Bing 每日壁纸/自定义多图轮播背景 + 左上角大号时间/日期/天气 + 底部一排可左右切换的圆角应用磁贴。
 * 无第三方依赖，全部用 Android 框架 API 手写以适配 YunOS 4.4(API19)。
 */
public class LauncherActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView timeView, dateView, weatherView;
    private LinearLayout appRow;
    private View wallpaperOverlay;
    private ImageView wallpaperView;
    private FrameLayout root;

    private BroadcastReceiver timeTick;
    private BroadcastReceiver wpReceiver;
    private BroadcastReceiver appsReceiver;
    private final Random rnd = new Random();
    private static final long WP_INTERVAL_MS = 10 * 60 * 1000L; // 10 分钟自动切换

    /** 每 10 分钟自动切换：bing 随机换一张；custom 多图按序轮播。 */
    private final Runnable wpRotate = new Runnable() {
        public void run() {
            advanceWallpaper();
            ui.postDelayed(this, WP_INTERVAL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // 桌面被拉起时确保遥控服务在跑（开机自启 + 保活的关键）
        RemoteService.startSelf(this);

        buildUi();
        updateClock();
        applyWallpaper();
        loadWeatherAsync();
        // loadApps() 放在 onResume：每次回到前台都刷新，及时剔除已卸载应用
    }

    // ------------------------------------------------------------------ UI

    private int dp(float v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0d1016")); // 壁纸加载前的兜底底色
        root.setClipChildren(false);

        // 壁纸图层：CENTER_CROP 按屏幕裁剪填满（cover），自定义图片不拉伸变形
        wallpaperView = new ImageView(this);
        wallpaperView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        root.addView(wallpaperView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 壁纸之上盖一层深色渐变遮罩，保证文字/磁贴可读
        wallpaperOverlay = new View(this);
        GradientDrawable scrim = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x66000000, 0x22000000, 0x00000000, 0x88000000});
        wallpaperOverlay.setBackground(scrim);
        root.addView(wallpaperOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 左上角：时间 / 天气 / 日期
        LinearLayout topBox = new LinearLayout(this);
        topBox.setOrientation(LinearLayout.VERTICAL);
        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        topLp.gravity = Gravity.TOP | Gravity.START;
        topLp.leftMargin = dp(44);
        topLp.topMargin = dp(40);
        root.addView(topBox, topLp);

        LinearLayout timeRow = new LinearLayout(this);
        timeRow.setOrientation(LinearLayout.HORIZONTAL);
        timeRow.setGravity(Gravity.BOTTOM);

        timeView = new TextView(this);
        timeView.setTextColor(Color.WHITE);
        timeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 76);
        timeView.setTypeface(timeView.getTypeface(), android.graphics.Typeface.BOLD);
        timeView.setShadowLayer(dp(6), 0, dp(2), 0x99000000);
        timeView.setText("--:--");
        timeRow.addView(timeView);

        weatherView = new TextView(this);
        weatherView.setTextColor(0xFFE6E9F2);
        weatherView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        weatherView.setShadowLayer(dp(4), 0, dp(1), 0x99000000);
        weatherView.setText("");
        LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wLp.leftMargin = dp(16);
        wLp.bottomMargin = dp(16);
        timeRow.addView(weatherView, wLp);

        topBox.addView(timeRow);

        dateView = new TextView(this);
        dateView.setTextColor(0xFFC9CEDD);
        dateView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        dateView.setShadowLayer(dp(4), 0, dp(1), 0x99000000);
        dateView.setText("");
        topBox.addView(dateView);

        // 底部：应用磁贴横向滚动
        HorizontalScrollView scroller = new HorizontalScrollView(this);
        scroller.setHorizontalScrollBarEnabled(false);
        scroller.setClipToPadding(false);
        scroller.setClipChildren(false);
        scroller.setPadding(dp(44), dp(28), dp(44), dp(28));
        FrameLayout.LayoutParams scLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scLp.gravity = Gravity.BOTTOM;
        scLp.bottomMargin = dp(30);
        root.addView(scroller, scLp);

        appRow = new LinearLayout(this);
        appRow.setOrientation(LinearLayout.HORIZONTAL);
        appRow.setClipChildren(false);
        scroller.addView(appRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);
    }

    // -------------------------------------------------------------- app row

    private void loadApps() {
        new Thread(() -> {
            final List<AppItem> items = queryLaunchable();
            ui.post(() -> populateApps(items));
        }, "launcher-apps").start();
    }

    private List<AppItem> queryLaunchable() {
        PackageManager pm = getPackageManager();
        Set<String> seen = new HashSet<>();
        List<AppItem> out = new ArrayList<>();
        String self = getPackageName();

        Intent main = new Intent(Intent.ACTION_MAIN);
        main.addCategory(Intent.CATEGORY_LAUNCHER);
        collect(pm, main, self, seen, out);

        Intent lean = new Intent(Intent.ACTION_MAIN);
        lean.addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
        collect(pm, lean, self, seen, out);

        Set<String> hidden = Wallpaper.hiddenPkgs(this);
        if (!hidden.isEmpty()) {
            for (java.util.Iterator<AppItem> it = out.iterator(); it.hasNext(); ) {
                if (hidden.contains(it.next().pkg)) it.remove();
            }
        }

        Collections.sort(out, new Comparator<AppItem>() {
            public int compare(AppItem a, AppItem b) {
                return a.label.compareToIgnoreCase(b.label);
            }
        });
        return out;
    }

    private void collect(PackageManager pm, Intent q, String self,
                         Set<String> seen, List<AppItem> out) {
        List<ResolveInfo> ris = pm.queryIntentActivities(q, 0);
        for (ResolveInfo ri : ris) {
            String pkg = ri.activityInfo.packageName;
            if (pkg == null || pkg.equals(self) || seen.contains(pkg)) continue;
            // 跳过将自身作为 HOME 候选时的循环项由系统处理，这里只按包名去重
            seen.add(pkg);
            AppItem it = new AppItem();
            it.pkg = pkg;
            it.label = String.valueOf(ri.loadLabel(pm));
            try { it.icon = ri.loadIcon(pm); } catch (Throwable ignore) {}
            out.add(it);
        }
    }

    private void populateApps(List<AppItem> items) {
        appRow.removeAllViews();
        for (int i = 0; i < items.size(); i++) {
            AppItem it = items.get(i);
            View tile = makeTile(it);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(150), dp(150));
            if (i > 0) lp.leftMargin = dp(18);
            appRow.addView(tile, lp);
            if (i == 0) tile.requestFocus();
        }
    }

    private View makeTile(final AppItem it) {
        final LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setFocusable(true);
        tile.setFocusableInTouchMode(true);
        tile.setClickable(true);
        tile.setPadding(dp(10), dp(14), dp(10), dp(14));
        tile.setBackground(tileBg(false));

        ImageView icon = new ImageView(this);
        if (it.icon != null) icon.setImageDrawable(it.icon);
        else icon.setImageResource(android.R.drawable.sym_def_app_icon);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(dp(64), dp(64));
        tile.addView(icon, iLp);

        TextView label = new TextView(this);
        label.setText(it.label);
        label.setTextColor(0xFFF2F4FA);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        label.setGravity(Gravity.CENTER);
        label.setSingleLine(true);
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lLp.topMargin = dp(8);
        tile.addView(label, lLp);

        tile.setOnFocusChangeListener((v, hasFocus) -> {
            tile.setBackground(tileBg(hasFocus));
            float s = hasFocus ? 1.12f : 1f;
            v.animate().scaleX(s).scaleY(s).setDuration(120).start();
        });
        tile.setOnClickListener(v -> launch(it.pkg));
        return tile;
    }

    private GradientDrawable tileBg(boolean focused) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(18));
        if (focused) {
            g.setColor(0xF23A6FB0);              // 选中：醒目蓝色实心
            g.setStroke(dp(3), 0xFFFFFFFF);      // 白色描边（四边完整显示）
        } else {
            g.setColor(0xB2161A24);              // 常态：半透明深色卡片背景
            g.setStroke(dp(1), 0x40FFFFFF);
        }
        return g;
    }

    private void launch(String pkg) {
        try {
            Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
            if (i == null) {
                Intent lean = new Intent(Intent.ACTION_MAIN);
                lean.addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
                lean.setPackage(pkg);
                List<ResolveInfo> ris = getPackageManager().queryIntentActivities(lean, 0);
                if (!ris.isEmpty()) {
                    ResolveInfo ri = ris.get(0);
                    i = new Intent(Intent.ACTION_MAIN);
                    i.addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
                    i.setClassName(pkg, ri.activityInfo.name);
                }
            }
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            }
        } catch (Throwable ignore) {
        }
    }

    // ---------------------------------------------------------------- clock

    private void updateClock() {
        Date now = new Date();
        timeView.setText(new SimpleDateFormat("HH:mm", Locale.getDefault()).format(now));
        String date = new SimpleDateFormat("M月d日 EEEE", Locale.CHINA).format(now);
        dateView.setText(date);
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateClock();
        if (timeTick == null) {
            timeTick = new BroadcastReceiver() {
                public void onReceive(Context c, Intent i) { updateClock(); }
            };
            IntentFilter f = new IntentFilter(Intent.ACTION_TIME_TICK);
            f.addAction(Intent.ACTION_TIME_CHANGED);
            f.addAction(Intent.ACTION_TIMEZONE_CHANGED);
            registerReceiver(timeTick, f);
        }
        if (wpReceiver == null) {
            wpReceiver = new BroadcastReceiver() {
                public void onReceive(Context c, Intent i) {
                    // next=前进一张（bing 随机 / custom 轮播下一张）；reload=重载当前模式
                    if ("next".equals(i.getStringExtra(Wallpaper.EXTRA_OP))) advanceWallpaper();
                    else applyWallpaper();
                }
            };
            registerReceiver(wpReceiver, new IntentFilter(Wallpaper.ACTION_CHANGED));
        }
        if (appsReceiver == null) {
            appsReceiver = new BroadcastReceiver() {
                public void onReceive(Context c, Intent i) { loadApps(); }
            };
            // 托盘隐藏/显示变更（同进程内部广播）
            registerReceiver(appsReceiver, new IntentFilter(Wallpaper.ACTION_APPS_CHANGED));
            // 应用安装/卸载/更新后自动刷新磁贴
            IntentFilter pf = new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
            pf.addAction(Intent.ACTION_PACKAGE_REMOVED);
            pf.addAction(Intent.ACTION_PACKAGE_REPLACED);
            pf.addDataScheme("package");
            registerReceiver(appsReceiver, pf);
        }
        ui.removeCallbacks(wpRotate);
        ui.postDelayed(wpRotate, WP_INTERVAL_MS);
        // 每次回到前台重新加载托盘：卸载确认框期间 onPause 会注销包变更接收器，
        // 收不到 ACTION_PACKAGE_REMOVED，故回前台时主动刷新以剔除已卸载应用。
        loadApps();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (timeTick != null) {
            try { unregisterReceiver(timeTick); } catch (Throwable ignore) {}
            timeTick = null;
        }
        if (wpReceiver != null) {
            try { unregisterReceiver(wpReceiver); } catch (Throwable ignore) {}
            wpReceiver = null;
        }
        if (appsReceiver != null) {
            try { unregisterReceiver(appsReceiver); } catch (Throwable ignore) {}
            appsReceiver = null;
        }
        ui.removeCallbacks(wpRotate);
    }

    /** HOME 桌面：按返回键不退出。 */
    @Override
    public void onBackPressed() {
        // no-op
    }

    // ------------------------------------------------------------ wallpaper

    /** 按当前模式应用壁纸（不前进轮播）：custom=当前轮播图；bing=随机一张 Bing UHD。 */
    private void applyWallpaper() {
        new Thread(() -> {
            try {
                if ("custom".equals(Wallpaper.mode(this))) {
                    File f = Wallpaper.currentCustom(this);
                    if (f != null && f.length() > 1024) { setBg(f); return; }
                }
                showRandomBing();
            } catch (Throwable t) {
                // 网络/解码失败时保持当前背景
                Log.w(RemoteService.TAG, "wallpaper apply failed", t);
            }
        }, "launcher-wallpaper").start();
    }

    /** 前进一张：custom=轮播下一张（持久化下标）；bing=随机换一张。 */
    private void advanceWallpaper() {
        new Thread(() -> {
            try {
                if ("custom".equals(Wallpaper.mode(this))) {
                    File f = Wallpaper.nextCustom(this);
                    if (f != null && f.length() > 1024) { setBg(f); return; }
                }
                showRandomBing();
            } catch (Throwable t) {
                Log.w(RemoteService.TAG, "wallpaper advance failed", t);
            }
        }, "launcher-wallpaper").start();
    }

    /** 从当日 8 张 Bing 中随机选一张，优先用 UHD(4K)原图，未缓存则下载。 */
    private void showRandomBing() throws Exception {
        ensureBingMeta();
        String urls = Wallpaper.prefs(this).getString(Wallpaper.K_BING_URLS, "");
        if (urls.isEmpty()) return;
        String[] bases = urls.split("\n");
        int i = rnd.nextInt(bases.length);
        File f = Wallpaper.bingFile(this, i);
        if (!f.exists() || f.length() < 1024) {
            // urlbase 形如 /th?id=OHR.Xxx_ZH-CN123，拼 _UHD.jpg 得到 3840x2160 高清图；
            // API19 默认 TLS1.0 无法与现代 bing 握手，故用 http（已开启 cleartext）。
            downloadTo("http://www.bing.com" + bases[i] + "_UHD.jpg", f);
        }
        setBg(f);
    }

    /** 确保当日 Bing 元数据（最多 8 张）已缓存；跨天则重拉并清理旧图。 */
    private void ensureBingMeta() throws Exception {
        String today = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
        SharedPreferences p = Wallpaper.prefs(this);
        if (today.equals(p.getString(Wallpaper.K_BING_DAY, ""))
                && !p.getString(Wallpaper.K_BING_URLS, "").isEmpty()) return;
        String meta = httpGet(
                "http://www.bing.com/HPImageArchive.aspx?format=js&idx=0&n=8&mkt=zh-CN", 8000);
        List<String> list = new ArrayList<>();
        Matcher m = Pattern.compile("\"urlbase\":\"(.*?)\"").matcher(meta);
        while (m.find()) list.add(m.group(1).replace("\\/", "/"));
        Log.i(RemoteService.TAG, "bing meta parsed " + list.size() + " images");
        if (!list.isEmpty()) {
            for (int i = 0; i < 8; i++) {
                File bf = Wallpaper.bingFile(this, i);
                if (bf.exists()) bf.delete();
            }
            p.edit().putString(Wallpaper.K_BING_DAY, today)
                    .putString(Wallpaper.K_BING_URLS, TextUtils.join("\n", list)).apply();
        }
    }

    private void setBg(File f) {
        final Bitmap bmp = decodeSampled(f);
        if (bmp != null) {
            ui.post(() -> wallpaperView.setImageBitmap(bmp)); // CENTER_CROP 按屏幕裁剪，不拉伸
        }
    }

    /** 按屏幕实际分辨率降采样解码：4K 屏几乎不降采样，1080p 屏自动减半避免 OOM。 */
    private Bitmap decodeSampled(File f) {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int reqW = dm.widthPixels > 0 ? dm.widthPixels : 1920;
        int reqH = dm.heightPixels > 0 ? dm.heightPixels : 1080;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        int s = 1;
        while (o.outWidth / (s * 2) >= reqW && o.outHeight / (s * 2) >= reqH) s *= 2;
        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = s;
        return BitmapFactory.decodeFile(f.getAbsolutePath(), o2);
    }

    private void downloadTo(String url, File dest) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0");
        InputStream in = c.getInputStream();
        FileOutputStream out = new FileOutputStream(dest);
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        out.close();
        in.close();
        c.disconnect();
    }

    // -------------------------------------------------------------- weather

    private void loadWeatherAsync() {
        new Thread(() -> {
            try {
                // wttr.in 按出口 IP 自动定位，无需 key；lang=zh 返回中文天气
                String w = httpGet("http://wttr.in/?format=%C+%t&lang=zh", 8000).trim();
                if (w.length() > 0 && !w.toLowerCase(Locale.US).contains("unknown")
                        && !w.toLowerCase(Locale.US).contains("html")) {
                    final String txt = w;
                    ui.post(() -> weatherView.setText(txt));
                }
            } catch (Throwable ignore) {
            }
        }, "launcher-weather").start();
    }

    // ------------------------------------------------------------- helpers

    private String httpGet(String url, int timeout) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(timeout);
        c.setReadTimeout(timeout);
        c.setRequestProperty("User-Agent", "curl/7.64");
        InputStream in = c.getInputStream();
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
        in.close();
        c.disconnect();
        return new String(bos.toByteArray(), "UTF-8");
    }

    private static class AppItem {
        String pkg;
        String label;
        Drawable icon;
    }
}
