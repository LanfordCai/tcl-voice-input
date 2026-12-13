package com.wangts.tclvoiceinput;

import android.graphics.Color;
import android.inputmethodservice.InputMethodService;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Optional lightweight companion TV IME that bridges InputConnection.commitText()
 * directly when users choose it (or for apps that only accept IME InputConnection).
 * Users can keep SogouIME as default because VoiceHijackAccessibilityService handles
 * standard EditText, WebView, self-drawn A-Z grids, and YouTube TV directly.
 */
public class VoiceBridgeImeService extends InputMethodService {
    private static volatile VoiceBridgeImeService sInstance;
    private static volatile boolean sEditorActive = false;

    public static boolean isInputActive() {
        VoiceBridgeImeService inst = sInstance;
        return inst != null && sEditorActive && inst.getCurrentInputConnection() != null
                && supportsVoice(inst.getCurrentInputEditorInfo());
    }

    private static boolean supportsVoice(EditorInfo info) {
        if (info == null || info.inputType == InputType.TYPE_NULL) return false;
        int type = info.inputType & InputType.TYPE_MASK_CLASS;
        int variation = info.inputType & InputType.TYPE_MASK_VARIATION;
        if (type == InputType.TYPE_CLASS_NUMBER) return variation != InputType.TYPE_NUMBER_VARIATION_PASSWORD;
        return type != InputType.TYPE_CLASS_TEXT || (variation != InputType.TYPE_TEXT_VARIATION_PASSWORD
                && variation != InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                && variation != InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD);
    }

    public static boolean commitVoiceText(String text, boolean replaceAll) {
        VoiceBridgeImeService inst = sInstance;
        if (inst == null || !isInputActive()) return false;
        InputConnection ic = inst.getCurrentInputConnection();
        if (ic == null) return false;
        ic.beginBatchEdit();
        try {
            if (replaceAll) {
                ic.performContextMenuAction(android.R.id.selectAll);
                ic.deleteSurroundingText(1000, 1000);
            }
            return ic.commitText(text, 1);
        } finally {
            ic.endBatchEdit();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
    }

    @Override
    public void onDestroy() {
        sEditorActive = false;
        if (sInstance == this) {
            sInstance = null;
        }
        super.onDestroy();
    }

    @Override
    public void onStartInput(EditorInfo attribute, boolean restarting) {
        super.onStartInput(attribute, restarting);
        sEditorActive = (attribute != null && attribute.inputType != EditorInfo.TYPE_NULL);
        Prefs.notifySync(this);
    }

    @Override
    public void onFinishInput() {
        super.onFinishInput();
        sEditorActive = false;
        Prefs.notifySync(this);
    }

    @Override
    public void onStartInputView(EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);
        sEditorActive = true;
        Prefs.notifySync(this);
    }

    @Override
    public void onFinishInputView(boolean finishingInput) {
        super.onFinishInputView(finishingInput);
        if (finishingInput) {
            sEditorActive = false;
            Prefs.notifySync(this);
        }
    }

    @Override
    public View onCreateInputView() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.parseColor("#E60F172A"));
        int padH = dp(24);
        int padV = dp(14);
        bar.setPadding(padH, padV, padH, padV);

        TextView hint = new TextView(this);
        hint.setText("TCL 语音桥接键盘已就绪 · 请按住遥控器【语音键】说话");
        hint.setTextColor(Color.parseColor("#38BDF8"));
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        bar.addView(hint, hintLp);

        bar.addView(makeBarButton("退格", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                InputConnection ic = getCurrentInputConnection();
                if (ic != null) ic.deleteSurroundingText(1, 0);
            }
        }));

        bar.addView(makeBarButton("清空", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                InputConnection ic = getCurrentInputConnection();
                if (ic != null) {
                    ic.performContextMenuAction(android.R.id.selectAll);
                    ic.deleteSurroundingText(1000, 1000);
                }
            }
        }));

        bar.addView(makeBarButton("搜索/确认", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendDefaultEditorAction(true);
                InputConnection ic = getCurrentInputConnection();
                if (ic != null) {
                    ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER));
                    ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER));
                }
            }
        }));

        bar.addView(makeBarButton("切回搜狗", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.showInputMethodPicker();
                }
            }
        }));

        return bar;
    }

    private Button makeBarButton(String label, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setBackgroundResource(R.drawable.btn_bg);
        b.setFocusable(true);
        b.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(10);
        b.setLayoutParams(lp);
        b.setPadding(dp(16), dp(8), dp(16), dp(8));
        return b;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
