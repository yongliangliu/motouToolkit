package com.motou.remote;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 首启入口：安装后手动点一次以激活开机广播（Android 3.1+ 要求应用被启动过一次）。
 * 界面仅展示服务状态与访问地址，随后服务在后台常驻。
 */
public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 启动/确保常驻服务
        RemoteService.startSelf(this);

        String ip = Net.localIp(this);
        String url = "http://" + ip + ":" + RemoteService.PORT;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.parseColor("#14141a"));
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("魔投遥控服务已启动");
        title.setTextColor(Color.WHITE);
        title.setTextSize(24);
        title.setGravity(Gravity.CENTER);

        TextView hint = new TextView(this);
        hint.setText("\n手机浏览器打开：\n" + url + "\n\n本服务已设为开机自启，可留在后台运行。");
        hint.setTextColor(Color.parseColor("#c9ccdd"));
        hint.setTextSize(18);
        hint.setGravity(Gravity.CENTER);

        root.addView(title);
        root.addView(hint);
        setContentView(root, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT));
    }
}
