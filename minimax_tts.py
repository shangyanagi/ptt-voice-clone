# Copyright (C) 2026 XM
# SPDX-License-Identifier: AGPL-3.0-or-later
# Commercial licensing: see COMMERCIAL.md

from __future__ import annotations

import asyncio
import json
import os
import re
import time
from pathlib import Path

import aiohttp

BASE_URL = "https://api.minimax.cn"
DEFAULT_MODEL = "speech-2.8-hd"
DEFAULT_VOICE_ID = "xm_voice_01"
CONFIG_PATH = (
    Path(os.environ.get("VOICE_DEMO_HOME") or Path(__file__).resolve().parent)
    / "minimax.json"
)

HINTS = {
    1004: "API key 无效",
    1008: "账户余额不足",
    2038: "无声音复刻权限：需在控制台完成实名认证并开通复刻",
}


def load_config(path: Path = CONFIG_PATH) -> dict:
    if path.exists():
        try:
            return json.loads(path.read_text(encoding="utf-8"))
        except Exception:
            return {}
    return {}


def save_config(cfg: dict, path: Path = CONFIG_PATH) -> None:
    path.write_text(json.dumps(cfg, indent=2, ensure_ascii=False), encoding="utf-8")


def parse_rate(rate: str) -> float:
    try:
        return max(0.5, min(2.0, 1.0 + float(rate.strip().rstrip("%")) / 100.0))
    except Exception:
        return 1.0


_REPEAT = re.compile(r"([\u4e00-\u9fff])\1{2,}")


def normalize_text(text: str, max_run: int = 3) -> str:
    return _REPEAT.sub(lambda m: m.group(1) * max_run, text)


class MiniMaxClient:
    def __init__(self, api_key: str, model: str = DEFAULT_MODEL) -> None:
        self.api_key = api_key.strip()
        self.model = model
        self.session: aiohttp.ClientSession | None = None

    async def _get_session(self) -> aiohttp.ClientSession:
        if self.session is None or self.session.closed:
            self.session = aiohttp.ClientSession(
                trust_env=False,
                timeout=aiohttp.ClientTimeout(total=180),
            )
        return self.session

    async def close(self) -> None:
        if self.session is not None and not self.session.closed:
            await self.session.close()
        self.session = None

    def _headers(self, json_body: bool = False) -> dict:
        h = {"Authorization": f"Bearer {self.api_key}"}
        if json_body:
            h["Content-Type"] = "application/json"
        return h

    @staticmethod
    def _check(payload: dict, action: str) -> dict:
        br = payload.get("base_resp") or {}
        code = int(br.get("status_code", -1))
        if code != 0:
            hint = HINTS.get(code, "")
            msg = br.get("status_msg", "")
            raise RuntimeError(
                f"{action} failed [{code}] {msg}" + (f" ({hint})" if hint else "")
            )
        return payload

    async def upload(self, path: Path, purpose: str = "voice_clone") -> int:
        sess = await self._get_session()
        form = aiohttp.FormData()
        form.add_field("purpose", purpose)
        form.add_field(
            "file",
            path.read_bytes(),
            filename=path.name,
            content_type="audio/wav",
        )
        async with sess.post(
            f"{BASE_URL}/v1/files/upload", data=form, headers=self._headers()
        ) as r:
            payload = await r.json(content_type=None)
        self._check(payload, "upload")
        return int(payload["file"]["file_id"])

    async def clone(
        self,
        file_id: int,
        voice_id: str,
        preview_text: str,
        clone_prompt: dict | None = None,
    ) -> dict:
        sess = await self._get_session()
        body = {
            "file_id": file_id,
            "voice_id": voice_id,
            "text": preview_text,
            "model": self.model,
        }
        if clone_prompt:
            body["clone_prompt"] = clone_prompt
        async with sess.post(
            f"{BASE_URL}/v1/voice_clone",
            json=body,
            headers=self._headers(json_body=True),
        ) as r:
            payload = await r.json(content_type=None)
        return self._check(payload, "voice_clone")

    async def synth_stream(
        self,
        text: str,
        voice_id: str,
        speed: float = 1.0,
        pitch: int = 0,
        sample_rate: int = 24000,
    ):
        sess = await self._get_session()
        body = {
            "model": self.model,
            "text": text,
            "stream": True,
            "voice_setting": {
                "voice_id": voice_id,
                "speed": speed,
                "vol": 1,
                "pitch": pitch,
            },
            "audio_setting": {
                "sample_rate": sample_rate,
                "format": "pcm",
                "channel": 1,
            },
        }
        hex_tail = ""
        async with sess.post(
            f"{BASE_URL}/v1/t2a_v2",
            json=body,
            headers=self._headers(json_body=True),
        ) as r:
            if r.status != 200:
                raise RuntimeError(f"t2a_v2 stream http {r.status}")
            async for raw in r.content:
                line = raw.strip()
                if not line:
                    continue
                if line.startswith(b"data:"):
                    line = line[5:].strip()
                if not line or line == b"[DONE]":
                    continue
                try:
                    payload = json.loads(line)
                except Exception:
                    continue
                br = payload.get("base_resp") or {}
                code = int(br.get("status_code", 0))
                if code != 0:
                    hint = HINTS.get(code, "")
                    raise RuntimeError(
                        f"t2a_v2 stream failed [{code}] {br.get('status_msg', '')}"
                        + (f" ({hint})" if hint else "")
                    )
                h = str((payload.get("data") or {}).get("audio") or "")
                if not h:
                    continue
                if hex_tail:
                    h = hex_tail + h
                    hex_tail = ""
                if len(h) % 2:
                    hex_tail, h = h[-1], h[:-1]
                if h:
                    yield bytes.fromhex(h)

    async def synth(
        self,
        text: str,
        voice_id: str,
        speed: float = 1.0,
        pitch: int = 0,
        sample_rate: int = 32000,
        bitrate: int = 128000,
        model: str | None = None,
    ) -> tuple[bytes, float, float]:
        sess = await self._get_session()
        t0 = time.time()
        body = {
            "model": model or self.model,
            "text": text,
            "stream": False,
            "output_format": "hex",
            "voice_setting": {
                "voice_id": voice_id,
                "speed": speed,
                "vol": 1,
                "pitch": pitch,
            },
            "audio_setting": {
                "sample_rate": sample_rate,
                "bitrate": bitrate,
                "format": "mp3",
                "channel": 1,
            },
        }
        async with sess.post(
            f"{BASE_URL}/v1/t2a_v2",
            json=body,
            headers=self._headers(json_body=True),
        ) as r:
            payload = await r.json(content_type=None)
        self._check(payload, "t2a_v2")
        data = payload.get("data") or {}
        hex_audio = data.get("audio") or ""
        if not hex_audio:
            raise RuntimeError("t2a_v2 returned empty audio")
        dt = time.time() - t0
        return bytes.fromhex(hex_audio), dt, dt


class MiniMaxTTS:

    def __init__(
        self,
        client: MiniMaxClient,
        voice_id: str,
        timeout_s: float = 3.0,
        turbo_model: str | None = "speech-2.6-turbo",
    ) -> None:
        self.client = client
        self.voice_id = voice_id
        self.timeout_s = timeout_s
        self.turbo_model = turbo_model

    async def synth(
        self,
        text: str,
        voice: str | None = None,
        rate: str = "+0%",
        pitch: str = "+0Hz",
    ) -> tuple[bytes, float, float]:
        text = normalize_text(text)
        vid = voice or self.voice_id
        speed = parse_rate(rate)
        last: Exception | None = None
        for _ in range(2):
            try:
                coro = self.client.synth(text, vid, speed=speed)
                if self.timeout_s and self.timeout_s > 0:
                    return await asyncio.wait_for(coro, timeout=self.timeout_s)
                return await coro
            except asyncio.TimeoutError as exc:
                last = exc
                if self.turbo_model and self.client.model != self.turbo_model:
                    try:
                        return await self.client.synth(
                            text, vid, speed=speed, model=self.turbo_model
                        )
                    except Exception as exc2:
                        last = exc2
                await asyncio.sleep(0.1)
            except Exception as exc:
                last = exc
                await asyncio.sleep(0.2)
        raise last

    async def stream(
        self,
        text: str,
        voice: str | None = None,
        rate: str = "+0%",
        sample_rate: int = 24000,
    ):
        async for pcm in self.client.synth_stream(
            normalize_text(text),
            voice or self.voice_id,
            speed=parse_rate(rate),
            sample_rate=sample_rate,
        ):
            yield pcm

    async def close(self) -> None:
        await self.client.close()
