package com.wangts.tclvoiceinput;

final class Initials {
    private Initials() {}

    static String convert(String text, byte[] table) {
        // Resolve names as phrases, preserving ordinary uses of 单 and 靓.
        text = text.replace("单依纯", "SYC").replace("张靓颖", "ZLY");
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch >= 'a' && ch <= 'z') {
                sb.append((char) (ch - 'a' + 'A'));
            } else if ((ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')) {
                sb.append(ch);
            } else if (ch >= 0x4E00 && ch <= 0x9FFF) {
                int idx = ch - 0x4E00;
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
