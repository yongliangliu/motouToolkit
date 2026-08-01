package com.motou.remote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** AlarmManager 心跳接收器：应用进程不在时由系统重建进程并拉起服务。 */
public class ServiceHeartbeatReceiver extends BroadcastReceiver {

    static final String ACTION_HEARTBEAT = "com.motou.remote.SERVICE_HEARTBEAT";

    @Override
    public void onReceive(Context context, Intent intent) {
        // 先续约心跳：即使本次 startService 被定制 ROM 拒绝，下次仍可自愈。
        RemoteService.scheduleHeartbeat(context);
        try {
            RemoteService.startSelf(context);
        } catch (Throwable t) {
            Log.w(RemoteService.TAG, "Heartbeat could not start service", t);
        }
    }
}
