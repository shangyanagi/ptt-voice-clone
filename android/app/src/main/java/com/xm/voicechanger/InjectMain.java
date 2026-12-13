package com.xm.voicechanger;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Looper;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;

public class InjectMain {
    public static void main(String[] args) {
        try {
            Class<?> vmr = Class.forName("dalvik.system.VMRuntime");
            Object rt = vmr.getMethod("getRuntime").invoke(null);
            vmr.getMethod("setHiddenApiExemptions", String[].class)
                    .invoke(rt, (Object) new String[]{"L"});
        } catch (Throwable ignored) {
        }

        if (args.length < 3) {
            System.out.println("usage: port token targetUid [sampleRate]");
            return;
        }
        final int port = Integer.parseInt(args[0]);
        final String token = args[1];
        final int uid = Integer.parseInt(args[2]);
        final int sr = args.length > 3 ? Integer.parseInt(args[3]) : 48000;

        Looper.prepareMainLooper();
        System.out.println("XMInject start uid=" + android.os.Process.myUid()
                + " pid=" + android.os.Process.myPid()
                + " port=" + port + " targetUid=" + uid + " sr=" + sr);

        AudioManager am = null;
        Object policy = null;
        AudioTrack track = null;
        ServerSocket ss = null;
        java.net.Socket client = null;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("systemMain").invoke(null);
            Context sys = (Context) at.getMethod("getSystemContext").invoke(thread);
            Context ctx;
            try {
                ctx = sys.createPackageContext("com.android.shell",
                        Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
            } catch (Throwable t) {
                System.out.println("shell package context failed: " + t + " (fallback system)");
                ctx = sys;
            }
            am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            System.out.println("MODIFY_AUDIO_ROUTING granted="
                    + ctx.checkSelfPermission("android.permission.MODIFY_AUDIO_ROUTING"));

            Class<?> ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule");
            Class<?> ruleB = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
            Class<?> mixCls = Class.forName("android.media.audiopolicy.AudioMix");
            Class<?> mixB = Class.forName("android.media.audiopolicy.AudioMix$Builder");
            Class<?> polCls = Class.forName("android.media.audiopolicy.AudioPolicy");
            Class<?> polB = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
            Class<?> I = int.class;

            Object rb = ruleB.getConstructor().newInstance();
            boolean roleOk = false;
            try {
                ruleB.getMethod("setTargetMixRole", I)
                        .invoke(rb, ruleCls.getField("MIX_ROLE_INJECTOR").getInt(null));
                roleOk = true;
            } catch (Throwable t) {
                System.out.println("MIX_ROLE_INJECTOR unavailable: " + t);
            }
            if (!roleOk) {
                ruleB.getMethod("setTargetMixType", I)
                        .invoke(rb, mixCls.getField("MIX_TYPE_RECORDERS").getInt(null));
            }
            int ruleUid = ruleCls.getField("RULE_MATCH_UID").getInt(null);
            ruleB.getMethod("addMixRule", I, Object.class)
                    .invoke(rb, ruleUid, Integer.valueOf(uid));
            Object rule = ruleB.getMethod("build").invoke(rb);

            AudioFormat fmt = new AudioFormat.Builder()
                    .setSampleRate(sr)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build();
            Object mb = mixB.getConstructor(ruleCls).newInstance(rule);
            mixB.getMethod("setRouteFlags", I)
                    .invoke(mb, mixCls.getField("ROUTE_FLAG_LOOP_BACK").getInt(null));
            mixB.getMethod("setFormat", AudioFormat.class).invoke(mb, fmt);
            Object mix = mixB.getMethod("build").invoke(mb);

            Object pb = polB.getConstructor(Context.class).newInstance(ctx);
            polB.getMethod("addMix", mixCls).invoke(pb, mix);
            policy = polB.getMethod("build").invoke(pb);

            int rc = (Integer) AudioManager.class
                    .getMethod("registerAudioPolicy", polCls)
                    .invoke(am, policy);
            System.out.println("registerAudioPolicy rc=" + rc);
            if (rc != 0) throw new RuntimeException("registerAudioPolicy rc=" + rc);

            String terr = "";
            try {
                track = srcTrack(policy, mix);
            } catch (Throwable t) {
                terr += "src=" + t + "; ";
            }
            if (track == null || track.getState() != AudioTrack.STATE_INITIALIZED) {
                if (track != null) {
                    try { track.release(); } catch (Throwable ignored) {}
                    track = null;
                }
                System.out.println("src track failed (" + terr + "), trying manual");
                try {
                    track = manualTrack(mix, ctx, true);
                } catch (Throwable t) {
                    terr += "manualLL=" + t + "; ";
                }
                if (track == null || track.getState() != AudioTrack.STATE_INITIALIZED) {
                    if (track != null) {
                        try { track.release(); } catch (Throwable ignored) {}
                        track = null;
                    }
                    try {
                        track = manualTrack(mix, ctx, false);
                    } catch (Throwable t) {
                        terr += "manualNO=" + t + "; ";
                    }
                }
            }
            System.out.println("track=" + (track == null ? "null" : track.getState()) + " " + terr);
            if (track == null || track.getState() != AudioTrack.STATE_INITIALIZED) {
                throw new RuntimeException("audio track init failed: " + terr);
            }
            track.play();

            final AudioTrack fTrack = track;
            final java.util.concurrent.LinkedBlockingQueue<byte[]> pcmQ =
                    new java.util.concurrent.LinkedBlockingQueue<>(64);
            final java.util.concurrent.atomic.AtomicBoolean stop =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            final java.util.concurrent.atomic.AtomicBoolean recOn =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            final java.util.concurrent.atomic.AtomicReference<java.io.ByteArrayOutputStream> recBufRef =
                    new java.util.concurrent.atomic.AtomicReference<>();
            final java.util.concurrent.atomic.AtomicReference<Thread> recThreadRef =
                    new java.util.concurrent.atomic.AtomicReference<>();
            final java.util.concurrent.atomic.AtomicReference<AudioRecord> recRef =
                    new java.util.concurrent.atomic.AtomicReference<>();
            Thread writer = new Thread(() -> {
                byte[] silence = new byte[3840];
                while (!stop.get()) {
                    byte[] d;
                    try {
                        d = pcmQ.poll(20, java.util.concurrent.TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        break;
                    }
                    if (d == null) d = silence;
                    int off = 0;
                    while (off < d.length) {
                        int w = fTrack.write(d, off, d.length - off);
                        if (w <= 0) break;
                        off += w;
                    }
                }
            }, "xm-inject-writer");
            writer.setDaemon(true);
            writer.start();
            System.out.println("writer started (silence keepalive)");

            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new java.net.InetSocketAddress(
                    InetAddress.getByName("127.0.0.1"), port), 1);
            ss.setSoTimeout(60000);
            System.out.println("waiting client on 127.0.0.1:" + port);
            client = ss.accept();
            final InputStream in = client.getInputStream();

            StringBuilder tb = new StringBuilder();
            int c;
            while ((c = in.read()) != -1 && c != '\n' && tb.length() < 64) {
                tb.append((char) c);
            }
            if (!token.equals(tb.toString())) {
                System.out.println("bad token");
                stop.set(true);
                return;
            }
            System.out.println("client connected, injecting PCM (silence on idle)");

            final OutputStream toApp = client.getOutputStream();
            Thread reader = new Thread(() -> {
                try {
                    java.io.ByteArrayOutputStream lb = new java.io.ByteArrayOutputStream();
                    while (true) {
                        int ch = in.read();
                        if (ch == -1) break;
                        if (ch != '\n') {
                            if (lb.size() < 64) lb.write(ch);
                            continue;
                        }
                        String cmd = lb.toString("UTF-8");
                        lb.reset();
                        if (cmd.startsWith("P ")) {
                            int len;
                            try {
                                len = Integer.parseInt(cmd.substring(2).trim());
                            } catch (Throwable bad) {
                                continue;
                            }
                            byte[] buf = new byte[len];
                            int off = 0;
                            while (off < len) {
                                int r = in.read(buf, off, len - off);
                                if (r < 0) break;
                                off += r;
                            }
                            if (off > 0) pcmQ.offer(java.util.Arrays.copyOf(buf, off), 200,
                                    java.util.concurrent.TimeUnit.MILLISECONDS);
                        } else if (cmd.equals("B")) {
                            startRec(recOn, recBufRef, recThreadRef, recRef);
                        } else if (cmd.equals("E")) {
                            stopRecAndReply(recOn, recBufRef, recThreadRef, recRef, toApp);
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    stop.set(true);
                    recOn.set(false);
                }
            }, "xm-inject-reader");
            reader.setDaemon(true);
            reader.start();
            writer.join();
            System.out.println("client EOF");
        } catch (Throwable t) {
            t.printStackTrace(System.out);
        } finally {
            try {
                if (track != null) {
                    track.stop();
                    track.release();
                }
            } catch (Throwable ignored) {
            }
            try {
                if (am != null && policy != null) {
                    Class<?> polCls = Class.forName("android.media.audiopolicy.AudioPolicy");
                    AudioManager.class.getMethod("unregisterAudioPolicy", polCls)
                            .invoke(am, policy);
                }
            } catch (Throwable t) {
                System.out.println("unregister failed: " + t);
            }
            try { if (client != null) client.close(); } catch (Throwable ignored) {}
            try { if (ss != null) ss.close(); } catch (Throwable ignored) {}
            System.out.println("XMInject exit");
            System.exit(0);
        }
    }

    /** 在 root 注入器进程里录麦克风（App 进程不再碰麦克风，避免污染 HAL 状态） */
    private static void startRec(
            java.util.concurrent.atomic.AtomicBoolean recOn,
            java.util.concurrent.atomic.AtomicReference<java.io.ByteArrayOutputStream> bufRef,
            java.util.concurrent.atomic.AtomicReference<Thread> thRef,
            java.util.concurrent.atomic.AtomicReference<AudioRecord> recRef) {
        try {
            if (recOn.get()) return;
            final AudioRecord r = new AudioRecord(MediaRecorder.AudioSource.MIC, 16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, 32000);
            if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                System.out.println("helper rec init failed");
                try { r.release(); } catch (Throwable ignored) {}
                return;
            }
            final java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            bufRef.set(buf);
            recRef.set(r);
            r.startRecording();
            recOn.set(true);
            Thread t = new Thread(() -> {
                byte[] b = new byte[3200];
                while (recOn.get()) {
                    int n = r.read(b, 0, b.length);
                    if (n > 0) buf.write(b, 0, n);
                }
                try { r.stop(); } catch (Throwable ignored) {}
                try { r.release(); } catch (Throwable ignored) {}
            }, "xm-helper-rec");
            thRef.set(t);
            t.start();
            System.out.println("helper rec started");
        } catch (Throwable t) {
            System.out.println("helper rec fail: " + t);
        }
    }

    private static void stopRecAndReply(
            java.util.concurrent.atomic.AtomicBoolean recOn,
            java.util.concurrent.atomic.AtomicReference<java.io.ByteArrayOutputStream> bufRef,
            java.util.concurrent.atomic.AtomicReference<Thread> thRef,
            java.util.concurrent.atomic.AtomicReference<AudioRecord> recRef,
            OutputStream toApp) {
        recOn.set(false);
        Thread t = thRef.get();
        try {
            if (t != null) t.join(2000);
        } catch (InterruptedException ignored) {
        }
        byte[] pcm = new byte[0];
        java.io.ByteArrayOutputStream buf = bufRef.get();
        if (buf != null) pcm = buf.toByteArray();
        try {
            synchronized (toApp) {
                toApp.write(("A " + pcm.length + "\n").getBytes("UTF-8"));
                toApp.write(pcm);
                toApp.flush();
            }
            System.out.println("helper rec reply " + pcm.length + " bytes");
        } catch (Throwable e) {
            System.out.println("helper rec reply fail: " + e);
        }
        recRef.set(null);
    }

    private static AudioTrack srcTrack(Object policy, Object mix) throws Exception {
        Class<?> polCls = Class.forName("android.media.audiopolicy.AudioPolicy");
        Class<?> mixCls = Class.forName("android.media.audiopolicy.AudioMix");
        return (AudioTrack) polCls.getMethod("createAudioTrackSource", mixCls)
                .invoke(policy, mix);
    }

    /** 按 MicMask 的 manual 方案：USAGE_VIRTUAL_SOURCE + addr=<mix registration> */
    private static AudioTrack manualTrack(Object mix, Context ctx, boolean lowLatency) throws Exception {
        Class<?> mixCls = Class.forName("android.media.audiopolicy.AudioMix");
        String reg = (String) mixCls.getMethod("getRegistration").invoke(mix);
        if (reg == null || reg.isEmpty()) throw new IllegalStateException("no registration");
        AudioFormat mf = (AudioFormat) mixCls.getMethod("getFormat").invoke(mix);
        int ch = mf.getChannelCount() == 1
                ? AudioFormat.CHANNEL_OUT_MONO
                : AudioFormat.CHANNEL_OUT_STEREO;
        AudioFormat tf = new AudioFormat.Builder()
                .setSampleRate(mf.getSampleRate())
                .setChannelMask(ch)
                .setEncoding(mf.getEncoding())
                .build();
        int usage = 15;
        boolean usageField = false;
        try {
            usage = AudioAttributes.class.getField("USAGE_VIRTUAL_SOURCE").getInt(null);
            usageField = true;
        } catch (Throwable ignored) {
        }
        AudioAttributes.Builder ab = new AudioAttributes.Builder().setUsage(usage);
        String tag = reg.startsWith("addr=") ? reg : "addr=" + reg;
        AudioAttributes.Builder.class.getMethod("addTag", String.class).invoke(ab, tag);

        int minBuf = AudioTrack.getMinBufferSize(tf.getSampleRate(), ch, tf.getEncoding());
        int bps = tf.getEncoding() == AudioFormat.ENCODING_PCM_FLOAT ? 4 : 2;
        int chans = ch == AudioFormat.CHANNEL_OUT_MONO ? 1 : 2;
        int buf = Math.max(minBuf, tf.getSampleRate() / 100 * chans * bps * 2);
        System.out.println("manual reg=" + reg + " fmt=" + tf.getSampleRate() + "/"
                + chans + "/" + tf.getEncoding() + " usage=" + usage
                + " field=" + usageField + " tag=" + tag + " buf=" + buf);

        for (int attempt = 0; attempt < 2; attempt++) {
            AudioTrack.Builder b = new AudioTrack.Builder()
                    .setAudioAttributes(ab.build())
                    .setAudioFormat(tf)
                    .setBufferSizeInBytes(buf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(lowLatency
                            ? AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
                            : AudioTrack.PERFORMANCE_MODE_NONE);
            if (attempt == 0) {
                try {
                    AudioTrack.Builder.class.getMethod("setContext", Context.class).invoke(b, ctx);
                } catch (Throwable t) {
                    System.out.println("manual setContext failed: " + t);
                }
            }
            AudioTrack t = null;
            try {
                t = b.build();
                System.out.println("manual attempt " + attempt + " state=" + t.getState());
            } catch (Throwable x) {
                System.out.println("manual attempt " + attempt + " build failed: " + x);
                x.printStackTrace(System.out);
            }
            if (t != null && t.getState() == AudioTrack.STATE_INITIALIZED) return t;
            if (t != null) {
                try { t.release(); } catch (Throwable ignored) {}
            }
        }
        throw new IllegalStateException("manual track failed");
    }
}
