# Nona 输入法（Nona IME）

[![Build & Privacy Gate](https://github.com/Rui-Fang/nona-ime/actions/workflows/ci.yml/badge.svg)](https://github.com/Rui-Fang/nona-ime/actions/workflows/ci.yml)

[English README](README.md)

**Nona 输入法**（包名 `online.rayf.nonaime`）是一款面向 Android 的纯离线中文输入法，聚焦原生 C++ 九键（T9）拼音解码、端侧离线语音识别与严格的零联网隐私边界。

本项目为独立衍生版本，底层基于 [fcitx5-android](https://github.com/fcitx5-android/fcitx5-android)（`0.1.3`）、[libime](https://github.com/fcitx/libime)、[fcitx5-chinese-addons](https://github.com/fcitx/fcitx5-chinese-addons) 与 [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) 开发。与依赖 Rime 插件的九键方案不同，Nona 输入法直接在 C++ `libime` 层实现了九键解码，使九键与 26 键共用同一份词典、KenLM 语言模型和本地词频学习记录。

## 主要特性

- **原生 C++ 九键解码（`libime`）**
  - 原生数字到音节切分图去重、Trie 状态合并与搜索预算控制，兼顾长句准确率与低延迟，退格与状态缓存严格一致。
  - 左栏可滚动音节锁定，展开候选窗自动对齐当前未锁前沿并支持笔画筛选（含单步退一笔状态条）。
  - 右栏动态功能键：未锁定音节时短按 `，` / 长按 `。`（随全半角映射自动切换 `,` / `.`，组词时一键上屏并带标点）；锁定音节时无高亮切换为「解锁」；退格键左滑清空当前组词。
  - 轻量九键中英混输：内置约 1,600 条规范大小写高频英文与缩写（位于第 5 候选位之后，不抢占前 4 个中文候选）。
  - 纯内存光标前文 KenLM 上下文恢复（密码、邮箱、网址及禁止个性化学习字段自动跳过）。
- **可选端侧离线语音输入（`sherpa-onnx`）**
  - 两段式本地识别：流式 Zipformer 实时上字，松手后可选 SenseVoiceSmall 局部精修。
  - 个人词库与自定义短语自动生成语音热词偏置（`modified_beam_search`，兼容自动回退 `greedy_search`）。
  - 全程离线导入：在设置中通过系统文件选择器（SAF）直接导入本地 `.zip` 模型包，无需存储权限或网络权限。
- **Material 3 设置界面、个人词库管理与多套内置配色**
  - Material 3 动态取色与分组卡片设置页，支持自定义一级工具栏（可固定简/繁切换、语音、剪贴板、常用语等）、5×3 快捷设置网格、九键长按 `abc2ABC` 弹出选择、自定义九键/数字左栏快捷符号、成对括号光标置中、独立调节候选词字号。
  - 内置个人词库管理（已学习词条 + 常用短语双标签页），支持区分个人自造词与系统加权词、展示词频与 KenLM 权重变化统计、单条重置以及按时间窗口（1 小时 / 24 小时 / 7 天）清除学习记录。
  - 内置 36 套精心校色的浅/深主题（含纸墨、暖沙、鼠尾草、复古 9009、机械灰橙、曜石黑金、Catppuccin、Tokyo Night、Dracula、Solarized 等）及 Material You 动态取色；支持顶部实时九键预览与浅/深色槽位直选切换。
- **离线词库扩展与校准工具**
  - 支持导入 `.dict` / `.scel` 词库，并附带社区 Rime `.dict.yaml` 到 `libime` 的权重校准脚本（[`scripts/rime_to_libime_dict.py`](scripts/rime_to_libime_dict.py)）。

## 隐私边界与验证

每次本地打包或 CI 构建均强制执行 [`scripts/check_apk_privacy.sh`](scripts/check_apk_privacy.sh) 白名单门禁：

- **无任何联网权限**：不声明 `INTERNET`、`ACCESS_NETWORK_STATE` 等网络权限。
- **严格权限白名单**：仅允许 `VIBRATE`、`POST_NOTIFICATIONS`、可选 `RECORD_AUDIO`（仅用于端侧离线语音识别）以及应用自有签名权限。
- **禁用云端自动备份**：编译后清单强制校验 `android:allowBackup="false"`。
- **敏感输入框保护**：密码框、邮箱、网址及 `IME_FLAG_NO_PERSONALIZED_LEARNING` 场景自动关闭词频学习、剪贴板监听与前文上下文提取。

## 从源码构建

### 环境依赖

- JDK 17
- Android SDK：Build-Tools `36.1.0`、NDK `28.0.13004108`、CMake `3.31.6`
- Linux 系统依赖：`sudo apt install extra-cmake-modules gettext`

### 构建步骤

```bash
git clone --recursive https://github.com/Rui-Fang/nona-ime.git nona-ime
cd nona-ime

# 下载并校验 sherpa-onnx AAR (2.0.4)
mkdir -p app/libs
curl -fL -o app/libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar \
  https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar
echo "0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087  app/libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar" | sha256sum -c -

# 编译 arm64-v8a Debug 或 Release APK
./gradlew :app:assembleDebug -PbuildABI=arm64-v8a
./gradlew :app:assembleRelease -PbuildABI=arm64-v8a

# 执行隐私与包名门禁检查
bash scripts/check_apk_privacy.sh app/build/outputs/apk/debug/*arm64-v8a-debug.apk online.rayf.nonaime
```

### 离线语音模型导入（可选）

为控制安装包体积，APK 内不预置大模型权重。如需启用离线语音：

1. 获取对应的 `sherpa-onnx` INT8 流式模型（Zipformer 中英）和/或精修模型（SenseVoiceSmall）压缩包。
2. 在 **Nona 输入法 → 键盘与候选 → 导入本地语音模型包 (.zip)** 中通过系统文件选择器导入即可，也可用 `scripts/push_voice_models.ps1` / `scripts/push_voice_models_wsl.sh` 通过 ADB 推送。

## 自动编译与发布（GitHub Actions）

- **正式版本发布（[`.github/workflows/release.yml`](.github/workflows/release.yml)）**：推送 `v*` 标签（如 `v0.1.0`）时运行全部测试、隐私门禁与 `apksigner` 验签，编译已签名的 `arm64-v8a` 与 `armeabi-v7a` APK，自动发布到 [GitHub Releases](https://github.com/Rui-Fang/nona-ime/releases) 并附带 `SHA256SUMS.txt`。
- **持续集成与 `nightly` 滚动预发布（[`.github/workflows/ci.yml`](.github/workflows/ci.yml)）**：每次推送到 `main` 自动执行测试、编译已签名 `arm64-v8a` APK、校验隐私门禁与签名，上传 Actions 构件并同步更新 Releases 页面上的 `nightly` Pre-release 供手机直接下载。
- **正式发布签名证书 SHA-256 指纹**：`30:C3:5B:A1:6D:2D:63:51:31:5B:49:15:24:BE:1A:BA:9C:4D:C9:CA:59:EF:D0:41:42:2B:53:12:A4:38:27:8C`（通过仓库 Secrets `SIGN_KEY_BASE64`、`SIGN_KEY_PWD`、`SIGN_KEY_ALIAS` 自动签名）。

## 测试与压测

- **JVM 单元测试**：`./gradlew :app:testDebugUnitTest`
- **词库转换器测试**：`python3 -m unittest scripts/test_rime_to_libime_dict.py`
- **C++ 原生 T9 测试与延迟基准**：见 [`native-bench/`](native-bench/) 与 [`benchmark/README.md`](benchmark/README.md)。

## 上游致谢与开源协议

Nona 输入法遵循 **LGPL-2.1-or-later** 协议开源（见 [`LICENSE`](LICENSE)）。

本项目为非官方独立衍生项目，基于以下优秀开源项目构建：
- [fcitx5-android](https://github.com/fcitx5-android/fcitx5-android)（`0.1.3`）、[fcitx5](https://github.com/fcitx/fcitx5)、[fcitx5-lua](https://github.com/fcitx/fcitx5-lua)、[libime](https://github.com/fcitx/libime)、[fcitx5-chinese-addons](https://github.com/fcitx/fcitx5-chinese-addons)（**LGPL-2.1-or-later**）
- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)（`2.0.4`，**Apache-2.0**）

完整第三方组件与许可证信息见 [`NOTICE.md`](NOTICE.md) 及应用内「关于 → 开源许可证」。
