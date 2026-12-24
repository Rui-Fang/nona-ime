# Third-Party Notices & Upstream Attribution

Nona IME (`online.rayf.nonaime`) is distributed as a combined work under the **GNU General Public License v3.0 or later (GPL-3.0-or-later)** (upgraded from `LGPL-2.1-or-later` pursuant to Section 3 of LGPL-2.1 to incorporate `iDvel/rime-ice`).

## Core Upstream Components & Data Sources

| Component | Upstream Repository | License | Usage in Nona IME |
| :--- | :--- | :--- | :--- |
| `fcitx5-android` (`0.1.3`) | https://github.com/fcitx5-android/fcitx5-android | LGPL-2.1-or-later | Android IME service shell, themes, settings UI infrastructure, Gradle conventions |
| `libime` data tarballs | https://github.com/fcitx/libime | LGPL-2.1-or-later | Upstream Chinese Pinyin pronunciation probabilities, stroke table, English dictionary, and 3-gram ARPA language model (`lm_sc.arpa`) compiled into zero-copy `.ndict` / `.nlm` / `.ntab` assets at build time |
| `rime-ice` (`a324536`) | https://github.com/iDvel/rime-ice | GPL-3.0-or-later | Modern Simplified Chinese lexicon (`8105`, `base`, `ext`, `others`, `41448`) quantile-calibrated with `lm_sc.arpa` and compiled into `base.ndict` / `base.nlm` at build time |
| `rime-wanxiang-data` (`eeff2a4`) | https://github.com/amzxyz/rime-wanxiang-data | CC-BY-4.0 | Modern Chinese spoken frequency statistics and lexicon (`dicts/zi.dict.yaml`, `dicts/jichu.dict.yaml`) used for OOV entity selection, high-frequency spoken phrase calibration, and compound bigram mining compiled into `base.ndict` / `base.nlm` at build time |
| `libchewing-data` (`c44e81a`) | https://github.com/chewing/libchewing-data | LGPL-2.1-or-later | Taiwan Traditional Chinese lexicon & corpus frequencies (`dict/chewing/tsi.csv`) compiled into the auto-mounted `tw_extra.ndict` overlay at build time |
| `OpenCC` (`1.4.2`) | https://github.com/BYVoid/OpenCC | Apache-2.0 | Simplified/Traditional Chinese conversion tables (`opencc.ntab`) and TW/HK regional phrase tables (`TWPhrasesRev.txt`, `HKPhrasesRev.txt`) |
| `MiniMind3-Pretrain` (`f92512d` / `edba70e`) | https://huggingface.co/jingyaogong/minimind-3 | Apache-2.0 | 64M-parameter Chinese causal language model (`pretrain_768.pth`, `config.json`, `tokenizer.json`) quantized to Q4_0/Q8_0 zero-copy `base.nnlm` at build time for offline on-device long-sentence neural rescoring |
| `sherpa-onnx` (`2.0.4`) | https://github.com/k2-fsa/sherpa-onnx | Apache-2.0 | On-device offline speech recognition runtime (downloaded & SHA-256 verified at build time) |

All original upstream copyright notices and SPDX headers have been preserved in source files.
