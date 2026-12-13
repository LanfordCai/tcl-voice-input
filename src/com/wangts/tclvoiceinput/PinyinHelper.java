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

    public static String toInitials(Context ctx, String text) {
        if (text == null || text.isEmpty()) return "";
        ensureLoaded(ctx);
        return Initials.convert(text, sTable);
    }
}
