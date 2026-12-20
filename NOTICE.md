# Third-Party Notices & Upstream Attribution

Nona IME (`online.rayf.nonaime`) is distributed under the **GNU Lesser General Public License v2.1 or later (LGPL-2.1-or-later)**, matching its upstream `fcitx5-android` foundation.

## Core Upstream Components & Data Sources

| Component | Upstream Repository | License | Usage in Nona IME |
| :--- | :--- | :--- | :--- |
| `fcitx5-android` (`0.1.3`) | https://github.com/fcitx5-android/fcitx5-android | LGPL-2.1-or-later | Android IME service shell, themes, settings UI infrastructure, Gradle conventions |
| `libime` data tarballs | https://github.com/fcitx/libime | LGPL-2.1-or-later | Upstream Chinese Pinyin dictionary, stroke table, English dictionary, and ARPA language model compiled into zero-copy `.ndict` / `.nlm` / `.ntab` assets at build time |
| `OpenCC` (`1.4.2`) | https://github.com/BYVoid/OpenCC | Apache-2.0 | Simplified/Traditional Chinese conversion dictionary tables compiled into `opencc.ntab` at build time |
| `sherpa-onnx` (`2.0.4`) | https://github.com/k2-fsa/sherpa-onnx | Apache-2.0 | On-device offline speech recognition runtime (Full flavor only; downloaded & SHA-256 verified at build time) |

All original upstream copyright notices and SPDX headers have been preserved in source files.
