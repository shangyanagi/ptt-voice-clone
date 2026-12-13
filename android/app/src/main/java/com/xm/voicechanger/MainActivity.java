package com.xm.voicechanger;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;

public class MainActivity extends Activity {
    private static final int BG = 0xFF0E0E13;
    private static final int CARD = 0xFF1A1A24;
    private static final int FIELD = 0xFF232330;
    private static final int TEXT = 0xFFFFFFFF;
    private static final int SUB = 0xFF9A9AAF;
    private static final int FAINT = 0xFF5A5A6E;
    private static final int ACCENT_A = 0xFF6C4CE0;
    private static final int ACCENT_B = 0xFFB06BFF;
    private static final int OK = 0xFF4CD964;
    private static final int OFF = 0xFFFF5A5F;

    private static final int REQ_MODEL = 1001;
    private static final int REQ_TOKENS = 1002;

    private EditText etKey, etVoice, etTarget, etPort;
    private TextView statusDot, statusText, statusTarget, hintView, modelStatus;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestPermissions(new String[]{
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.POST_NOTIFICATIONS}, 1);
        if (Build.VERSION.SDK_INT >= 21) {
            getWindow().setStatusBarColor(BG);
            getWindow().setNavigationBarColor(BG);
        }
        buildUi();
        loadPrefs();
        showHint("配置完成后点「启动变声服务」");
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateStatus();
    }

    private int dp(float v) {
        return (int) (getResources().getDisplayMetrics().density * v);
    }

    private GradientDrawable rounded(int color, float radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radius));
        return g;
    }

    private void buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(20), dp(20), dp(28));
        sv.addView(root);

        // 顶部品牌区
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setPadding(dp(22), dp(24), dp(22), dp(22));
        GradientDrawable heroBg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{ACCENT_A, ACCENT_B});
        heroBg.setCornerRadius(dp(24));
        hero.setBackground(heroBg);
        TextView title = new TextView(this);
        title.setText("幻声");
        title.setTextColor(TEXT);
        title.setTextSize(27);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        hero.addView(title);
        TextView tag = new TextView(this);
        tag.setText("实时声音克隆 · 按住悬浮按钮，即刻变声");
        tag.setTextColor(0xE6FFFFFF);
        tag.setTextSize(13);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(6);
        hero.addView(tag, tlp);
        root.addView(hero);

        // 状态卡片
        LinearLayout statusCard = card();
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = new TextView(this);
        statusDot.setText("●");
        statusDot.setTextSize(15);
        statusDot.setTextColor(OFF);
        statusRow.addView(statusDot);
        statusText = new TextView(this);
        statusText.setText("服务未启动");
        statusText.setTextColor(TEXT);
        statusText.setTextSize(16);
        statusText.setTypeface(null, android.graphics.Typeface.BOLD);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(8);
        statusRow.addView(statusText, slp);
        statusCard.addView(statusRow);
        statusTarget = new TextView(this);
        statusTarget.setText("目标应用：-");
        statusTarget.setTextColor(SUB);
        statusTarget.setTextSize(12);
        LinearLayout.LayoutParams tgp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tgp.topMargin = dp(5);
        tgp.leftMargin = dp(22);
        statusCard.addView(statusTarget, tgp);
        modelStatus = new TextView(this);
        modelStatus.setText("识别模型：-");
        modelStatus.setTextColor(SUB);
        modelStatus.setTextSize(12);
        LinearLayout.LayoutParams mgp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mgp.topMargin = dp(3);
        mgp.leftMargin = dp(22);
        statusCard.addView(modelStatus, mgp);
        addToRoot(root, statusCard);

        // 配置卡片
        LinearLayout cfg = card();
        TextView cfgTitle = sectionTitle("配置");
        cfg.addView(cfgTitle);
        etKey = field(cfg, "MiniMax API Key", "", true);
        etVoice = field(cfg, "音色 ID（voice_id）", "xm_voice_01", false);
        etTarget = field(cfg, "目标应用包名", "", false);
        etPort = field(cfg, "注入端口", "39321", false);
        addToRoot(root, cfg);

        // 主按钮
        Button start = primaryButton("启动变声服务");
        start.setOnClickListener(v -> startSvc());
        addToRoot(root, start);

        Button stop = secondaryButton("停止服务");
        stop.setTextColor(OFF);
        stop.setOnClickListener(v -> stopSvc());
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(50));
        stopLp.topMargin = dp(10);
        root.addView(stop, stopLp);

        // 次要操作行
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(10);
        Button save = chipButton("保存配置");
        save.setOnClickListener(v -> savePrefs());
        Button overlay = chipButton("悬浮窗权限");
        overlay.setOnClickListener(v -> {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
            showHint("请在弹出的系统设置中允许悬浮窗");
        });
        LinearLayout.LayoutParams chip1 = new LinearLayout.LayoutParams(0, dp(46), 1f);
        chip1.rightMargin = dp(5);
        LinearLayout.LayoutParams chip2 = new LinearLayout.LayoutParams(0, dp(46), 1f);
        chip2.leftMargin = dp(5);
        row.addView(save, chip1);
        row.addView(overlay, chip2);
        root.addView(row, rowLp);

        Button importBtn = chipButton("导入识别模型");
        LinearLayout.LayoutParams impLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46));
        impLp.topMargin = dp(10);
        importBtn.setOnClickListener(v -> importModel());
        root.addView(importBtn, impLp);

        // 提示与页脚
        hintView = new TextView(this);
        hintView.setTextColor(SUB);
        hintView.setTextSize(12);
        hintView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(18);
        root.addView(hintView, hlp);

        TextView footer = new TextView(this);
        footer.setText("v1.0.0 · 需要 Root（KernelSU / Magisk）\n由 MiniMax Speech 提供语音克隆与合成");
        footer.setTextColor(FAINT);
        footer.setTextSize(11);
        footer.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        flp.topMargin = dp(14);
        root.addView(footer, flp);

        setContentView(sv);
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(18), dp(16), dp(18), dp(16));
        c.setBackground(rounded(CARD, 20));
        return c;
    }

    private TextView sectionTitle(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(TEXT);
        t.setTextSize(15);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        return t;
    }

    private void addToRoot(LinearLayout root, View v) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        root.addView(v, lp);
    }

    private EditText field(LinearLayout parent, String label, String def, boolean secret) {
        TextView l = new TextView(this);
        l.setText(label);
        l.setTextColor(SUB);
        l.setTextSize(12);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        llp.topMargin = dp(12);
        parent.addView(l, llp);

        EditText et = new EditText(this);
        et.setHint(label);
        et.setText(def);
        et.setSingleLine(true);
        et.setTextColor(TEXT);
        et.setHintTextColor(FAINT);
        et.setTextSize(15);
        et.setPadding(dp(14), dp(11), dp(14), dp(11));
        et.setBackground(rounded(FIELD, 13));
        et.setInputType(secret
                ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                : InputType.TYPE_CLASS_TEXT);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        elp.topMargin = dp(6);
        parent.addView(et, elp);
        return et;
    }

    private Button primaryButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(17);
        b.setTextColor(TEXT);
        b.setTypeface(null, android.graphics.Typeface.BOLD);
        GradientDrawable g = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{ACCENT_A, ACCENT_B});
        g.setCornerRadius(dp(17));
        b.setBackground(g);
        b.setStateListAnimator(null);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56));
        lp.topMargin = dp(18);
        b.setLayoutParams(lp);
        return b;
    }

    private Button secondaryButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(SUB);
        b.setBackground(rounded(FIELD, 15));
        b.setStateListAnimator(null);
        return b;
    }

    private Button chipButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTextColor(SUB);
        b.setBackground(rounded(FIELD, 13));
        b.setStateListAnimator(null);
        return b;
    }

    private void showHint(String s) {
        Log.i("XMVoice", s);
        if (hintView != null) hintView.setText(s);
    }

    private void updateStatus() {
        boolean running = VoiceService.RUNNING;
        if (statusDot != null) {
            statusDot.setTextColor(running ? OK : OFF);
            statusText.setText(running ? "服务运行中" : "服务未启动");
        }
        String t = etTarget != null ? etTarget.getText().toString().trim() : "";
        if (statusTarget != null) {
            statusTarget.setText("目标应用：" + (t.isEmpty() ? "-" : t));
        }
        refreshModelStatus(false);
    }

    private File modelDir() {
        File d = new File(getFilesDir(), "sensevoice");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private boolean modelReady() {
        File d = modelDir();
        return new File(d, "model.int8.onnx").length() > 10_000_000
                && new File(d, "tokens.txt").length() > 10_000;
    }

    private void refreshModelStatus(boolean reloadService) {
        if (modelStatus == null) return;
        File d = modelDir();
        long m = new File(d, "model.int8.onnx").length();
        boolean ok = m > 10_000_000 && new File(d, "tokens.txt").length() > 10_000;
        if (ok) {
            modelStatus.setText("识别模型：已就绪 · " + (m >> 20) + " MB");
            modelStatus.setTextColor(OK);
        } else {
            modelStatus.setText(m > 0 ? "识别模型：不完整" : "识别模型：未导入");
            modelStatus.setTextColor(OFF);
        }
        if (reloadService && ok && VoiceService.RUNNING) {
            startForegroundService(new Intent(this, VoiceService.class).setAction("START"));
            showHint("模型已导入，服务正在重新加载识别器");
        }
    }

    private void importModel() {
        if (modelReady()) {
            showHint("识别模型已存在，如需更新请重新选择");
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, REQ_MODEL);
        showHint("请选择 model.int8.onnx 文件");
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        if (req == REQ_MODEL) {
            copyIntoModelDir(data.getData(), "model.int8.onnx", this::pickTokensFile);
        } else if (req == REQ_TOKENS) {
            copyIntoModelDir(data.getData(), "tokens.txt", () -> refreshModelStatus(true));
        }
    }

    private void pickTokensFile() {
        showHint("请选择 tokens.txt 文件");
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, REQ_TOKENS);
    }

    private void copyIntoModelDir(Uri uri, String name, Runnable done) {
        final File dst = new File(modelDir(), name);
        showHint("正在导入 " + name + " …");
        new Thread(() -> {
            try (java.io.InputStream in = getContentResolver().openInputStream(uri);
                 java.io.FileOutputStream fos = new java.io.FileOutputStream(dst)) {
                if (in == null) throw new java.io.IOException("无法读取文件");
                byte[] buf = new byte[1 << 16];
                long total = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    total += n;
                }
                final long t = total;
                runOnUiThread(() -> {
                    showHint(name + " 导入完成 · " + (t >> 20) + " MB");
                    done.run();
                });
            } catch (Throwable e) {
                runOnUiThread(() -> showHint("导入失败：" + e));
            }
        }, "xm-model-import").start();
    }

    private void loadPrefs() {
        SharedPreferences sp = getSharedPreferences("xm", MODE_PRIVATE);
        etKey.setText(sp.getString("key", ""));
        etVoice.setText(sp.getString("voice", "xm_voice_01"));
        etTarget.setText(sp.getString("target", ""));
        etPort.setText(String.valueOf(sp.getInt("port", 39321)));
        updateStatus();
    }

    private void savePrefs() {
        int port;
        try {
            port = Integer.parseInt(etPort.getText().toString().trim());
        } catch (Exception e) {
            port = 39321;
        }
        getSharedPreferences("xm", MODE_PRIVATE).edit()
                .putString("key", etKey.getText().toString().trim())
                .putString("voice", etVoice.getText().toString().trim())
                .putString("target", etTarget.getText().toString().trim())
                .putInt("port", port)
                .apply();
        showHint("配置已保存");
        Toast.makeText(this, "配置已保存", Toast.LENGTH_SHORT).show();
        updateStatus();
    }

    private void startSvc() {
        savePrefs();
        if (etTarget.getText().toString().trim().isEmpty()) {
            showHint("请先填写目标应用包名");
            Toast.makeText(this, "请先填写目标应用包名", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            showHint("缺少悬浮窗权限，请先授予");
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
            return;
        }
        Intent i = new Intent(this, VoiceService.class).setAction("START");
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
        showHint("已启动 · 切到目标 App，按住悬浮按钮说话");
        updateStatus();
    }

    private void stopSvc() {
        startService(new Intent(this, VoiceService.class).setAction("STOP"));
        showHint("已请求停止");
        updateStatus();
    }
}
