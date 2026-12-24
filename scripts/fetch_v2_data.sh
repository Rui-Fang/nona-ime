#!/usr/bin/env bash
set -euo pipefail

DEST="${1:-/root/nona_v2_raw}"
mkdir -p "$DEST/tarballs" "$DEST/extracted" "$DEST/opencc" "$DEST/rime-ice" "$DEST/chewing-data" "$DEST/wanxiang/dicts" "$DEST/minimind3"

fetch_and_verify() {
  local url="$1"
  local file="$2"
  local sha="$3"
  local path="$DEST/tarballs/$file"
  if [ ! -f "$path" ]; then
    echo "Downloading $file..."
    curl -fL --retry 3 -o "$path" "$url"
  fi
  if [ -n "$sha" ]; then
    echo "$sha  $path" | sha256sum -c -
  else
    sha256sum "$path"
  fi
}

fetch_and_verify \
  "https://download.fcitx-im.org/data/lm_sc.arpa-20260629.tar.zst" \
  "lm_sc.arpa-20260629.tar.zst" \
  "06808333b9173e5374cf2cb5afc12d08f5625bf9abb536489cac376fc05f2e7f"

fetch_and_verify \
  "https://download.fcitx-im.org/data/dict-20260703.tar.zst" \
  "dict-20260703.tar.zst" \
  "c686cab6df8964c48d596f57d205bac31fc72870b06a83017e44503df8c09697"

fetch_and_verify \
  "https://download.fcitx-im.org/data/py_stroke-20250329.tar.gz" \
  "py_stroke-20250329.tar.gz" \
  "c1a7ca7225d3614ab83353fc827503006a980447762018f53760425d7b5303a6"

fetch_and_verify \
  "https://download.fcitx-im.org/data/en_dict-20121020.tar.gz" \
  "en_dict-20121020.tar.gz" \
  "c44a5d7847925eea9e4d2d04748d442cd28dd9299a0b572ef7d91eac4f5a6ceb"

fetch_and_verify \
  "https://github.com/BYVoid/OpenCC/archive/refs/tags/ver.1.4.2.tar.gz" \
  "opencc-ver.1.4.2.tar.gz" \
  "8e5f5cf7fe195bd9b9be851adc9738c1ef7dc5c24441dd5878a56db4087a9a70"

fetch_and_verify \
  "https://github.com/iDvel/rime-ice/archive/a324536f15d62f0f46315c4ee93f58d01d294342.tar.gz" \
  "rime-ice-a324536f15d6.tar.gz" \
  "ddcac42009c808af9dd9e193bf3857729c4bce07824a102527df218265280b15"

fetch_and_verify \
  "https://github.com/chewing/libchewing-data/archive/c44e81aef24b06f1509f19e1be54c99812d0c43f.tar.gz" \
  "libchewing-data-c44e81aef24b.tar.gz" \
  "8a3847b7f4b2d5493b0abbbffcd409c1844703e10b6a31572abc1a3ceb5017b3"

fetch_and_verify \
  "https://raw.githubusercontent.com/amzxyz/rime-wanxiang-data/eeff2a4d101981c99def6cb5a569e89f020120b7/dicts/zi.dict.yaml" \
  "wanxiang-eeff2a4-zi.dict.yaml" \
  "72d19be950e11a71688b1991534f35ddc9a56fcbf6692baa7524cdf8be478777"

fetch_and_verify \
  "https://raw.githubusercontent.com/amzxyz/rime-wanxiang-data/eeff2a4d101981c99def6cb5a569e89f020120b7/dicts/jichu.dict.yaml" \
  "wanxiang-eeff2a4-jichu.dict.yaml" \
  "44b1c395196dd25c8ae04b6d42ddd5fa96df839c903d5fb1d32d35696d77b25e"

fetch_and_verify \
  "https://huggingface.co/jingyaogong/minimind-3/resolve/f92512d4cd6142fa9acc0d6022375049a8974bf6/config.json" \
  "minimind3-f92512d-config.json" \
  "efcfa39ede9bbb5b64ded2bb90969e4b840f0f9e1e36725d386acb7eca1c6d05"

fetch_and_verify \
  "https://huggingface.co/jingyaogong/minimind-3/resolve/f92512d4cd6142fa9acc0d6022375049a8974bf6/tokenizer.json" \
  "minimind3-f92512d-tokenizer.json" \
  "71f32c68cf63a15355a8fc171b7594b3d41870fe0ddb54fc6aefa55f73a4a668"

fetch_and_verify \
  "https://huggingface.co/jingyaogong/minimind-3-pytorch/resolve/edba70ec15e06bc4280fbb96ac3383d73a7eab91/pretrain_768.pth" \
  "minimind3-edba70e-pretrain_768.pth" \
  "0191958e7a96ef7cd1e443d379dc2ebea90cfea72cc4450fbcb4a7b87ff945f6"

if [ ! -f "$DEST/extracted/lm_sc.arpa" ]; then
  echo "Extracting lm_sc.arpa..."
  tar --zstd -xf "$DEST/tarballs/lm_sc.arpa-20260629.tar.zst" -C "$DEST/extracted"
fi
if [ ! -f "$DEST/extracted/dict_sc.txt" ]; then
  echo "Extracting dict_sc.txt & dict_extb.txt..."
  tar --zstd -xf "$DEST/tarballs/dict-20260703.tar.zst" -C "$DEST/extracted"
fi
if [ ! -f "$DEST/extracted/py_stroke.mb" ]; then
  echo "Extracting py_stroke.mb..."
  tar -xzf "$DEST/tarballs/py_stroke-20250329.tar.gz" -C "$DEST/extracted"
fi
if [ ! -f "$DEST/extracted/en_dict.txt" ]; then
  echo "Extracting en_dict.txt..."
  tar -xzf "$DEST/tarballs/en_dict-20121020.tar.gz" -C "$DEST/extracted"
fi
if [ ! -f "$DEST/opencc/STPhrases.txt" ]; then
  echo "Extracting OpenCC dictionaries..."
  tar -xzf "$DEST/tarballs/opencc-ver.1.4.2.tar.gz" --strip-components=3 -C "$DEST/opencc" "OpenCC-ver.1.4.2/data/dictionary"
fi
if [ ! -f "$DEST/rime-ice/cn_dicts/base.dict.yaml" ]; then
  echo "Extracting rime-ice dictionaries..."
  tar -xzf "$DEST/tarballs/rime-ice-a324536f15d6.tar.gz" --strip-components=1 -C "$DEST/rime-ice"
fi
if [ ! -f "$DEST/chewing-data/dict/chewing/tsi.csv" ]; then
  echo "Extracting libchewing-data Taiwan dictionary..."
  tar -xzf "$DEST/tarballs/libchewing-data-c44e81aef24b.tar.gz" --strip-components=1 -C "$DEST/chewing-data"
fi
if [ ! -f "$DEST/wanxiang/dicts/zi.dict.yaml" ]; then
  cp "$DEST/tarballs/wanxiang-eeff2a4-zi.dict.yaml" "$DEST/wanxiang/dicts/zi.dict.yaml"
fi
if [ ! -f "$DEST/wanxiang/dicts/jichu.dict.yaml" ]; then
  cp "$DEST/tarballs/wanxiang-eeff2a4-jichu.dict.yaml" "$DEST/wanxiang/dicts/jichu.dict.yaml"
fi
if [ ! -f "$DEST/minimind3/config.json" ]; then
  cp "$DEST/tarballs/minimind3-f92512d-config.json" "$DEST/minimind3/config.json"
fi
if [ ! -f "$DEST/minimind3/tokenizer.json" ]; then
  cp "$DEST/tarballs/minimind3-f92512d-tokenizer.json" "$DEST/minimind3/tokenizer.json"
fi
if [ ! -f "$DEST/minimind3/pretrain_768.pth" ]; then
  cp "$DEST/tarballs/minimind3-edba70e-pretrain_768.pth" "$DEST/minimind3/pretrain_768.pth"
fi

ls -lh "$DEST/extracted"
ls -lh "$DEST/rime-ice/cn_dicts"
ls -lh "$DEST/chewing-data/dict/chewing/tsi.csv"
ls -lh "$DEST/wanxiang/dicts"
ls -lh "$DEST/minimind3"
echo "FETCH_V2_DATA_OK"
