#!/usr/bin/env python3
"""Offline converter from Rime .dict.yaml (e.g. rime-ice) to libime text/binary .dict.

Features:
- Recursive import_tables resolution with cycle detection and include/exclude filters.
- Full YAML header & columns parsing (text, code, weight, stem).
- Pinyin normalization (ü/u: -> v, lue/nue -> lve/nve, j/q/x/y+v -> u, tone stripping,
  apostrophe normalization) validated against libime's exact 422-syllable canonical table.
- Anti-Cartesian polyphone guard for missing-code entries (strict-unambiguous /
  dominant-only / skip; never computes Cartesian products of polyphonic characters).
- Optional delta filtering against a base libime dictionary (e.g. sc.dict) and optional
  zh_CN.lm vocabulary check so in-LM words never receive an OOV bonus.
- Calibrated log-scaled weight formula:
      b(w) = clip(b_oov + lambda * log10((f(w) + alpha) / (f_ref + alpha)), b_min, b_max)
- Direct compilation via libime_pinyindict with strict zero-skip verification.
"""

from __future__ import annotations

import argparse
import json
import math
import os
import re
import subprocess
import sys
import tempfile
import unicodedata
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Sequence, Set, Tuple

# Exact canonical full-pinyin syllable set accepted by libime::PinyinEncoder
# (verified directly against PinyinEncoder::encodeFullPinyinWithFlags(..., VE_UE)).
LIBIME_VALID_SYLLABLES: frozenset[str] = frozenset(
    """
    a ai an ang ao ba bai ban bang bao bei ben beng bi bian biang biao bie bin bing bo
    bong bu ca cai can cang cao ce cen ceng cha chai chan chang chao che chen cheng chi
    chong chou chu chua chuai chuan chuang chui chun chuo ci cong cou cu cuan cui cun
    cuo da dai dan dang dao de dei den deng di dia dian diao die din ding diu dong dou
    du duan dui dun duo e ei en eng er fa fan fang fei fen feng fiao fo fou fu ga gai
    gan gang gao ge gei gen geng gong gou gu gua guai guan guang gui gun guo ha hai han
    hang hao he hei hen heng hong hou hu hua huai huan huang hui hun huo ji jia jian
    jiang jiao jie jin jing jiong jiu ju juan jue jun ka kai kan kang kao ke kei ken
    keng kong kou ku kua kuai kuan kuang kui kun kuo la lai lan lang lao le lei leng li
    lia lian liang liao lie lin ling liu lo long lou lu luan lun luo lv lve m ma mai man
    mang mao me mei men meng mi mian miao mie min ming miu mo mou mu n na nai nan nang
    nao ne nei nen neng ng ni nia nian niang niao nie nin ning niu nong nou nu nuan nun
    nuo nv nve o ou pa pai pan pang pao pei pen peng pi pian piao pie pin ping po pou pu
    qi qia qian qiang qiao qie qin qing qiong qiu qu quan que qun r ran rang rao re ren
    reng ri rong rou ru rua ruan rui run ruo sa sai san sang sao se sen seng sha shai
    shan shang shao she shei shen sheng shi shou shu shua shuai shuan shuang shui shun
    shuo si song sou su suan sui sun suo ta tai tan tang tao te tei teng ti tian tiao
    tie ting tong tou tu tuan tui tun tuo wa wai wan wang wei wen weng wo wong wu xi xia
    xian xiang xiao xie xin xing xiong xiu xu xuan xue xun ya yan yang yao ye yi yin
    ying yo yong you yu yuan yue yun za zai zan zang zao ze zei zen zeng zha zhai zhan
    zhang zhao zhe zhei zhen zheng zhi zhong zhou zhu zhua zhuai zhuan zhuang zhui zhun
    zhuo zi zong zou zu zuan zui zun zuo
    """.split()
)

# Tone-diacritic mapping (preserving ü so we can convert ü -> v afterwards).
_TONE_CHAR_MAP = str.maketrans(
    {
        "ā": "a", "á": "a", "ǎ": "a", "à": "a",
        "ē": "e", "é": "e", "ě": "e", "è": "e",
        "ī": "i", "í": "i", "ǐ": "i", "ì": "i",
        "ō": "o", "ó": "o", "ǒ": "o", "ò": "o",
        "ū": "u", "ú": "u", "ǔ": "u", "ù": "u",
        "ǖ": "v", "ǘ": "v", "ǚ": "v", "ǜ": "v", "ü": "v",
        "ń": "n", "ň": "n", "ǹ": "n",
        "ḿ": "m",
    }
)

_ALLOWED_CONNECTORS = frozenset({"·", "-"})


def is_han_char(ch: str) -> bool:
    """Return True if ch is a CJK Unified Ideograph or 〇 (U+3007)."""
    cp = ord(ch)
    return (
        0x4E00 <= cp <= 0x9FFF
        or 0x3400 <= cp <= 0x4DBF
        or 0x20000 <= cp <= 0x2A6DF
        or 0x2A700 <= cp <= 0x2B73F
        or 0x2B740 <= cp <= 0x2B81F
        or 0x2B820 <= cp <= 0x2CEAF
        or 0x2CEB0 <= cp <= 0x2EBEF
        or 0x30000 <= cp <= 0x3134F
        or 0xF900 <= cp <= 0xFAFF
        or cp == 0x3007  # 〇
    )


def count_valid_han_chars(word: str) -> Optional[int]:
    """Validate word contains only Han characters and optional internal connectors.

    Returns the number of Han characters, or None if the word contains disallowed
    characters (ASCII letters/digits, whitespace, quotes, punctuation, etc.).
    """
    if not word:
        return None
    han_count = 0
    for idx, ch in enumerate(word):
        if is_han_char(ch):
            han_count += 1
        elif ch in _ALLOWED_CONNECTORS and 0 < idx < len(word) - 1:
            continue
        else:
            return None
    return han_count if han_count > 0 else None


def normalize_syllable(raw_syl: str) -> Optional[str]:
    """Normalize a single pinyin syllable to libime canonical ASCII form."""
    s = unicodedata.normalize("NFC", raw_syl.strip().lower())
    if not s:
        return None
    s = s.replace("u:", "v").translate(_TONE_CHAR_MAP)
    # Strip trailing numeric tone (1-5) if present.
    if len(s) >= 2 and s[-1] in "12345" and s[:-1].isalpha():
        s = s[:-1]
    if not s.isascii() or not s.isalpha():
        return None
    # Normalize lue/nue -> lve/nve and j/q/x/y + v -> u.
    if s == "lue":
        s = "lve"
    elif s == "nue":
        s = "nve"
    elif len(s) >= 2 and s[0] in "jqxy" and s[1] == "v":
        s = s[0] + "u" + s[2:]
    if s not in LIBIME_VALID_SYLLABLES:
        return None
    return s


def normalize_pinyin_code(raw_code: str) -> Optional[List[str]]:
    """Split and normalize a Rime pinyin code string into canonical syllables."""
    code = raw_code.strip()
    if not code:
        return None
    tokens = [tok for tok in re.split(r"[\s']+", code) if tok]
    if not tokens:
        return None
    out: List[str] = []
    for tok in tokens:
        norm = normalize_syllable(tok)
        if norm is None:
            return None
        out.append(norm)
    return out


def parse_weight(raw_weight: Optional[str], default_weight: float = 100.0) -> float:
    """Parse a Rime weight field (supports integers, floats, or percentage strings)."""
    if raw_weight is None:
        return default_weight
    s = raw_weight.strip()
    if not s:
        return default_weight
    if s.endswith("%"):
        try:
            return max(0.0, float(s[:-1]))
        except ValueError:
            return default_weight
    try:
        val = float(s)
        return val if math.isfinite(val) and val >= 0.0 else default_weight
    except ValueError:
        return default_weight


@dataclass
class DictTableHeader:
    name: str = ""
    version: str = ""
    import_tables: List[str] = field(default_factory=list)
    columns: List[str] = field(default_factory=lambda: ["text", "code", "weight", "stem"])


@dataclass
class RawDictEntry:
    table: str
    text: str
    code: Optional[str]
    weight: float
    explicit_weight: bool


@dataclass
class CalibrationConfig:
    weight_mode: str = "calibrated"  # calibrated | zero
    b_oov: float = 1.25
    lam: float = 0.35
    alpha: float = 10.0
    f_ref: float = 100.0
    b_min: float = 0.90
    b_max: float = 2.10

    def compute(self, freq: float, in_lm: bool = False) -> float:
        if in_lm or self.weight_mode == "zero":
            return 0.0
        f = max(0.0, freq)
        ratio = (f + self.alpha) / (self.f_ref + self.alpha)
        val = self.b_oov + self.lam * math.log10(max(ratio, 1e-12))
        return max(self.b_min, min(self.b_max, val))


def _strip_yaml_comment(line: str) -> str:
    """Strip inline # comments outside quotes."""
    in_single = False
    in_double = False
    for idx, ch in enumerate(line):
        if ch == "'" and not in_double:
            in_single = not in_single
        elif ch == '"' and not in_single:
            in_double = not in_double
        elif ch == "#" and not in_single and not in_double:
            return line[:idx].rstrip()
    return line.rstrip()


def _unquote(val: str) -> str:
    val = val.strip()
    if len(val) >= 2 and ((val[0] == '"' and val[-1] == '"') or (val[0] == "'" and val[-1] == "'")):
        return val[1:-1]
    return val


def parse_rime_dict_file(path: Path, table_id: str) -> Tuple[DictTableHeader, List[RawDictEntry]]:
    """Parse one Rime .dict.yaml file into its header and data entries."""
    header = DictTableHeader(name=table_id)
    entries: List[RawDictEntry] = []

    in_header = False
    in_body = False
    current_list_key: Optional[str] = None
    parsed_columns: List[str] = []

    with path.open("r", encoding="utf-8-sig") as f:
        for raw_line in f:
            line = raw_line.rstrip("\r\n")
            if not in_body:
                stripped = line.strip()
                if stripped == "---":
                    in_header = True
                    current_list_key = None
                    continue
                if stripped == "...":
                    in_header = False
                    in_body = True
                    if parsed_columns:
                        header.columns = parsed_columns
                    continue
                if not in_header:
                    continue
                cleaned = _strip_yaml_comment(line)
                if not cleaned.strip():
                    continue
                list_match = re.match(r"^\s*-\s+(.+?)\s*$", cleaned)
                if list_match and current_list_key:
                    item = _unquote(list_match.group(1))
                    if current_list_key == "import_tables":
                        header.import_tables.append(item)
                    elif current_list_key == "columns":
                        parsed_columns.append(item)
                    continue
                kv_match = re.match(r"^([A-Za-z0-9_]+)\s*:\s*(.*)$", cleaned.strip())
                if kv_match:
                    key, val = kv_match.group(1), kv_match.group(2).strip()
                    current_list_key = None
                    if key == "name":
                        header.name = _unquote(val)
                    elif key == "version":
                        header.version = _unquote(val)
                    elif key in ("import_tables", "columns"):
                        if val.startswith("[") and val.endswith("]"):
                            items = [_unquote(x) for x in val[1:-1].split(",") if x.strip()]
                            if key == "import_tables":
                                header.import_tables.extend(items)
                            else:
                                parsed_columns.extend(items)
                        else:
                            current_list_key = key
                continue

            # Body parsing
            stripped = line.strip()
            if not stripped or stripped.startswith("#"):
                continue
            parts = line.split("\t")
            cols = header.columns
            text: Optional[str] = None
            code: Optional[str] = None
            weight_str: Optional[str] = None

            for idx, part in enumerate(parts):
                if idx >= len(cols):
                    break
                col_name = cols[idx]
                if col_name == "text":
                    text = part.strip()
                elif col_name == "code":
                    code = part.strip() or None
                elif col_name == "weight":
                    weight_str = part.strip() or None

            if not text:
                continue
            # Handle common Rime shorthand where columns=[text, code, weight]
            # but a 2-column row actually has text\tweight (numeric 2nd field).
            if code is not None and weight_str is None and len(parts) == 2:
                if re.fullmatch(r"\d+(?:\.\d+)?%?", code):
                    weight_str = code
                    code = None

            explicit_weight = weight_str is not None
            weight = parse_weight(weight_str, default_weight=100.0)
            entries.append(
                RawDictEntry(
                    table=table_id,
                    text=text,
                    code=code,
                    weight=weight,
                    explicit_weight=explicit_weight,
                )
            )

    return header, entries


def resolve_table_path(base_dir: Path, table_ref: str) -> Path:
    """Resolve a Rime import_tables reference to a .dict.yaml path."""
    ref = table_ref.strip()
    candidates = [
        base_dir / f"{ref}.dict.yaml",
        base_dir / ref,
    ]
    for cand in candidates:
        if cand.is_file():
            return cand
    raise FileNotFoundError(f"Could not resolve import_table '{table_ref}' under {base_dir}")


def load_rime_tables_recursive(
    root_yaml: Path,
    include_tables: Optional[Set[str]] = None,
    exclude_tables: Optional[Set[str]] = None,
) -> Tuple[List[str], List[RawDictEntry]]:
    """Recursively load a Rime root .dict.yaml and all imported tables."""
    root_dir = root_yaml.parent.resolve()
    visited: Set[Path] = set()
    loaded_order: List[str] = []
    all_entries: List[RawDictEntry] = []

    def _matches_filter(table_id: str, filter_set: Set[str]) -> bool:
        short = Path(table_id).name
        return table_id in filter_set or short in filter_set

    def _visit(path: Path, table_id: str, is_root: bool) -> None:
        resolved = path.resolve()
        if resolved in visited:
            return
        visited.add(resolved)

        header, entries = parse_rime_dict_file(resolved, table_id)

        # Keep table's own entries if not excluded.
        take_self = True
        if not is_root:
            if exclude_tables and _matches_filter(table_id, exclude_tables):
                take_self = False
            if include_tables and not _matches_filter(table_id, include_tables):
                take_self = False
        if take_self:
            loaded_order.append(table_id)
            all_entries.extend(entries)

        for imp in header.import_tables:
            if exclude_tables and _matches_filter(imp, exclude_tables):
                continue
            imp_path = resolve_table_path(root_dir, imp)
            _visit(imp_path, imp, is_root=False)

    root_id = root_yaml.name.removesuffix(".dict.yaml")
    _visit(root_yaml, root_id, is_root=True)
    return loaded_order, all_entries


class CharReadingIndex:
    """Single-character pronunciation lookup for missing-code entries without Cartesian blowup."""

    def __init__(self, polyphone_ratio: float = 0.05) -> None:
        self.polyphone_ratio = polyphone_ratio
        self._readings: Dict[str, Dict[str, float]] = defaultdict(dict)
        self._sorted_cache: Dict[str, List[Tuple[str, float]]] = {}

    def add(self, ch: str, syl: str, weight: float) -> None:
        prev = self._readings[ch].get(syl, -1.0)
        if weight > prev:
            self._readings[ch][syl] = weight
            self._sorted_cache.pop(ch, None)

    def _get_sorted(self, ch: str) -> List[Tuple[str, float]]:
        cached = self._sorted_cache.get(ch)
        if cached is None:
            cached = sorted(self._readings.get(ch, {}).items(), key=lambda x: (-x[1], x[0]))
            self._sorted_cache[ch] = cached
        return cached

    def encode_word(self, word: str, policy: str) -> Tuple[Optional[List[str]], str]:
        """Encode a missing-code word strictly without Cartesian product.

        Returns (syllables_or_None, reason_tag).
        """
        if policy == "skip":
            return None, "skipped_missing_code_policy"

        out: List[str] = []
        for ch in word:
            if ch in _ALLOWED_CONNECTORS:
                continue
            rds = self._get_sorted(ch)
            if not rds:
                return None, "skipped_missing_char_reading"
            if policy == "strict-unambiguous" and len(rds) >= 2:
                w1 = rds[0][1]
                w2 = rds[1][1]
                if w1 <= 0.0 or (w2 / w1) > self.polyphone_ratio:
                    return None, "skipped_ambiguous_polyphone"
            out.append(rds[0][0])
        return out, "ok"


def load_base_dict(
    path: Path, libime_pinyindict_bin: Optional[str] = None
) -> Tuple[Set[str], Set[Tuple[str, str]], List[Tuple[str, str]]]:
    """Load words and (word, pinyin) pairs from an existing libime .dict or .txt file."""
    tmp_txt: Optional[Path] = None
    src_path = path
    if path.suffix == ".dict":
        bin_path = libime_pinyindict_bin or "libime_pinyindict"
        fd, tmp_name = tempfile.mkstemp(prefix="libime_base_", suffix=".txt")
        os.close(fd)
        tmp_txt = Path(tmp_name)
        env = os.environ.copy()
        lib_dir = str(Path(bin_path).parent.parent / "lib")
        if os.path.isdir(lib_dir):
            env["LD_LIBRARY_PATH"] = lib_dir + (":" + env["LD_LIBRARY_PATH"] if "LD_LIBRARY_PATH" in env else "")
        subprocess.run(
            [bin_path, "-d", str(path), str(tmp_txt)],
            check=True,
            env=env,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        src_path = tmp_txt

    words: Set[str] = set()
    pairs: Set[Tuple[str, str]] = set()
    single_chars: List[Tuple[str, str]] = []
    try:
        with src_path.open("r", encoding="utf-8") as f:
            for line in f:
                parts = line.strip().split()
                if len(parts) < 2:
                    continue
                w, py = parts[0], parts[1]
                words.add(w)
                pairs.add((w, py))
                if len(w) == 1 and is_han_char(w) and py in LIBIME_VALID_SYLLABLES:
                    single_chars.append((w, py))
    finally:
        if tmp_txt is not None and tmp_txt.exists():
            tmp_txt.unlink()

    return words, pairs, single_chars


def load_lm_vocab(path: Path) -> Set[str]:
    """Load one-word-per-line vocabulary file for optional in-LM weight zeroing."""
    vocab: Set[str] = set()
    with path.open("r", encoding="utf-8") as f:
        for line in f:
            w = line.strip().split()[0] if line.strip() else ""
            if w:
                vocab.add(w)
    return vocab


def convert_entries(
    entries: Sequence[RawDictEntry],
    char_index: CharReadingIndex,
    calibration: CalibrationConfig,
    *,
    min_chars: int = 2,
    max_chars: int = 8,
    min_weight: float = 0.0,
    missing_code_policy: str = "strict-unambiguous",
    dedup_mode: str = "first-table",
    exclude_words: Optional[Set[str]] = None,
    exclude_pairs: Optional[Set[Tuple[str, str]]] = None,
    exclude_mode: str = "word",
    lm_vocab: Optional[Set[str]] = None,
) -> Tuple[List[Tuple[str, str, float]], Dict[str, int]]:
    """Filter, normalize, deduplicate, and calibrate entries into libime tuples."""
    stats: Counter[str] = Counter()

    # Pass 1: Harvest single-character readings from loaded tables (e.g. 8105.dict.yaml)
    # so missing-code lookup always uses the dictionary's own authoritative table first.
    for ent in entries:
        if len(ent.text) == 1 and is_han_char(ent.text) and ent.code:
            syls = normalize_pinyin_code(ent.code)
            if syls and len(syls) == 1:
                char_index.add(ent.text, syls[0], ent.weight)

    # Pass 2: Normalize and deduplicate multi-character (or requested length) entries.
    # Map (word, normalized_pinyin) -> (freq, source_table)
    kept: Dict[Tuple[str, str], Tuple[float, str]] = {}

    for ent in entries:
        stats["raw_entries"] += 1
        han_len = count_valid_han_chars(ent.text)
        if han_len is None:
            stats["skipped_non_han_or_mixed"] += 1
            continue
        if han_len < min_chars or han_len > max_chars:
            stats["skipped_length_out_of_range"] += 1
            continue
        if ent.weight < min_weight:
            stats["skipped_below_min_weight"] += 1
            continue

        if ent.code is not None:
            syls = normalize_pinyin_code(ent.code)
            if syls is None:
                stats["skipped_invalid_pinyin"] += 1
                continue
            if len(syls) != han_len:
                stats["skipped_syllable_len_mismatch"] += 1
                continue
        else:
            syls, reason = char_index.encode_word(ent.text, missing_code_policy)
            if syls is None:
                stats[reason] += 1
                continue
            stats["encoded_missing_code"] += 1

        py_str = "'".join(syls)

        if exclude_mode == "word" and exclude_words and ent.text in exclude_words:
            stats["excluded_in_base"] += 1
            continue
        if exclude_mode == "pair" and exclude_pairs and (ent.text, py_str) in exclude_pairs:
            stats["excluded_in_base"] += 1
            continue

        key = (ent.text, py_str)
        if key in kept:
            stats["dedup_merged"] += 1
            prev_w, prev_table = kept[key]
            if dedup_mode == "max-weight":
                if ent.weight > prev_w:
                    kept[key] = (ent.weight, ent.table)
            else:
                # first-table: keep first table's weight; within same table keep max weight
                if ent.table == prev_table and ent.weight > prev_w:
                    kept[key] = (ent.weight, ent.table)
        else:
            kept[key] = (ent.weight, ent.table)

    result: List[Tuple[str, str, float]] = []
    for (word, py_str), (freq, _table) in sorted(kept.items(), key=lambda kv: (kv[0][1], kv[0][0])):
        in_lm = bool(lm_vocab and word in lm_vocab)
        if in_lm:
            stats["in_lm_zeroed"] += 1
        score = round(calibration.compute(freq, in_lm=in_lm), 6)
        result.append((word, py_str, score))

    stats["output_entries"] = len(result)
    return result, dict(stats)


def compile_libime_dict(txt_path: Path, dict_path: Path, libime_pinyindict_bin: str) -> None:
    """Compile a libime text dictionary to binary .dict and assert zero skipped lines."""
    env = os.environ.copy()
    lib_dir = str(Path(libime_pinyindict_bin).parent.parent / "lib")
    if os.path.isdir(lib_dir):
        env["LD_LIBRARY_PATH"] = lib_dir + (":" + env["LD_LIBRARY_PATH"] if "LD_LIBRARY_PATH" in env else "")
    dict_path.parent.mkdir(parents=True, exist_ok=True)
    proc = subprocess.run(
        [libime_pinyindict_bin, str(txt_path), str(dict_path)],
        check=True,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    if "Skipped line" in proc.stderr or "Skipped line" in proc.stdout:
        raise RuntimeError(
            f"libime_pinyindict skipped lines during compilation:\n{proc.stderr[:500]}"
        )


def build_arg_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        description="Convert Rime .dict.yaml (e.g. rime-ice) to calibrated libime text/binary .dict."
    )
    p.add_argument("input_yaml", type=Path, help="Path to root or single Rime .dict.yaml file")
    p.add_argument("--output-txt", type=Path, required=True, help="Output libime text dictionary path")
    p.add_argument("--output-dict", type=Path, default=None, help="Optional compiled binary .dict path")
    p.add_argument(
        "--libime-pinyindict",
        default="libime_pinyindict",
        help="Path to libime_pinyindict executable (for .dict base read and binary compile)",
    )
    p.add_argument(
        "--include-tables",
        nargs="*",
        default=None,
        help="Only include these imported table names (e.g. cn_dicts/8105 cn_dicts/base cn_dicts/ext)",
    )
    p.add_argument(
        "--exclude-tables",
        nargs="*",
        default=None,
        help="Exclude these imported table names (e.g. cn_dicts/tencent cn_dicts/others)",
    )
    p.add_argument(
        "--char-table",
        type=Path,
        default=None,
        help="Optional extra single-character Rime .dict.yaml (e.g. 8105.dict.yaml) for missing-code lookup",
    )
    p.add_argument(
        "--exclude-base",
        type=Path,
        default=None,
        help="Base libime .dict or .txt (e.g. sc.dict) to subtract for delta dictionary generation",
    )
    p.add_argument(
        "--exclude-mode",
        choices=("word", "pair"),
        default="word",
        help="Subtract by word (default) or exact (word, pinyin) pair when --exclude-base is set",
    )
    p.add_argument(
        "--lm-vocab",
        type=Path,
        default=None,
        help="Optional file listing zh_CN.lm vocabulary words (in-LM words get 0.0 bonus)",
    )
    p.add_argument("--min-chars", type=int, default=3, help="Minimum Han character length (default: 3; avoids Rime 2-char pseudo-bigrams)")
    p.add_argument("--max-chars", type=int, default=8, help="Maximum Han character length (default: 8)")
    p.add_argument("--min-weight", type=float, default=0.0, help="Minimum raw Rime weight to keep")
    p.add_argument(
        "--missing-code-policy",
        choices=("strict-unambiguous", "dominant-only", "skip"),
        default="strict-unambiguous",
        help="Policy for missing-code entries (never Cartesian product; default: strict-unambiguous)",
    )
    p.add_argument(
        "--polyphone-ratio",
        type=float,
        default=0.05,
        help="Max w2/w1 ratio for a char to count as unambiguous (default: 0.05)",
    )
    p.add_argument(
        "--dedup-mode",
        choices=("first-table", "max-weight"),
        default="first-table",
        help="Weight precedence on duplicate (word, pinyin) across tables (default: first-table)",
    )
    # Weight calibration parameters
    p.add_argument(
        "--weight-mode",
        choices=("calibrated", "zero"),
        default="calibrated",
        help="calibrated: log-scaled OOV offset; zero: emit 0.0 for all entries",
    )
    p.add_argument("--b-oov", type=float, default=1.25, help="Base OOV offset at f=f_ref (default: 1.25)")
    p.add_argument("--lambda", dest="lam", type=float, default=0.35, help="Log10 frequency slope (default: 0.35)")
    p.add_argument("--alpha", type=float, default=10.0, help="Smoothing constant alpha (default: 10.0)")
    p.add_argument("--f-ref", type=float, default=100.0, help="Reference frequency f_ref (default: 100.0)")
    p.add_argument("--b-min", type=float, default=0.90, help="Minimum calibrated bonus (default: 0.90)")
    p.add_argument("--b-max", type=float, default=2.10, help="Maximum calibrated bonus (default: 2.10)")
    p.add_argument("--report-json", type=Path, default=None, help="Optional path to save conversion summary JSON")
    return p


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = build_arg_parser().parse_args(argv)

    include_set = set(args.include_tables) if args.include_tables else None
    exclude_set = set(args.exclude_tables) if args.exclude_tables else None

    loaded_tables, entries = load_rime_tables_recursive(
        args.input_yaml, include_tables=include_set, exclude_tables=exclude_set
    )

    char_index = CharReadingIndex(polyphone_ratio=args.polyphone_ratio)
    if args.char_table is not None:
        _, char_entries = parse_rime_dict_file(args.char_table, args.char_table.stem)
        for ce in char_entries:
            if len(ce.text) == 1 and is_han_char(ce.text) and ce.code:
                syls = normalize_pinyin_code(ce.code)
                if syls and len(syls) == 1:
                    char_index.add(ce.text, syls[0], ce.weight)

    exclude_words: Optional[Set[str]] = None
    exclude_pairs: Optional[Set[Tuple[str, str]]] = None
    if args.exclude_base is not None:
        exclude_words, exclude_pairs, _ = load_base_dict(
            args.exclude_base, libime_pinyindict_bin=args.libime_pinyindict
        )

    lm_vocab: Optional[Set[str]] = None
    if args.lm_vocab is not None:
        lm_vocab = load_lm_vocab(args.lm_vocab)

    cal = CalibrationConfig(
        weight_mode=args.weight_mode,
        b_oov=args.b_oov,
        lam=args.lam,
        alpha=args.alpha,
        f_ref=args.f_ref,
        b_min=args.b_min,
        b_max=args.b_max,
    )

    output_rows, stats = convert_entries(
        entries,
        char_index,
        cal,
        min_chars=args.min_chars,
        max_chars=args.max_chars,
        min_weight=args.min_weight,
        missing_code_policy=args.missing_code_policy,
        dedup_mode=args.dedup_mode,
        exclude_words=exclude_words,
        exclude_pairs=exclude_pairs,
        exclude_mode=args.exclude_mode,
        lm_vocab=lm_vocab,
    )

    args.output_txt.parent.mkdir(parents=True, exist_ok=True)
    with args.output_txt.open("w", encoding="utf-8", newline="\n") as fout:
        for word, py_str, score in output_rows:
            fout.write(f"{word} {py_str} {score:.6g}\n")

    scores = sorted(r[2] for r in output_rows)
    score_summary = {}
    if scores:
        def _pct(p: float) -> float:
            return scores[min(len(scores) - 1, int(p * len(scores)))]
        score_summary = {
            "min": _pct(0.0),
            "p10": _pct(0.10),
            "p50": _pct(0.50),
            "p90": _pct(0.90),
            "max": _pct(1.0),
        }

    dict_bytes: Optional[int] = None
    if args.output_dict is not None:
        compile_libime_dict(args.output_txt, args.output_dict, args.libime_pinyindict)
        dict_bytes = args.output_dict.stat().st_size

    report = {
        "input_yaml": str(args.input_yaml),
        "loaded_tables": loaded_tables,
        "calibration": {
            "weight_mode": cal.weight_mode,
            "b_oov": cal.b_oov,
            "lambda": cal.lam,
            "alpha": cal.alpha,
            "f_ref": cal.f_ref,
            "b_min": cal.b_min,
            "b_max": cal.b_max,
        },
        "stats": stats,
        "score_summary": score_summary,
        "output_txt": str(args.output_txt),
        "output_dict": str(args.output_dict) if args.output_dict else None,
        "output_dict_bytes": dict_bytes,
    }
    if args.report_json is not None:
        args.report_json.parent.mkdir(parents=True, exist_ok=True)
        args.report_json.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
