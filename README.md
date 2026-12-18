# voice_demo — PTT 对讲式语音克隆变声器

按住 F8 说话，松开后对方听到的是你克隆的另一个声音。整条链路本地收音、云端合成、虚拟声卡送进各类语音软件/游戏/会议软件。

定位：按住说话的“对讲式”变声，单句延迟约 1–2 秒，适合聊天和语音消息；不适合唱歌、直播或低延迟实时会议。

```
麦克风(Wo Mic/任意) → 本地 ASR(SenseVoice) → MiniMax Speech 2.8(克隆音色) → VB-CABLE 虚拟麦克风 → 目标语音软件
     按下期间: VAD 检测停顿 → 已完成短语立即合成并开始播放（边说边出）
```

## 特性

- **PTT 按住说话**，分段流水线：停顿即识别合成并播放，松开只处理最后一段
- **本地 ASR**（sherpa-onnx SenseVoice int8），识别 50–200ms，不上传语音
- **音色克隆**（MiniMax Speech 2.8-hd），支持 prompt 精修克隆
- **文本规整**：叠词压缩（4 个以上连续同字压到 3 个，避免引擎乱断句）
- **静音压缩**：句中停顿封顶 0.35s，开头 0.12s，长句不拖沓
- **响度归一**：每段输出统一到 -20dBFS 附近，音量稳定
- **慢包治理**：合成超时自动切 turbo 模型重试；MiniMax 故障时 Edge TTS 兜底
- **设备按名字绑定**：不再受设备索引漂移影响
- **文字直出**：`--say` 不占麦克风，生成文件或直接灌进虚拟麦
- **播完提示音**：发语音消息时「叮」一声再松手

## Android 版：幻声

同一个变声思路的安卓实现：悬浮按钮按住说话 → 本地 SenseVoice → MiniMax 克隆音色 → AudioPolicy 注入目标 App 麦克风（需要 Root）。

安卓版已闭源（不再公开源码），只提供 APK 下载：见本仓库 Releases 的 `huansheng-*.apk`，使用说明见 [ANDROID.md](ANDROID.md)。

## 环境

- Windows 10/11，Python 3.12
- [VB-CABLE](https://vb-audio.com/Cable/)（虚拟声卡，免费）
- MiniMax 开放平台账号（声音复刻需实名认证）：https://platform.minimaxi.com/docs/guides/speech-voice-clone
- 可选：Wo Mic（手机当麦克风），或任意物理麦克风

## 安装

```bash
pip install -r requirements.txt
```

1. 安装 VB-CABLE：解压官方包，管理员运行 `VBCABLE_Setup_x64.exe`，按提示重启（通常免重启即可用）
2. 下载 SenseVoice 模型：https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models
   （`sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17.tar.bz2`）
   解压后把 `model.int8.onnx`、`tokens.txt` 放到 `models/sensevoice/`
3. 复制配置模板并填 key：
   ```bash
   copy minimax.example.json minimax.json
   ```
   在 minimax.json 填 `api_key`（也可用环境变量 `MINIMAX_API_KEY`）
4. 克隆音色（需要一段 10s–5min、单人清晰、有授权的参考音频）：
   ```bash
   python demo.py --clone --ref ref/ref_voice_full_24k.wav
   ```
   可选 prompt 精修（参考片段 <8s，附带精确文本可提升相似度）：
   ```bash
   python demo.py --clone-prompt --prompt-ref ref/ref_prompt_7s16.wav
   ```

## 使用

对讲变声（按住 F8，推荐按名字选设备）：

```bash
python demo.py --provider minimax --input-name "WO Mic" --output-name "CABLE Input" --cue-name "Monitor"
```

- 按住 F8 说话；句子间停顿 ≥0.45s 时上一句就开始合成播放
- 松开 F8 处理尾句；播放结束「叮」一声
- 把目标软件的**麦克风设为 `CABLE Output (VB-Audio Virtual Cable)`**，对方听到的是克隆声
- 本机听不到是正常的：声音全部进了虚拟线

文字直出（不占麦）：

```bash
python demo.py --provider minimax --say "想说的话" --play
```

`qq_say.cmd "想说的话"` 是包装好的版本，直接灌进虚拟麦。

其他：

```bash
python demo.py --list-devices          # 看设备与索引
python demo.py --preview               # Edge 试听多个音色
python demo.py --selftest --play       # 无麦自检：TTS→ASR→TTS
python demo.py --provider minimax --preview   # 试听克隆音色
python smoke_test.py --net --asr       # 环境冒烟测试
```

## 配置字段（minimax.json）

| 字段 | 说明 |
|---|---|
| `api_key` | MiniMax 接口密钥（不要提交到 git） |
| `model` | 默认 `speech-2.8-hd`；追求低延迟可换 `speech-2.6-turbo` |
| `voice_id` | `--clone` 生成的克隆音色 ID |
| `prompt_voice_id` | `--clone-prompt` 生成的音色 ID，用 `--voice-id` 显式启用 |
| `timeout_s` | 合成超时秒数，默认 3.0；超时自动切 turbo 重试；0 关闭 |
| `turbo_model` | 超时/重试用模型，默认 `speech-2.6-turbo` |

## 常见问题

- **`[2038] voice clone user forbidden`**：账号未实名或未开通声音复刻
- **`[1008]`**：余额不足
- **录音 rms=0.0000**：麦克风设备不对 / Wo Mic 未连接 / Windows 麦克风隐私被关闭
- **对方听不到**：输出设备必须是 `CABLE Input`，目标软件麦克风必须是 `CABLE Output`
- **索引变了**：永远用 `--input-name/--output-name`，不要写死索引
- **声音像加了特效**：检查参考素材本身的情感和音质；换一段更平的参考重新 `--clone`
- **延迟高**：加 `--stream`（流式，首响快但引擎会多插停顿）；或把 model 换成 turbo

## 隐私与授权

- `minimax.json`、`ref/`、`samples/`、`models/` 已在 `.gitignore` 中，不要把 key、克隆素材、个人录音提交到仓库
- 音色克隆仅可用于你拥有授权的素材；对外提供服务时遵守平台条款与所在地关于深度合成/声音权的规定
- 语音识别（ASR）完全本地运行；变声时只有识别出的文本会发送给 MiniMax 云服务
- 使用 `--clone` / `--clone-prompt` 克隆音色时，**参考音频会上传到 MiniMax** 用于生成音色，请仅使用你有权使用的素材；生成的音色 ID 保存在本地 `minimax.json`

## License

本项目以 **GNU Affero General Public License v3.0 or later（AGPL-3.0-or-later）** 开源，见 [LICENSE](LICENSE)。

### 商业授权

闭源分发、闭源托管服务、OEM 集成等需要 AGPL 源码义务豁免的场景，需单独购买商业授权。详见 [COMMERCIAL.md](COMMERCIAL.md)，联系方式：`158429784@qq.com`。

### 贡献

欢迎 PR。提交 PR 即表示你同意 [贡献者许可协议（CLA）](CLA.md)，该协议允许维护者将贡献（包括以商业条款）再许可。详见 [CONTRIBUTING.md](CONTRIBUTING.md)。

参考音频、音色、模型文件不随代码授权。
