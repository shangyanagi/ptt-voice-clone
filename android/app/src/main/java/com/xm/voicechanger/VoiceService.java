package com.xm.voicechanger;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

public class VoiceService extends Service {
    private static final String TAG = "XMVoiceSvc";
    private static final String CHANNEL = "xm_voice";
    private static final int NOTIF_ID = 1001;
    private static final String ACT_START = "START";
    private static final String ACT_STOP = "STOP";

    public static volatile boolean RUNNING = false;

    private Process helper;
    private volatile Socket socket;
    private volatile OutputStream out;
    private View overlay;
    private WindowManager wm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private String apiKey = "";
    private String voiceId = "";
    private String targetPkg = "";
    private int port = 39321;

    private Asr asr;
    private volatile boolean asrLoading = false;
    private final AtomicBoolean recRun = new AtomicBoolean(false);

    @Override
    public void onCreate() {
        super.onCreate();
        RUNNING = true;
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACT_START;
        if (ACT_STOP.equals(action)) {
            cleanup();
            stopSelf();
            return START_NOT_STICKY;
        }
        startForegroundCompat();
        loadPrefs();
        ensureOverlay();
        startInjection();
        startAsr();
        return START_NOT_STICKY;
    }

    private void loadPrefs() {
        SharedPreferences sp = getSharedPreferences("xm", MODE_PRIVATE);
        apiKey = sp.getString("key", "");
        voiceId = sp.getString("voice", "xm_voice_01");
        targetPkg = sp.getString("target", "");
        port = sp.getInt("port", 39321);
    }

    private void startForegroundCompat() {
        Notification n = buildNotification("变声器运行中", "按住悬浮按钮说话");
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                startForeground(NOTIF_ID, n,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                return;
            } catch (Throwable t) {
                Log.w(TAG, "startForeground with type failed: " + t);
            }
        }
        startForeground(NOTIF_ID, n);
    }

    private Notification buildNotification(String title, String text) {
        Intent stop = new Intent(this, VoiceService.class).setAction(ACT_STOP);
        PendingIntent pi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel, "停止", pi).build());
        return b.build();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(
                CHANNEL, "变声器", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private void notifyStatus(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID, buildNotification("变声器运行中", text));
        } catch (Throwable ignored) {
        }
        Log.i(TAG, text);
    }

    private void startAsr() {
        if (asr != null || asrLoading) return;
        asrLoading = true;
        new Thread(() -> {
            try {
                asr = new Asr(new File(getFilesDir(), "sensevoice"));
                notifyStatus("SenseVoice 就绪");
            } catch (Throwable t) {
                notifyStatus("SenseVoice 加载失败: " + t);
            } finally {
                asrLoading = false;
            }
        }, "xm-asr-load").start();
    }

    private void ensureOverlay() {
        if (overlay != null) return;
        if (!Settings.canDrawOverlays(this)) {
            notifyStatus("缺少悬浮窗权限，请在设置中授予");
            return;
        }
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        TextView v = new TextView(this);
        v.setText("按住\n说话");
        v.setTextColor(Color.WHITE);
        v.setTextSize(15);
        v.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xCC6C4CE0);
        bg.setCornerRadius(200);
        v.setBackground(bg);
        v.setPadding(28, 28, 28, 28);
        v.setOnTouchListener((view, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    beginPtt(v);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    endPtt(v);
                    return true;
                default:
                    return true;
            }
        });
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = 60;
        lp.y = 520;
        try {
            wm.addView(v, lp);
            overlay = v;
        } catch (Throwable t) {
            notifyStatus("悬浮窗创建失败: " + t);
        }
    }

    private void beginPtt(TextView v) {
        if (asr == null) {
            v.setText(asrLoading ? "ASR加载中…" : "ASR不可用");
            return;
        }
        if (!recRun.compareAndSet(false, true)) return;
        final OutputStream o = out;
        if (o == null) {
            recRun.set(false);
            v.setText("注入未连接");
            return;
        }
        v.setText("正在听…");
        new Thread(() -> {
            try {
                synchronized (o) {
                    o.write("B\n".getBytes("UTF-8"));
                    o.flush();
                }
            } catch (Throwable t) {
                recRun.set(false);
                setOverlayText("录音失败");
                Log.w(TAG, "start ptt: " + t);
            }
        }, "xm-ptt-start").start();
    }

    /** 通知注入器停止录音并取回 PCM（16k mono） */
    private byte[] requestRecording() throws Exception {
        Socket s = socket;
        OutputStream o = out;
        if (s == null || o == null) throw new IllegalStateException("注入未连接");
        synchronized (o) {
            o.write("E\n".getBytes("UTF-8"));
            o.flush();
        }
        java.io.InputStream in = s.getInputStream();
        s.setSoTimeout(10000);
        try {
            StringBuilder sb = new StringBuilder();
            while (true) {
                int c = in.read();
                if (c == -1) throw new java.io.EOFException();
                if (c == '\n') break;
                if (sb.length() < 32) sb.append((char) c);
            }
            String head = sb.toString();
            if (!head.startsWith("A ")) throw new java.io.IOException("协议错误: " + head);
            int len = Integer.parseInt(head.substring(2).trim());
            byte[] buf = new byte[len];
            int off = 0;
            while (off < len) {
                int n = in.read(buf, off, len - off);
                if (n < 0) throw new java.io.EOFException();
                off += n;
            }
            return buf;
        } finally {
            try { s.setSoTimeout(0); } catch (Throwable ignored) {}
        }
    }

    private void endPtt(TextView v) {
        if (!recRun.get()) return;
        v.setText("识别中…");
        new Thread(() -> {
            try {
                byte[] pcm = requestRecording();
                recRun.set(false);
                int n = pcm.length / 2;
                short[] samples = new short[n];
                ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples);
                if (samples.length < 4800) {
                    setOverlayText("太短");
                    return;
                }
                String text = asr.recognize(samples, 16000);
                if (text.isEmpty()) {
                    setOverlayText("没听清");
                    return;
                }
                notifyStatus("识别: " + text);
                setOverlayText("合成中…");
                synthAndSend(text);
            } catch (Throwable t) {
                recRun.set(false);
                notifyStatus("ASR 失败: " + t);
                setOverlayText("ASR失败");
            }
        }, "xm-asr").start();
    }

    private void setOverlayText(String s) {
        main.post(() -> {
            if (overlay instanceof TextView) ((TextView) overlay).setText(s);
        });
        if (overlay != null) {
            main.postDelayed(() -> {
                if (overlay instanceof TextView) ((TextView) overlay).setText("按住\n说话");
            }, 2500);
        }
    }

    private void synthAndSend(String text) {
        try {
            byte[] mono = Tts.synth(apiKey, voiceId, text);
            byte[] pcm = Tts.toStereo48(mono);
            OutputStream o = out;
            if (o == null) {
                notifyStatus("注入未连接，TTS 未发送");
                setOverlayText("注入未连接");
                return;
            }
            o.write(("P " + pcm.length + "\n").getBytes("UTF-8"));
            o.write(pcm);
            o.flush();
            notifyStatus("已送麦克风: " + text + String.format(Locale.US, " (%.1fs)",
                    mono.length / 2.0 / 24000.0));
        } catch (Throwable t) {
            notifyStatus("TTS 失败: " + t);
            setOverlayText("TTS 失败");
        }
    }

    private void startInjection() {
        if (socket != null && socket.isConnected()) return;
        if (targetPkg == null || targetPkg.trim().isEmpty()) {
            notifyStatus("请先在 App 中配置目标应用包名");
            return;
        }
        int uid;
        try {
            ApplicationInfo ai = getPackageManager().getApplicationInfo(targetPkg, 0);
            uid = ai.uid;
        } catch (PackageManager.NameNotFoundException e) {
            notifyStatus("目标包名不存在: " + targetPkg);
            return;
        }
        if (uid == android.os.Process.myUid()) {
            notifyStatus("目标不能是本应用");
            return;
        }
        final String token = randomHex();
        final String apk = getPackageCodePath();
        final String cmd = "app_process -Djava.class.path=" + apk
                + " /system/bin --nice-name=xm-inject "
                + "com.xm.voicechanger.InjectMain " + port + " " + token + " " + uid + " 48000";
        notifyStatus("目标: " + targetPkg + " uid=" + uid);
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", cmd);
            pb.redirectErrorStream(true);
            helper = pb.start();
        } catch (Throwable t) {
            notifyStatus("启动 su 失败: " + t);
            return;
        }
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(helper.getInputStream(), "UTF-8"))) {
                String line;
                while ((line = br.readLine()) != null) Log.i(TAG, "[helper] " + line);
            } catch (Throwable ignored) {
            }
        }, "xm-helper-reader");
        reader.setDaemon(true);
        reader.start();
        new Thread(() -> {
            for (int i = 0; i < 200; i++) {
                try {
                    Socket s = new Socket("127.0.0.1", port);
                    OutputStream o = s.getOutputStream();
                    o.write((token + "\n").getBytes("UTF-8"));
                    o.flush();
                    socket = s;
                    out = o;
                    notifyStatus("注入通道已连接");
                    return;
                } catch (Throwable e) {
                    try { Thread.sleep(300); } catch (InterruptedException ignored) {
                    }
                }
            }
            notifyStatus("连接注入服务失败");
        }, "xm-connect").start();
    }


    private static String randomHex() {
        byte[] b = new byte[16];
        new java.security.SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private void cleanup() {
        recRun.set(false);
        if (asr != null) {
            try { asr.release(); } catch (Throwable ignored) {}
            asr = null;
        }
        if (overlay != null && wm != null) {
            try { wm.removeView(overlay); } catch (Throwable ignored) {}
            overlay = null;
        }
        try { if (socket != null) socket.close(); } catch (Throwable ignored) {}
        socket = null;
        out = null;
        try { if (helper != null) helper.destroy(); } catch (Throwable ignored) {}
        helper = null;
        try { stopForeground(true); } catch (Throwable ignored) {}
    }

    @Override
    public void onDestroy() {
        RUNNING = false;
        cleanup();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
