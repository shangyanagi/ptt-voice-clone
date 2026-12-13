package com.xm.voicechanger;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig;
import com.k2fsa.sherpa.onnx.OfflineStream;

import java.io.File;

public class Asr {
    private OfflineRecognizer recognizer;

    public Asr(File dir) {
        File model = new File(dir, "model.int8.onnx");
        File tokens = new File(dir, "tokens.txt");
        if (!model.exists() || !tokens.exists()) {
            throw new IllegalStateException("SenseVoice 模型缺失: " + dir);
        }
        FeatureConfig feat = new FeatureConfig(16000, 80, 0f);
        OfflineSenseVoiceModelConfig sv = new OfflineSenseVoiceModelConfig(
                model.getAbsolutePath(), "auto", true);
        OfflineModelConfig mc = new OfflineModelConfig();
        mc.setSenseVoice(sv);
        mc.setTokens(tokens.getAbsolutePath());
        mc.setNumThreads(2);
        mc.setDebug(false);
        mc.setProvider("cpu");
        mc.setModelType("sense_voice");
        OfflineRecognizerConfig cfg = new OfflineRecognizerConfig();
        cfg.setFeatConfig(feat);
        cfg.setModelConfig(mc);
        cfg.setDecodingMethod("greedy_search");
        recognizer = new OfflineRecognizer(null, cfg);
    }

    public synchronized String recognize(short[] samples, int sampleRate) {
        if (recognizer == null) return "";
        OfflineStream stream = recognizer.createStream();
        try {
            float[] f = new float[samples.length];
            for (int i = 0; i < samples.length; i++) f[i] = samples[i] / 32768f;
            stream.acceptWaveform(f, sampleRate);
            recognizer.decode(stream);
            String t = recognizer.getResult(stream).getText();
            return t == null ? "" : t.trim();
        } finally {
            stream.release();
        }
    }

    public synchronized void release() {
        if (recognizer != null) {
            try { recognizer.release(); } catch (Throwable ignored) {}
            recognizer = null;
        }
    }
}
