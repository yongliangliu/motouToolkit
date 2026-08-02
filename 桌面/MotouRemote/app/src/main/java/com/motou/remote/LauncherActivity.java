package com.motou.remote;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pManager;
import android.text.TextUtils;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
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
 * TV 桌面启动器（HOME）：由 BootReceiver 在开机窗口显式拉起，并顺带保活常驻遥控服务。
 * 运行期只接管 HomeShell 的桌面 MainActivity，同包的 DLNA/Miracast Activity 均放行。
 * 界面：Bing 每日壁纸/自定义多图轮播背景 + 左上角大号时间/日期/天气 + 底部一排可左右切换的圆角应用磁贴。
 * 无第三方依赖，全部用 Android 框架 API 手写以适配 YunOS 4.4(API19)。
 */
public class LauncherActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private ClockView timeView;
    private TextView dateView, weatherView, forecastView, remoteAddressView;
    private LinearLayout appRow;
    private ImageView wallpaperView;
    private FrameLayout root;
    private FrameLayout tray; // 应用托盘与右下角地址：无遥控输入超时后一起隐藏
    private volatile boolean launcherVisible;
    private Bitmap wallpaperBitmap;

    private BroadcastReceiver timeTick;
    private BroadcastReceiver wpReceiver;
    private BroadcastReceiver appsReceiver;
    private BroadcastReceiver networkReceiver;
    private final Random rnd = new Random();
    private static final long WP_CUSTOM_INTERVAL_MS = 5 * 1000L; // 多图轮播模式：5 秒切一张
    private static final long WP_SELECTED_HOLD_MS = 15 * 1000L;   // 手动选图后固定展示 15 秒
    private static final long WP_INTERVAL_MS = 2 * 60 * 1000L;    // Bing 活跃态：2 分钟切一张
    private static final long WP_INTERVAL_IDLE_MS = 30 * 1000L;  // Bing 空闲态：30 秒切一张
    private static final long TRAY_IDLE_MS = 2 * 60 * 1000L;      // 2 分钟无遥控输入则隐藏托盘

    /** 每 N 分/秒自动切换：bing/custom 均随机换图；间隔按模式和托盘可见性取值。 */
    private final Runnable wpRotate = new Runnable() {
        public void run() {
            advanceWallpaper();
            ui.postDelayed(this, wpInterval());
        }
    };

    /** 空闲到点：隐藏应用托盘（保留时间/天气），下次遥控输入时重现。 */
    private final Runnable trayHide = new Runnable() {
        public void run() { setTrayVisible(false); }
    };

    private static final long WEATHER_REFRESH_MS = 30 * 60 * 1000L; // 每 30 分钟刷新天气（兼顾出口 IP 变化）

    /** 定时刷新天气：立即拉一次，之后每 30 分钟一次。 */
    private final Runnable weatherTick = new Runnable() {
        public void run() {
            loadWeatherAsync();
            ui.postDelayed(this, WEATHER_REFRESH_MS);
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
        // 壁纸、天气与托盘均在 onResume 驱动，进入其他应用后可完整释放。
    }

    // ------------------------------------------------------------------ UI

    private int dp(float v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    /**
     * 用字形的实际边界绘制大号时间。
     *
     * 部分 YunOS 4.4 系统字体的 FontMetrics 与实际粗体字形不一致：
     * TextView 关闭 font padding 后会把数字上半部分裁掉，打开后又会留下很大的下方空白。
     * 这里使用 getTextBounds 计算真实字形高度，同时为阴影留足空间，
     * 既不裁字也不依赖该设备有问题的字体指标。
     */
    private final class ClockView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        private final Rect glyphBounds = new Rect();
        private final Rect textBounds = new Rect();
        private String text = "--:--";
        private float shadowRadius;
        private float shadowDy;

        ClockView(Context context) {
            super(context);
            paint.setColor(Color.WHITE);
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            setContentDescription(text);
        }

        void setTextSizeSp(float size) {
            paint.setTextSize(TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP, size, getResources().getDisplayMetrics()));
            requestLayout();
        }

        void setClockShadow(float radius, float dy, int color) {
            shadowRadius = radius;
            shadowDy = dy;
            paint.setShadowLayer(radius, 0, dy, color);
            requestLayout();
        }

        void setText(String value) {
            if (value == null) value = "";
            if (value.equals(text)) return;
            text = value;
            setContentDescription(value);
            requestLayout();
            invalidate();
        }

        private void updateGlyphBounds() {
            // 包含所有可能出现的时间字符，保证分钟跳变时高度和基线不抖动。
            paint.getTextBounds("0123456789:", 0, 11, glyphBounds);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            updateGlyphBounds();
            // 这台 YunOS 的字体 advance width 同样会小于实际粗体字形，
            // 因此宽度同时取 measureText 与 getTextBounds 的较大值，并留出安全边距。
            paint.getTextBounds(text, 0, text.length(), textBounds);
            int safety = dp(10);
            int left = (int) Math.ceil(shadowRadius) + safety + Math.max(0, -textBounds.left);
            int right = (int) Math.ceil(shadowRadius) + safety;
            int top = (int) Math.ceil(shadowRadius + Math.max(0, -shadowDy));
            int bottom = (int) Math.ceil(shadowRadius + Math.max(0, shadowDy));
            float textWidth = Math.max(paint.measureText("00:00"), paint.measureText(text));
            int glyphRight = Math.max((int) Math.ceil(textWidth), textBounds.right);
            int desiredWidth = left + glyphRight + right;
            int desiredHeight = top + glyphBounds.height() + bottom;
            setMeasuredDimension(resolveSize(desiredWidth, widthMeasureSpec),
                    resolveSize(desiredHeight, heightMeasureSpec));
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            super.onDraw(canvas);
            updateGlyphBounds();
            paint.getTextBounds(text, 0, text.length(), textBounds);
            float x = (float) Math.ceil(shadowRadius) + dp(10) + Math.max(0, -textBounds.left);
            float top = (float) Math.ceil(shadowRadius + Math.max(0, -shadowDy));
            canvas.drawText(text, x, top - glyphBounds.top, paint);
        }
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

        // 左上角：时间 / 天气 / 日期
        LinearLayout topBox = new LinearLayout(this);
        topBox.setOrientation(LinearLayout.VERTICAL);
        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        topLp.gravity = Gravity.TOP | Gravity.START;
        topLp.leftMargin = dp(44);
        // 顶部留约 5% 安全区，防止 TV overscan 裁到时间。
        topLp.topMargin = dp(48);
        root.addView(topBox, topLp);

        timeView = new ClockView(this);
        timeView.setTextSizeSp(76);
        timeView.setClockShadow(dp(6), dp(2), 0x99000000);
        timeView.setText("--:--");
        topBox.addView(timeView);

        weatherView = new TextView(this);
        weatherView.setTextColor(0xFFE6E9F2);
        weatherView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        weatherView.setShadowLayer(dp(4), 0, dp(1), 0x99000000);
        weatherView.setIncludeFontPadding(false);
        weatherView.setText("");

        dateView = new TextView(this);
        dateView.setTextColor(0xFFE6E9F2);
        dateView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        dateView.setShadowLayer(dp(4), 0, dp(1), 0x99000000);
        dateView.setIncludeFontPadding(false);
        dateView.setText("");
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        // 与时钟的可见数字左边缘对齐：时钟内部预留了 6dp 阴影 + 10dp 安全区。
        int infoLeftMargin = dp(16);
        dLp.leftMargin = infoLeftMargin;
        dLp.topMargin = dp(10); // 时间与日期间的固定小间距（取代之前字体内边距造成的巨大空隙）
        topBox.addView(dateView, dLp);

        // 当前天气独立成行，避免大号时间的宽度把体感/湿度挤出屏幕。
        LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wLp.leftMargin = infoLeftMargin;
        wLp.topMargin = dp(10);
        topBox.addView(weatherView, wLp);

        // 当前天气下方：未来 3 天预报（今/明/后 + 最低~最高温 + 状况）
        forecastView = new TextView(this);
        forecastView.setTextColor(0xFFE6E9F2);
        forecastView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        forecastView.setShadowLayer(dp(4), 0, dp(1), 0x99000000);
        forecastView.setText("");
        LinearLayout.LayoutParams fcLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fcLp.leftMargin = infoLeftMargin;
        fcLp.topMargin = dp(10);
        topBox.addView(forecastView, fcLp);

        // 底部托盘层：应用磁贴 + 右下角当前 IP:端口
        tray = new FrameLayout(this);
        root.addView(tray, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        HorizontalScrollView scroller = new HorizontalScrollView(this);
        scroller.setHorizontalScrollBarEnabled(false);
        scroller.setClipToPadding(false);
        scroller.setClipChildren(false);
        scroller.setPadding(dp(44), dp(28), dp(44), dp(28));
        FrameLayout.LayoutParams scLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scLp.gravity = Gravity.BOTTOM;
        scLp.bottomMargin = dp(30);
        tray.addView(scroller, scLp);

        appRow = new LinearLayout(this);
        appRow.setOrientation(LinearLayout.HORIZONTAL);
        appRow.setClipChildren(false);
        scroller.addView(appRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        remoteAddressView = new TextView(this);
        remoteAddressView.setTextColor(0xCCFFFFFF);
        remoteAddressView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        remoteAddressView.setShadowLayer(dp(3), 0, dp(1), 0xCC000000);
        remoteAddressView.setIncludeFontPadding(false);
        remoteAddressView.setFocusable(false);
        FrameLayout.LayoutParams addressLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        addressLp.gravity = Gravity.BOTTOM | Gravity.END;
        addressLp.rightMargin = dp(44);
        addressLp.bottomMargin = dp(18);
        tray.addView(remoteAddressView, addressLp);
        updateRemoteAddress();

        setContentView(root);

    }

    // -------------------------------------------------------------- app row

    private void loadApps() {
        new Thread(() -> {
            final List<AppItem> items = queryLaunchable();
            if (launcherVisible) ui.post(() -> {
                if (launcherVisible) populateApps(items);
            });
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
                AppSwitcher.onAppLaunched(this, pkg);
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
        launcherVisible = true;
        updateClock();
        applyWallpaper();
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
                    String op = i.getStringExtra(Wallpaper.EXTRA_OP);
                    // next=随机换一张；select=显示手动选图；reload=重载当前模式
                    if ("next".equals(op)) advanceWallpaper();
                    else applyWallpaper();
                    // 手动换图或切换模式后重新计时，避免新图立即被旧定时任务覆盖。
                    ui.removeCallbacks(wpRotate);
                    ui.postDelayed(wpRotate, "select".equals(op) ? WP_SELECTED_HOLD_MS : wpInterval());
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
        if (networkReceiver == null) {
            networkReceiver = new BroadcastReceiver() {
                public void onReceive(Context c, Intent i) { updateRemoteAddress(); }
            };
            IntentFilter nf = new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION);
            nf.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
            nf.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
            registerReceiver(networkReceiver, nf);
        }
        ui.removeCallbacks(wpRotate);
        ui.postDelayed(wpRotate, wpInterval());
        // 回到前台视为一次交互：确保托盘可见并启动 2 分钟空闲隐藏计时
        setTrayVisible(true);
        resetTrayIdle();
        // 天气：回前台立即拉一次，并持续每 30 分钟刷新
        ui.removeCallbacks(weatherTick);
        ui.post(weatherTick);
        // 每次回到前台重新加载托盘：卸载确认框期间 onPause 会注销包变更接收器，
        // 收不到 ACTION_PACKAGE_REMOVED，故回前台时主动刷新以剔除已卸载应用。
        loadApps();
    }

    @Override
    protected void onPause() {
        super.onPause();
        launcherVisible = false;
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
        if (networkReceiver != null) {
            try { unregisterReceiver(networkReceiver); } catch (Throwable ignore) {}
            networkReceiver = null;
        }
        ui.removeCallbacks(wpRotate);
        ui.removeCallbacks(trayHide);
        ui.removeCallbacks(weatherTick);
    }

    /**
     * 其他应用全屏前台时，清空壁纸 Bitmap 和应用图标 View。
     * 遥控 HTTP 服务仍在同一进程常驻，但不再为后台桌面保留大图内存。
     */
    @Override
    protected void onStop() {
        releaseLauncherGraphics();
        super.onStop();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_UI_HIDDEN) releaseLauncherGraphics();
    }

    private void releaseLauncherGraphics() {
        if (wallpaperView != null) wallpaperView.setImageDrawable(null);
        Bitmap old = wallpaperBitmap;
        wallpaperBitmap = null;
        if (old != null && !old.isRecycled()) old.recycle();
        if (appRow != null) appRow.removeAllViews();
    }

    /** HOME 桌面：按返回键不退出。 */
    @Override
    public void onBackPressed() {
        // no-op
    }

    // -------------------------------------------------------------- 托盘空闲

    /** 任意遥控/触摸输入都会经此：先唤出托盘，再复位空闲计时。 */
    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        setTrayVisible(true);
        resetTrayIdle();
    }

    /** 当前轮播间隔：custom 固定 5 秒；Bing 根据托盘可见性为 2 分钟/30 秒。 */
    private long wpInterval() {
        if ("custom".equals(Wallpaper.mode(this))) return WP_CUSTOM_INTERVAL_MS;
        return (tray != null && tray.getVisibility() != View.VISIBLE)
                ? WP_INTERVAL_IDLE_MS : WP_INTERVAL_MS;
    }

    /** 重置“无输入 2 分钟隐藏托盘”计时。 */
    private void resetTrayIdle() {
        ui.removeCallbacks(trayHide);
        ui.postDelayed(trayHide, TRAY_IDLE_MS);
    }

    /** 显示/隐藏应用托盘；切换后按当前模式和新状态重排轮播节奏。 */
    private void setTrayVisible(boolean show) {
        if (tray == null) return;
        if (show) updateRemoteAddress();
        boolean visible = tray.getVisibility() == View.VISIBLE;
        if (show == visible) return;
        if (show) {
            tray.setVisibility(View.VISIBLE);
            tray.animate().alpha(1f).setDuration(180).start();
            if (appRow.getChildCount() > 0) appRow.getChildAt(0).requestFocus();
        } else {
            tray.animate().alpha(0f).setDuration(180)
                    .withEndAction(() -> tray.setVisibility(View.GONE)).start();
        }
        // 托盘可见性变化会改变轮播节奏，立即按新间隔重排下一次切换
        ui.removeCallbacks(wpRotate);
        ui.postDelayed(wpRotate, wpInterval());
    }

    /** 托盘右下角只显示当前可访问的 IP 和端口。 */
    private void updateRemoteAddress() {
        if (remoteAddressView != null)
            remoteAddressView.setText(Net.localIp(this) + ":" + RemoteService.PORT);
    }

    // ------------------------------------------------------------ wallpaper

    /** 按当前模式应用壁纸（不前进轮播）：custom=当前轮播图；bing=随机一张 Bing UHD。 */
    private void applyWallpaper() {
        new Thread(() -> {
            try {
                if (!launcherVisible) return;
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

    /** 随机换一张：custom 有多张时不连续重复；bing 从当日图片中随机。 */
    private void advanceWallpaper() {
        new Thread(() -> {
            try {
                if (!launcherVisible) return;
                if ("custom".equals(Wallpaper.mode(this))) {
                    File f = Wallpaper.randomCustom(this);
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
            ui.post(() -> {
                if (!launcherVisible) {
                    bmp.recycle();
                    return;
                }
                Bitmap old = wallpaperBitmap;
                wallpaperBitmap = bmp;
                wallpaperView.setImageBitmap(bmp); // CENTER_CROP 按屏幕裁剪，不拉伸
                if (old != null && old != bmp && !old.isRecycled()) old.recycle();
            });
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
            // 开机后网络/DNS 可能尚未就绪，wttr.in 也偶发限流/超时；
            // 故失败时退避重试几次，避免一次失败后永远空白。
            for (int attempt = 0; attempt < 4; attempt++) {
                if (!launcherVisible) return;
                try {
                    // j1 = 完整 JSON（当前天气 + 未来 3 天预报），按出口 IP 自动定位；
                    // lang=zh-cn 使状况文字为中文（JSON 里键名为 "lang_zh-cn"）。
                    String json = httpGet("http://wttr.in/?format=j1&lang=zh-cn", 12000);
                    org.json.JSONObject root = new org.json.JSONObject(json);
                    org.json.JSONObject cc = root.getJSONArray("current_condition").getJSONObject(0);
                    String cur = zhDesc(cc) + " " + cc.getString("temp_C") + "° 体感"
                            + cc.getString("FeelsLikeC") + "° 湿度" + cc.getString("humidity") + "%";

                    org.json.JSONArray days = root.getJSONArray("weather");
                    StringBuilder fc = new StringBuilder();
                    int n = Math.min(3, days.length());
                    for (int i = 0; i < n; i++) {
                        org.json.JSONObject d = days.getJSONObject(i);
                        org.json.JSONArray hourly = d.getJSONArray("hourly");
                        // 取正午时段（index 4 ≈ 12:00）代表当天状况
                        org.json.JSONObject mid = hourly.getJSONObject(Math.min(4, hourly.length() - 1));
                        if (i > 0) fc.append('\n');
                        fc.append(dayLabel(i)).append(' ')
                          .append(d.getString("mintempC")).append('~')
                          .append(d.getString("maxtempC")).append("° ")
                          .append(zhDesc(mid));
                    }
                    final String curTxt = cur;
                    final String fcTxt = fc.toString();
                    ui.post(() -> {
                        if (launcherVisible) {
                            weatherView.setText(curTxt);
                            forecastView.setText(fcTxt);
                        }
                    });
                    Log.i(RemoteService.TAG, "weather ok: " + curTxt + " | " + fcTxt);
                    return;
                } catch (Throwable t) {
                    // 返回非 JSON（限流 HTML/错误页）时 JSONObject 构造会抛异常，归入重试
                    Log.w(RemoteService.TAG, "weather fetch failed (attempt " + attempt + ")", t);
                }
                try { Thread.sleep(3000L * (attempt + 1)); } catch (InterruptedException e) { return; }
            }
        }, "launcher-weather").start();
    }

    /** 从 j1 节点取中文天气状况（键 "lang_zh-cn"），缺失时回退英文 weatherDesc。 */
    private static String zhDesc(org.json.JSONObject node) {
        try {
            return node.getJSONArray("lang_zh-cn").getJSONObject(0).getString("value").trim();
        } catch (Throwable ignore) {
            try { return node.getJSONArray("weatherDesc").getJSONObject(0).getString("value").trim(); }
            catch (Throwable e) { return ""; }
        }
    }

    /** 预报日期标签：今天/明天/后天。 */
    private static String dayLabel(int i) {
        return i == 0 ? "今天" : i == 1 ? "明天" : i == 2 ? "后天" : ("+" + i + "天");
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
