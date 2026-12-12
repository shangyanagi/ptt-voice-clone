# Copyright (C) 2026 XM
# SPDX-License-Identifier: AGPL-3.0-or-later
# Commercial licensing: see COMMERCIAL.md

from __future__ import annotations

import argparse
import asyncio
import ctypes
import io
import os
import queue
import re
import sys
import threading
import time
from pathlib import Path

import numpy as np
import sounddevice as sd
import soundfile as sf
from scipy.signal import resample_poly

BASE = Path(
    os.environ.get("VOICE_DEMO_HOME") or Path(__file__).resolve().parent
).resolve()
ASR_MODEL = BASE / "models" / "sensevoice" / "model.int8.onnx"
ASR_TOKENS = BASE / "models" / "sensevoice" / "tokens.txt"
SAMPLE_DIR = BASE / "samples"
IN_SR = 48000
ASR_SR = 16000
OUT_SR = 48000
PTT_VK = 0x77
DEFAULT_VOICE = "zh-CN-YunxiNeural"

import aiohttp
from edge_tts.config import TTSConfig
from edge_tts.constants import SEC_MS_GEC_VERSION, WSS_HEADERS, WSS_URL
from edge_tts.drm import DRM
from edge_tts.network import SSL_CTX, ws_receive_timeout
from edge_tts.protocol import (
    connect_id,
    date_to_string,
    get_headers_and_data,
    mkssml,
    ssml_headers_plus_data,
)

import sherpa_onnx

from minimax_tts import (
    DEFAULT_MODEL,
    DEFAULT_VOICE_ID,
    MiniMaxClient,
    MiniMaxTTS,
    load_config as load_minimax_config,
    save_config as save_minimax_config,
)


def log(*a) -> None:
    msg = " ".join(str(x) for x in a)
    print(msg, flush=True)
    try:
        p = BASE / "samples" / "demo.log"
        p.parent.mkdir(parents=True, exist_ok=True)
        with open(p, "a", encoding="utf-8") as f:
            f.write(time.strftime("%H:%M:%S ") + msg + "\n")
    except Exception:
        pass


def pick_input_device() -> int | None:
    devs = sd.query_devices()
    best = None
    for i, d in enumerate(devs):
        if d["max_input_channels"] < 1:
            continue
        name = d["name"].lower()
        score = 0
        if "麦克风" in d["name"] or "microphone" in name or "mic" in name:
            score += 10
        if "realtek" in name:
            score += 3
        if "立体声混音" in d["name"] or "stereo mix" in name:
            score -= 20
        if best is None or score > best[0]:
            best = (score, i)
    return best[1] if best else None


def find_device(name_part: str, kind: str) -> int | None:
    sub = name_part.lower()
    best = None
    for i, d in enumerate(sd.query_devices()):
        if kind == "input" and d["max_input_channels"] < 1:
            continue
        if kind != "input" and d["max_output_channels"] < 2:
            continue
        if sub not in d["name"].lower():
            continue
        score = 0
        if int(d["default_samplerate"]) == 48000:
            score += 2
        if kind != "input" and d["max_output_channels"] == 2:
            score += 1
        if best is None or score > best[0]:
            best = (score, i)
    return best[1] if best else None


def pick_output_device() -> int | None:
    devs = sd.query_devices()
    best = None
    for i, d in enumerate(devs):
        if d["max_output_channels"] < 2:
            continue
        name = d["name"].lower()
        score = 0
        if "speakers" in name or "扬声器" in d["name"]:
            score += 10
        if "realtek" in name:
            score += 5
        if "cable" in name or "vb-audio" in name or "voicemeeter" in name:
            score += 20
            if "16ch" in name:
                score -= 10
            if int(d["default_samplerate"]) == 48000:
                score += 5
        if "hdmi" in name or "monitor" in name or "amd high definition" in name:
            score -= 10
        if best is None or score > best[0]:
            best = (score, i)
    return best[1] if best else None


class EdgeTTS:

    def __init__(self) -> None:
        self.session: aiohttp.ClientSession | None = None
        self.ws = None

    async def close(self) -> None:
        if self.ws is not None:
            await self.ws.close()
            self.ws = None
        if self.session is not None:
            await self.session.close()
            self.session = None

    async def _connect(self) -> None:
        await self.close()
        self.session = aiohttp.ClientSession(trust_env=False)
        url = (
            f"{WSS_URL}&ConnectionId={connect_id()}"
            f"&Sec-MS-GEC={DRM.generate_sec_ms_gec()}"
            f"&Sec-MS-GEC-Version={SEC_MS_GEC_VERSION}"
        )
        self.ws = await self.session.ws_connect(
            url,
            compress=15,
            headers=DRM.headers_with_muid(WSS_HEADERS),
            ssl=SSL_CTX,
            **ws_receive_timeout(30),
        )
        cfg = (
            f"X-Timestamp:{date_to_string()}\r\n"
            "Content-Type:application/json; charset=utf-8\r\n"
            "Path:speech.config\r\n\r\n"
            '{"context":{"synthesis":{"audio":{"metadataoptions":'
            '{"sentenceBoundaryEnabled":"true","wordBoundaryEnabled":"false"},'
            '"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}\r\n'
        )
        await self.ws.send_str(cfg)

    async def synth(
        self,
        text: str,
        voice: str = DEFAULT_VOICE,
        rate: str = "+0%",
        pitch: str = "+0Hz",
        volume: str = "+0%",
    ) -> tuple[bytes, float, float]:
        for attempt in range(2):
            try:
                if self.ws is None or self.ws.closed:
                    await self._connect()
                t0 = time.time()
                first: float | None = None
                buf = bytearray()
                tcfg = TTSConfig(voice, rate, volume, pitch, "SentenceBoundary")
                await self.ws.send_str(
                    ssml_headers_plus_data(
                        connect_id(), date_to_string(), mkssml(tcfg, text)
                    )
                )
                async for msg in self.ws:
                    if msg.type == aiohttp.WSMsgType.TEXT:
                        data = msg.data.encode("utf-8")
                        params, _ = get_headers_and_data(
                            data, data.find(b"\r\n\r\n")
                        )
                        if params.get(b"Path") == b"turn.end":
                            break
                    elif msg.type == aiohttp.WSMsgType.BINARY:
                        hl = int.from_bytes(msg.data[:2], "big")
                        params, payload = get_headers_and_data(msg.data, hl)
                        if params.get(b"Path") == b"audio":
                            if first is None:
                                first = time.time() - t0
                            buf.extend(payload)
                    elif msg.type in (
                        aiohttp.WSMsgType.CLOSED,
                        aiohttp.WSMsgType.CLOSE,
                        aiohttp.WSMsgType.ERROR,
                    ):
                        raise ConnectionError("edge ws closed")
                return bytes(buf), (first or 0.0), time.time() - t0
            except Exception as exc:
                log("  [tts] retry after:", type(exc).__name__, str(exc)[:80])
                self.ws = None
                await asyncio.sleep(0.1)
        raise RuntimeError("Edge TTS failed")


def load_asr():
    if not ASR_MODEL.exists():
        raise SystemExit(f"ASR model missing: {ASR_MODEL}")
    return sherpa_onnx.OfflineRecognizer.from_sense_voice(
        model=str(ASR_MODEL),
        tokens=str(ASR_TOKENS),
        num_threads=4,
        use_itn=True,
        language="zh",
        debug=False,
    )


def transcribe(rec, samples: np.ndarray) -> tuple[str, float]:
    t0 = time.time()
    stream = rec.create_stream()
    stream.accept_waveform(ASR_SR, samples.astype(np.float32))
    rec.decode_stream(stream)
    return stream.result.text.strip(), time.time() - t0


def to_16k(samples: np.ndarray, sr: int) -> np.ndarray:
    if sr == ASR_SR:
        return samples
    return resample_poly(samples, ASR_SR, sr).astype(np.float32)


def mp3_to_out(mp3: bytes) -> np.ndarray:
    data, sr = sf.read(io.BytesIO(mp3), dtype="float32")
    if data.ndim > 1:
        data = data.mean(axis=1)
    if sr != OUT_SR:
        data = resample_poly(data, OUT_SR, sr).astype(np.float32)
    return data


def play(samples: np.ndarray, device: int | None) -> None:
    if len(samples) == 0:
        return
    stereo = np.column_stack([samples, samples])
    sd.play(stereo, samplerate=OUT_SR, device=device)
    sd.wait()


def cue(device: int | None) -> None:
    if device is None:
        return
    t = np.linspace(0, 0.12, int(OUT_SR * 0.12), endpoint=False)
    tone = (0.2 * np.sin(2 * np.pi * 880 * t)).astype(np.float32)
    try:
        sd.play(np.column_stack([tone, tone]), samplerate=OUT_SR, device=device)
        sd.wait()
    except Exception as e:
        log("  cue failed:", type(e).__name__, str(e)[:80])


def voiced_seconds(samples: np.ndarray, sr: int = ASR_SR, thr: float = 0.01) -> float:
    hop = int(sr * 0.03)
    voiced = 0
    for i in range(0, max(1, len(samples) - hop + 1), hop):
        seg = samples[i:i + hop]
        if float(np.sqrt((seg.astype(np.float64) ** 2).mean())) > thr:
            voiced += hop
    return voiced / sr


def speed_boost_pct(text: str, speech_sec: float) -> int:
    n = len(re.findall(r"[\u4e00-\u9fff]", text))
    if n < 2 or speech_sec <= 0.3:
        return 0
    cps = n / speech_sec
    if cps >= 9.0:
        return 15
    if cps >= 7.5:
        return 10
    if cps >= 6.5:
        return 5
    return 0


def combined_rate(rate: str, boost: int) -> str:
    try:
        user = int(float(rate.strip().rstrip("%")))
    except Exception:
        user = 0
    return f"{user + boost:+d}%"


def normalize_loudness(x: np.ndarray, target_db: float = -20.0, peak: float = 0.95) -> np.ndarray:
    if len(x) == 0:
        return x
    rms = float(np.sqrt((x.astype(np.float64) ** 2).mean()))
    if rms < 1e-5:
        return x
    gain = 10 ** (target_db / 20.0) / rms
    p = float(np.abs(x).max()) * gain
    if p > peak:
        gain *= peak / p
    return (x * gain).astype(np.float32)


def _upsample2(x: np.ndarray, tail: np.float32 | None):
    if tail is not None:
        x = np.concatenate(([tail], x))
    out = np.empty(2 * len(x) - 1, dtype=np.float32)
    out[0::2] = x
    out[1::2] = 0.5 * (x[:-1] + x[1:])
    if tail is not None:
        out = out[1:]
    return out, np.float32(x[-1])


class PauseCut:

    def __init__(
        self,
        sr: int,
        max_pause: float = 0.35,
        lead_pause: float = 0.12,
        thr: float = 0.02,
        block: int = 32,
    ):
        self.max = int(sr * max_pause)
        self.max_lead = int(sr * lead_pause)
        self.thr = thr
        self.block = block
        self.run = 0
        self.started = False

    def _limit(self) -> int:
        return self.max if self.started else self.max_lead

    def _push(self, blk: np.ndarray, keep: list) -> None:
        if float(np.abs(blk).max()) < self.thr:
            self.run += len(blk)
            if self.run <= self._limit():
                keep.append(blk)
        else:
            self.started = True
            self.run = 0
            keep.append(blk)

    def process(self, x: np.ndarray) -> np.ndarray:
        b, n = self.block, (len(x) // self.block) * self.block
        keep = []
        for i in range(0, n, b):
            self._push(x[i:i + b], keep)
        rest = x[n:]
        if len(rest):
            self._push(rest, keep)
        return np.concatenate(keep) if keep else np.zeros(0, dtype=np.float32)


async def stream_speak(
    tts,
    text: str,
    voice: str,
    rate: str,
    device_out: int | None,
) -> tuple[np.ndarray, int, float, float]:
    dev_sr = 48000
    if device_out is not None:
        dev_sr = int(sd.query_devices(device_out)["default_samplerate"]) or 48000
    supported = (8000, 16000, 22050, 24000, 32000, 44100, 48000)
    if dev_sr not in supported:
        log(f"  [stream] 设备采样率 {dev_sr} 不受支持，改用 48000（交由系统混音重采样）")
        dev_sr = 48000
    if dev_sr == 24000:
        pcm_sr, up = 24000, 1
    elif dev_sr == 48000:
        pcm_sr, up = 24000, 2
    else:
        pcm_sr, up = dev_sr, 1
    try:
        out = sd.OutputStream(samplerate=dev_sr, channels=2, dtype="float32",
                              device=device_out, latency="low")
    except Exception:
        out = sd.OutputStream(samplerate=dev_sr, channels=2, dtype="float32",
                              device=device_out)
    out.start()
    t0 = time.time()
    first: float | None = None
    tail = None
    cut = PauseCut(dev_sr)
    played: list[np.ndarray] = []
    try:
        async for pcm in tts.stream(text, voice, rate, sample_rate=pcm_sr):
            if first is None:
                first = time.time() - t0
            x = np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768.0
            if up == 2:
                y, tail = _upsample2(x, tail)
            else:
                y = x
            y = cut.process(y)
            if len(y):
                out.write(np.column_stack([y, y]))
                played.append(y.copy())
        total = time.time() - t0
    finally:
        out.stop()
        out.close()
    audio = np.concatenate(played) if played else np.zeros(0, dtype=np.float32)
    return audio, dev_sr, first or 0.0, total


async def synth_to_file(
    tts: EdgeTTS,
    text: str,
    voice: str,
    path: Path,
    rate: str = "+0%",
    pitch: str = "+0Hz",
) -> tuple[np.ndarray, float, float]:
    mp3, first, total = await tts.synth(text, voice, rate, pitch)
    if not mp3:
        raise RuntimeError("no audio")
    path.parent.mkdir(parents=True, exist_ok=True)
    samples = mp3_to_out(mp3)
    if path.suffix.lower() == ".mp3":
        path.write_bytes(mp3)
    else:
        sf.write(str(path), samples, OUT_SR)
    return samples, first, total


async def preview(device: int | None) -> None:
    SAMPLE_DIR.mkdir(exist_ok=True)
    voices = [
        ("zh-CN-YunxiNeural", "云希(默认青年男声)"),
        ("zh-CN-YunyeNeural", "云野(年轻/偏冷)"),
        ("zh-CN-YunjianNeural", "云健(偏低沉解说)"),
        ("zh-CN-YunyangNeural", "云扬(新闻/成熟)"),
    ]
    text = "风挺大的，我一个人走走。"
    tts = EdgeTTS()
    try:
        for voice, label in voices:
            try:
                p = SAMPLE_DIR / f"preview_{voice}.mp3"
                samples, first, total = await synth_to_file(
                    tts, text, voice, p
                )
                log(f"{label:16s} {voice:24s} first={first:.2f}s total={total:.2f}s -> {p.name}")
                play(samples, device)
                await asyncio.sleep(0.2)
            except Exception as exc:
                log(f"{label} FAILED:", type(exc).__name__, str(exc)[:100])
    finally:
        await tts.close()


def selftest(device: int | None, play_audio: bool) -> None:
    log("loading ASR...")
    rec = load_asr()
    log("ASR ready")

    async def run() -> None:
        tts = EdgeTTS()
        try:
            text_in = "风挺大的，我一个人走走。"
            src = SAMPLE_DIR / "selftest_in.mp3"
            samples_in, first, total = await synth_to_file(
                tts, text_in, "zh-CN-YunjianNeural", src
            )
            log(f"[1] synth input  first={first:.2f}s total={total:.2f}s")
            heard, asr_dt = transcribe(
                rec, to_16k(samples_in, OUT_SR)
            )
            log(f"[2] ASR           {asr_dt*1000:.0f}ms  text={heard!r}")
            out = SAMPLE_DIR / "selftest_out.mp3"
            samples_out, first, total = await synth_to_file(
                tts, heard or text_in, DEFAULT_VOICE, out
            )
            log(f"[3] synth output  first={first:.2f}s total={total:.2f}s -> {out.name}")
            if play_audio:
                play(samples_out, device)
        finally:
            await tts.close()

    asyncio.run(run())


def resolve_minimax(args) -> tuple[str, str, dict]:
    cfg = load_minimax_config()
    api_key = (os.environ.get("MINIMAX_API_KEY") or cfg.get("api_key") or "").strip()
    voice_id = (args.voice_id or cfg.get("voice_id") or "").strip()
    return api_key, voice_id, cfg


def clone_voice(args, device: int | None) -> int:
    cfg = load_minimax_config()
    api_key = (os.environ.get("MINIMAX_API_KEY") or cfg.get("api_key") or "").strip()
    if not api_key:
        log("缺少 MiniMax API key：写入 voice_demo/minimax.json 的 api_key 字段，或设 MINIMAX_API_KEY")
        return 3
    use_prompt = bool(getattr(args, "clone_prompt", False))
    if args.voice_id:
        voice_id = args.voice_id
    elif use_prompt:
        voice_id = cfg.get("prompt_voice_id") or "xm_voice_02"
        if voice_id == cfg.get("voice_id"):
            voice_id = "xm_voice_02"
    else:
        voice_id = cfg.get("voice_id") or DEFAULT_VOICE_ID
    ref = Path(args.ref) if args.ref else BASE / "ref" / "ref_voice_full_24k.wav"
    if not ref.exists():
        log("参考音频不存在:", ref)
        return 2

    async def run() -> int:
        client = MiniMaxClient(api_key, cfg.get("model") or DEFAULT_MODEL)
        try:
            log(f"upload {ref.name} ({ref.stat().st_size / 1024:.0f} KB)...")
            file_id = await client.upload(ref)
            log(f"upload ok file_id={file_id}")
            clone_prompt = None
            if use_prompt:
                pref = (
                    Path(args.prompt_ref)
                    if getattr(args, "prompt_ref", None)
                    else BASE / "ref" / "ref_prompt_7s16.wav"
                )
                if not pref.exists():
                    log("prompt 参考音频不存在:", pref)
                    return 2
                prompt_text = (getattr(args, "prompt_text", None) or "").strip()
                if not prompt_text:
                    log("转写 prompt 参考...")
                    rec_asr = load_asr()
                    wav, sr0 = sf.read(str(pref), dtype="float32")
                    if wav.ndim > 1:
                        wav = wav.mean(axis=1)
                    prompt_text = transcribe(rec_asr, to_16k(wav, sr0))[0]
                    log(f"prompt_text={prompt_text!r}")
                prompt_file_id = await client.upload(pref, purpose="prompt_audio")
                log(f"prompt upload ok file_id={prompt_file_id}")
                clone_prompt = {
                    "prompt_audio": prompt_file_id,
                    "prompt_text": prompt_text,
                }
            log(f"clone voice_id={voice_id}" + (" (prompt)" if clone_prompt else "") + " ...")
            await client.clone(
                file_id, voice_id, "你好，我是你的新声音，很高兴认识你。",
                clone_prompt=clone_prompt,
            )
            new_cfg = {
                **cfg,
                "api_key": api_key,
                "model": cfg.get("model") or DEFAULT_MODEL,
            }
            if use_prompt:
                new_cfg["prompt_voice_id"] = voice_id
            else:
                new_cfg["voice_id"] = voice_id
            save_minimax_config(new_cfg)
            log("clone ok -> minimax.json")
            mp3, first, total = await client.synth(
                "风挺大的，我一个人走走。", voice_id
            )
            SAMPLE_DIR.mkdir(parents=True, exist_ok=True)
            p = SAMPLE_DIR / "preview_minimax.mp3"
            p.write_bytes(mp3)
            out = mp3_to_out(mp3)
            sf.write(str(SAMPLE_DIR / "preview_minimax.wav"), out, OUT_SR)
            log(
                f"preview first={first * 1000:.0f}ms total={total * 1000:.0f}ms"
                f" audio={len(out) / OUT_SR:.2f}s -> {p.name}"
            )
            play(out, device)
            return 0
        except Exception as exc:
            log("!! clone failed:", type(exc).__name__, str(exc)[:300])
            return 1
        finally:
            await client.close()

    return asyncio.run(run())


async def preview_minimax(tts: MiniMaxTTS, device: int | None) -> None:
    try:
        mp3, first, total = await tts.synth("风挺大的，我一个人走走。")
        SAMPLE_DIR.mkdir(parents=True, exist_ok=True)
        p = SAMPLE_DIR / "preview_minimax.mp3"
        p.write_bytes(mp3)
        out = mp3_to_out(mp3)
        sf.write(str(SAMPLE_DIR / "preview_minimax.wav"), out, OUT_SR)
        log(
            f"minimax first={first * 1000:.0f}ms total={total * 1000:.0f}ms"
            f" audio={len(out) / OUT_SR:.2f}s -> {p.name}"
        )
        play(out, device)
    finally:
        await tts.close()


async def say_text(
    tts,
    text: str,
    voice: str,
    rate: str,
    pitch: str,
    device: int | None,
    play_it: bool,
) -> int:
    try:
        mp3, first, total = await tts.synth(text, voice, rate, pitch)
        if not mp3:
            log("say: no audio")
            return 1
        SAMPLE_DIR.mkdir(parents=True, exist_ok=True)
        stem = "say_" + time.strftime("%H%M%S")
        p = SAMPLE_DIR / f"{stem}.mp3"
        p.write_bytes(mp3)
        out = normalize_loudness(mp3_to_out(mp3))
        sf.write(str(SAMPLE_DIR / f"{stem}.wav"), out, OUT_SR)
        log(
            f"say first={first * 1000:.0f}ms total={total * 1000:.0f}ms"
            f" audio={len(out) / OUT_SR:.2f}s -> {p}"
        )
        if play_it:
            play(out, device)
        return 0
    except Exception as exc:
        log("!! say failed:", type(exc).__name__, str(exc)[:200])
        return 1
    finally:
        await tts.close()


def ptt_loop(device_in: int, device_out: int | None, tts, voice: str, rate: str, pitch: str, cue_device: int | None = None, use_stream: bool = False) -> None:
    user32 = ctypes.windll.user32
    log("loading ASR...")
    rec = load_asr()
    log("ASR ready")
    log(f"input device : {sd.query_devices(device_in)['name']}")
    if device_out is None:
        log("output device: default")
    else:
        log(f"output device: {sd.query_devices(device_out)['name']}")
    log(f"voice        : {voice}  rate={rate} pitch={pitch}")
    log("")
    if use_stream:
        log("按住 F8 说话，松开后流式合成播放；Ctrl+C 退出。")
    else:
        log("按住 F8 说话：停顿即开始合成，松开后播放剩余；Ctrl+C 退出。")

    async def main_async() -> None:
        frames: list[np.ndarray] = []
        recording = False
        stream = None
        dev_info = sd.query_devices(device_in)
        dev_sr = int(dev_info["default_samplerate"]) or 44100
        dev_ch = 2 if dev_info["max_input_channels"] >= 2 else 1
        lock = threading.Lock()
        speech_thr = 0.008
        sil_gap = int(dev_sr * 0.45)
        min_seg = int(dev_sr * 0.5)
        state: dict = {}

        def on_audio(indata, nframes, t, status):
            with lock:
                frames.append(indata.copy())

        def extract(start: int, end: int) -> np.ndarray:
            out = []
            pos = state.get("frame_base", 0)
            with lock:
                for ch in frames:
                    n = len(ch)
                    a = max(start, pos)
                    b = min(end, pos + n)
                    if b > a:
                        out.append(ch[a - pos:b - pos])
                    pos += n
            if not out:
                return np.zeros(0, dtype=np.float32)
            x = np.concatenate(out)
            if x.ndim > 1:
                x = x.mean(axis=1)
            return x.astype(np.float32)

        def take_new() -> list:
            """取出尚未送检测的音频块（检测游标独立于帧裁剪）"""
            out = []
            pos = state.get("frame_base", 0)
            with lock:
                for ch in frames:
                    n = len(ch)
                    a = max(pos, state.get("detect_pos", 0))
                    b = pos + n
                    if b > a:
                        out.append(ch[a - pos:b - pos])
                    pos += n
                state["detect_pos"] = pos
            return out

        def prune_before(idx: int) -> None:
            """丢弃已消费的帧，避免长按 PTT 时内存与 extract 扫描成本线性增长"""
            with lock:
                while frames:
                    n = len(frames[0])
                    if state.get("frame_base", 0) + n <= idx:
                        state["frame_base"] = state.get("frame_base", 0) + n
                        frames.pop(0)
                    else:
                        break

        def detect(new_chunks: list) -> None:
            for ch in new_chunks:
                mono = ch.mean(axis=1) if ch.ndim > 1 else ch
                n = len(mono)
                state["total"] += n
                rms = float(np.sqrt((mono.astype(np.float64) ** 2).mean()))
                thr = max(speech_thr, state.get("noise", 0.001) * 3.5)
                if rms > thr:
                    state["speech"] = True
                    state["silence"] = 0
                else:
                    state["noise"] = 0.95 * state.get("noise", 0.001) + 0.05 * rms
                    if state["speech"]:
                        state["silence"] += n
                        if state["silence"] >= sil_gap:
                            cut = state["total"] - state["silence"]
                            if cut - state["seg_start"] >= min_seg:
                                state["seg_q"].put_nowait(
                                    extract(state["seg_start"], cut)
                                )
                                state["seg_start"] = cut
                                prune_before(state["seg_start"])
                            state["speech"] = False
                            state["silence"] = 0

        edge_tts = None

        async def synth_fallback(text: str, rate_eff: str):
            nonlocal edge_tts
            try:
                mp3, first, total = await tts.synth(text, voice, rate_eff, pitch)
                if not mp3:
                    raise RuntimeError("MiniMax returned empty audio")
                return mp3, first, total
            except Exception as e:
                log("  !! MiniMax 失败，Edge 兜底:", type(e).__name__, str(e)[:100])
                if edge_tts is None:
                    edge_tts = EdgeTTS()
                mp3, first, total = await edge_tts.synth(
                    text, DEFAULT_VOICE, rate_eff, "+0Hz"
                )
                if not mp3:
                    raise RuntimeError("Edge TTS returned empty audio")
                return mp3, first, total

        async def synth_worker(seg_q: asyncio.Queue, play_q, done: list) -> None:
            seg_no = 0
            while True:
                seg = await seg_q.get()
                if seg is None:
                    break
                seg_no += 1
                try:
                    pcm16 = to_16k(seg, dev_sr)
                    if len(pcm16) < ASR_SR * 0.2:
                        continue
                    heard, asr_dt = await asyncio.to_thread(
                        transcribe, rec, pcm16
                    )
                    if not heard or len(heard) < 2:
                        log(f"  seg{seg_no}: (没听清) {asr_dt*1000:.0f}ms")
                        continue
                    boost = speed_boost_pct(heard, voiced_seconds(pcm16))
                    rate_eff = combined_rate(rate, boost)
                    log(
                        f"  seg{seg_no} ASR {asr_dt*1000:.0f}ms: {heard}"
                        + (f"  +{boost}%" if boost else "")
                    )
                    mp3, first, total = await synth_fallback(heard, rate_eff)
                    if not mp3:
                        log(f"  seg{seg_no}: no audio")
                        continue
                    out = normalize_loudness(
                        PauseCut(OUT_SR).process(mp3_to_out(mp3))
                    )
                    if len(out) == 0:
                        continue
                    play_q.put(out)
                    done.append(seg_no)
                    log(
                        f"  seg{seg_no} TTS {first*1000:.0f}ms"
                        f" audio={len(out)/OUT_SR:.2f}s -> 播放"
                    )
                except Exception as e:
                    log(f"  !! seg{seg_no} failed:", type(e).__name__, str(e)[:120])

        def play_worker(q, device, acc: list, err: list) -> None:
            stream_out = None
            try:
                ctypes.windll.ole32.CoInitializeEx(None, 0x0)
                try:
                    stream_out = sd.OutputStream(
                        samplerate=OUT_SR, channels=2, dtype="float32",
                        device=device, latency="low",
                    )
                except Exception:
                    stream_out = sd.OutputStream(
                        samplerate=OUT_SR, channels=2, dtype="float32",
                        device=device,
                    )
                stream_out.start()
                while True:
                    item = q.get()
                    if item is None:
                        break
                    stream_out.write(np.column_stack([item, item]))
                    acc.append(item.copy())
            except Exception as e:
                err.append(e)
            finally:
                if stream_out is not None:
                    try:
                        stream_out.stop()
                        stream_out.close()
                    except Exception:
                        pass
                try:
                    ctypes.windll.ole32.CoUninitialize()
                except Exception:
                    pass

        async def legacy_stream_utterance() -> None:
            with lock:
                chunks = list(frames)
            audio = (
                np.concatenate(chunks).astype(np.float32)
                if chunks else np.zeros(0, dtype=np.float32)
            )
            if audio.ndim > 1:
                audio = audio.mean(axis=1)
            if len(audio) < dev_sr * 0.35:
                log("  (太短，跳过)")
                return
            pcm16 = to_16k(audio, dev_sr)
            heard, asr_dt = await asyncio.to_thread(transcribe, rec, pcm16)
            if not heard or len(heard) < 2:
                log(f"  ASR: (没听清) {asr_dt*1000:.0f}ms")
                return
            log(f"  ASR {asr_dt*1000:.0f}ms: {heard}")
            boost = speed_boost_pct(heard, voiced_seconds(pcm16))
            rate_eff = combined_rate(rate, boost)
            (BASE / "samples").mkdir(parents=True, exist_ok=True)
            if hasattr(tts, "stream"):
                try:
                    out, out_sr, first, total = await stream_speak(
                        tts, heard, voice, rate_eff, device_out
                    )
                    sf.write(str(BASE / "samples" / "last_reply.wav"), out, out_sr)
                    log(
                        f"  TTS stream first={first*1000:.0f}ms"
                        f" audio={len(out)/out_sr:.2f}s (边收边播)"
                    )
                    cue(cue_device)
                    return
                except Exception as e:
                    log("  !! stream failed:", type(e).__name__, str(e)[:120])
            mp3, first, total = await synth_fallback(heard, rate_eff)
            out = normalize_loudness(PauseCut(OUT_SR).process(mp3_to_out(mp3)))
            sf.write(str(BASE / "samples" / "last_reply.wav"), out, OUT_SR)
            log(f"  TTS synth total={total*1000:.0f}ms audio={len(out)/OUT_SR:.2f}s")
            sd.play(np.column_stack([out, out]), samplerate=OUT_SR, device=device_out)
            sd.wait()
            cue(cue_device)

        try:
            while True:
                down = bool(user32.GetAsyncKeyState(PTT_VK) & 0x8000)
                if down and not recording:
                    with lock:
                        frames.clear()
                    state.update(total=0, seg_start=0, detect_pos=0, frame_base=0,
                                 speech=False, silence=0, noise=0.001)
                    seg_q = play_q = play_thread = worker_task = None
                    acc: list = []
                    perr: list = []
                    done: list = []
                    if not use_stream:
                        seg_q = asyncio.Queue()
                        state["seg_q"] = seg_q
                        play_q = queue.Queue()
                        play_thread = threading.Thread(
                            target=play_worker,
                            args=(play_q, device_out, acc, perr),
                            daemon=True,
                        )
                        play_thread.start()
                        worker_task = asyncio.create_task(
                            synth_worker(seg_q, play_q, done)
                        )
                    recording = True
                    stream = sd.InputStream(
                        samplerate=dev_sr,
                        channels=dev_ch,
                        dtype="float32",
                        device=device_in,
                        callback=on_audio,
                    )
                    stream.start()
                    log("● 录音中…")
                elif not down and recording:
                    recording = False
                    time.sleep(0.10)
                    if stream is not None:
                        stream.stop()
                        stream.close()
                        stream = None
                    if use_stream:
                        await legacy_stream_utterance()
                        with lock:
                            frames.clear()
                        continue
                    detect(take_new())
                    if state["total"] < dev_sr * 0.35:
                        log("  (太短，跳过)")
                        await seg_q.put(None)
                        await worker_task
                        play_q.put(None)
                        while play_thread.is_alive():
                            await asyncio.sleep(0.02)
                        with lock:
                            frames.clear()
                        continue
                    tail = extract(state["seg_start"], state["total"])
                    if len(tail) >= dev_sr * 0.1:
                        seg_q.put_nowait(tail)
                    await seg_q.put(None)
                    await worker_task
                    play_q.put(None)
                    while play_thread.is_alive():
                        await asyncio.sleep(0.02)
                    if perr:
                        log(
                            "  !! play failed:", type(perr[0]).__name__,
                            str(perr[0])[:120],
                        )
                    if acc:
                        out = np.concatenate(acc)
                        try:
                            (BASE / "samples").mkdir(parents=True, exist_ok=True)
                            sf.write(
                                str(BASE / "samples" / "last_reply.wav"),
                                out, OUT_SR,
                            )
                        except Exception as e:
                            log(
                                "  output save failed:",
                                type(e).__name__, str(e)[:80],
                            )
                        log(
                            f"  松开→完成：segments={len(done)}"
                            f" played={len(out)/OUT_SR:.2f}s -> samples/last_reply.wav"
                        )
                        cue(cue_device)
                    else:
                        log("  (无输出)")
                    with lock:
                        frames.clear()
                if recording and not use_stream:
                    detect(take_new())
                await asyncio.sleep(0.008)
        finally:
            if stream is not None:
                stream.stop()
                stream.close()
            if edge_tts is not None:
                await edge_tts.close()
            await tts.close()

    try:
        asyncio.run(main_async())
    except KeyboardInterrupt:
        log("\nbye")


def main() -> int:
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="backslashreplace")
    except Exception:
        pass
    ap = argparse.ArgumentParser()
    ap.add_argument("--list-devices", action="store_true")
    ap.add_argument("--selftest", action="store_true")
    ap.add_argument("--preview", action="store_true")
    ap.add_argument("--play", action="store_true", help="play selftest output")
    ap.add_argument("--voice", default=DEFAULT_VOICE)
    ap.add_argument("--rate", default="+0%")
    ap.add_argument("--pitch", default="+0Hz")
    ap.add_argument("--input-device", type=int, default=None)
    ap.add_argument("--output-device", type=int, default=None)
    ap.add_argument("--provider", choices=["edge", "minimax"], default="edge")
    ap.add_argument("--voice-id", default=None, help="MiniMax cloned voice id")
    ap.add_argument("--clone", action="store_true", help="clone ref voice on MiniMax")
    ap.add_argument("--ref", default=None, help="reference wav for --clone")
    ap.add_argument("--clone-prompt", action="store_true",
                    help="clone with prompt audio for better similarity")
    ap.add_argument("--prompt-ref", default=None, help="prompt wav (<8s) for --clone-prompt")
    ap.add_argument("--prompt-text", default=None, help="transcript of the prompt wav")
    ap.add_argument("--input-name", default=None, help="input device name substring (e.g. WO Mic)")
    ap.add_argument("--output-name", default=None, help="output device name substring (e.g. CABLE Input)")
    ap.add_argument("--cue-name", default=None, help="cue beep device name substring")
    ap.add_argument("--say", default=None, help="text -> cloned voice mp3 (no mic)")
    ap.add_argument("--cue-device", type=int, default=None,
                    help="local beep device after playback (voice-message timing)")
    ap.add_argument("--stream", action="store_true",
                    help="streaming TTS playback (low latency, extra pauses)")
    args = ap.parse_args()

    if args.list_devices:
        log(sd.query_devices())
        return 0

    cue_device = args.cue_device
    if args.cue_name:
        idx = find_device(args.cue_name, "output")
        if idx is None:
            log(f"找不到提示音设备: {args.cue_name}")
            return 2
        cue_device = idx
    if args.output_name:
        device_out = find_device(args.output_name, "output")
        if device_out is None:
            log(f"找不到输出设备: {args.output_name}")
            return 2
    else:
        device_out = (
            args.output_device
            if args.output_device is not None
            else pick_output_device()
        )
    if args.input_name:
        device_in = find_device(args.input_name, "input")
        if device_in is None:
            log(f"找不到输入设备: {args.input_name}")
            return 2
    else:
        device_in = (
            args.input_device if args.input_device is not None else pick_input_device()
        )

    if args.clone:
        return clone_voice(args, device_out)

    if args.selftest:
        selftest(device_out, args.play)
        return 0

    if args.provider == "minimax":
        api_key, voice_id, cfg = resolve_minimax(args)
        if not api_key:
            log("缺少 MiniMax API key：写入 voice_demo/minimax.json 的 api_key 字段，或设 MINIMAX_API_KEY")
            return 3
        if not voice_id:
            log("还没有克隆音色：先运行 python demo.py --clone")
            return 3
        model = cfg.get("model") or DEFAULT_MODEL
        tts = MiniMaxTTS(
            MiniMaxClient(api_key, model),
            voice_id,
            timeout_s=float(cfg.get("timeout_s", 3.0) or 0),
            turbo_model=cfg.get("turbo_model", "speech-2.6-turbo"),
        )
        voice = voice_id
    else:
        tts = EdgeTTS()
        voice = args.voice

    if args.preview:
        if args.provider == "minimax":
            asyncio.run(preview_minimax(tts, device_out))
        else:
            asyncio.run(preview(device_out))
        return 0

    if args.say is not None:
        text = args.say.strip()
        if not text:
            log("--say 文本为空")
            return 1
        return asyncio.run(
            say_text(tts, text, voice, args.rate, args.pitch, device_out, args.play)
        )

    if device_in is None:
        log("找不到麦克风设备，用 --list-devices 查一下再用 --input-device N 指定")
        return 2
    ptt_loop(device_in, device_out, tts, voice, args.rate, args.pitch,
             cue_device, args.stream)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
