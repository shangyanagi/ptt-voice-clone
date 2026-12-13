package com.xm.voicechanger;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class Tts {
    private Tts() {
    }

    /** MiniMax T2A，返回 24k mono PCM16 */
    public static byte[] synth(String key, String voice, String text) throws Exception {
        URL url = new URL("https://api.minimax.cn/v1/t2a_v2");
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        c.setDoOutput(true);
        c.setRequestProperty("Authorization", "Bearer " + key);
        c.setRequestProperty("Content-Type", "application/json");

        JSONObject body = new JSONObject();
        body.put("model", "speech-2.8-hd");
        body.put("text", text);
        body.put("stream", false);
        body.put("output_format", "hex");
        JSONObject vs = new JSONObject();
        vs.put("voice_id", voice);
        vs.put("speed", 1.0);
        vs.put("vol", 1);
        vs.put("pitch", 0);
        body.put("voice_setting", vs);
        JSONObject as = new JSONObject();
        as.put("sample_rate", 24000);
        as.put("format", "pcm");
        as.put("channel", 1);
        body.put("audio_setting", as);
        byte[] payload = body.toString().getBytes("UTF-8");
        OutputStream os = c.getOutputStream();
        os.write(payload);
        os.flush();

        int code = c.getResponseCode();
        if (code != 200) throw new RuntimeException("MiniMax HTTP " + code);
        BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line);
        JSONObject r = new JSONObject(sb.toString());
        JSONObject brp = r.optJSONObject("base_resp");
        int sc = brp != null ? brp.optInt("status_code", -1) : -1;
        if (sc != 0) {
            throw new RuntimeException("MiniMax " + sc + " "
                    + (brp != null ? brp.optString("status_msg") : ""));
        }
        JSONObject data = r.optJSONObject("data");
        String hex = data != null ? data.optString("audio", "") : "";
        if (hex.isEmpty()) throw new RuntimeException("MiniMax empty audio");
        int n = hex.length() / 2;
        byte[] bytes = new byte[n];
        for (int i = 0; i < n; i++) {
            bytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }

    /** 输出增益：MiniMax 是 0dBFS 满刻度，系统 Dolby 音效会再加电平导致削波，
     *  这里预留约 -10dB 余量，避免削波产生"电音" */
    private static final float GAIN = 0.30f;

    /** 2x 上采样低通 FIR（63 抽头 Blackman 窗 sinc，截止 ~10.8k） */
    private static final int TAPS = 63;
    private static final int CENTER = TAPS / 2;
    private static final float[] KERNEL = buildKernel();

    private static float[] buildKernel() {
        double fc = 10800.0 / 48000.0; // 相对 48k 采样率的归一化截止
        double[] h = new double[TAPS];
        double sum = 0;
        for (int i = 0; i < TAPS; i++) {
            int k = i - CENTER;
            double sinc = k == 0 ? 1.0 : Math.sin(2 * Math.PI * fc * k) / (2 * Math.PI * fc * k);
            double w = 0.42 + 0.5 * Math.cos(Math.PI * k / CENTER)
                    + 0.08 * Math.cos(2 * Math.PI * k / CENTER);
            h[i] = sinc * w;
            sum += h[i];
        }
        // 归一化到 DC 增益 1（零插值后各奇偶抽头子组和 ≈ 1）
        float[] f = new float[TAPS];
        for (int i = 0; i < TAPS; i++) f[i] = (float) (h[i] * 2.0 / sum);
        return f;
    }

    /** 24k mono PCM16 -> 48k stereo PCM16（零插值 + FIR 抗镜像 + 增益） */
    public static byte[] toStereo48(byte[] mono) {
        int n = mono.length / 2;
        ByteBuffer in = ByteBuffer.wrap(mono).order(ByteOrder.LITTLE_ENDIAN);
        float[] x = new float[n];
        for (int i = 0; i < n; i++) x[i] = in.getShort() / 32768f;
        int total = n * 2; // 48k 帧数
        ByteBuffer out = ByteBuffer.allocate(total * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int k = 0; k < total; k++) {
            // 对应输入下标 j 满足 k-2j+CENTER ∈ [0,TAPS)
            int lo = (k + CENTER - (TAPS - 1) + 1) >> 1;
            int hi = (k + CENTER) >> 1;
            if (lo < 0) lo = 0;
            if (hi >= n) hi = n - 1;
            float acc = 0;
            for (int j = lo; j <= hi; j++) {
                int tap = k - 2 * j + CENTER;
                if (tap >= 0 && tap < TAPS) acc += x[j] * KERNEL[tap];
            }
            int v = Math.round(acc * GAIN * 32767f);
            if (v > 32767) v = 32767;
            if (v < -32768) v = -32768;
            out.putShort((short) v);
            out.putShort((short) v);
        }
        return out.array();
    }
}
