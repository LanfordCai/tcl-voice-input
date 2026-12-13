package com.wangts.tclvoiceinput;

import java.util.HashSet;
import java.util.Set;

/** Classifies visible, clickable buttons from a single scan of one window. */
final class SearchKeyboard {
    static final char CLEAR = '\b';
    private final boolean qqMusic;
    private final Set<Character> keys = new HashSet<>();
    private int letters;

    SearchKeyboard(String pkg) {
        qqMusic = "com.tencent.qqmusictv".equals(pkg);
    }

    char add(String id, String label) {
        // QQ Music also has cl_history_clear and tv_clear_all on this page.
        if (qqMusic) {
            if (id == null) return 0;
            if (id.endsWith(":id/btn_clear")) return record(CLEAR);
            if (!id.endsWith(":id/tv_keyboard")) return 0;
        } else if ("清空".equals(label) || "清除".equals(label) || "Clear".equalsIgnoreCase(label)) {
            return record(CLEAR);
        }
        if (label.length() != 1) return 0;
        char key = Character.toUpperCase(label.charAt(0));
        if ((key >= 'A' && key <= 'Z') || (key >= '0' && key <= '9')) return record(key);
        return 0;
    }

    private char record(char key) {
        if (keys.add(key) && key >= 'A' && key <= 'Z') letters++;
        return key;
    }

    boolean isGrid() {
        return letters >= 15;
    }

    boolean preferGrid() {
        return qqMusic && isGrid();
    }

    boolean canClear() {
        return keys.contains(CLEAR);
    }

    boolean accepts(String word) {
        if (!isGrid() || word.isEmpty()) return false;
        for (int i = 0; i < word.length(); i++) {
            if (!keys.contains(word.charAt(i))) return false;
        }
        return true;
    }
}
