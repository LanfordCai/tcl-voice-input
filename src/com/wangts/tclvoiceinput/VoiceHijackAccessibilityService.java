package com.wangts.tclvoiceinput;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Rect;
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
    private static final long ASR_SESSION_LOCK_MS = 15_000L;
    private static final long POST_ASR_GRACE_MS = 1_500L;
    private static final long OVERLAY_COOLDOWN_MS = 1_500L;
    private static final long AZ_CLEAR_DELAY_MS = 150L;
    private static final long AZ_KEY_INTERVAL_MS = 80L;
    private static final int MAX_DFS_NODES = 600;

    private static volatile VoiceHijackAccessibilityService sInstance;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private volatile String mLastForegroundAppPkg = "";

    // Anti-focus-steal lock: while Walleve's floating voice bar overlay is on screen during
    // an ASR utterance, the underlying app's EditText temporarily loses focus. We MUST keep
    // ime.view visible=false throughout the entire press->speak->release cycle so NearFieldJni
    // properly handles down=0 (stopAudioData) and ImeManger.queryContext does not push
    // TestModeContext into FLAG_BACKGROUND (disabled).
    private volatile long mAsrSessionLockUntilMs = 0L;
    private volatile long mLastWalleveOverlayMs = 0L;
    private volatile ContextType mLastArmedType = ContextType.NONE;
    private volatile String mLastArmedPkg = "";
    private VoiceTarget mVoiceTarget;
    private boolean mAwaitingResult;

    private static final class DetectedContext {
        final ContextType type;
        final String packageName;
        final String label;
        final AccessibilityNodeInfo editableNode; // owned; caller must recycle
        final boolean hasClearButton;

        DetectedContext(ContextType type, String pkg, String label,
                        AccessibilityNodeInfo editableNode, boolean hasClearButton) {
            this.type = type;
            this.packageName = pkg == null ? "" : pkg;
            this.label = label;
            this.editableNode = editableNode;
            this.hasClearButton = hasClearButton;
        }

        boolean isInputActive() {
            return type != ContextType.NONE;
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
                mVoiceTarget = currentTarget();
                mAwaitingResult = mVoiceTarget != null;
                // Walleve just started an ASR session (down=1) and is about to show its floating
                // voice overlay which temporarily steals focus from the underlying EditText.
                long now = SystemClock.uptimeMillis();
                if (mAwaitingResult) {
                    mAsrSessionLockUntilMs = now + ASR_SESSION_LOCK_MS;
                }
            } else if (WalleveController.ACTION_SQA_ASR.equals(action)) {
                final String raw = intent.getStringExtra(WalleveController.EXTRA_SQA_ASR);
                long now = SystemClock.uptimeMillis();
                if (!mAwaitingResult || now > mAsrSessionLockUntilMs) return;
                mAwaitingResult = false;
                final VoiceTarget target = mVoiceTarget;
                // Release ASR lock shortly after Walleve finishes dismissing its voice bar.
                mAsrSessionLockUntilMs = now + POST_ASR_GRACE_MS;
                if (raw == null || raw.trim().isEmpty()) {
                    Log.d(TAG, "Ignored empty sqa_asr");
                    return;
                }
                mHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (target == mVoiceTarget) handleAsrResult(raw, target);
                    }
                }, ASR_INJECT_DELAY_MS);
                mHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        refreshContextAndSyncWalleve(false);
                    }
                }, POST_ASR_GRACE_MS + 150L);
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
        mVoiceTarget = null;
        mAwaitingResult = false;
        mAsrSessionLockUntilMs = 0L;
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
            if (mVoiceTarget != null && !mVoiceTarget.matches(pkg, event.getWindowId())) {
                cancelSpeech();
            }
            mLastForegroundAppPkg = pkg;
        }

        mHandler.removeCallbacks(mDetectRunnable);
        mHandler.postDelayed(mDetectRunnable, DETECT_DEBOUNCE_MS);
    }

    private void refreshContextAndSyncWalleve(boolean force) {
        long now = SystemClock.uptimeMillis();
        DetectedContext ctx = detectInputContext();
        try {
            boolean active = ctx.isInputActive();
            if (active) {
                mLastArmedType = ctx.type;
                mLastArmedPkg = ctx.packageName;
            } else {
                boolean locked = (now < mAsrSessionLockUntilMs)
                        || (now - mLastWalleveOverlayMs) < OVERLAY_COOLDOWN_MS;
                if (locked && Prefs.isLastInInputContext()) {
                    // Walleve's floating voice bar temporarily stole focus during speech!
                    // Keep visible=false so NearFieldJni processes down=0 and TestModeContext stays active.
                    Log.d(TAG, "Holding armed state while Walleve ASR overlay is active");
                    mHandler.removeCallbacks(mDetectRunnable);
                    mHandler.postDelayed(mDetectRunnable, 600L);
                    return;
                }
            }

            boolean statusChanged = (active != Prefs.isLastInInputContext())
                    || !ctx.label.equals(Prefs.getLastContextLabel());
            Prefs.setContextStatus(active, ctx.label);
            WalleveController.syncState(this, active, Prefs.getHijackMode(this), force);
            if (statusChanged && getPackageName().equals(ctx.packageName)) {
                Intent ui = new Intent(Prefs.ACTION_LOG_UPDATED);
                ui.setPackage(getPackageName());
                sendBroadcast(ui);
            }
        } finally {
            ctx.recycle();
        }
    }

    private VoiceTarget currentTarget() {
        AccessibilityNodeInfo root = getTopAppWindowRoot(null);
        if (root == null) return null;
        try {
            CharSequence pkg = root.getPackageName();
            if (pkg == null || isIgnoredOverlayPackage(pkg.toString())) return null;
            ContextType type = Prefs.isLastInInputContext() && mLastArmedPkg.contentEquals(pkg)
                    ? mLastArmedType : ContextType.NONE;
            return new VoiceTarget(pkg.toString(), root.getWindowId(), type);
        } finally {
            root.recycle();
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
     * outInfo[0] = packageName, outInfo[1] = "1"/"0" imeVisible, outInfo[2] = "1"/"0" walleveOverlay.
     */
    private AccessibilityNodeInfo getTopAppWindowRoot(String[] outPkg) {
        boolean imeVisible = false;
        boolean walleveOverlayVisible = false;
        AccessibilityNodeInfo chosenRoot = null;
        String chosenPkg = "";
        Rect bounds = new Rect();

        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null) {
                int bestLayer = Integer.MIN_VALUE;
                for (AccessibilityWindowInfo w : windows) {
                    if (w == null) continue;
                    int type = w.getType();
                    if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                        imeVisible = true;
                        continue;
                    }
                    AccessibilityNodeInfo root = w.getRoot();
                    if (root == null) continue;
                    String pkg = root.getPackageName() != null ? root.getPackageName().toString() : "";
                    if (WalleveController.WALLEVE_PKG.equals(pkg)) {
                        w.getBoundsInScreen(bounds);
                        if (type != AccessibilityWindowInfo.TYPE_APPLICATION || bounds.height() < 900) {
                            walleveOverlayVisible = true;
                        }
                        root.recycle();
                        continue;
                    }
                    if ("com.android.systemui".equals(pkg) || type != AccessibilityWindowInfo.TYPE_APPLICATION) {
                        root.recycle();
                        continue;
                    }
                    int layer = w.getLayer();
                    if (chosenRoot == null || layer > bestLayer) {
                        if (chosenRoot != null) chosenRoot.recycle();
                        chosenRoot = root;
                        chosenPkg = pkg;
                        bestLayer = layer;
                    } else {
                        root.recycle();
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "getWindows() error: " + t.getMessage());
        }

        if (walleveOverlayVisible) {
            mLastWalleveOverlayMs = SystemClock.uptimeMillis();
        }

        if (chosenRoot == null) {
            AccessibilityNodeInfo active = getRootInActiveWindow();
            if (active != null) {
                String pkg = active.getPackageName() != null ? active.getPackageName().toString() : "";
                if (!WalleveController.WALLEVE_PKG.equals(pkg)) {
                    chosenRoot = active;
                    chosenPkg = pkg;
                } else {
                    walleveOverlayVisible = true;
                    mLastWalleveOverlayMs = SystemClock.uptimeMillis();
                    active.recycle();
                }
            }
        }

        if (outPkg != null && outPkg.length > 0) {
            outPkg[0] = chosenPkg.isEmpty() ? mLastForegroundAppPkg : chosenPkg;
        }
        if (outPkg != null && outPkg.length > 1) {
            outPkg[1] = imeVisible ? "1" : "0";
        }
        if (outPkg != null && outPkg.length > 2) {
            outPkg[2] = walleveOverlayVisible ? "1" : "0";
        }
        return chosenRoot;
    }

    private DetectedContext detectInputContext() {
        // Tier 1: Our own VoiceBridgeImeService currently has an active InputConnection
        if (VoiceBridgeImeService.isInputActive()) {
            return new DetectedContext(ContextType.IME_BRIDGE, mLastForegroundAppPkg,
                    "桥接键盘已激活", null, false);
        }

        String[] info = new String[3];
        AccessibilityNodeInfo root = getTopAppWindowRoot(info);
        String pkg = info[0] != null ? info[0] : "";
        boolean imeVisible = "1".equals(info[1]);

        if (!pkg.isEmpty() && !isIgnoredOverlayPackage(pkg)) {
            mLastForegroundAppPkg = pkg;
        }

        try {
            // Tier 2: YouTube TV (Cobalt OpenGL app without native EditText)
            if (Prefs.isYoutubeDirectSearch(this) && isYoutubePackage(pkg)) {
                return new DetectedContext(ContextType.YOUTUBE_APP, pkg,
                        "YouTube TV 应用内语音直搜", null, false);
            }

            if (root == null) {
                return new DetectedContext(ContextType.NONE, pkg, "无输入框 (" + pkg + ")", null, false);
            }

            // QQ Music exposes both et_search and a virtual keyboard. Its buttons drive
            // the search suggestions, so give that keyboard priority over the EditText.
            ScanResult scan = scanTree(root, pkg, (char) 0);
            try {
                if (scan.passwordFocused) {
                    return new DetectedContext(ContextType.NONE, pkg, "密码框", null, false);
                }
                if (scan.keyboard.preferGrid()) {
                    return new DetectedContext(ContextType.AZ_GRID_KEYBOARD, pkg,
                            "QQ 音乐首字母键盘", null, scan.keyboard.canClear());
                }
                if (scan.focusedEditable != null) {
                    AccessibilityNodeInfo kept = scan.takeFocusedEditable();
                    return new DetectedContext(ContextType.EDITABLE_NODE, pkg,
                            "网页/输入框聚焦 (" + shortPkg(pkg) + ")", kept, false);
                }
                if (imeVisible && scan.firstVisibleEditable != null) {
                    AccessibilityNodeInfo kept = scan.takeFirstVisibleEditable();
                    return new DetectedContext(ContextType.EDITABLE_NODE, pkg,
                            "系统软键盘已弹出 (" + shortPkg(pkg) + ")", kept, false);
                }
                if (scan.keyboard.isGrid()) {
                    if (scan.firstVisibleEditable != null) {
                        AccessibilityNodeInfo kept = scan.takeFirstVisibleEditable();
                        return new DetectedContext(ContextType.EDITABLE_NODE, pkg,
                                "自绘键盘+输入框 (" + shortPkg(pkg) + ")", kept, false);
                    }
                    return new DetectedContext(ContextType.AZ_GRID_KEYBOARD, pkg,
                            "自绘首字母键盘 (" + shortPkg(pkg) + ")",
                            null, scan.keyboard.canClear());
                }
            } finally {
                scan.recycleAll();
            }

            return new DetectedContext(ContextType.NONE, pkg, "非输入界面 (" + shortPkg(pkg) + ")", null, false);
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
        VoiceTarget current = currentTarget();
        if (current == null || !target.matches(current.pkg, current.windowId)) return;
        String text = cleanAsrText(rawText);
        if (text.isEmpty()) {
            Log.d(TAG, "Cleaned ASR text is empty, skipping");
            return;
        }

        boolean replaceMode = Prefs.isReplaceMode(this);
        DetectedContext ctx = detectInputContext();
        try {
            if (!target.pkg.equals(ctx.packageName) || target.type != ctx.type) {
                return;
            }
            switch (ctx.type) {
                case IME_BRIDGE:
                    reportResult("桥接键盘", VoiceBridgeImeService.commitVoiceText(text, replaceMode));
                    break;
                case YOUTUBE_APP:
                    reportResult("YouTube 搜索", injectYoutubeSearch(ctx.packageName, text));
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
        if (target != mVoiceTarget) return;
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
