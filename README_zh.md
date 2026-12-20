# Nona 输入法（Nona IME）

[![Build & Privacy Gate](https://github.com/Rui-Fang/nona-ime/actions/workflows/ci.yml/badge.svg)](https://github.com/Rui-Fang/nona-ime/actions/workflows/ci.yml)

[English README](README.md)

**Nona 输入法**（包名 `online.rayf.nonaime`）是一款面向 Android 的纯离线中文输入法，基于纯 Rust 零拷贝 `mmap` 拼音引擎构建，聚焦原生九键（T9）/ 26 键 / 双拼输入、端侧离线语音识别与严格的零联网隐私边界。

Android 壳层与设置框架衍生自 [fcitx5-android](https://github.com/fcitx5-android/fcitx5-android)（`0.1.3`），原 C++ `fcitx5` / `libime` 后端已全面替换为 [`rust/`](rust/) 下的独立 Rust 工作区（`nona-pinyin`、`nona-dict`、`nona-lm`、`nona-text`、`nona-user`、`nona-engine`、`nona-jni`、`nona-cli`）。九键、26 键与双拼共用同一份零拷贝二进制词典（`.ndict`）、量化 Kneser-Ney 语言模型（`.nlm`）、OpenCC / 英文 / 拆字查找表（`.ntab`）与本地追加写入词频日志（WAL）。

## 主要特性

- **纯 Rust 零拷贝 `mmap` 引擎（`rust/`）**
  - 直接 `mmap` 加载词典与语言模型（冷启动约 0.1 ms，匿名内存 RSS 约 2.1 MB），结合 O(1) popcount T9 数字 Trie 与音节 CSR Trie，实现低延迟增量解码与严格的前向/退格一致性。
  - 支持九键 T9（含单键 `zh/ch/sh` 简拼、全拼+简拼混输、尾段前缀补全与左栏滚动音节锁定）、26 键全拼、双拼（小鹤、自然码、微软、智能 ABC、紫光、拼音加加）、14 组模糊音、`u` 模式拆字反查以及 26 键英文补全与拼写纠错。
  - 内置 OpenCC 简繁转换（`S2T` / `S2TW` / `S2TWP` / `S2HK` / `T2S`），顶栏与快捷设置一键切换简/繁，具体简繁变体在设置中独立指定。
  - 支持非抢占式九键中英混输（约 1,600 条规范大小写高频英文与缩写）与纯内存前文下词联想（密码框、邮箱、网址及禁止个性化学习字段自动关闭）。
- **端侧外挂词库编译与个人词库管理**
  - 应用内直接导入 Rime `.dict.yaml` / `.zip`、搜狗 `.scel`、`.dict` 或 TSV 词表并在端侧即时编译为 `.ndict`。
  - 个人词库管理（个人词条 + 自定义短语双标签页），支持按来源筛选（全部 / 自造词 / 提权词）、按权重/频次/最近排序、词条编辑、单条词频重置及按时间窗口（1 小时 / 24 小时 / 7 天）清除学习记录。
- **单画布键盘与原生 Material 3 界面**
  - 基于单画布 `KeyboardCanvasView` 渲染，支持自定义一级工具栏、5×3 快捷设置网格、九键长按 `abc2ABC` 弹出选择、自定义九键/数字左栏快捷符号、三栏展开候选窗（左栏音节与单字筛选 + 中间自适应网格 + 右侧翻页/退格/换行）、剪贴板敏感项遮罩与 Emoji/符号/颜文字面板。
  - 内置 36 套浅/深主题与 Material You 动态取色，支持自定义字体导入与实时键盘预览。
- **可选端侧离线语音输入（`sherpa-onnx`，Full 变体）**
  - 顶栏内联听写交互（不遮挡键盘），支持长按空格松手精修或点击工具栏开关连续听写。
  - 两段式本地识别：流式 Zipformer 实时上字 + 松手后可选 SenseVoiceSmall 精修，自动注入个人词库与自定义短语热词。
  - 提供 **Full**（含离线语音运行时）与 **Lite**（不含语音运行时、体积更小）两种构建变体；语音模型通过系统文件选择器（SAF）离线导入，无需存储或网络权限。

## 隐私边界与验证

每次本地打包或 CI 构建均强制执行 [`scripts/check_apk_privacy.sh`](scripts/check_apk_privacy.sh) 白名单门禁：

- **无任何联网权限**：不声明 `INTERNET`、`ACCESS_NETWORK_STATE` 等网络权限。
- **严格权限白名单**：仅允许 `VIBRATE`、`POST_NOTIFICATIONS`、`RECORD_AUDIO`（仅用于端侧离线语音识别）以及应用自有签名权限。
- **禁用云端自动备份**：编译后清单强制校验 `android:allowBackup="false"`。
- **敏感输入框保护**：密码框、邮箱、网址及 `IME_FLAG_NO_PERSONALIZED_LEARNING` 场景自动关闭词频学习、剪贴板监听与前文上下文提取。

## 从源码构建

### 环境依赖

- JDK 17
- Android SDK：Build-Tools `36.1.0`、NDK `28.0.13004108`
- Rust stable 工具链及 Android 编译目标（`aarch64-linux-android`、`armv7-linux-androideabi`、`x86_64-linux-android`）、`cargo-ndk`
- `zstd`（用于解压基础语料压缩包）

### 构建步骤

```bash
git clone https://github.com/Rui-Fang/nona-ime.git
cd nona-ime

# 1. 编译 Rust JNI 动态库与零拷贝 mmap 资源（.ndict / .nlm / .ntab）
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.0.13004108"
bash scripts/build_v2_rust_and_assets.sh --abis arm64-v8a

# 2. 下载并校验 sherpa-onnx AAR（2.0.4，Full 变体需要）
mkdir -p app/libs
curl -fL -o app/libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar \
  https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar
echo "0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087  app/libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar" | sha256sum -c -

# 3. 编译 Full 与 Lite APK
./gradlew :app:assembleFullDebug :app:assembleFullRelease :app:assembleLiteRelease -PbuildABI=arm64-v8a

# 4. 执行隐私与包名门禁检查
bash scripts/check_apk_privacy.sh app/build/outputs/apk/full/release/*arm64-v8a-release*.apk online.rayf.nonaime
```

### 离线语音模型导入（可选，Full 变体）

为控制安装包体积，APK 内不预置大模型权重。如需启用离线语音：

1. 获取对应的 `sherpa-onnx` INT8 流式模型（Zipformer 中英）和/或精修模型（SenseVoiceSmall）压缩包。
2. 在 **Nona 输入法 → 虚拟键盘 → 导入本地语音模型包 (.zip)**（或「一键部署默认双语音模型」）中通过系统文件选择器导入即可，也可用 `scripts/push_voice_models.ps1` / `scripts/push_voice_models_wsl.sh` 通过 ADB 推送。

## 自动编译与发布（GitHub Actions）

- **持续集成与 `nightly` 滚动预发布（[`.github/workflows/ci.yml`](.github/workflows/ci.yml)）**：每次推送到 `main` 自动执行 Rust 与 JVM 单元测试、编译已签名 `arm64-v8a` Full & Lite APK、校验隐私门禁与签名，并同步更新 [GitHub Releases](https://github.com/Rui-Fang/nona-ime/releases) 上的 `nightly` Pre-release。
- **正式版本发布（[`.github/workflows/release.yml`](.github/workflows/release.yml)）**：推送 `v*` 标签时运行全部测试、隐私门禁与 `apksigner` 验签，编译已签名的 `arm64-v8a` 与 `armeabi-v7a` Full & Lite APK，自动发布至 GitHub Releases 并附带 `SHA256SUMS.txt`。
- **正式发布签名证书 SHA-256 指纹**：`30:C3:5B:A1:6D:2D:63:51:31:5B:49:15:24:BE:1A:BA:9C:4D:C9:CA:59:EF:D0:41:42:2B:53:12:A4:38:27:8C`。

## 测试与压测

- **Rust 工作区单元测试**：`(cd rust && cargo test --workspace)`
- **JVM 单元测试**：`./gradlew :app:testFullDebugUnitTest -PbuildABI=arm64-v8a`
- **Rust T9 冒烟与延迟/准确率基准**：
  ```bash
  (cd rust && cargo run --release -p nona-cli -- smoke ../app/src/main/assets/nona)
  (cd rust && cargo run --release -p nona-cli -- bench ../app/src/main/assets/nona /path/to/zh_t9_bench_v1.tsv)
  ```

## 上游致谢与开源协议

Nona 输入法遵循 **LGPL-2.1-or-later** 协议开源（见 [`LICENSE`](LICENSE)）。

- Android 输入法壳层、主题系统与 Gradle 构建约定衍生自 [fcitx5-android](https://github.com/fcitx5-android/fcitx5-android)（`0.1.3`，**LGPL-2.1-or-later**）。
- 基础词典与语言模型编译自 [libime](https://github.com/fcitx/libime) 公开语料及 [OpenCC](https://github.com/BYVoid/OpenCC)（`1.4.2`，**Apache-2.0**）转换词表。
- 端侧离线语音运行时使用 [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)（`2.0.4`，**Apache-2.0**）。

完整第三方组件与许可证信息见 [`NOTICE.md`](NOTICE.md) 及应用内「关于 → 开源许可证」。
