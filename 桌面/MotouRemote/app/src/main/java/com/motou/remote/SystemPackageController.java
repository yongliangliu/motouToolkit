package com.motou.remote;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.util.Log;

import java.util.regex.Pattern;

/** 通过厂商预装的 system UID 服务执行严格白名单内的包管理操作。 */
final class SystemPackageController {
    private static final String DINGTALK_PACKAGE = "com.alibaba.dingtalk.focus";
    private static final String MING_PACKAGE = "ming.focus.service";
    private static final String MING_RECEIVER =
            "ming.focus.service.broadcast.ClientBroadcaseReceiver";
    private static final String MING_ACTION = "MING_SETTING";
    private static final int FUNCTION_EXEC_COMMAND = 0x1001;
    private static final Pattern MAC = Pattern.compile("(?i)^[0-9a-f]{2}(:[0-9a-f]{2}){5}$");
    private static final Pattern SAFE_APK_PATH = Pattern.compile("^/[A-Za-z0-9_./-]+\\.apk$");

    private SystemPackageController() {
    }

    /**
     * 强制停止钉钉投屏。
     *
     * <p>ming.focus.service 的预装广播接收器以 android.uid.system 运行，
     * 并持有 FORCE_STOP_PACKAGES。它要求 Intent.package 伪装为钉钉才允许
     * function=0x1001；显式 Component 仍确保广播只投递给厂商接收器。
     * 命令完全固定，不接受 HTTP 或用户输入，避免把 system shell 暴露为通用入口。</p>
     */
    static void forceStopDingtalk(Context context) {
        sendSystemCommand(context, "am force-stop --user 0 " + DINGTALK_PACKAGE);
        Log.i(RemoteService.TAG, "Requested system force-stop for DingTalk Focus");
    }

    /** 由 system UID 的独立 Dalvik 进程发起配对，具备确认无界面蓝牙配对所需权限。 */
    static boolean pairBluetooth(Context context, String mac) {
        return runMotouSystemTool(context, "bt-pair", mac);
    }

    /**
     * 清除诊断期间留下的 A2DP/HFP 强制启用状态。
     *
     * <p>46 固件没有在蓝牙栈启动时初始化这两个 profile，单独 pm enable
     * 会令 A2dpService 在 mStateMachine == null 时被调用，可导致系统进程重启。</p>
     */
    static void disableBluetoothAudioProfiles(Context context) {
        ComponentName a2dp = new ComponentName("com.android.bluetooth",
                "com.android.bluetooth.a2dp.A2dpService");
        ComponentName headset = new ComponentName("com.android.bluetooth",
                "com.android.bluetooth.hfp.HeadsetService");
        PackageManager pm = context.getPackageManager();
        boolean changed = false;
        if (pm.getComponentEnabledSetting(a2dp) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
            sendSystemCommand(context, "pm disable --user 0 com.android.bluetooth/.a2dp.A2dpService");
            changed = true;
        }
        if (pm.getComponentEnabledSetting(headset) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
            sendSystemCommand(context, "pm disable --user 0 com.android.bluetooth/.hfp.HeadsetService");
            changed = true;
        }
        Log.i(RemoteService.TAG, changed ? "Requested disabling unsafe Bluetooth A2DP/HFP overrides"
                : "No unsafe Bluetooth A2DP/HFP component override found");
    }

    /** 连接厂商 MediaTek BluetoothProfileManager 的 A2DP 与 HFP Profile。 */
    static boolean connectBluetoothAudio(Context context, String mac) {
        return runMotouSystemTool(context, "bt-connect", mac);
    }

    static boolean disconnectBluetoothAudio(Context context, String mac) {
        return runMotouSystemTool(context, "bt-disconnect", mac);
    }

    static boolean unpairBluetooth(Context context, String mac) {
        return runMotouSystemTool(context, "bt-unpair", mac);
    }

    static boolean confirmBluetoothPairing(Context context, String mac, String pin) {
        if (!validMac(mac)) return false;
        if (pin != null && !pin.matches("^[0-9]{1,16}$")) return false;
        return runMotouSystemTool(context, "bt-confirm", mac, pin == null ? "-" : pin);
    }

    private static boolean runMotouSystemTool(Context context, String action, String... args) {
        if (!("bt-pair".equals(action) || "bt-connect".equals(action)
                || "bt-disconnect".equals(action) || "bt-unpair".equals(action)
                || "bt-confirm".equals(action))) return false;
        if (args.length == 0 || !validMac(args[0])) return false;
        for (String arg : args) {
            if (arg == null || !arg.matches("^[A-Za-z0-9:._-]+$")) return false;
        }
        try {
            String apk = context.getApplicationInfo().sourceDir;
            if (apk == null || !SAFE_APK_PATH.matcher(apk).matches()) return false;
            // app_process 会初始化 AndroidRuntime/Binder JNI；裸 dalvikvm 无法访问 ServiceManager。
            StringBuilder cmd = new StringBuilder("/system/bin/app_process -Djava.class.path=")
                    .append(apk).append(" /system/bin com.motou.remote.SystemCommandMain ").append(action);
            for (String arg : args) cmd.append(' ').append(arg);
            sendSystemCommand(context, cmd.toString());
            Log.i(RemoteService.TAG, "Requested system tool action " + action + " for " + args[0]);
            return true;
        } catch (Throwable t) {
            Log.w(RemoteService.TAG, "Unable to request system tool action " + action, t);
            return false;
        }
    }

    static boolean validMac(String mac) {
        return mac != null && MAC.matcher(mac).matches();
    }

    private static void sendSystemCommand(Context context, String cmd) {
        try {
            Intent command = new Intent(MING_ACTION);
            command.setComponent(new ComponentName(MING_PACKAGE, MING_RECEIVER));
            command.setPackage(DINGTALK_PACKAGE);
            command.putExtra("function", FUNCTION_EXEC_COMMAND);
            command.putExtra("cmd", cmd);
            context.sendBroadcast(command);
        } catch (Throwable t) {
            Log.w(RemoteService.TAG, "Unable to send command through ming.focus.service", t);
        }
    }
}
