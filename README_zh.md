# Nona 输入法（Nona IME）

[![Build & Privacy Gate](https://github.com/Rui-Fang/nona-ime/actions/workflows/ci.yml/badge.svg)](https://github.com/Rui-Fang/nona-ime/actions/workflows/ci.yml)

[English README](README.md)

**Nona 输入法**（包名 `online.rayf.nonaime`）是一款面向 Android 的纯离线中文输入法，基于纯 Rust 零拷贝 `mmap` 拼音解码与端侧神经重排引擎构建，聚焦原生九键（T9）输入体验，同时支持 26 键全拼、双拼、可选端侧离线语音识别与严格的零联网隐私边界。

Android 壳层与设置框架衍生自 [fcitx5-android](https://github.com/fcitx5-android/fcitx5-android)（`0.1.3`），原 C++ `fcitx5` / `libime` 后端已全面替换为 [`rust/`](rust/) 下的独立 Rust 工作区（`nona-pinyin`、`nona-dict`、`nona-lm`、`nona-text`、`nona-user`、`nona-nn`、`nona-engine`、`nona-jni`、`nona-cli`）。九键、26 键与双拼共用同一套零拷贝二进制词典（`.ndict`）、3-gram Kneser-Ney 语言模型（`.nlm`）、量化字级神经重排模型（`.nnlm`）、OpenCC / 英文 / 拆字查找表（`.ntab`）与本地追加写入词频日志（WAL）。

## 界面预览

<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/media/nona_demo.gif" alt="Nona 输入法交互演示" width="270" /><br />
      <sub>实机交互演示：九键输入、两行长按弹窗、展开单字网格、快捷设置</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/media/t9_light.png" alt="九键中文输入（Nona Light）" width="270" /><br />
      <sub>九键拼音输入（浅色主题）</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/media/t9_popup.png" alt="两行长按方向选字弹窗与下滑切大小写" width="270" /><br />
      <sub>两行长按方向选字与下滑切大小写</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="33%">
      <img src="docs/media/t9_dark.png" alt="九键中文输入（Nona Dark）" width="270" /><br />
      <sub>九键拼音输入（深色主题）</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/media/expanded_candidates.png" alt="三栏展开候选窗与单字筛选" width="270" /><br />
      <sub>三栏展开候选窗与无上限单字筛选</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/media/quick_settings.png" alt="5x3 快捷设置面板" width="270" /><br />
      <sub>5×3 快捷设置网格</sub>
    </td>
  </tr>
</table>

<table>
  <tr>
    <td align="center" width="50%">
      <img src="docs/media/settings_home.png" alt="Material 3 设置首页" width="250" /><br />
      <sub>Material 3 原生设置首页</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/media/theme_gallery.png" alt="主题外观与实时键盘预览" width="250" /><br />
      <sub>主题外观与实时九键预览</sub>
    </td>
  </tr>
</table>

## 主要特性

- **纯 Rust 零拷贝 `mmap` 引擎与现代 3-gram 语言模型（`rust/`）**
  - 直接 `mmap` 加载资源并启用 `MADV_RANDOM`，所有 `NDICT002` 词典均基于打包语言模型直接编译对齐（`matches_lm() == true` 与预排序 Top-K LM 索引）：`base.ndict`（约 131 万词条，融合 `libime`、雾凇拼音 `rime-ice` 与万象词库 `rime-wanxiang-data`）配合自训练现代中文混合 3-gram Modified Kneser-Ney 语言模型 `base.nlm`（`modern_kb_040.nlm`，52.4 万词表 / 784 万 2-gram / 154 万 3-gram）。
  - 结合 O(1) popcount T9 数字 Trie、音节 CSR Trie 与多通道简拼解码，实现低延迟增量解码与严格的前向/退格状态一致性。
  - 长句（≥ 5 字）候选分槽展示：首位仅保留 1 条最佳整句，紧接着展示 2–4 字前缀切分词、备选短词与单字，避免长句截断变体刷屏候选条与展开网格。
- **端侧字级神经重排（`nona-nn`）**
  - 纯 Rust 零拷贝 `mmap` 运行 `base.nnlm`（`nona_char_15m_s2.nnlm`，10.5 MB，15M 参数 8 层 GQA 字级因果 Transformer，8,192 字词表，Q4_0 权重 + Q8_0 嵌入，经 Candidate-Balanced DPO 面向 T9/拼音候选重排微调）。
  - 内置 ARMv8.6 `i8mm`（`smmla`）、ARMv8.2 `dotprod`、ARM64 NEON 与 x86_64 AVX2 SIMD 算子，支持前缀树批处理、持久 KV 树缓存与可选的神经引导束搜索。
  - 神经重排在 Android `THREAD_PRIORITY_BACKGROUND`（`SP_BACKGROUND`）后台线程异步执行，配合击键节奏自适应防抖（`115–195 ms`）、单键屏蔽与活跃点击/滚动保护，不阻塞按键也不误吞点选。
- **多布局输入、混输与离线输入辅助**
  - 支持九键 T9（单键 `zh/ch/sh` 简拼、全拼+简拼混输、尾段前缀补全与左栏滚动音节锁定）、26 键全拼、可选双拼（小鹤、自然码、微软、智能 ABC、紫光、拼音加加；支持在设置中关闭）、14 组模糊音、无上限全量单字候选与 `u` 模式拆字反查。
  - 支持九键与 26 键中英混输，以及可开关的 26 键英文单词补全、空格自动纠错（按一次退格撤销）、英文句首自动大写与双空格句号。
  - 离线学习型逐键 2D 触控坐标漂移修正（含九键接缝保护，可在设置中开关或重置）。
  - 支持输入框前文上下文建模（本地 40 字尾段镜像 + 编辑器前文）、PMI 下词联想、延迟写入学习（上屏后立刻回删不计入词库）、数字/字母后智能半角 `.` / `:`、动态本地日期/时间/星期候选（如 `今天` / `日期` / `时间`）、离线 Emoji 搜索（支持中文/拼音/英文）与候选条 Emoji 推荐、滑动删除一键撤销。
  - 内置 OpenCC 简繁转换（`S2T` / `S2TW` / `S2TWP` / `S2HK` / `T2S`），切换至台湾（`S2TW`/`S2TWP`）或香港（`S2HK`）模式时自动零拷贝挂载区域增量词库（`tw_extra.ndict` 基于 `libchewing-data` 与 OpenCC 构建、`hk_extra.ndict`），切回简体时立即卸载。
- **端侧外挂词库编译与个人词库管理**
  - 应用内直接导入 Rime `.dict.yaml` / `.zip`、搜狗 `.scel`、`.dict` 或 TSV 词表并在端侧即时编译为 `.ndict`。
  - 个人词库管理（个人词条 + 自定义短语双标签页），支持按来源筛选、按权重/频次/最近排序、词条编辑、单条重置、时间衰减及按窗口（1 小时 / 24 小时 / 7 天）清理学习记录。
- **单画布键盘与原生 Material 3 界面**
  - 基于单画布 `KeyboardCanvasView` 渲染，支持自定义一级工具栏（含收起键盘按钮、统一图标视觉尺寸）、5×3 快捷设置网格（支持跟随无边框按键样式）、Gboard 风格两行九键长按方向弹出选字（支持下滑切大小写）、按键上滑快捷符号、26 键按键气泡预览、首候选加粗/高亮开关、Android 11+ 顶栏内联自动填充建议（密码管理器与短信验证码）、三栏展开候选窗、剪贴板敏感项遮罩与 Emoji/符号/颜文字面板。
  - 内置 36 套浅/深主题与 Material You 动态取色，支持自定义字体导入与实时键盘预览。
- **可选端侧离线语音输入（`sherpa-onnx`）**
  - 顶栏内联听写交互（不遮挡键盘），支持长按空格松手精修或点击工具栏开关连续听写。
  - 两段式本地识别：流式 Zipformer 实时上字 + 松手后可选 SenseVoiceSmall 精修，自动注入个人词库与自定义短语热词，并随当前键盘简繁/地区变体模式自动转换语音输出。
  - **一键部署默认双语音模型**提供 Pass 1（Zipformer INT8）与 Pass 2（SenseVoiceSmall INT8）直链下载，并通过系统文件选择器（SAF）批量导入（`.zip` / `.tar.bz2` / `.tar.gz` / `.tar`），无需存储或网络权限。

## 隐私边界与验证

每次本地打包或 CI 构建均强制执行 [`scripts/check_apk_privacy.sh`](scripts/check_apk_privacy.sh) 白名单门禁：

- **无任何联网权限**：不声明 `INTERNET`、`ACCESS_NETWORK_STATE` 等网络权限。
- **严格权限与导出组件白名单**：仅允许 `VIBRATE`、`POST_NOTIFICATIONS`、`RECORD_AUDIO`（仅用于端侧离线语音识别）三项权限及 2 个导出组件（`MainActivity`、`NonaInputMethodService`）。
- **禁用云端自动备份**：编译后清单强制校验 `android:allowBackup="false"`。
- **敏感输入框保护**：密码框、邮箱、网址及 `IME_FLAG_NO_PERSONALIZED_LEARNING` 场景自动关闭词频学习与前文上下文提取；密码框同时禁用 26 键按键气泡预览、语音输入与剪贴板建议。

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

# 1. 拉取带 SHA-256 校验的基础语料与 v3 预训练模型（models-v3-r1），
#    编译对齐后的 NDICT002 资源（.ndict / .nlm / .nnlm / .ntab）、运行冒烟测试并编译 Rust JNI 动态库
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.0.13004108"
bash scripts/build_v2_rust_and_assets.sh --abis arm64-v8a

# 2. 下载并校验 sherpa-onnx AAR（2.0.4）
mkdir -p app/libs
curl -fL -o app/libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar \
  https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar
echo "0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087  app/libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar" | sha256sum -c -

# 3. 编译 APK
./gradlew :app:assembleDebug :app:assembleRelease -PbuildABI=arm64-v8a

# 4. 执行隐私与包名门禁检查
bash scripts/check_apk_privacy.sh app/build/outputs/apk/release/*arm64-v8a-release*.apk online.rayf.nonaime
```

### 离线语音模型导入（可选）

为控制安装包体积，APK 内不预置语音识别大模型权重。如需启用离线语音：

1. 打开 **Nona 输入法 → 键盘与候选 → 一键部署默认双语音模型**，点击直链在浏览器下载 Pass 1（流式 Zipformer INT8）和/或 Pass 2（SenseVoiceSmall INT8）压缩包。
2. 返回同一弹窗点击 **导入已下载压缩包**，通过系统文件选择器一次导入一个或两个 `.tar.bz2` / `.zip` 压缩包（也可用 `scripts/push_voice_models.ps1` / `scripts/push_voice_models_wsl.sh` 通过 ADB 推送）。

## 自动编译与发布（GitHub Actions）

- **持续集成与 `nightly` 滚动预发布（[`.github/workflows/ci.yml`](.github/workflows/ci.yml)）**：每次推送到 `main` 自动执行 Rust 单元测试、`nona-cli smoke`、JVM 单元测试与 Release lint，编译已签名 `arm64-v8a` APK、校验隐私门禁与签名，并同步更新 [GitHub Releases](https://github.com/Rui-Fang/nona-ime/releases) 上的 `nightly` Pre-release。
- **正式版本发布（[`.github/workflows/release.yml`](.github/workflows/release.yml)）**：推送 `v*` 标签时运行全部测试、隐私门禁与 `apksigner` 验签，编译已签名的 `arm64-v8a` 与 `armeabi-v7a` APK，自动发布至 GitHub Releases 并附带 `SHA256SUMS.txt`。
- **预训练模型资产（`models-v3-r1`）**：`modern_kb_040.nlm` 与 `nona_char_15m_s2.nnlm` 托管在专用模型发布 [`models-v3-r1`](https://github.com/Rui-Fang/nona-ime/releases/tag/models-v3-r1)，并在 [`scripts/fetch_v2_data.sh`](scripts/fetch_v2_data.sh) 中以 SHA-256 锁定。
- **正式发布签名证书 SHA-256 指纹**：`30:C3:5B:A1:6D:2D:63:51:31:5B:49:15:24:BE:1A:BA:9C:4D:C9:CA:59:EF:D0:41:42:2B:53:12:A4:38:27:8C`。

## 测试与离线评测

- **Rust 工作区单元测试**：`(cd rust && cargo test --workspace)`
- **JVM 单元测试与 Release lint**：`./gradlew :app:testDebugUnitTest :app:lintRelease -PbuildABI=arm64-v8a`
- **Rust T9 冒烟与 v3 离线基准评测（`benchmark/datasets/zh_ime_bench_v3.jsonl`）**：
  ```bash
  (cd rust && cargo run --release -p nona-cli -- smoke ../app/src/main/assets/nona)
  (cd rust && cargo run --release -p nona-cli -- eval-v3 ../app/src/main/assets/nona ../benchmark/datasets/zh_ime_bench_v3.jsonl --split test --mode t9 --neural --neural-gate contextual --neural-min-chars 3 --neural-topk 16 --neural-beta 700 --neural-beam 0)
  ```

### 冻结 T9 离线评测对比（`zh_ime_bench_v3` `test` 集，`N = 1,236`，桌面 x86_64）

| 版本 / 模型栈 | `base.nnlm` 体积 | Sent@1 | Recall@5 | PrefixHit@3 | 按键 P50 / P95 | 重排 P50 / P95 | 回删失配 |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `v0.5.2`（`libime` LM + `MiniMind3`，`legacy k=8`） | 37.0 MB | 49.76% | 64.56% | 78.41% | 0.18 / 1.42 ms | 13.61 / 27.43 ms | 0 |
| `v0.6.1`（`modern_kb_040.nlm` + 对齐 `NDICT002` + `nona_char_15m_s2.nnlm`，`B=0`） | 10.5 MB | **58.01%** | **70.87%** | **82.70%** | **0.18 / 1.17 ms** | **5.25 / 13.84 ms** | **0** |

## 上游致谢与开源协议

Nona 输入法遵循 **GPL-3.0-or-later** 协议开源（见 [`LICENSE`](LICENSE)）。

- Android 输入法壳层、主题系统与 Gradle 构建约定衍生自 [fcitx5-android](https://github.com/fcitx5-android/fcitx5-android)（`0.1.3`，**LGPL-2.1-or-later**）。
- 基础词典、区域增量词库与语言模型编译自 [libime](https://github.com/fcitx/libime) 公开语料（**LGPL-2.1-or-later**）、[雾凇拼音 rime-ice](https://github.com/iDvel/rime-ice)（**GPL-3.0-or-later**）、[万象词库 rime-wanxiang-data](https://github.com/amzxyz/rime-wanxiang-data)（**CC-BY-4.0**）、[新酷音词库 libchewing-data](https://github.com/chewing/libchewing-data)（**LGPL-2.1-or-later**）及 [OpenCC](https://github.com/BYVoid/OpenCC)（`1.4.2`，**Apache-2.0**）转换词表。
- 端侧离线语音运行时使用 [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)（`2.0.4`，**Apache-2.0**）。

完整第三方组件与许可证信息见 [`NOTICE.md`](NOTICE.md) 及应用内「关于 → 开源许可证」。
