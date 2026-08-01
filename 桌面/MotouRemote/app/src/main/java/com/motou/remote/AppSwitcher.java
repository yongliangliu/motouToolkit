package com.motou.remote;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * 低内存设备的大型应用切换策略。
 *
 * <p>只跟踪明确列入名单的视频/音乐/投屏应用。启动另一个大型应用成功后，
 * 延迟回收上一个后台应用，避免两个视频应用同时占用约 512MB 的设备内存。
 * 魔投桌面/遥控服务、BT Pair、系统蓝牙和其它系统组件不在此名单中，永远不会被本类清理。</p>
 */
final class AppSwitcher {
    private static final String TAG = "MotouAppSwitcher";
    private static final String PREFS = "motou_app_switcher";
    private static final String KEY_LAST_HEAVY_APP = "last_heavy_app";
    private static final long CLEANUP_DELAY_MS = 5000L;
    private static final int CLEANUP_ATTEMPTS = 6;
    private static final Object STATE_LOCK = new Object();
    private static boolean stateLoaded;
    private static String lastHeavyPackage;

    private static final Set<String> HEAVY_APPS = new HashSet<>(Arrays.asList(
            "org.smarttube.beta",
            "com.xiaodianshi.tv.yst",
            "com.netease.cloudmusic.tv",
            "com.alibaba.dingtalk.focus",
            "com.dangbei.tvlauncher"
    ));

    private AppSwitcher() {
    }

    /** 在目标应用的 startActivity 成功返回后调用。 */
    static void onAppLaunched(Context context, String targetPackage) {
        if (context == null || !HEAVY_APPS.contains(targetPackage)) {
            return;
        }

        final Context app = context.getApplicationContext();
        final SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        final String previousPackage;
        synchronized (STATE_LOCK) {
            if (!stateLoaded) {
                lastHeavyPackage = prefs.getString(KEY_LAST_HEAVY_APP, null);
                stateLoaded = true;
            }
            previousPackage = lastHeavyPackage;
            lastHeavyPackage = targetPackage;
            // 这里只写一个很小的字符串；同步提交避免旧 ROM 在 HTTP 工作线程间丢失切换顺序。
            prefs.edit().putString(KEY_LAST_HEAVY_APP, targetPackage).commit();
        }
        Log.i(TAG, "Heavy app switch: " + previousPackage + " -> " + targetPackage);

        if (previousPackage == null || previousPackage.equals(targetPackage)
                || !HEAVY_APPS.contains(previousPackage)) {
            return;
        }

        Thread cleanupThread = new Thread(new Runnable() {
            @Override
            public void run() {
                final ActivityManager am =
                        (ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
                if (am == null) {
                    return;
                }

                // 冷启动 SmartTube 可能需要十几秒才真正接管前台。此前 Android 会拒绝
                // killBackgroundProcesses(仍在前台的旧应用)。重试到旧应用转入后台即可回收。
                for (int attempt = 1; attempt <= CLEANUP_ATTEMPTS; attempt++) {
                    try {
                        Thread.sleep(CLEANUP_DELAY_MS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }

                    String latestPackage;
                    synchronized (STATE_LOCK) {
                        latestPackage = lastHeavyPackage;
                    }
                    if (previousPackage.equals(latestPackage)) {
                        // 用户在延迟期间又切回了原应用，它已不再是待回收目标。
                        return;
                    }
                    if (latestPackage == null || !HEAVY_APPS.contains(latestPackage)) {
                        return;
                    }

                    try {
                        Log.i(TAG, "Reclaim previous heavy app " + previousPackage
                                + " after launching " + latestPackage + " (attempt " + attempt + ")");
                        am.killBackgroundProcesses(previousPackage);
                    } catch (Throwable t) {
                        Log.w(TAG, "Unable to reclaim " + previousPackage, t);
                        return;
                    }
                }
            }
        }, "motou-app-cleanup");
        cleanupThread.setDaemon(true);
        cleanupThread.start();
    }
}
