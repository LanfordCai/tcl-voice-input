package com.wangts.tclvoiceinput;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * Compact Hanzi (U+4E00..U+9FFF) to uppercase Pinyin initial converter
 * backed by res/raw/pinyin_initials.bin (20,992 bytes).
 */
public final class PinyinHelper {
    private static final String TAG = "TclVoicePinyin";
    private static final int CJK_START = 0x4E00;
    private static final int CJK_END = 0x9FFF;

    private static volatile byte[] sTable;

    private PinyinHelper() {}

    public static void ensureLoaded(Context ctx) {
        if (sTable != null) return;
        synchronized (PinyinHelper.class) {
            if (sTable != null) return;
            try (InputStream is = ctx.getResources().openRawResource(R.raw.pinyin_initials)) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream(CJK_END - CJK_START + 1);
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) > 0) {
                    baos.write(buf, 0, n);
                }
                sTable = baos.toByteArray();
                Log.i(TAG, "Loaded pinyin_initials table: " + sTable.length + " bytes");
            } catch (Throwable t) {
                Log.e(TAG, "Failed to load pinyin_initials.bin", t);
                sTable = new byte[0];
            }
        }
    }

    /**
     * Converts Chinese text into uppercase A-Z initials while preserving ASCII letters & digits.
     * Example: "流浪地球2" -> "LLDQ2", "哪吒之魔童闹海" -> "NZZMTNH".
     */
    public static String toInitials(Context ctx, String text) {
        if (text == null || text.isEmpty()) return "";
        ensureLoaded(ctx);
        byte[] table = sTable;
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch >= 'a' && ch <= 'z') {
                sb.append((char) (ch - 'a' + 'A'));
            } else if ((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')) {
                sb.append(ch);
            } else if (ch >= CJK_START && ch <= CJK_END) {
                int idx = ch - CJK_START;
                if (table != null && idx < table.length) {
                    int b = table[idx] & 0xFF;
                    if (b >= 'A' && b <= 'Z') {
                        sb.append((char) b);
                    }
                }
            }
        }
        return sb.toString();
    }
}
