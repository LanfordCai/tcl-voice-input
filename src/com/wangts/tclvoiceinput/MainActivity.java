package com.wangts.tclvoiceinput;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * TV D-pad friendly settings, status dashboard, and live voice-input test console.
 */
public class MainActivity extends Activity {

    private TextView mStatusA11y;
    private TextView mStatusWalleve;
    private TextView mStatusContext;
    private Button mBtnMode;
    private Button mBtnStripPunct;
    private Button mBtnReplaceMode;
    private Button mBtnYoutubeDirect;
    private Button mBtnToast;
    private EditText mTestInput;
    private TextView mLogView;

    private final BroadcastReceiver mUiReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshUi();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        refreshUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter();
        f.addAction(Prefs.ACTION_LOG_UPDATED);
        f.addAction(Prefs.ACTION_SYNC_STATE);
        registerReceiver(mUiReceiver, f);
        WalleveController.ensureWalleveServiceStarted(this);
        Prefs.notifySync(this);
        refreshUi();
    }

    @Override
    protected void onPause() {
        try {
            unregisterReceiver(mUiReceiver);
        } catch (Throwable ignored) {}
        super.onPause();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0F172A"));
        root.setPadding(dp(36), dp(24), dp(36), dp(24));

        // Header
        TextView title = new TextView(this);
        title.setText("TCL 语音输入助手  v1.0.3");
        title.setTextColor(Color.parseColor("#F8FAFC"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("在搜索页按住语音键，说完松开。QQ 音乐输入首字母，B 站和 SmartTube 输入中文。");
        subtitle.setTextColor(Color.parseColor("#94A3B8"));
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(4);
        subLp.bottomMargin = dp(16);
        root.addView(subtitle, subLp);

        // Two-column TV content body
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(body, bodyLp);

        // Left column: status + controls
        ScrollView leftScroll = new ScrollView(this);
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        leftScroll.addView(left);
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1.15f);
        leftLp.rightMargin = dp(20);
        body.addView(leftScroll, leftLp);

        // Status card
        LinearLayout statusCard = makeCard();
        mStatusA11y = makeStatusLine();
        mStatusWalleve = makeStatusLine();
        mStatusContext = makeStatusLine();
        statusCard.addView(mStatusA11y);
        statusCard.addView(mStatusWalleve);
        statusCard.addView(mStatusContext);
        left.addView(statusCard, cardLp());

        // Settings buttons
        mBtnMode = makeActionButton("", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int next = (Prefs.getHijackMode(MainActivity.this) + 1) % 4;
                Prefs.setHijackMode(MainActivity.this, next);
                Prefs.appendLog(MainActivity.this, "切换模式 -> " + Prefs.getModeTitle(next));
                refreshUi();
            }
        });
        left.addView(mBtnMode, btnLp());

        mBtnStripPunct = makeActionButton("", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean nv = !Prefs.isStripPunctuation(MainActivity.this);
                Prefs.setStripPunctuation(MainActivity.this, nv);
                refreshUi();
            }
        });
        left.addView(mBtnStripPunct, btnLp());

        mBtnReplaceMode = makeActionButton("", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean nv = !Prefs.isReplaceMode(MainActivity.this);
                Prefs.setReplaceMode(MainActivity.this, nv);
                refreshUi();
            }
        });
        left.addView(mBtnReplaceMode, btnLp());

        mBtnYoutubeDirect = makeActionButton("", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean nv = !Prefs.isYoutubeDirectSearch(MainActivity.this);
                Prefs.setYoutubeDirectSearch(MainActivity.this, nv);
                refreshUi();
            }
        });
        left.addView(mBtnYoutubeDirect, btnLp());

        mBtnToast = makeActionButton("", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean nv = !Prefs.isShowToast(MainActivity.this);
                Prefs.setShowToast(MainActivity.this, nv);
                refreshUi();
            }
        });
        left.addView(mBtnToast, btnLp());

        // Utility row
        LinearLayout utilRow = new LinearLayout(this);
        utilRow.setOrientation(LinearLayout.HORIZONTAL);
        Button btnA11ySettings = makeActionButton("无障碍设置", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "无法打开无障碍设置", Toast.LENGTH_SHORT).show();
                }
            }
        });
        Button btnImePicker = makeActionButton("切换输入法", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) imm.showInputMethodPicker();
            }
        });
        Button btnResync = makeActionButton("重同步语音引擎", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!VoiceHijackAccessibilityService.isRunning()) {
                    Toast.makeText(MainActivity.this, "请先开启无障碍输入服务", Toast.LENGTH_SHORT).show();
                    return;
                }
                WalleveController.ensureWalleveServiceStarted(MainActivity.this);
                Prefs.notifySync(MainActivity.this);
                Prefs.appendLog(MainActivity.this, "已同步语音模式");
                Toast.makeText(MainActivity.this, "已重同步 Walleve 状态", Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams u1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        u1.rightMargin = dp(8);
        LinearLayout.LayoutParams u2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        u2.rightMargin = dp(8);
        LinearLayout.LayoutParams u3 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        utilRow.addView(btnA11ySettings, u1);
        utilRow.addView(btnImePicker, u2);
        utilRow.addView(btnResync, u3);
        left.addView(utilRow, btnLp());

        // Right column: test EditText + live logs
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        body.addView(right, rightLp);

        LinearLayout testCard = makeCard();
        TextView testTitle = new TextView(this);
        testTitle.setText("实时测试输入框（焦点移入此处后，按住遥控器语音键说话）");
        testTitle.setTextColor(Color.parseColor("#38BDF8"));
        testTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        testTitle.setTypeface(Typeface.DEFAULT_BOLD);
        testCard.addView(testTitle);

        mTestInput = new EditText(this);
        mTestInput.setId(View.generateViewId());
        mTestInput.setHint("点击此处聚焦后按住遥控器语音键，测试语音填入...");
        mTestInput.setHintTextColor(Color.parseColor("#64748B"));
        mTestInput.setTextColor(Color.WHITE);
        mTestInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        mTestInput.setBackgroundResource(R.drawable.edit_bg);
        mTestInput.setPadding(dp(14), dp(12), dp(14), dp(12));
        mTestInput.setSingleLine(true);
        mBtnMode.setId(View.generateViewId());
        int testId = mTestInput.getId();
        mBtnMode.setNextFocusRightId(testId);
        mBtnStripPunct.setNextFocusRightId(testId);
        mBtnReplaceMode.setNextFocusRightId(testId);
        mBtnYoutubeDirect.setNextFocusRightId(testId);
        mBtnToast.setNextFocusRightId(testId);
        btnResync.setNextFocusRightId(testId);
        mTestInput.setNextFocusLeftId(mBtnMode.getId());
        LinearLayout.LayoutParams editLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        editLp.topMargin = dp(10);
        testCard.addView(mTestInput, editLp);
        right.addView(testCard, cardLp());

        // Log card
        LinearLayout logCard = makeCard();
        TextView logTitle = new TextView(this);
        logTitle.setText("输入状态记录");
        logTitle.setTextColor(Color.parseColor("#38BDF8"));
        logTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        logTitle.setTypeface(Typeface.DEFAULT_BOLD);
        logCard.addView(logTitle);

        ScrollView logScroll = new ScrollView(this);
        mLogView = new TextView(this);
        mLogView.setTextColor(Color.parseColor("#CBD5E1"));
        mLogView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        mLogView.setTypeface(Typeface.MONOSPACE);
        mLogView.setLineSpacing(dp(2), 1.0f);
        logScroll.addView(mLogView);
        LinearLayout.LayoutParams logScrollLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        logScrollLp.topMargin = dp(8);
        logCard.addView(logScroll, logScrollLp);

        LinearLayout.LayoutParams logCardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        right.addView(logCard, logCardLp);

        setContentView(root);
        mBtnMode.requestFocus();
    }

    private void refreshUi() {
        boolean a11yOk = VoiceHijackAccessibilityService.isRunning();
        boolean walleveOk = WalleveController.isWalleveEnabled(this);

        mStatusA11y.setText("● 无障碍输入服务：" + (a11yOk ? "运行中 ✓" : "未开启（请先启用无障碍服务）"));
        mStatusA11y.setTextColor(Color.parseColor(a11yOk ? "#4ADE80" : "#F87171"));

        mStatusWalleve.setText("● TCL 语音引擎 (Walleve)：" + (walleveOk ? "已就绪 ✓" : "被禁用 ✗"));
        mStatusWalleve.setTextColor(Color.parseColor(walleveOk ? "#4ADE80" : "#FBBF24"));

        mStatusContext.setText("● 当前焦点检测：" + Prefs.getLastContextLabel()
                + (Prefs.isLastInInputContext() ? " [可语音输入]" : " [输入区域外]"));
        mStatusContext.setTextColor(Color.parseColor("#E2E8F0"));

        mBtnMode.setText("拦截模式：" + Prefs.getModeTitle(Prefs.getHijackMode(this)));
        mBtnStripPunct.setText("自动去除句末标点：" + (Prefs.isStripPunctuation(this) ? "开启 ✓" : "关闭"));
        mBtnReplaceMode.setText("输入写入方式：" + (Prefs.isReplaceMode(this) ? "覆盖原内容（自绘键盘自动先清空）" : "追加到末尾"));
        boolean dictation = Prefs.getHijackMode(this) == Prefs.MODE_DICTATION;
        mBtnYoutubeDirect.setEnabled(!dictation);
        mBtnYoutubeDirect.setText(dictation ? "YouTube TV 直搜（仅听写模式下停用）"
                : "YouTube TV 应用内语音直搜：" + (Prefs.isYoutubeDirectSearch(this) ? "开启 ✓" : "关闭"));
        mBtnToast.setText("输入状态气泡提示：" + (Prefs.isShowToast(this) ? "开启 ✓" : "关闭"));
        mLogView.setText(Prefs.getLogsText());
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(Color.parseColor("#1E293B"));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        return card;
    }

    private TextView makeStatusLine() {
        TextView tv = new TextView(this);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(4);
        tv.setLayoutParams(lp);
        return tv;
    }

    private Button makeActionButton(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        b.setTextColor(Color.parseColor("#F8FAFC"));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setBackgroundResource(R.drawable.btn_bg);
        b.setPadding(dp(16), dp(11), dp(16), dp(11));
        b.setFocusable(true);
        b.setOnClickListener(listener);
        return b;
    }

    private LinearLayout.LayoutParams cardLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        return lp;
    }

    private LinearLayout.LayoutParams btnLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(9);
        return lp;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
