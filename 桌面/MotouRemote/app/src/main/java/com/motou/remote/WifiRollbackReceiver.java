package com.motou.remote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** AlarmManager 到期后恢复 Wi-Fi 修改前配置，防止错误静态地址令设备永久离线。 */
public class WifiRollbackReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || !WifiController.ACTION_ROLLBACK.equals(intent.getAction())) return;
        String token = intent.getStringExtra(WifiController.EXTRA_ROLLBACK_TOKEN);
        boolean restored = WifiController.rollbackPending(context, token == null ? "" : token);
        Log.i(RemoteService.TAG, "Timed Wi-Fi rollback fired; restored=" + restored);
    }
}
