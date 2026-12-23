package com.phonebridge.agent;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }
        SharedPreferences prefs = context.getSharedPreferences(BridgeForegroundService.PREFS_NAME, Context.MODE_PRIVATE);
        String deviceId = prefs.getString("deviceId", "");
        String secret = prefs.getString("deviceSecret", "");
        boolean autoStart = prefs.getBoolean("autoStart", true);
        if (autoStart && !deviceId.isEmpty() && !secret.isEmpty()) {
            Intent svc = new Intent(context, BridgeForegroundService.class);
            svc.setAction(BridgeForegroundService.ACTION_START);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc);
            } else {
                context.startService(svc);
            }
        }
    }
}
