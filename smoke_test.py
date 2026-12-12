# Copyright (C) 2026 XM
# SPDX-License-Identifier: AGPL-3.0-or-later
# Commercial licensing: see COMMERCIAL.md

from __future__ import annotations

import argparse
import ctypes
import importlib
import os
import subprocess
import sys
import time
from pathlib import Path

import numpy as np
import sounddevice as sd

BASE = Path(__file__).resolve().parent
results: list[tuple[str, bool, str]] = []


def check(name: str, ok: bool, detail: str = "") -> None:
    results.append((name, ok, detail))
    line = ("PASS " if ok else "FAIL ") + name
    if detail:
        line += " | " + detail
    print(line, flush=True)


def main() -> int:
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="backslashreplace")
    except Exception:
        pass
    ap = argparse.ArgumentParser()
    ap.add_argument("--net", action="store_true", help="test MiniMax TTS (costs a few characters)")
    ap.add_argument("--asr", action="store_true", help="load the SenseVoice model")
    args = ap.parse_args()

    for mod in ["numpy", "scipy", "sounddevice", "soundfile", "aiohttp", "sherpa_onnx"]:
        try:
            importlib.import_module(mod)
            check(f"import {mod}", True)
        except Exception as e:
            check(f"import {mod}", False, str(e)[:80])

    try:
        import demo
    except Exception as e:
        check("import demo", False, str(e)[:120])
        print("smoke_test: cannot import demo, aborting", flush=True)
        return 1
    check("import demo", True)

    cin = demo.find_device("CABLE Input", "output")
    cout = demo.find_device("CABLE Output", "input")
    check("device CABLE Input", cin is not None, str(cin))
    check("device CABLE Output", cout is not None, str(cout))

    if cin is not None and cout is not None:
        play_code = (
            "import time, numpy as np, sounddevice as sd\n"
            "t = np.linspace(0, 0.5, int(48000 * 0.5), endpoint=False)\n"
            "tone = (0.2 * np.sin(2 * np.pi * 440 * t)).astype(np.float32)\n"
            "time.sleep(0.4)\n"
            f"sd.play(np.column_stack([tone, tone]), samplerate=48000, device={cin})\n"
            "sd.wait()\n"
        )
        try:
            proc = subprocess.Popen([sys.executable, "-c", play_code])
            data = sd.rec(int(48000 * 2.5), samplerate=48000, channels=2,
                          device=cout, dtype="float32", blocking=True)
            proc.wait(timeout=30)
            rms = float(np.sqrt((data.astype(np.float64) ** 2).mean()))
            check("cable loopback", rms > 0.01,
                  f"rms={rms:.4f}" + ("" if rms > 0.01 else " (CABLE Output busy?)"))
        except Exception as e:
            check("cable loopback", False,
                  f"{type(e).__name__}: {str(e)[:100]}")

    cfg = demo.load_minimax_config()
    key = (os.environ.get("MINIMAX_API_KEY") or cfg.get("api_key") or "").strip()
    vid = (cfg.get("voice_id") or cfg.get("prompt_voice_id") or "").strip()
    check("minimax api_key", bool(key), "fill minimax.json or set MINIMAX_API_KEY")
    check("minimax voice_id", bool(vid), "run: python demo.py --clone")

    model_ok = (BASE / "models" / "sensevoice" / "model.int8.onnx").exists() and \
               (BASE / "models" / "sensevoice" / "tokens.txt").exists()
    check("SenseVoice model files", model_ok,
          "models/sensevoice/model.int8.onnx + tokens.txt")

    if args.asr and model_ok:
        try:
            t0 = time.time()
            demo.load_asr()
            check("load SenseVoice", True, f"{(time.time() - t0) * 1000:.0f}ms")
        except Exception as e:
            check("load SenseVoice", False, f"{type(e).__name__}: {str(e)[:100]}")

    if args.net:
        if not (key and vid):
            check("minimax tts", False, "missing key or voice_id")
        else:
            import asyncio
            from minimax_tts import MiniMaxClient

            async def run() -> tuple[bytes, float]:
                client = MiniMaxClient(key, cfg.get("model") or demo.DEFAULT_MODEL)
                try:
                    t0 = time.time()
                    mp3, _, _ = await client.synth("测试一下", vid)
                    return mp3, time.time() - t0
                finally:
                    await client.close()

            try:
                mp3, dt = asyncio.run(run())
                check("minimax tts", len(mp3) > 1000,
                      f"{dt * 1000:.0f}ms, {len(mp3)} bytes")
            except Exception as e:
                check("minimax tts", False, f"{type(e).__name__}: {str(e)[:100]}")

    failed = [r for r in results if not r[1]]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed", flush=True)
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
