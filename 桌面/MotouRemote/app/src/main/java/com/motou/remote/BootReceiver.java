package com.motou.remote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** 开机自启：收到 BOOT_COMPLETED 等广播后拉起常驻服务。 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        Log.i(RemoteService.TAG, "BootReceiver: " + action);
        // 开机 / 自更新完成：拉起常驻服务，并在稍后拉起魔投桌面（绕过被 homeshell 抢占的默认 HOME）。
        RemoteService.scheduleHeartbeat(context);
        // AlarmManager 的普通闹钟重启后会丢失；若网络修改仍待确认，重新安排自动恢复。
        WifiController.resumePendingRollback(context);
        RemoteService.startSelf(context, true);
        // 自更新完成（MY_PACKAGE_REPLACED 仅在本应用被替换后由系统投递）：立即打开魔投桌面，
        // 恢复遥控服务与控制，避免自装更新后进程被杀、必须断电重启。
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            try {
                Intent i = new Intent(context, LauncherActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                context.startActivity(i);
            } catch (Throwable ignore) {
            }
        }
    }
}
