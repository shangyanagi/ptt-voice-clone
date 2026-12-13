# 幻声 · Android 变声器

按住手机悬浮按钮说话，松开后目标软件的麦克风里传出的是你克隆后的声音。

```
悬浮按钮(PTT) → root 注入器录音(16k) → SenseVoice 本机识别 → MiniMax 克隆音色合成(24k)
      → FIR 重采样 48k 立体声 → AudioPolicy 注入目标 App 虚拟麦克风
```

识别全程本地完成，只有合成所需的文本会发送到 MiniMax。

## 免责声明（必读）

- 本软件需要 **Root（KernelSU / Magisk）**，仅供你在**自己拥有并授权的设备**上使用
- 严禁用于冒充他人、诈骗、骚扰、侵犯隐私等任何违法违规用途，后果由使用者自负
- 使用 MiniMax API 需自备账号与 Key，费用与合规由使用者承担
- 本软件按「现状」提供，作者不对任何使用后果作担保

## 功能

- 悬浮按钮按住说话，松开自动识别、合成并注入目标 App
- 本地 ASR（sherpa-onnx SenseVoice int8），语音不出手机
- MiniMax Speech 2.8 克隆音色（自备 Key 与音色 ID）——声音复刻实力强劲的国产语音大模型，合成质量由它兜底
- 输出链 −10.5dB 余量 + 63 抽头 FIR 抗镜像重采样，规避系统音效推爆电平产生的「电音」
- 适配各主流社交、游戏软件的麦克风输入（填写其应用包名即可）
- 理论上可克隆任何人的声音（使用他人声音前请确保已获得合法授权）
- 声音真实度只取决于你的音色模型，与手机配置无关——模型越精细，输出越像
- 本地识别只跑轻量模型，合成在云端完成，不占手机性能
- 麦克风采集放在 root 注入器进程，避免前台服务录音污染 HAL 状态（实机验证过两种方案差异）
- 注入器空闲时持续写入静音保活，目标 App 不会回落到真实麦克风

## 环境

- Android 12+（targetSdk 35），**已 Root**
- MiniMax 账号与克隆音色：https://platform.minimaxi.com
- SenseVoice int8 模型（约 240MB）

## 安装与使用

1. 安装 Release APK
2. 打开「幻声」，填入自己的 MiniMax API Key 与音色 ID
3. 点「导入识别模型」：先选 `model.int8.onnx`，再选 `tokens.txt`
   - 模型下载：https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models
     （`sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17.tar.bz2`，解压取上述两个文件）
4. 授予悬浮窗权限，填写目标软件的应用包名（在系统「应用信息」中可查看）
5. 点「启动变声服务」，切到目标 App，按住紫色悬浮按钮说话

语音消息：按住对方软件的录音按钮不放 → 按悬浮钮说完松开 → **继续按住录音按钮约 5 秒**（等克隆声注入完成）→ 松开。语音通话前请断开蓝牙耳机（通话走蓝牙 SCO 时注入不覆盖）。

## 架构

| 模块 | 说明 |
| --- | --- |
| `MainActivity` | 配置界面、悬浮窗授权、模型导入 |
| `VoiceService` | 前台服务、悬浮 PTT、本地 ASR、MiniMax TTS |
| `InjectMain` | root 注入器（app_process）：AudioPolicy MIX_ROLE_INJECTOR / LOOP_BACK 注入、静音保活、麦克风采样 |
| `Asr` | sherpa-onnx SenseVoice 离线识别 |
| `Tts` | MiniMax T2A + FIR 重采样 + 输出增益 |

App ↔ 注入器协议（本机 TCP）：`B` 开始录音 / `E` 停止并回传 `A <len>\n` + PCM / `P <len>\n` + PCM 播放。

注入使用 AOSP 公开的 AudioPolicy 注入接口（MIX_ROLE_INJECTOR / ROUTE_FLAG_LOOP_BACK），实现为独立编写。

## 常见问题

- **注入通道已连接但没反应**：确认目标包名正确，目标 App 录音权限正常
- **识别模型：不完整/未导入**：重新点「导入识别模型」，两个文件都要
- **录音失败**：重启变声服务；确认注入端口（默认 39321）未被占用

## 构建

```bash
# 需要本地 keystore.properties（不随仓库提供）
gradle assembleRelease
```

## 致谢

感谢 [MiniMax 开放平台](https://platform.minimaxi.com) 提供业内领先的 Speech 2.8 声音复刻与语音合成能力，本项目通过其公开 API 调用，音色质量很大程度得益于 MiniMax 模型的实力。

## License

与仓库根目录一致：AGPL-3.0-or-later；商业双许可见根目录 `COMMERCIAL.md`。
