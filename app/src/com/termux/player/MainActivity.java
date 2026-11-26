package com.termux.player;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(48, 96, 48, 48);

        TextView tv = new TextView(this);
        tv.setText("Termux Player v0.1\n\n共享 UID: com.termux\n可直读 $HOME/Music\n\n终端控制: m / m status");
        tv.setTextSize(14);
        root.addView(tv);

        Button start = new Button(this);
        start.setText("启动播放服务");
        start.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { startPlayer(); }
        });
        root.addView(start);

        Button stop = new Button(this);
        stop.setText("停止并退出");
        stop.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) {
                Intent i = new Intent(MainActivity.this, PlayerService.class)
                        .setAction(PlayerService.ACTION_STOP);
                startForegroundService(i);
            }
        });
        root.addView(stop);

        setContentView(root);

        startPlayer();

        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
    }

    void startPlayer() {
        Intent i = new Intent(this, PlayerService.class).setAction(PlayerService.ACTION_START);
        startForegroundService(i);
    }
}
