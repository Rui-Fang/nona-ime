# Third-Party Notices & Upstream Attribution

Nona IME (`online.rayf.nonaime`) is distributed under the **GNU Lesser General Public License v2.1 or later (LGPL-2.1-or-later)**, matching its upstream Fcitx5 and libime foundations.

## Core Upstream Components

| Component | Upstream Repository | License | Usage in Nona IME |
| :--- | :--- | :--- | :--- |
| `fcitx5-android` (`0.1.3`) | https://github.com/fcitx5-android/fcitx5-android | LGPL-2.1-or-later | Android IME service, Kotlin frontend framework, Gradle build logic |
| `libime` | https://github.com/fcitx/libime | LGPL-2.1-or-later | Inlined & extended with native C++ Chinese T9 decoding (`lib/libime/src/main/cpp/libime`) |
| `fcitx5-chinese-addons` | https://github.com/fcitx/fcitx5-chinese-addons | LGPL-2.1-or-later | Inlined & extended with T9 Pinyin engine bindings, mixed English lookup, cursor context, and voice hotword export (`lib/fcitx5-chinese-addons/src/main/cpp/fcitx5-chinese-addons`) |
| `fcitx5` | https://github.com/fcitx/fcitx5 | LGPL-2.1-or-later | Core input method framework (git submodule) |
| `fcitx5-lua` | https://github.com/fcitx/fcitx5-lua | LGPL-2.1-or-later | Lua addon loader (git submodule) |
| `fcitx5-android/prebuilt` | https://github.com/fcitx5-android/prebuilt | Various OSS licenses | Prebuilt native dependencies (`boost`, `libuv`, `opencc`, `zstd`, `libintl-lite`, `lua`) |
| `sherpa-onnx` (`2.0.4`) | https://github.com/k2-fsa/sherpa-onnx | Apache-2.0 | On-device offline speech recognition runtime (downloaded & SHA-256 verified at build time) |

All original upstream copyright notices and SPDX headers have been preserved in source files.
