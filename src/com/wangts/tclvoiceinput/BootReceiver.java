package com.wangts.tclvoiceinput;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * Re-applies Walleve Mode A state after TV reboot or app upgrade.
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "TclVoiceBoot";

    @Override
    public void onReceive(final Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        Log.i(TAG, "Received " + action);
        final Context appCtx = context.getApplicationContext();
        // Delay slightly so com.tcl.walleve finishes registering its dynamic receivers on boot.
        Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                WalleveController.ensureWalleveServiceStarted(appCtx);
                WalleveController.syncState(appCtx, false, Prefs.getHijackMode(appCtx), true);
            }
        }, 8000L);
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                WalleveController.syncState(appCtx, Prefs.isLastInInputContext(), Prefs.getHijackMode(appCtx), true);
            }
        }, 20000L);
    }
}
