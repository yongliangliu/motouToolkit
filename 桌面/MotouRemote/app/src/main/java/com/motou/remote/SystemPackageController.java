package com.motou.remote;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.security.MessageDigest;
import java.util.regex.Pattern;

/** 通过厂商预装的 system UID 服务执行严格白名单内的包管理操作。 */
final class SystemPackageController {
    private static final String DINGTALK_PACKAGE = "com.alibaba.dingtalk.focus";
    private static final String MING_PACKAGE = "ming.focus.service";
    private static final String MING_RECEIVER =
            "ming.focus.service.broadcast.ClientBroadcaseReceiver";
    private static final String MING_ACTION = "MING_SETTING";
    private static final int FUNCTION_EXEC_COMMAND = 0x1001;
    private static final String BLUETOOTH_ODEX = "/system/app/Bluetooth.odex";
    private static final String BLUETOOTH_ODEX_ORIGINAL_SHA256 =
            "9eaa9a8215dfb92540c2cb77eacbb2fd343be15cc633941f3f40ff0fd06dfe2a";
    private static final String BLUETOOTH_ODEX_A2DP_SHA256 =
            "1f1f39238c2824057a4e4e8e2d7a6dbacfacbb4d2ace9cf7568f517b79a875d0";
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

    /** 连接厂商 MediaTek BluetoothProfileManager 的 A2DP 播放 Profile。 */
    static boolean connectBluetoothAudio(Context context, String mac) {
        return runMotouSystemTool(context, "bt-connect", mac);
    }

    static boolean disconnectBluetoothAudio(Context context, String mac) {
        return runMotouSystemTool(context, "bt-disconnect", mac);
    }

    /** 连接厂商 MediaTek BluetoothProfileManager 的 HID 输入 Profile。 */
    static boolean connectBluetoothHid(Context context, String mac) {
        return runMotouSystemTool(context, "bt-hid-connect", mac);
    }

    static boolean disconnectBluetoothHid(Context context, String mac) {
        return runMotouSystemTool(context, "bt-hid-disconnect", mac);
    }

    static boolean unpairBluetooth(Context context, String mac) {
        return runMotouSystemTool(context, "bt-unpair", mac);
    }

    static boolean confirmBluetoothPairing(Context context, String mac, String pin) {
        if (!validMac(mac)) return false;
        if (pin != null && !pin.matches("^[0-9]{1,16}$")) return false;
        return runMotouSystemTool(context, "bt-confirm", mac, pin == null ? "-" : pin);
    }

    /**
     * 仅在目标 ODEX 补丁已安装时启用 A2DP manifest service；原始固件则强制禁用。
     * 未知哈希不做任何系统修改。
     */
    static void configureBluetoothA2dpComponent(Context context) {
        String digest = sha256(new File(BLUETOOTH_ODEX));
        String action;
        if (BLUETOOTH_ODEX_A2DP_SHA256.equals(digest)) {
            action = "bt-a2dp-enable";
        } else if (BLUETOOTH_ODEX_ORIGINAL_SHA256.equals(digest)) {
            action = "bt-a2dp-disable";
        } else {
            Log.e(RemoteService.TAG, "Unknown Bluetooth.odex; refusing A2DP component change: "
                    + digest);
            return;
        }
        if (runMotouSystemTool(context, action)) {
            Log.i(RemoteService.TAG, "Requested Bluetooth A2DP component action " + action
                    + " for ODEX " + digest);
        }
    }

    private static String sha256(File file) {
        FileInputStream input = null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            input = new FileInputStream(file);
            byte[] buffer = new byte[16384];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                if (count > 0) digest.update(buffer, 0, count);
            }
            StringBuilder value = new StringBuilder(64);
            for (byte b : digest.digest()) value.append(String.format("%02x", b & 0xff));
            return value.toString();
        } catch (Throwable t) {
            Log.e(RemoteService.TAG, "Unable to hash " + file, t);
            return "";
        } finally {
            if (input != null) try { input.close(); } catch (Throwable ignore) {}
        }
    }

    private static boolean runMotouSystemTool(Context context, String action, String... args) {
        boolean noDeviceArgument = "bt-a2dp-enable".equals(action)
                || "bt-a2dp-disable".equals(action);
        if (!(noDeviceArgument || "bt-pair".equals(action) || "bt-connect".equals(action)
                || "bt-disconnect".equals(action) || "bt-unpair".equals(action)
                || "bt-confirm".equals(action) || "bt-hid-connect".equals(action)
                || "bt-hid-disconnect".equals(action))) return false;
        if (noDeviceArgument && args.length != 0) return false;
        if (!noDeviceArgument && (args.length == 0 || !validMac(args[0]))) return false;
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
            Log.i(RemoteService.TAG, "Requested system tool action " + action
                    + (args.length == 0 ? "" : " for " + args[0]));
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
