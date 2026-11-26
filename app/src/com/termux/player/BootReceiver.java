package com.termux.player;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 开机自启播放服务 (target 28, 允许后台拉起 FGS)。 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            Intent i = new Intent(context, PlayerService.class).setAction(PlayerService.ACTION_START);
            context.startForegroundService(i);
        }
    }
}
