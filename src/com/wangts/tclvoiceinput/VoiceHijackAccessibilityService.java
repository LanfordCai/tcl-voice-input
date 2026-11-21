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
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Toast;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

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
    private static final long ARMED_RECOVER_WINDOW_MS = 18_000L;
    private static final long AZ_CLEAR_DELAY_MS = 150L;
    private static final long AZ_KEY_INTERVAL_MS = 80L;
    private static final int AZ_MIN_DISTINCT_LETTERS = 15;
    private static final int MAX_DFS_NODES = 600;

    private static volatile VoiceHijackAccessibilityService sInstance;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private volatile String mLastForegroundAppPkg = "";
    private volatile String mLastAsrText = "";
    private volatile long mLastAsrTimeMs = 0L;

    // Anti-focus-steal lock: while Walleve's floating voice bar overlay is on screen during
    // an ASR utterance, the underlying app's EditText temporarily loses focus. We MUST keep
    // ime.view visible=false throughout the entire press->speak->release cycle so NearFieldJni
    // properly handles down=0 (stopAudioData) and ImeManger.queryContext does not push
    // TestModeContext into FLAG_BACKGROUND (disabled).
    private volatile long mAsrSessionLockUntilMs = 0L;
    private volatile long mLastWalleveOverlayMs = 0L;
    private volatile ContextType mLastArmedType = ContextType.NONE;
    private volatile String mLastArmedPkg = "";
    private volatile String mLastArmedEditableId = "";
    private volatile boolean mLastArmedHasClear = false;
    private volatile long mLastArmedTimeMs = 0L;

    private enum ContextType {
        NONE,
        IME_BRIDGE,
        YOUTUBE_APP,
        EDITABLE_NODE,
        AZ_GRID_KEYBOARD
    }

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
                // Walleve just started an ASR session (down=1) and is about to show its floating
                // voice overlay which temporarily steals focus from the underlying EditText.
                long now = System.currentTimeMillis();
                if (Prefs.isLastInInputContext() || (now - mLastArmedTimeMs) < 3000L) {
                    mAsrSessionLockUntilMs = now + ASR_SESSION_LOCK_MS;
                    Log.i(TAG, "ASR session started (xiri QUERY); locking visible=false for "
                            + ASR_SESSION_LOCK_MS + "ms, target=" + mLastArmedType + "/" + mLastArmedPkg);
                }
            } else if (WalleveController.ACTION_SQA_ASR.equals(action)) {
                final String raw = intent.getStringExtra(WalleveController.EXTRA_SQA_ASR);
                long now = System.currentTimeMillis();
                // Release ASR lock shortly after Walleve finishes dismissing its voice bar.
                mAsrSessionLockUntilMs = now + POST_ASR_GRACE_MS;
                if (raw == null || raw.trim().isEmpty()) {
                    Log.d(TAG, "Ignored empty sqa_asr");
                    return;
                }
                // Dedup identical back-to-back broadcasts within 500ms
                if (raw.equals(mLastAsrText) && (now - mLastAsrTimeMs) < 500L) {
                    return;
                }
                mLastAsrText = raw;
                mLastAsrTimeMs = now;
                Log.i(TAG, "Received ASR text: " + raw);
                mHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        handleAsrResult(raw);
                    }
                }, ASR_INJECT_DELAY_MS);
                mHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        refreshContextAndSyncWalleve(false);
                    }
                }, POST_ASR_GRACE_MS + 150L);
            } else if (Prefs.ACTION_SYNC_STATE.equals(action)) {
                mAsrSessionLockUntilMs = 0L;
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

        Prefs.appendLog(this, "无障碍劫持服务已启动 (" + Prefs.getModeTitle(Prefs.getHijackMode(this)) + ")");
    }

    @Override
    public void onDestroy() {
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
        // No-op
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
            mLastForegroundAppPkg = pkg;
        }

        mHandler.removeCallbacks(mDetectRunnable);
        mHandler.postDelayed(mDetectRunnable, DETECT_DEBOUNCE_MS);
    }

    private void refreshContextAndSyncWalleve(boolean force) {
        long now = System.currentTimeMillis();
        DetectedContext ctx = detectInputContext(true);
        try {
            boolean active = ctx.isInputActive();
            if (active) {
                rememberArmedContext(ctx, now);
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

    private void rememberArmedContext(DetectedContext ctx, long now) {
        mLastArmedType = ctx.type;
        mLastArmedPkg = ctx.packageName;
        mLastArmedHasClear = ctx.hasClearButton;
        mLastArmedTimeMs = now;
        if (ctx.editableNode != null) {
            String vid = ctx.editableNode.getViewIdResourceName();
            mLastArmedEditableId = vid != null ? vid : "";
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
            mLastWalleveOverlayMs = System.currentTimeMillis();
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
                    mLastWalleveOverlayMs = System.currentTimeMillis();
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

    /**
     * Detects the current input context using our 4-tier priority chain.
     *
     * @param keepEditableNode If true, keeps and returns an owned Editable AccessibilityNodeInfo.
     */
    private DetectedContext detectInputContext(boolean keepEditableNode) {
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

            // Tier 3a: Standard FOCUS_INPUT editable node
            AccessibilityNodeInfo inputFocus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (inputFocus != null) {
                if (inputFocus.isEditable() && inputFocus.isVisibleToUser()) {
                    AccessibilityNodeInfo kept = keepEditableNode ? inputFocus : null;
                    if (!keepEditableNode) inputFocus.recycle();
                    return new DetectedContext(ContextType.EDITABLE_NODE, pkg,
                            "输入框聚焦 (" + shortPkg(pkg) + ")", kept, false);
                }
                inputFocus.recycle();
            }

            // Tier 3b + Tier 4 single-pass DFS scan:
            // - Finds focused editable nodes inside WebViews (e.g. HongguoTV search-input)
            // - Finds first visible editable node if system IME is open
            // - Counts distinct A-Z clickable letter tiles for self-drawn TV keyboards (e.g. KKYS)
            ScanResult scan = scanTree(root, keepEditableNode);
            try {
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
                if (scan.distinctLetters.size() >= AZ_MIN_DISTINCT_LETTERS) {
                    if (scan.firstVisibleEditable != null) {
                        AccessibilityNodeInfo kept = scan.takeFirstVisibleEditable();
                        return new DetectedContext(ContextType.EDITABLE_NODE, pkg,
                                "自绘键盘+输入框 (" + shortPkg(pkg) + ")", kept, false);
                    }
                    return new DetectedContext(ContextType.AZ_GRID_KEYBOARD, pkg,
                            "自绘首字母键盘 (" + shortPkg(pkg) + ", " + scan.distinctLetters.size() + "键)",
                            null, scan.hasClearButton);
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
        final Set<Character> distinctLetters = new HashSet<Character>();
        boolean hasClearButton = false;
        int visited = 0;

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

    private ScanResult scanTree(AccessibilityNodeInfo root, boolean keepEditable) {
        ScanResult res = new ScanResult();
        dfsScan(root, res, keepEditable);
        return res;
    }

    private void dfsScan(AccessibilityNodeInfo node, ScanResult res, boolean keepEditable) {
        if (node == null || res.visited >= MAX_DFS_NODES) return;
        res.visited++;

        boolean visible = node.isVisibleToUser();
        if (visible) {
            if (node.isEditable()) {
                if (node.isFocused() && res.focusedEditable == null) {
                    res.focusedEditable = keepEditable ? AccessibilityNodeInfo.obtain(node) : AccessibilityNodeInfo.obtain(node);
                } else if (res.firstVisibleEditable == null) {
                    res.firstVisibleEditable = AccessibilityNodeInfo.obtain(node);
                }
            }

            CharSequence textCs = node.getText();
            if (textCs != null) {
                String t = textCs.toString().trim();
                if (t.length() == 1) {
                    char c = Character.toUpperCase(t.charAt(0));
                    if (c >= 'A' && c <= 'Z' && isClickableOrClickableParent(node)) {
                        res.distinctLetters.add(c);
                    }
                } else if (!res.hasClearButton && isClearLabel(t, node.getViewIdResourceName())) {
                    if (isClickableOrClickableParent(node)) {
                        res.hasClearButton = true;
                    }
                }
            }
        }

        int childCount = node.getChildCount();
        for (int i = 0; i < childCount && res.visited < MAX_DFS_NODES; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                try {
                    dfsScan(child, res, keepEditable);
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
                return parent.isClickable();
            } finally {
                parent.recycle();
            }
        }
        return false;
    }

    private boolean isClearLabel(String text, String viewId) {
        if ("清空".equals(text) || "清除".equals(text) || "Clear".equalsIgnoreCase(text)) {
            return true;
        }
        if (viewId != null) {
            String lower = viewId.toLowerCase(Locale.US);
            if (lower.endsWith("clear") || lower.contains("_clear") || lower.contains("txt_clear")) {
                return true;
            }
        }
        return false;
    }

    // =========================================================================
    // ASR Result Dispatch & 4-Tier Injection
    // =========================================================================

    private void handleAsrResult(String rawText) {
        String text = cleanAsrText(rawText);
        if (text.isEmpty()) {
            Log.d(TAG, "Cleaned ASR text is empty, skipping");
            return;
        }

        boolean replaceMode = Prefs.isReplaceMode(this);
        DetectedContext ctx = detectInputContext(true);
        if (ctx.type == ContextType.NONE) {
            DetectedContext recovered = tryRecoverArmedContext(ctx.packageName);
            if (recovered != null) {
                ctx.recycle();
                ctx = recovered;
            }
        }
        try {
            switch (ctx.type) {
                case IME_BRIDGE: {
                    boolean ok = VoiceBridgeImeService.commitVoiceText(text, replaceMode);
                    Prefs.appendLog(this, "[桥接键盘] " + text + (ok ? " ✓" : " ✗"));
                    showToastIfEnabled("语音输入: " + text);
                    break;
                }
                case YOUTUBE_APP: {
                    boolean ok = injectYoutubeSearch(ctx.packageName, text);
                    Prefs.appendLog(this, "[YouTube搜索] " + text + (ok ? " ✓" : " ✗"));
                    showToastIfEnabled(ok ? ("YouTube 搜索: " + text) : ("YouTube 搜索启动失败: " + text));
                    break;
                }
                case EDITABLE_NODE: {
                    boolean ok = injectEditableNode(ctx.editableNode, text, replaceMode);
                    Prefs.appendLog(this, "[输入框:" + shortPkg(ctx.packageName) + "] " + text + (ok ? " ✓" : " ✗"));
                    showToastIfEnabled(ok ? ("语音输入: " + text) : ("填入失败，已复制: " + text));
                    if (!ok) {
                        copyToClipboard(text);
                    }
                    break;
                }
                case AZ_GRID_KEYBOARD: {
                    String initials = PinyinHelper.toInitials(this, text);
                    if (initials.isEmpty()) {
                        Prefs.appendLog(this, "[首字母键盘:" + shortPkg(ctx.packageName) + "] 无法转首字母: " + text);
                        showToastIfEnabled("无匹配字母: " + text);
                    } else {
                        Prefs.appendLog(this, "[首字母键盘:" + shortPkg(ctx.packageName) + "] " + text + " -> " + initials);
                        showToastIfEnabled("语音首字母: " + text + " → " + initials);
                        injectAzGridSequence(initials, replaceMode && ctx.hasClearButton);
                    }
                    break;
                }
                case NONE:
                default: {
                    int mode = Prefs.getHijackMode(this);
                    if (mode == Prefs.MODE_A_PLUS_CLIPBOARD) {
                        copyToClipboard(text);
                        Prefs.appendLog(this, "[框外已复制] " + text);
                        showToastIfEnabled("已复制语音文本: " + text);
                    } else {
                        // Mode A: silently ignore and re-assert key suppression
                        Prefs.appendLog(this, "[框外静默忽略] " + text);
                        WalleveController.syncState(this, false, mode, true);
                    }
                    break;
                }
            }
        } finally {
            ctx.recycle();
        }
    }

    /**
     * If Walleve's floating voice bar temporarily stole window focus from the underlying EditText
     * right before sqa_asr arrived, recover the armed target on the same foreground app.
     */
    private DetectedContext tryRecoverArmedContext(String currentTopPkg) {
        long now = System.currentTimeMillis();
        if (mLastArmedType == ContextType.NONE || (now - mLastArmedTimeMs) > ARMED_RECOVER_WINDOW_MS) {
            return null;
        }
        String pkg = (currentTopPkg != null && !currentTopPkg.isEmpty()) ? currentTopPkg : mLastForegroundAppPkg;
        if (!mLastArmedPkg.isEmpty() && !pkg.isEmpty() && !mLastArmedPkg.equals(pkg)) {
            return null;
        }
        if (mLastArmedType == ContextType.YOUTUBE_APP && Prefs.isYoutubeDirectSearch(this)) {
            return new DetectedContext(ContextType.YOUTUBE_APP, mLastArmedPkg,
                    "YouTube TV (恢复焦点)", null, false);
        }
        if (mLastArmedType == ContextType.AZ_GRID_KEYBOARD) {
            return new DetectedContext(ContextType.AZ_GRID_KEYBOARD, mLastArmedPkg,
                    "自绘首字母键盘 (恢复焦点)", null, mLastArmedHasClear);
        }
        if (mLastArmedType == ContextType.EDITABLE_NODE) {
            AccessibilityNodeInfo root = getTopAppWindowRoot(null);
            if (root != null) {
                try {
                    AccessibilityNodeInfo node = findEditableNodeForRecovery(root, mLastArmedEditableId, new int[]{0});
                    if (node != null) {
                        Log.i(TAG, "Recovered unfocused EditText after Walleve overlay on " + mLastArmedPkg);
                        return new DetectedContext(ContextType.EDITABLE_NODE, mLastArmedPkg,
                                "输入框 (恢复焦点)", node, false);
                    }
                } finally {
                    root.recycle();
                }
            }
        }
        return null;
    }

    private AccessibilityNodeInfo findEditableNodeForRecovery(AccessibilityNodeInfo root, String preferredViewId, int[] visited) {
        AccessibilityNodeInfo[] fallback = new AccessibilityNodeInfo[1];
        AccessibilityNodeInfo exact = dfsFindEditable(root, preferredViewId, visited, fallback);
        if (exact != null) {
            if (fallback[0] != null) {
                fallback[0].recycle();
            }
            return exact;
        }
        return fallback[0];
    }

    private AccessibilityNodeInfo dfsFindEditable(AccessibilityNodeInfo node, String preferredViewId, int[] visited, AccessibilityNodeInfo[] fallback) {
        if (node == null || visited[0] >= MAX_DFS_NODES) return null;
        visited[0]++;
        if (node.isVisibleToUser() && node.isEditable()) {
            if (preferredViewId != null && !preferredViewId.isEmpty()
                    && preferredViewId.equals(node.getViewIdResourceName())) {
                return AccessibilityNodeInfo.obtain(node);
            }
            if (fallback[0] == null) {
                fallback[0] = AccessibilityNodeInfo.obtain(node);
            }
        }
        int count = node.getChildCount();
        for (int i = 0; i < count && visited[0] < MAX_DFS_NODES; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                try {
                    AccessibilityNodeInfo found = dfsFindEditable(child, preferredViewId, visited, fallback);
                    if (found != null) {
                        if (fallback[0] != null) {
                            fallback[0].recycle();
                            fallback[0] = null;
                        }
                        return found;
                    }
                } finally {
                    child.recycle();
                }
            }
        }
        return null;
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
            Log.e(TAG, "Failed launching YouTube search deeplink", t);
            return false;
        }
    }

    private boolean injectEditableNode(AccessibilityNodeInfo node, String text, boolean replaceMode) {
        if (node == null) return false;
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

            // Fallback: Clipboard + ACTION_PASTE
            Log.w(TAG, "ACTION_SET_TEXT returned false, falling back to clipboard paste");
            copyToClipboard(text);
            if (replaceMode && !node.isShowingHintText() && node.getText() != null) {
                int len = node.getText().length();
                if (len > 0) {
                    Bundle selAll = new Bundle();
                    selAll.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0);
                    selAll.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len);
                    node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selAll);
                }
            }
            return node.performAction(AccessibilityNodeInfo.ACTION_PASTE);
        } catch (Throwable t) {
            Log.e(TAG, "injectEditableNode error", t);
            return false;
        }
    }

    private void injectAzGridSequence(final String initials, boolean clickClearFirst) {
        long delay = 0L;
        if (clickClearFirst) {
            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    clickClearButtonInTopWindow();
                }
            });
            delay += AZ_CLEAR_DELAY_MS;
        }

        for (int i = 0; i < initials.length(); i++) {
            final char ch = initials.charAt(i);
            mHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    clickSingleTileInTopWindow(ch);
                }
            }, delay);
            delay += AZ_KEY_INTERVAL_MS;
        }
    }

    private boolean clickClearButtonInTopWindow() {
        AccessibilityNodeInfo root = getTopAppWindowRoot(null);
        if (root == null) return false;
        try {
            AccessibilityNodeInfo clearNode = findClearNode(root, new int[]{0});
            if (clearNode != null) {
                try {
                    return performClickOrParentClick(clearNode);
                } finally {
                    clearNode.recycle();
                }
            }
            return false;
        } finally {
            root.recycle();
        }
    }

    private boolean clickSingleTileInTopWindow(char targetChar) {
        AccessibilityNodeInfo root = getTopAppWindowRoot(null);
        if (root == null) return false;
        try {
            AccessibilityNodeInfo tile = findTileNode(root, targetChar, new int[]{0});
            if (tile != null) {
                try {
                    boolean ok = performClickOrParentClick(tile);
                    Log.d(TAG, "Clicked A-Z tile '" + targetChar + "' -> " + ok);
                    return ok;
                } finally {
                    tile.recycle();
                }
            }
            Log.w(TAG, "Tile not found for char '" + targetChar + "'");
            return false;
        } finally {
            root.recycle();
        }
    }

    private AccessibilityNodeInfo findTileNode(AccessibilityNodeInfo node, char targetUpper, int[] visited) {
        if (node == null || visited[0] >= MAX_DFS_NODES) return null;
        visited[0]++;

        if (node.isVisibleToUser()) {
            CharSequence cs = node.getText();
            if (cs != null) {
                String t = cs.toString().trim();
                if (t.length() == 1 && Character.toUpperCase(t.charAt(0)) == targetUpper
                        && isClickableOrClickableParent(node)) {
                    return AccessibilityNodeInfo.obtain(node);
                }
            }
        }

        int count = node.getChildCount();
        for (int i = 0; i < count && visited[0] < MAX_DFS_NODES; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                try {
                    AccessibilityNodeInfo found = findTileNode(child, targetUpper, visited);
                    if (found != null) return found;
                } finally {
                    child.recycle();
                }
            }
        }
        return null;
    }

    private AccessibilityNodeInfo findClearNode(AccessibilityNodeInfo node, int[] visited) {
        if (node == null || visited[0] >= MAX_DFS_NODES) return null;
        visited[0]++;

        if (node.isVisibleToUser()) {
            CharSequence cs = node.getText();
            String t = cs != null ? cs.toString().trim() : "";
            if (isClearLabel(t, node.getViewIdResourceName()) && isClickableOrClickableParent(node)) {
                return AccessibilityNodeInfo.obtain(node);
            }
        }

        int count = node.getChildCount();
        for (int i = 0; i < count && visited[0] < MAX_DFS_NODES; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                try {
                    AccessibilityNodeInfo found = findClearNode(child, visited);
                    if (found != null) return found;
                } finally {
                    child.recycle();
                }
            }
        }
        return null;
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
            Log.w(TAG, "Clipboard copy failed: " + t.getMessage());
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
