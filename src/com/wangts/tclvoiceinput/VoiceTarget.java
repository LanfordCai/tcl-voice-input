package com.wangts.tclvoiceinput;

/** One utterance belongs to the app window where the voice key was pressed. */
final class VoiceTarget {
    final String pkg;
    final int windowId;
    enum ContextType {
        NONE, PASSWORD, IME_BRIDGE, YOUTUBE_APP, EDITABLE_NODE, AZ_GRID_KEYBOARD
    }

    final ContextType type;

    VoiceTarget(String pkg, int windowId, ContextType type) {
        this.pkg = pkg;
        this.windowId = windowId;
        this.type = type;
    }

    boolean matches(CharSequence currentPackage, int currentWindowId) {
        return currentPackage != null && pkg.contentEquals(currentPackage) && windowId == currentWindowId;
    }
}
