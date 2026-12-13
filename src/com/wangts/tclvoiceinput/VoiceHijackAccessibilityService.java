package com.wangts.tclvoiceinput;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Toast;

import com.wangts.tclvoiceinput.VoiceTarget.ContextType;

import java.util.List;

/**
 * Core accessibility service that:
 * 1. Tracks whether the TV user is currently in an input context:
 *    - Active VoiceBridgeImeService InputConnection
 *    - YouTube TV (com.amazon.firetv.youtube / com.google.android.youtube.tv)
 *    - Focused / IME-backed EditText (native Android or Chromium WebView like HongguoTV)
 *    - Self-drawn TV A-Z keyboard grid (like KKYS VodSearchActivity)
 * 2. Syncs TCL native Walleve state dynamically (Mode A = silent outside input, pure ASR inside).
 * 3. Receives recognized text from Walleve's com.tcl.test.sqa.asr broadcast ("sqa_asr") and
 *    injects it via the appropriate tier without triggering native TCL voice search.
 */
public class VoiceHijackAccessibilityService extends AccessibilityService {
    private static final String TAG = "TclVoiceService";

    private static final String PKG_YOUTUBE_FIRETV = "com.amazon.firetv.youtube";
    private static final String PKG_YOUTUBE_ATV = "com.google.android.youtube.tv";

    private static final long DETECT_DEBOUNCE_MS = 100L;
    private static final long KEEPALIVE_INTERVAL_MS = 30_000L;
    private static final long ASR_INJECT_DELAY_MS = 120L;
    private static final long AZ_CLEAR_DELAY_MS = 150L;
    private static final long AZ_KEY_INTERVAL_MS = 80L;
    private static final int MAX_DFS_NODES = 600;

    private static volatile VoiceHijackAccessibilityService sInstance;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final VoiceSession mSession = new VoiceSession();

    private static final class DetectedContext {
        final ContextType type;
        final VoiceTarget target;
        final String label;
        final AccessibilityNodeInfo editableNode; // owned; caller must recycle
        final boolean hasClearButton;

        DetectedContext(ContextType type, String pkg, int windowId, String label,
                        AccessibilityNodeInfo editableNode, boolean hasClearButton) {
            this.type = type;
            this.target = windowId < 0 || pkg.isEmpty() ? null : new VoiceTarget(pkg, windowId, type);
            this.label = label;
            this.editableNode = editableNode;
            this.hasClearButton = hasClearButton;
        }

        void recycle() {
            if (editableNode != null) {
                try {
                    editableNode.recycle();
                } catch (Throwable ignored) {}
            }
        }
    }

    private final Runnable mDetectRunnable = new Runnable() {
        @Override
        public void run() {
            refreshContextAndSyncWalleve(false);
        }
    };

    private final Runnable mSessionTimeout = () -> refreshContextAndSyncWalleve(false);

    private final Runnable mKeepAliveRunnable = new Runnable() {
        @Override
        public void run() {
            refreshContextAndSyncWalleve(true);
            mHandler.postDelayed(this, KEEPALIVE_INTERVAL_MS);
        }
    };

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (WalleveController.ACTION_XIRI_QUERY.equals(action)) {
                int mode = Prefs.getHijackMode(context);
                DetectedContext ctx = detectInputContext();
                try {
                    boolean started = mSession.begin(ctx.target, SystemClock.uptimeMillis(),
                            mode == Prefs.MODE_DICTATION, mode == Prefs.MODE_A_PLUS_CLIPBOARD);
                    Log.i(TAG, started ? "Dictation session started" : "No eligible input target");
                    if (started) {
                        mHandler.removeCallbacks(mSessionTimeout);
                        mHandler.postDelayed(mSessionTimeout, VoiceSession.TIMEOUT_MS);
                    }
                } finally {
                    ctx.recycle();
                }
            } else if (WalleveController.ACTION_SQA_ASR.equals(action)) {
                VoiceTarget target = mSession.result(SystemClock.uptimeMillis());
                if (target == null) return;
                mHandler.removeCallbacks(mSessionTimeout);
                mHandler.postDelayed(mSessionTimeout, VoiceSession.DISMISS_MS);
                String raw = intent.getStringExtra(WalleveController.EXTRA_SQA_ASR);
                if (raw == null || raw.trim().isEmpty()) return;
                Log.i(TAG, "Dictation result received");
                mHandler.postDelayed(() -> handleAsrResult(raw, target), ASR_INJECT_DELAY_MS);
            } else if (Prefs.ACTION_SYNC_STATE.equals(action)) {
                cancelSpeech();
                refreshContextAndSyncWalleve(true);
            } else if (WalleveController.ACTION_VOICE_KEY.equals(action)) {
                int keyAction = intent.getIntExtra("keyAction", -1);
                Log.d(TAG, "Suppressed voice key event keyAction=" + keyAction);
            }
        }
    };

    public static boolean isRunning() {
        return sInstance != null;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        PinyinHelper.ensureLoaded(this);

        IntentFilter filter = new IntentFilter();
        filter.addAction(WalleveController.ACTION_XIRI_QUERY);
        filter.addAction(WalleveController.ACTION_SQA_ASR);
        filter.addAction(WalleveController.ACTION_VOICE_KEY);
        filter.addAction(Prefs.ACTION_SYNC_STATE);
        registerReceiver(mReceiver, filter);

        WalleveController.ensureWalleveServiceStarted(this);
        refreshContextAndSyncWalleve(true);
        // Cold-boot safety: Walleve may finish registering dynamic receivers a few seconds after boot.
        mHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                refreshContextAndSyncWalleve(true);
            }
        }, 4000L);
        mHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                refreshContextAndSyncWalleve(true);
            }
        }, 12000L);
        mHandler.removeCallbacks(mKeepAliveRunnable);
        mHandler.postDelayed(mKeepAliveRunnable, KEEPALIVE_INTERVAL_MS);

        Prefs.appendLog(this, "无障碍输入服务已启动 (" + Prefs.getModeTitle(Prefs.getHijackMode(this)) + ")");
    }

    @Override
    public void onDestroy() {
        cancelSpeech();
        mHandler.removeCallbacksAndMessages(null);
        try {
            unregisterReceiver(mReceiver);
        } catch (Throwable ignored) {}
        if (sInstance == this) {
            sInstance = null;
        }
        // Restore Walleve normal state on service shutdown so user is never stuck without voice.
        WalleveController.restoreNormal(this);
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {
        cancelSpeech();
    }

    private void cancelSpeech() {
        mHandler.removeCallbacks(mSessionTimeout);
        mSession.reset();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        CharSequence pkgCs = event.getPackageName();
        String pkg = pkgCs != null ? pkgCs.toString() : "";

        // CRITICAL: Ignore Walleve's own floating voice bar overlay events so holding
        // the voice key never flips inInputContext -> false mid-utterance!
        if (WalleveController.WALLEVE_PKG.equals(pkg)
                || "com.android.systemui".equals(pkg)) {
            return;
        }

        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && !pkg.isEmpty()
                && !isIgnoredOverlayPackage(pkg)) {
            if (event.getWindowId() >= 0) mSession.windowChanged(pkg, event.getWindowId());
        }

        mHandler.removeCallbacks(mDetectRunnable);
        mHandler.postDelayed(mDetectRunnable, DETECT_DEBOUNCE_MS);
    }

    private void refreshContextAndSyncWalleve(boolean force) {
        DetectedContext ctx = detectInputContext();
        try {
            int mode = Prefs.getHijackMode(this);
            boolean active = mSession.observe(ctx.target, SystemClock.uptimeMillis(),
                    mode == Prefs.MODE_DICTATION);
            if (active && ctx.type == ContextType.NONE) {
                // Recheck even if the overlay disappearing generates no new event.
                mHandler.removeCallbacks(mDetectRunnable);
                mHandler.postDelayed(mDetectRunnable, 200L);
                return;
            }

            boolean statusChanged = (active != Prefs.isLastInInputContext())
                    || !ctx.label.equals(Prefs.getLastContextLabel());
            Prefs.setContextStatus(active, ctx.label);
            WalleveController.syncState(this, active, mode, force);
            if (statusChanged && ctx.target != null && getPackageName().equals(ctx.target.pkg)) {
                Intent ui = new Intent(Prefs.ACTION_LOG_UPDATED);
                ui.setPackage(getPackageName());
                sendBroadcast(ui);
            }
        } finally {
            ctx.recycle();
        }
    }

    private boolean isIgnoredOverlayPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return true;
        return WalleveController.WALLEVE_PKG.equals(pkg)
                || "com.android.systemui".equals(pkg)
                || "android".equals(pkg)
                || pkg.contains("inputmethod")
                || pkg.contains("sogou");
    }

    private boolean isYoutubePackage(String pkg) {
        return PKG_YOUTUBE_FIRETV.equals(pkg) || PKG_YOUTUBE_ATV.equals(pkg);
    }

    /**
     * Finds the topmost real application window root, completely ignoring Walleve's overlay,
     * SystemUI, and IME windows. Caller owns and must recycle returned root.
     */
    private AccessibilityNodeInfo getTopAppWindowRoot(boolean[] imeVisible) {
        AccessibilityNodeInfo chosenRoot = null;
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null) {
                int bestLayer = Integer.MIN_VALUE;
                for (AccessibilityWindowInfo w : windows) {
                    if (w == null) continue;
                    int type = w.getType();
                    if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                        if (imeVisible != null) imeVisible[0] = true;
                        continue;
                    }
                    AccessibilityNodeInfo root = w.getRoot();
                    if (root == null) continue;
                    String pkg = root.getPackageName() != null ? root.getPackageName().toString() : "";
                    if (isIgnoredOverlayPackage(pkg) || type != AccessibilityWindowInfo.TYPE_APPLICATION) {
                        root.recycle();
                        continue;
                    }
                    int layer = w.getLayer();
                    if (chosenRoot == null || layer > bestLayer) {
                        if (chosenRoot != null) chosenRoot.recycle();
                        chosenRoot = root;
                        bestLayer = layer;
                    } else {
                        root.recycle();
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "getWindows() error: " + t.getMessage());
        }

        if (chosenRoot == null) {
            AccessibilityNodeInfo active = getRootInActiveWindow();
            if (active != null) {
                CharSequence pkg = active.getPackageName();
                if (pkg != null && !isIgnoredOverlayPackage(pkg.toString())) return active;
                active.recycle();
            }
        }
        return chosenRoot;
    }

    private DetectedContext detectInputContext() {
        boolean[] imeVisible = new boolean[1];
        AccessibilityNodeInfo root = getTopAppWindowRoot(imeVisible);
        if (root == null) {
            return new DetectedContext(ContextType.NONE, "", -1, "无输入框", null, false);
        }
        try {
            String pkg = root.getPackageName().toString();
            int windowId = root.getWindowId();
            if (VoiceBridgeImeService.isInputActive()) {
                return new DetectedContext(ContextType.IME_BRIDGE, pkg, windowId,
                        "桥接键盘已激活", null, false);
            }
            if (Prefs.getHijackMode(this) != Prefs.MODE_DICTATION
                    && Prefs.isYoutubeDirectSearch(this) && isYoutubePackage(pkg)) {
                return new DetectedContext(ContextType.YOUTUBE_APP, pkg, windowId,
                        "YouTube TV 应用内语音直搜", null, false);
            }

            // QQ Music exposes both et_search and a virtual keyboard. Its buttons drive
            // the search suggestions, so give that keyboard priority over the EditText.
            ScanResult scan = scanTree(root, pkg, (char) 0);
            try {
                if (scan.passwordFocused) {
                    return new DetectedContext(ContextType.PASSWORD, pkg, windowId, "密码框", null, false);
                }
                if (scan.keyboard.preferGrid()) {
                    return new DetectedContext(ContextType.AZ_GRID_KEYBOARD, pkg, windowId,
                            "QQ 音乐首字母键盘", null, scan.keyboard.canClear());
                }
                if (scan.focusedEditable != null) {
                    AccessibilityNodeInfo kept = scan.takeFocusedEditable();
                    return new DetectedContext(ContextType.EDITABLE_NODE, pkg, windowId,
                            "网页/输入框聚焦 (" + shortPkg(pkg) + ")", kept, false);
                }
                if (imeVisible[0] && scan.firstVisibleEditable != null) {
                    AccessibilityNodeInfo kept = scan.takeFirstVisibleEditable();
                    return new DetectedContext(ContextType.EDITABLE_NODE, pkg, windowId,
                            "系统软键盘已弹出 (" + shortPkg(pkg) + ")", kept, false);
                }
                if (scan.keyboard.isGrid()) {
                    if (scan.firstVisibleEditable != null) {
                        AccessibilityNodeInfo kept = scan.takeFirstVisibleEditable();
                        return new DetectedContext(ContextType.EDITABLE_NODE, pkg, windowId,
                                "自绘键盘+输入框 (" + shortPkg(pkg) + ")", kept, false);
                    }
                    return new DetectedContext(ContextType.AZ_GRID_KEYBOARD, pkg, windowId,
                            "自绘首字母键盘 (" + shortPkg(pkg) + ")",
                            null, scan.keyboard.canClear());
                }
            } finally {
                scan.recycleAll();
            }

            return new DetectedContext(ContextType.NONE, pkg, windowId, "非输入界面 (" + shortPkg(pkg) + ")", null, false);
        } finally {
            if (root != null) {
                try {
                    root.recycle();
                } catch (Throwable ignored) {}
            }
        }
    }

    private static final class ScanResult {
        AccessibilityNodeInfo focusedEditable;
        AccessibilityNodeInfo firstVisibleEditable;
        final SearchKeyboard keyboard;
        AccessibilityNodeInfo button;
        boolean passwordFocused;
        int visited;

        ScanResult(String pkg) {
            keyboard = new SearchKeyboard(pkg);
        }

        AccessibilityNodeInfo takeFocusedEditable() {
            AccessibilityNodeInfo n = focusedEditable;
            focusedEditable = null;
            return n;
        }

        AccessibilityNodeInfo takeFirstVisibleEditable() {
            AccessibilityNodeInfo n = firstVisibleEditable;
            firstVisibleEditable = null;
            return n;
        }

        void recycleAll() {
            if (button != null) button.recycle();
            if (focusedEditable != null) {
                try { focusedEditable.recycle(); } catch (Throwable ignored) {}
                focusedEditable = null;
            }
            if (firstVisibleEditable != null) {
                try { firstVisibleEditable.recycle(); } catch (Throwable ignored) {}
                firstVisibleEditable = null;
            }
        }
    }

    private ScanResult scanTree(AccessibilityNodeInfo root, String pkg, char wanted) {
        ScanResult scan = new ScanResult(pkg);
        dfsScan(root, scan, wanted);
        return scan;
    }

    private void dfsScan(AccessibilityNodeInfo node, ScanResult res, char wanted) {
        if (node == null || res.visited >= MAX_DFS_NODES) return;
        res.visited++;
        if (node.isVisibleToUser()) {
            if (node.isPassword()) {
                if (node.isFocused()) res.passwordFocused = true;
            } else if (node.isEditable()) {
                if (node.isFocused() && res.focusedEditable == null) {
                    res.focusedEditable = AccessibilityNodeInfo.obtain(node);
                } else if (res.firstVisibleEditable == null) {
                    res.firstVisibleEditable = AccessibilityNodeInfo.obtain(node);
                }
            } else if (node.isEnabled()) {
                CharSequence text = node.getText();
                String label = text == null ? "" : text.toString().trim();
                if (node.isClickable() || (!label.isEmpty() && isClickableOrClickableParent(node))) {
                    char key = res.keyboard.add(node.getViewIdResourceName(), label);
                    if (wanted != 0 && wanted == key && res.button == null) {
                        res.button = AccessibilityNodeInfo.obtain(node);
                    }
                }
            }
        }

        int childCount = node.getChildCount();
        for (int i = 0; i < childCount && res.visited < MAX_DFS_NODES; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                try {
                    dfsScan(child, res, wanted);
                } finally {
                    child.recycle();
                }
            }
        }
    }

    private boolean isClickableOrClickableParent(AccessibilityNodeInfo node) {
        if (node.isClickable()) return true;
        AccessibilityNodeInfo parent = node.getParent();
        if (parent != null) {
            try {
                return parent.isEnabled() && parent.isClickable();
            } finally {
                parent.recycle();
            }
        }
        return false;
    }

    private void handleAsrResult(String rawText, VoiceTarget target) {
        if (!mSession.canRetry(target, SystemClock.uptimeMillis())) return;
        String text = cleanAsrText(rawText);
        if (text.isEmpty()) {
            Log.d(TAG, "Cleaned ASR text is empty, skipping");
            return;
        }

        boolean replaceMode = Prefs.isReplaceMode(this);
        DetectedContext ctx = detectInputContext();
        try {
            if (ctx.target != null && (!target.matches(ctx.target.pkg, ctx.target.windowId)
                    || ctx.type == ContextType.PASSWORD)) {
                cancelSpeech();
                return;
            }
            if (ctx.target == null || (ctx.type == ContextType.NONE && target.type != ctx.type)) {
                // The result can precede dismissal of the voice bar. Never write via a cached node.
                mHandler.postDelayed(() -> handleAsrResult(rawText, target), ASR_INJECT_DELAY_MS);
                return;
            }
            if (target.type != ctx.type) return;
            switch (ctx.type) {
                case IME_BRIDGE:
                    reportResult("桥接键盘", VoiceBridgeImeService.commitVoiceText(text, replaceMode));
                    break;
                case YOUTUBE_APP:
                    reportResult("YouTube 搜索", injectYoutubeSearch(target.pkg, text));
                    break;
                case EDITABLE_NODE:
                    if (target.matches(ctx.editableNode.getPackageName(), ctx.editableNode.getWindowId())) {
                        reportResult("输入框", injectEditableNode(ctx.editableNode, text, replaceMode));
                    }
                    break;
                case AZ_GRID_KEYBOARD:
                    String initials = PinyinHelper.toInitials(this, text);
                    if (initials.isEmpty()) {
                        reportResult("首字母键盘", false);
                    } else {
                        typeGridKey(target, initials, replaceMode && ctx.hasClearButton ? -1 : 0);
                    }
                    break;
                case NONE:
                    if (Prefs.getHijackMode(this) == Prefs.MODE_A_PLUS_CLIPBOARD) {
                        copyToClipboard(text);
                        showToastIfEnabled("已复制语音文本");
                    }
                    break;
            }
        } finally {
            ctx.recycle();
        }
    }

    private void reportResult(String route, boolean ok) {
        String message = route + (ok ? "输入完成" : "输入中止");
        Log.i(TAG, message);
        Prefs.appendLog(this, message);
        showToastIfEnabled(message);
    }

    private String cleanAsrText(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (Prefs.isStripPunctuation(this)) {
            int end = s.length();
            while (end > 0) {
                char c = s.charAt(end - 1);
                if (c == '。' || c == '？' || c == '！' || c == '，' || c == '、'
                        || c == '.' || c == '?' || c == '!' || c == ',' || c == '…'
                        || c == ' ' || c == '\n' || c == '\r' || c == '\t') {
                    end--;
                } else {
                    break;
                }
            }
            s = s.substring(0, end).trim();
        }
        return s;
    }

    private boolean injectYoutubeSearch(String ytPkg, String query) {
        try {
            Uri uri = Uri.parse("youtube://search?query=" + Uri.encode(query));
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.setPackage(ytPkg != null && !ytPkg.isEmpty() ? ytPkg : PKG_YOUTUBE_FIRETV);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "YouTube search unavailable");
            return false;
        }
    }

    private boolean injectEditableNode(AccessibilityNodeInfo node, String text, boolean replaceMode) {
        if (node == null || node.isPassword()) return false;
        try {
            if (!node.isFocused()) {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            }

            String finalText = text;
            if (!replaceMode) {
                String existing = "";
                if (!node.isShowingHintText()) {
                    CharSequence cur = node.getText();
                    if (cur != null) existing = cur.toString();
                }
                finalText = existing + text;
            }

            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText);
            boolean setOk = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            if (setOk) {
                // Move cursor to end for clean UX
                Bundle sel = new Bundle();
                sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, finalText.length());
                sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, finalText.length());
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel);
                return true;
            }

            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // A negative index denotes the optional clear operation. Never queue the remaining
    // word in advance: a page change, new utterance or failed click ends this sequence.
    private void typeGridKey(VoiceTarget target, String word, int index) {
        if (!mSession.isCurrent(target)) return;
        AccessibilityNodeInfo root = getTopAppWindowRoot(null);
        if (root == null) return;
        boolean clicked;
        try {
            if (!target.matches(root.getPackageName(), root.getWindowId())) return;
            char wanted = index < 0 ? SearchKeyboard.CLEAR : word.charAt(index);
            ScanResult scan = scanTree(root, target.pkg, wanted);
            try {
                clicked = !scan.passwordFocused && scan.keyboard.accepts(word)
                        && scan.button != null && performClickOrParentClick(scan.button);
            } finally {
                scan.recycleAll();
            }
        } finally {
            root.recycle();
        }
        if (!clicked || index + 1 == word.length()) {
            reportResult("首字母键盘", clicked);
            return;
        }
        mHandler.postDelayed(() -> typeGridKey(target, word, index + 1),
                index < 0 ? AZ_CLEAR_DELAY_MS : AZ_KEY_INTERVAL_MS);
    }

    private boolean performClickOrParentClick(AccessibilityNodeInfo node) {
        if (node.isClickable()) {
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        }
        AccessibilityNodeInfo parent = node.getParent();
        if (parent != null) {
            try {
                if (parent.isClickable()) {
                    return parent.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                }
            } finally {
                parent.recycle();
            }
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }

    private void copyToClipboard(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("tcl_voice", text));
            }
        } catch (Throwable t) {
            Log.w(TAG, "Clipboard copy failed");
        }
    }

    private void showToastIfEnabled(final String msg) {
        if (!Prefs.isShowToast(this)) return;
        mHandler.post(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private String shortPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "未知";
        if ("com.kkys.tv1".equals(pkg)) return "看看影视";
        if ("rocks.aston.hongguotv.mpv".equals(pkg)) return "红果TV";
        if (PKG_YOUTUBE_FIRETV.equals(pkg) || PKG_YOUTUBE_ATV.equals(pkg)) return "YouTube TV";
        if (getPackageName().equals(pkg)) return "本助手";
        int idx = pkg.lastIndexOf('.');
        return idx >= 0 && idx + 1 < pkg.length() ? pkg.substring(idx + 1) : pkg;
    }
}
