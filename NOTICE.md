# Third-Party Notices & Upstream Attribution

Nona IME (`online.rayf.nonaime`) is distributed as a combined work under the **GNU General Public License v3.0 or later (GPL-3.0-or-later)** (upgraded from `LGPL-2.1-or-later` pursuant to Section 3 of LGPL-2.1 to incorporate `iDvel/rime-ice`).

## Core Upstream Components & Data Sources

| Component | Upstream Repository | License | Usage in Nona IME |
| :--- | :--- | :--- | :--- |
| `fcitx5-android` (`0.1.3`) | https://github.com/fcitx5-android/fcitx5-android | LGPL-2.1-or-later | Android IME service shell, themes, settings UI infrastructure, Gradle conventions |
| `libime` data tarballs | https://github.com/fcitx/libime | LGPL-2.1-or-later | Upstream Chinese Pinyin pronunciation probabilities, stroke table, English dictionary, and baseline 3-gram probabilities blended into `base.ndict` / `base.nlm` / `.ntab` assets |
| `rime-ice` (`a324536`) | https://github.com/iDvel/rime-ice | GPL-3.0-or-later | Modern Simplified Chinese lexicon (`8105`, `base`, `ext`, `others`, `41448`) compiled into `base.ndict` aligned against `base.nlm` at build time |
| `rime-wanxiang-data` (`eeff2a4`) | https://github.com/amzxyz/rime-wanxiang-data | CC-BY-4.0 | Modern Chinese spoken frequency statistics and lexicon (`dicts/zi.dict.yaml`, `dicts/jichu.dict.yaml`) used for OOV entity selection and high-frequency spoken phrase coverage in `base.ndict` |
| `libchewing-data` (`c44e81a`) | https://github.com/chewing/libchewing-data | LGPL-2.1-or-later | Taiwan Traditional Chinese lexicon & corpus frequencies (`dict/chewing/tsi.csv`) compiled into the auto-mounted `tw_extra.ndict` overlay at build time |
| `OpenCC` (`1.4.2`) | https://github.com/BYVoid/OpenCC | Apache-2.0 | Simplified/Traditional Chinese conversion tables (`opencc.ntab`) and TW/HK regional phrase tables (`TWPhrasesRev.txt`, `HKPhrasesRev.txt`) |
| `sherpa-onnx` (`2.0.4`) | https://github.com/k2-fsa/sherpa-onnx | Apache-2.0 | On-device offline speech recognition runtime (downloaded & SHA-256 verified at build time) |

## Project-Trained Model Assets (`models-v3-r1`)

Starting in `v0.6.0`, the bundled `base.nlm` (`modern_kb_040.nlm`) and `base.nnlm` (`nona_char_15m_s2.nnlm`) are trained specifically for Nona IME's T9/Pinyin decoding stack and hosted as SHA-256-verified build assets under [`models-v3-r1`](https://github.com/Rui-Fang/nona-ime/releases/tag/models-v3-r1). The legacy `scripts/build_nnlm.py` converter remains in the repository for optional conversion of external Apache-2.0 causal LM checkpoints such as `MiniMind3-Pretrain`.

All original upstream copyright notices and SPDX headers have been preserved in source files.
