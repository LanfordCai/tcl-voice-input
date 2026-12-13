package com.wangts.tclvoiceinput;

import static com.wangts.tclvoiceinput.VoiceTarget.ContextType.*;

public final class VoiceSessionTest {
    public static void main(String[] args) {
        VoiceTarget search = new VoiceTarget("com.xiaodianshi.tv.yst", 17, EDITABLE_NODE);
        VoiceTarget obscured = new VoiceTarget(search.pkg, 17, NONE);
        VoiceTarget other = new VoiceTarget("com.tencent.qqmusictv", 19, AZ_GRID_KEYBOARD);
        VoiceSession session = new VoiceSession();

        // 75Q9K: the input disappeared 76 ms BEFORE the start broadcast.
        assert session.observe(search, 0, true);
        assert session.observe(obscured, 27000, true);
        assert session.begin(null, 27076, true, false);
        assert session.observe(null, 30000, true);
        VoiceTarget first = session.result(30200);
        assert first != null && first.matches(search.pkg, 17) && first.type == EDITABLE_NODE;
        assert session.result(30201) == null;
        assert session.canRetry(first, 30400);
        assert !session.canRetry(first, 32000);

        // Earlier traces: the keyboard vanished 90 or 160 ms AFTER the start.
        assert session.begin(search, 33000, true, false);
        assert !session.isCurrent(first);
        assert session.observe(obscured, 33090, true);
        assert session.observe(null, 33160, true);
        assert session.observe(search, 34400, true);
        assert session.result(34500) != null;

        assert session.begin(search, 35000, true, false);
        session.windowChanged(other.pkg, other.windowId);
        session.observe(search, 35100, true);
        assert session.result(35200) == null;
        assert session.begin(search, 36000, true, false);
        session.windowChanged(search.pkg, 18);
        assert session.result(36001) == null;
        assert session.begin(search, 37000, true, false);
        session.observe(other, 37010, true);
        assert session.result(37020) == null;

        session.reset();
        assert !session.begin(null, 38000, true, false);
        session.observe(search, 38050, true);
        assert session.observe(null, 38080, true);
        assert !session.observe(null, 39100, true);
        assert !session.begin(obscured, 39200, true, false);
        assert session.begin(search, 40000, true, false);
        assert !session.observe(null, 56000, true);
        assert session.result(56001) == null;
        assert !session.begin(obscured, 56002, true, false);

        assert session.begin(search, 57000, true, false);
        VoiceTarget old = session.result(58000);
        assert session.begin(search, 58010, true, false);
        assert !session.isCurrent(old);
        session.reset();
        assert session.result(58015) == null;
        assert !session.begin(obscured, 59000, false, false);
        assert session.begin(obscured, 60000, false, true);
        assert session.result(60100).type == NONE;
        assert session.begin(search, 61000, true, false);
        VoiceTarget password = new VoiceTarget(search.pkg, 17, PASSWORD);
        assert !session.observe(password, 61010, true);
        assert session.result(61020) == null;
        assert !session.begin(password, 61030, true, true);
        // A completed utterance must not disable pre-QUERY protection on the next press.
        assert session.begin(search, 62000, true, false);
        assert session.result(63000) != null;
        assert session.observe(search, 64600, true);
        assert session.observe(null, 70000, true);
        assert session.begin(null, 70076, true, false);
        assert session.result(71200) != null;
        System.out.println("Voice session timing and window isolation passed");
    }
}
