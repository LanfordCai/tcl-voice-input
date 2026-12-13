package com.wangts.tclvoiceinput;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * Persistent preferences and in-memory live diagnostic log ring buffer.
 */
public final class Prefs {
    public static final String PREFS_NAME = "tcl_voice_input_prefs";

    /** Mode A: silent outside input boxes, pure ASR-to-text inside input boxes. */
    public static final int MODE_A_SILENT = 0;
    /** Mode A+: always hijack ASR; outside input boxes copy recognized text to clipboard. */
    public static final int MODE_A_PLUS_CLIPBOARD = 1;
    /** Mode B: inside input boxes hijack ASR; outside input boxes restore native TCL voice search. */
    public static final int MODE_B_NATIVE_FALLBACK = 2;
    /** Dictation only. Hold the last real input window across transient focus loss. */
    public static final int MODE_DICTATION = 3;

    public static final String ACTION_SYNC_STATE = "com.wangts.tclvoiceinput.ACTION_SYNC_STATE";
    public static final String ACTION_LOG_UPDATED = "com.wangts.tclvoiceinput.ACTION_LOG_UPDATED";

    private static final String KEY_HIJACK_MODE = "hijack_mode";
    private static final String KEY_STRIP_PUNCTUATION = "strip_punctuation";
    private static final String KEY_REPLACE_MODE = "replace_mode";
    private static final String KEY_YOUTUBE_DIRECT = "youtube_direct_search";
    private static final String KEY_SHOW_TOAST = "show_toast";

    private static final int MAX_LOGS = 24;
    private static final ArrayDeque<String> LOG_LINES = new ArrayDeque<String>(MAX_LOGS);
    private static final SimpleDateFormat TIME_FMT = new SimpleDateFormat("HH:mm:ss", Locale.US);

    private static volatile String lastContextLabel = "等待服务连接";
    private static volatile boolean lastInInputContext = false;

    private Prefs() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static int getHijackMode(Context ctx) {
        return sp(ctx).getInt(KEY_HIJACK_MODE, MODE_DICTATION);
    }

    public static void setHijackMode(Context ctx, int mode) {
        sp(ctx).edit().putInt(KEY_HIJACK_MODE, mode).apply();
        notifySync(ctx);
    }

    public static boolean isStripPunctuation(Context ctx) {
        return sp(ctx).getBoolean(KEY_STRIP_PUNCTUATION, true);
    }

    public static void setStripPunctuation(Context ctx, boolean v) {
        sp(ctx).edit().putBoolean(KEY_STRIP_PUNCTUATION, v).apply();
    }

    public static boolean isReplaceMode(Context ctx) {
        return sp(ctx).getBoolean(KEY_REPLACE_MODE, true);
    }

    public static void setReplaceMode(Context ctx, boolean v) {
        sp(ctx).edit().putBoolean(KEY_REPLACE_MODE, v).apply();
    }

    public static boolean isYoutubeDirectSearch(Context ctx) {
        return sp(ctx).getBoolean(KEY_YOUTUBE_DIRECT, true);
    }

    public static void setYoutubeDirectSearch(Context ctx, boolean v) {
        sp(ctx).edit().putBoolean(KEY_YOUTUBE_DIRECT, v).apply();
        notifySync(ctx);
    }

    public static boolean isShowToast(Context ctx) {
        return sp(ctx).getBoolean(KEY_SHOW_TOAST, true);
    }

    public static void setShowToast(Context ctx, boolean v) {
        sp(ctx).edit().putBoolean(KEY_SHOW_TOAST, v).apply();
    }

    public static String getModeTitle(int mode) {
        switch (mode) {
            case MODE_DICTATION:
                return "仅听写（框外静默，保护输入焦点）";
            case MODE_A_PLUS_CLIPBOARD:
                return "模式 A+（框外识别并复制到剪贴板）";
            case MODE_B_NATIVE_FALLBACK:
                return "模式 B（框外恢复原厂语音搜索）";
            case MODE_A_SILENT:
            default:
                return "模式 A（全局静默，仅输入框生效）";
        }
    }

    public static void notifySync(Context ctx) {
        Intent i = new Intent(ACTION_SYNC_STATE);
        i.setPackage(ctx.getPackageName());
        ctx.sendBroadcast(i);
    }

    public static void setContextStatus(boolean inInput, String label) {
        lastInInputContext = inInput;
        lastContextLabel = label;
    }

    public static boolean isLastInInputContext() {
        return lastInInputContext;
    }

    public static String getLastContextLabel() {
        return lastContextLabel;
    }

    public static void appendLog(Context ctx, String msg) {
        String ts;
        synchronized (TIME_FMT) {
            ts = TIME_FMT.format(new Date());
        }
        String line = "[" + ts + "] " + msg;
        synchronized (LOG_LINES) {
            if (LOG_LINES.size() >= MAX_LOGS) {
                LOG_LINES.removeFirst();
            }
            LOG_LINES.addLast(line);
        }
        if (ctx != null) {
            Intent i = new Intent(ACTION_LOG_UPDATED);
            i.setPackage(ctx.getPackageName());
            ctx.sendBroadcast(i);
        }
    }

    public static String getLogsText() {
        StringBuilder sb = new StringBuilder();
        synchronized (LOG_LINES) {
            for (String s : LOG_LINES) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(s);
            }
        }
        return sb.length() == 0 ? "暂无记录。将光标移入输入框后按住遥控器语音键说话即可测试。" : sb.toString();
    }
}
