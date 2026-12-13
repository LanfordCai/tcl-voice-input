package com.wangts.tclvoiceinput;

import java.nio.file.Files;
import java.nio.file.Paths;

public final class SearchKeyboardTest {
    public static void main(String[] args) throws Exception {
        String qq = "com.tencent.qqmusictv";
        VoiceTarget voice = new VoiceTarget(qq, 123, VoiceTarget.ContextType.AZ_GRID_KEYBOARD);
        assert voice.matches(qq, 123);
        assert !voice.matches("other.app", 123);
        assert !voice.matches(qq, 124);
        assert !voice.matches(null, 123);
        String id = qq + ":id/";
        SearchKeyboard keyboard = new SearchKeyboard(qq);
        for (char c : "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".toCharArray()) {
            keyboard.add(id + "tv_keyboard", Character.toString(c));
        }
        // QQ Music 9.2.0.6 has an EditText, search clear and history clear on one screen.
        keyboard.add(id + "cl_history_clear", "清空");
        keyboard.add(id + "tv_clear_all", "清空");
        assert keyboard.preferGrid();
        assert !keyboard.canClear();
        assert keyboard.add(id + "btn_clear", "") == SearchKeyboard.CLEAR;
        assert keyboard.canClear();
        assert keyboard.add(id + "title", "Z") == 0;
        assert keyboard.accepts("ZJL2");
        assert !keyboard.accepts("");
        assert !keyboard.accepts("A?");
        SearchKeyboard other = new SearchKeyboard(qq);
        for (char c : "ABCDEFGHIJKLMNOPQRSTUVWXYZ".toCharArray()) {
            other.add(id + "title", Character.toString(c));
        }
        assert !other.isGrid();
        SearchKeyboard generic = new SearchKeyboard("com.kkys.tv1");
        for (char c : "abcdefghijklmnop".toCharArray()) {
            generic.add(null, Character.toString(c));
        }
        assert generic.isGrid() && !generic.preferGrid();
        assert !generic.accepts("AZ");
        assert generic.add(null, "清空") == SearchKeyboard.CLEAR;
        byte[] table = Files.readAllBytes(Paths.get("res/raw/pinyin_initials.bin"));
        assert "ZJL".equals(Initials.convert("周杰伦", table));
        assert "QLX".equals(Initials.convert("七里香", table));
        assert "SYC".equals(Initials.convert("单依纯", table));
        assert "ZLY".equals(Initials.convert("张靓颖", table));
        assert "D".equals(Initials.convert("单", table));
        assert "JJ20".equals(Initials.convert("Jj 20", table));
        System.out.println("Search keyboard and initials passed");
    }
}
