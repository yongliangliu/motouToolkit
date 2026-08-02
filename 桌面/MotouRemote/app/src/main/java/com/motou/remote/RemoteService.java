package com.motou.remote;

import android.app.ActivityManager;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.util.List;

/**
 * 常驻前台服务：进程内启动内嵌 HTTP 服务，供手机浏览器访问遥控页面。
 * START_STICKY 保证被系统回收后自动重启。
 */
public class RemoteService extends Service {

    static final String TAG = "MotouRemote";
    static final int PORT = 9999;
    private static final String CHANNEL_ID = "motou_remote";
    private static final int NOTIF_ID = 1;
    private static final long HEARTBEAT_INTERVAL_MS = 15_000L;

    private RemoteHttpServer httpServer;
    private MotouController controller;
    private ProvisioningHotspotController provisioningHotspot;
    private PowerManager.WakeLock wakeLock;

    // HomeShell 的 MainActivity 是原厂桌面；DLNA/Miracast 是同包内的其它 Activity，必须允许显示。
    private static final ComponentName HOMESHELL_MAIN_ACTIVITY = new ComponentName(
            "com.yunos.tv.homeshell", "com.yunos.tv.homeshell.activity.MainActivity");
    private static final String DINGTALK_FOCUS_PKG = "com.alibaba.dingtalk.focus";
    // 老设备只有约 512MB 内存；2 秒检查一次足以处理桌面和钉钉切换。
    private static final long GUARD_INTERVAL_MS = 2000L;
    private static final long DINGTALK_RECLAIM_DELAY_MS = 1000L;
    // BOOT_COMPLETED 在系统 HOME 已启动后到达；只延迟拉起一次，避免扩大可能打断 DLNA 的时间窗口。
    private static final long BOOT_HOME_LAUNCH_DELAY_MS = 5000L;
    private Handler guardHandler;
    private Handler bootHomeHandler;

    @Override
    public void onCreate() {
        super.onCreate();
        controller = new MotouController(this);
        startForegroundCompat();
        acquireWakeLock();
        scheduleHeartbeat(this);
        provisioningHotspot = ProvisioningHotspotController.get(this);
        provisioningHotspot.start();
        // 发现 controlURL + 启动 HTTP 服务，放到后台线程避免阻塞主线程
        new Thread(() -> {
            controller.discoverUrls();
            try {
                httpServer = new RemoteHttpServer(this, controller, PORT);
                httpServer.start();
                Log.i(TAG, "HTTP server started on 0.0.0.0:" + PORT
                        + " , open http://" + Net.localIp(this) + ":" + PORT);
            } catch (IOException e) {
                Log.e(TAG, "HTTP server start failed", e);
            }
        }, "motou-http-boot").start();

        startForegroundGuard();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 每次被启动（包括心跳唤醒）都续约下一次系统心跳。
        scheduleHeartbeat(this);
        // 只在开机接收器显式标记时拉起桌面；平时服务心跳不会抢占前台。
        if (intent != null && intent.getBooleanExtra(EXTRA_BOOT_HOME, false)) {
            scheduleHomeLaunch();
        }
        return START_STICKY;
    }

    /** 开机后只拉起一次魔投桌面；运行期由 Activity 精确匹配决定是否切回。 */
    private void scheduleHomeLaunch() {
        if (bootHomeHandler == null) bootHomeHandler = new Handler(Looper.getMainLooper());
        bootHomeHandler.removeCallbacks(bootHomeLaunchTask);
        bootHomeHandler.postDelayed(bootHomeLaunchTask, BOOT_HOME_LAUNCH_DELAY_MS);
    }

    private final Runnable bootHomeLaunchTask = new Runnable() {
        @Override public void run() {
            try {
                Log.i(TAG, "Boot window: bringing MotouRemote launcher to foreground");
                launchMotouHome();
            } catch (Throwable t) {
                Log.w(TAG, "Unable to launch MotouRemote during boot window", t);
            }
        }
    };

    @Override
    public void onDestroy() {
        if (guardHandler != null) guardHandler.removeCallbacks(foregroundGuardTask);
        if (bootHomeHandler != null) bootHomeHandler.removeCallbacks(bootHomeLaunchTask);
        if (httpServer != null) httpServer.stop();
        if (provisioningHotspot != null) provisioningHotspot.stop();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "魔投遥控服务", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            if (nm != null) nm.createNotificationChannel(ch);
            Notification n = new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle("魔投遥控服务运行中")
                    .setContentText("手机浏览器访问 " + Net.localIp(this) + ":" + PORT)
                    .setSmallIcon(android.R.drawable.ic_menu_manage)
                    .build();
            startForeground(NOTIF_ID, n);
        } else {
            // 旧系统（含目标 YunOS 4.x）：普通 startForeground 用最简 Notification
            try {
                Notification n = new Notification.Builder(this)
                        .setContentTitle("魔投遥控服务运行中")
                        .setContentText("手机浏览器访问 " + Net.localIp(this) + ":" + PORT)
                        .setSmallIcon(android.R.drawable.ic_menu_manage)
                        .getNotification();
                startForeground(NOTIF_ID, n);
            } catch (Throwable t) {
                // 某些定制 ROM 不支持前台通知，退化为普通后台服务
            }
        }
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG + ":wl");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Throwable ignore) {
        }
    }

    /** 只拦截 HomeShell 桌面主页和钉钉；HomeShell 的所有投屏 Activity 均放行。 */
    private void startForegroundGuard() {
        if (guardHandler != null) return;
        guardHandler = new Handler(Looper.getMainLooper());
        guardHandler.postDelayed(foregroundGuardTask, GUARD_INTERVAL_MS);
    }

    private final Runnable foregroundGuardTask = new Runnable() {
        @Override public void run() {
            try {
                if (!isScreenOn()) {
                    return;
                }

                ComponentName foregroundActivity = getForegroundActivity();
                if (HOMESHELL_MAIN_ACTIVITY.equals(foregroundActivity)) {
                    Log.i(TAG, "HomeShell launcher is foreground; returning to Motou home");
                    launchMotouHome();
                } else if (foregroundActivity != null
                        && DINGTALK_FOCUS_PKG.equals(foregroundActivity.getPackageName())) {
                    Log.i(TAG, "DingTalk Focus is foreground; returning to Motou home");
                    launchMotouHome();
                    scheduleDingtalkReclaim();
                }
            } catch (Throwable ignore) {
            } finally {
                if (guardHandler != null) guardHandler.postDelayed(this, GUARD_INTERVAL_MS);
            }
        }
    };

    /** 返回前台 Activity（GET_TASKS 在 API19 仍返回真实栈顶）。 */
    private ComponentName getForegroundActivity() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
            if (tasks != null && !tasks.isEmpty()) {
                return tasks.get(0).topActivity;
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    private void launchMotouHome() {
        Intent i = new Intent(RemoteService.this, LauncherActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        startActivity(i);
    }

    /**
     * 魔投桌面接管前台后，通过厂商 system 服务彻底停止钉钉两个进程。
     *
     * <p>钉钉是 /system/app，普通 killBackgroundProcesses 无效；
     * 先延迟 1 秒，确保它已从前台退出。</p>
     */
    private void scheduleDingtalkReclaim() {
        if (guardHandler == null) return;
        guardHandler.postDelayed(new Runnable() {
            @Override public void run() {
                SystemPackageController.forceStopDingtalk(RemoteService.this);
            }
        }, DINGTALK_RECLAIM_DELAY_MS);
    }

    /** 屏幕熄灭时不打扰（避免看门狗把设备唤醒/切屏）。 */
    private boolean isScreenOn() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm == null || pm.isScreenOn();
        } catch (Throwable t) {
            return true;
        }
    }

    /** 便捷启动入口 */
    static void startSelf(Context ctx) {
        startSelf(ctx, false);
    }

    static final String EXTRA_BOOT_HOME = "boot_home";

    /**
     * 用 AlarmManager 在系统进程中保留一次性心跳。
     *
     * <p>YunOS 在 512MB 内存压力下不一定及时重启 START_STICKY 服务；
     * 即使本进程已被回收，系统仍会投递这个显式广播，由接收器重新拉起服务。
     * 使用一次性精确闹钟而不是重复闹钟，避免 API19 自动合并重复闹钟。</p>
     */
    static void scheduleHeartbeat(Context ctx) {
        try {
            Context app = ctx.getApplicationContext();
            AlarmManager alarm = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (alarm == null) return;

            Intent heartbeat = new Intent(app, ServiceHeartbeatReceiver.class);
            heartbeat.setAction(ServiceHeartbeatReceiver.ACTION_HEARTBEAT);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pending = PendingIntent.getBroadcast(app, 0, heartbeat, flags);
            long triggerAt = SystemClock.elapsedRealtime() + HEARTBEAT_INTERVAL_MS;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                alarm.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending);
            } else {
                alarm.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Unable to schedule service heartbeat", t);
        }
    }

    /** 启动服务；bootHome=true 时开机后额外拉起魔投桌面。 */
    static void startSelf(Context ctx, boolean bootHome) {
        Intent i = new Intent(ctx, RemoteService.class);
        if (bootHome) i.putExtra(EXTRA_BOOT_HOME, true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }
}
