package com.phonebridge.agent;

import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/**
 * Receives the pairing code typed into the notification inline reply, so the
 * user never has to leave the Wireless debugging pairing screen (leaving it
 * cancels the code).
 */
public class AdbPairingReceiver extends BroadcastReceiver {

    public static final String ACTION_PAIRING_REPLY =
            "com.phonebridge.agent.ADB_PAIRING_REPLY";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_PAIRING_REPLY.equals(intent.getAction())) return;
        Bundle results = RemoteInput.getResultsFromIntent(intent);
        CharSequence code = results != null
                ? results.getCharSequence(AdbManager.REMOTE_INPUT_KEY) : null;
        AdbManager manager = AdbManager.get(context);
        if (code == null
                || AdbPairingCodeParser.digitsOnly(code.toString()).length() != 6) {
            manager.postPairingNotification("رمز اقتران غير صالح",
                    "اكتب الرمز المكون من 6 أرقام كما يظهر في شاشة إقران الجهاز.",
                    true, false);
            return;
        }
        final PendingResult pending = goAsync();
        manager.postPairingNotification("جاري اقتران ADB...",
                "يتم الآن الاتصال بـ adbd عبر TLS وإتمام تبادل SPAKE2.", false, false);
        manager.pairWithCodeAsync(code.toString(), 0, (ok, message) -> {
            try { pending.finish(); } catch (Exception ignored) {}
        });
    }
}
