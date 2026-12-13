package com.wangts.tclvoiceinput;

import static com.wangts.tclvoiceinput.VoiceTarget.ContextType.NONE;

/** Main-thread state. Only window identity is cached, never nodes or spoken text. */
final class VoiceSession {
    // The Walleve overlay can obscure the editor before QUERY reaches the app.
    private static final long FOCUS_GRACE_MS = 600;
    static final long TIMEOUT_MS = 15_000;
    static final long DISMISS_MS = 1_500;

    private VoiceTarget armed;
    private long lostAt = -1;
    private VoiceTarget utterance;
    private boolean awaiting;
    private long deadline;

    void reset() {
        armed = null;
        lostAt = -1;
        utterance = null;
        awaiting = false;
        deadline = 0;
    }

    void windowChanged(String pkg, int windowId) {
        if ((armed != null && !armed.matches(pkg, windowId))
                || (utterance != null && !utterance.matches(pkg, windowId))) {
            reset();
        }
    }

    /** A missing root isn't proof of a window change. A different known window is. */
    boolean observe(VoiceTarget current, long now, boolean protectFocus) {
        if (current != null && current.type == VoiceTarget.ContextType.PASSWORD) {
            reset();
            return false;
        }
        if (current != null) windowChanged(current.pkg, current.windowId);
        if (current != null && current.type != NONE) {
            if (now >= deadline) awaiting = false;
            armed = current;
            lostAt = -1;
            return true;
        }
        if (armed == null) return false;
        if (lostAt < 0) lostAt = now;
        if (utterance != null && now < deadline) return true;
        if (protectFocus && !awaiting && now - lostAt < FOCUS_GRACE_MS) return true;
        reset();
        return false;
    }

    boolean begin(VoiceTarget current, long now, boolean protectFocus, boolean clipboard) {
        boolean active = observe(current, now, protectFocus);
        VoiceTarget target = active ? armed : null;
        if (clipboard && current != null && current.type == NONE) target = current;
        if (target == null) {
            reset();
            return false;
        }
        // A second press on the same keyboard must invalidate the first press's queued clicks.
        utterance = new VoiceTarget(target.pkg, target.windowId, target.type);
        awaiting = true;
        deadline = now + TIMEOUT_MS;
        return true;
    }

    VoiceTarget result(long now) {
        if (!awaiting || now >= deadline) return null;
        awaiting = false;
        deadline = now + DISMISS_MS;
        return utterance;
    }

    boolean isCurrent(VoiceTarget target) {
        return target != null && target == utterance;
    }

    boolean canRetry(VoiceTarget target, long now) {
        return isCurrent(target) && !awaiting && now < deadline;
    }
}
