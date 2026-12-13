package com.wangts.tclvoiceinput;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.util.Log;

/**
 * Controls TCL native voice engine (com.tcl.walleve) using verified broadcast protocols:
 * - com.tcl.walleve.action.asrmode : pure ASR mode (intercepts SessionEnd, broadcasts
 *   com.tcl.test.sqa.asr with extra "sqa_asr", dismisses voice bar, suppresses NLP/search/TTS).
 * - com.tcl.walleve.action.normal  : restores native TCL voice search/NLP mode.
 * - com.iflytek.xiri.ime.view      : boolean extra "visible"; when true, NearFieldJni skips
 *   starting AsrSession on remote voice button press (total silence outside input boxes).
 */
public final class WalleveController {
    private static final String TAG = "TclVoiceWalleve";

    public static final String WALLEVE_PKG = "com.tcl.walleve";
    public static final String WALLEVE_SPEECH_SERVICE = "com.tcl.walleve.SpeechService";

    public static final String ACTION_ASR_MODE = "com.tcl.walleve.action.asrmode";
    public static final String ACTION_NORMAL_MODE = "com.tcl.walleve.action.normal";
    public static final String ACTION_IME_VIEW = "com.iflytek.xiri.ime.view";
    public static final String EXTRA_IME_VISIBLE = "visible";

    public static final String ACTION_SQA_ASR = "com.tcl.test.sqa.asr";
    public static final String EXTRA_SQA_ASR = "sqa_asr";
    public static final String ACTION_VOICE_KEY = "com.android.tcl.voicekey";
    /** Broadcast emitted by Walleve immediately when an ASR session begins (down=1). */
    public static final String ACTION_XIRI_QUERY = "com.iflytek.xiri2.allActivity.QUERY";

    private static final long REASSERT_INTERVAL_MS = 25_000L;

    private static volatile int sLastAppliedMode = -1;
    private static volatile Boolean sLastAppliedImeVisible = null;
    private static volatile Boolean sLastAppliedAsrMode = null;
    private static volatile long sLastSyncTimeMs = 0L;

    private WalleveController() {}

    public static boolean isWalleveEnabled(Context ctx) {
        try {
            int state = ctx.getPackageManager().getApplicationEnabledSetting(WALLEVE_PKG);
            if (state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER) {
                return false;
            }
            return ctx.getPackageManager().getApplicationInfo(WALLEVE_PKG, 0).enabled;
        } catch (Throwable t) {
            return false;
        }
    }

    public static void ensureWalleveServiceStarted(Context ctx) {
        try {
            Intent svc = new Intent();
            svc.setComponent(new ComponentName(WALLEVE_PKG, WALLEVE_SPEECH_SERVICE));
            ctx.startService(svc);
        } catch (Throwable t) {
            // Expected on Android 8+ when called from background; Walleve is usually already running.
            Log.d(TAG, "startService(SpeechService) skipped: " + t.getMessage());
        }
    }

    /**
     * Synchronizes Walleve's mode and silent-suppress state with current input focus & user mode.
     *
     * @param force Re-send broadcasts even if cached state matches (e.g. startup or manual toggle).
     */
    public static synchronized void syncState(Context ctx, boolean inInputContext, int hijackMode, boolean force) {
        boolean wantAsrMode;
        boolean wantImeVisibleSuppress;

        if (hijackMode == Prefs.MODE_B_NATIVE_FALLBACK) {
            // Mode B: hijack only inside input boxes; restore normal TCL voice outside.
            wantAsrMode = inInputContext;
            wantImeVisibleSuppress = false;
        } else if (hijackMode == Prefs.MODE_A_PLUS_CLIPBOARD) {
            // Mode A+: always ASR hijack (never trigger native search), never silence remote key.
            wantAsrMode = true;
            wantImeVisibleSuppress = false;
        } else {
            // Mode A and dictation: always keep asrmode armed, and silence remote key outside input boxes.
            wantAsrMode = true;
            wantImeVisibleSuppress = !inInputContext;
        }

        long now = System.currentTimeMillis();
        boolean stale = (now - sLastSyncTimeMs) > REASSERT_INTERVAL_MS;
        boolean changed = force
                || sLastAppliedMode != hijackMode
                || sLastAppliedAsrMode == null || sLastAppliedAsrMode != wantAsrMode
                || sLastAppliedImeVisible == null || sLastAppliedImeVisible != wantImeVisibleSuppress;

        if (!changed && !stale) {
            return;
        }

        // Order matters! When arming ASR (wantImeVisibleSuppress == false), clear ime.view
        // FIRST so ImeManger.queryContext is unregistered and TestModeContext is NOT marked
        // FLAG_BACKGROUND (0x800) / disabled before asrmode is asserted.
        if (!wantImeVisibleSuppress) {
            if (force || stale || sLastAppliedImeVisible == null || sLastAppliedImeVisible != false) {
                sendBroadcastAction(ctx, ACTION_IME_VIEW, EXTRA_IME_VISIBLE, false);
            }
            // Leaving suppression must reactivate the ASR context even when its
            // cached flag was already true while the key was suppressed.
            if (force || stale || Boolean.TRUE.equals(sLastAppliedImeVisible)
                    || sLastAppliedAsrMode == null || sLastAppliedAsrMode != wantAsrMode) {
                sendBroadcastAction(ctx, wantAsrMode ? ACTION_ASR_MODE : ACTION_NORMAL_MODE, null, false);
            }
        } else {
            if (force || stale || sLastAppliedAsrMode == null || sLastAppliedAsrMode != wantAsrMode) {
                sendBroadcastAction(ctx, wantAsrMode ? ACTION_ASR_MODE : ACTION_NORMAL_MODE, null, false);
            }
            if (force || stale || sLastAppliedImeVisible == null || sLastAppliedImeVisible != true) {
                sendBroadcastAction(ctx, ACTION_IME_VIEW, EXTRA_IME_VISIBLE, true);
            }
        }

        sLastAppliedMode = hijackMode;
        sLastAppliedAsrMode = wantAsrMode;
        sLastAppliedImeVisible = wantImeVisibleSuppress;
        sLastSyncTimeMs = now;

        if (changed) {
            Log.i(TAG, "Walleve synced: inInput=" + inInputContext
                    + " mode=" + hijackMode
                    + " asrMode=" + wantAsrMode
                    + " suppressKey=" + wantImeVisibleSuppress);
        }
    }

    public static void restoreNormal(Context ctx) {
        sendBroadcastAction(ctx, ACTION_IME_VIEW, EXTRA_IME_VISIBLE, false);
        sendBroadcastAction(ctx, ACTION_NORMAL_MODE, null, false);
        sLastAppliedAsrMode = false;
        sLastAppliedImeVisible = false;
    }

    private static void sendBroadcastAction(Context ctx, String action, String boolExtraKey, boolean boolExtraVal) {
        try {
            Intent intent = new Intent(action);
            intent.setPackage(WALLEVE_PKG);
            intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            if (boolExtraKey != null) {
                intent.putExtra(boolExtraKey, boolExtraVal);
            }
            ctx.sendBroadcast(intent);
        } catch (Throwable t) {
            Log.w(TAG, "Failed sending " + action + ": " + t.getMessage());
        }
    }
}
