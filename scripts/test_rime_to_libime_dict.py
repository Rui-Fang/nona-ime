#!/usr/bin/env python3
"""Unit tests for scripts/rime_to_libime_dict.py."""

import tempfile
import unittest
from pathlib import Path

from rime_to_libime_dict import (
    CalibrationConfig,
    CharReadingIndex,
    convert_entries,
    count_valid_han_chars,
    load_rime_tables_recursive,
    normalize_pinyin_code,
    normalize_syllable,
)


class RimeToLibimeDictTests(unittest.TestCase):
    def test_syllable_normalization(self) -> None:
        self.assertEqual(normalize_syllable("lü"), "lv")
        self.assertEqual(normalize_syllable("lu:"), "lv")
        self.assertEqual(normalize_syllable("nüe"), "nve")
        self.assertEqual(normalize_syllable("lue"), "lve")
        self.assertEqual(normalize_syllable("nue"), "nve")
        self.assertEqual(normalize_syllable("jü"), "ju")
        self.assertEqual(normalize_syllable("xve"), "xue")
        self.assertEqual(normalize_syllable("hǎo"), "hao")
        self.assertEqual(normalize_syllable("ni3"), "ni")
        self.assertIsNone(normalize_syllable("cei"))
        self.assertIsNone(normalize_syllable("hm"))
        self.assertIsNone(normalize_syllable("5g"))

    def test_pinyin_code_splitting(self) -> None:
        self.assertEqual(normalize_pinyin_code("xi'an"), ["xi", "an"])
        self.assertEqual(normalize_pinyin_code("da mo xing"), ["da", "mo", "xing"])
        self.assertEqual(normalize_pinyin_code("lüè  duó"), ["lve", "duo"])
        self.assertIsNone(normalize_pinyin_code("san D da yin"))

    def test_han_char_validation(self) -> None:
        self.assertEqual(count_valid_han_chars("大模型"), 3)
        self.assertEqual(count_valid_han_chars("阿尔伯特·爱因斯坦"), 8)
        self.assertEqual(count_valid_han_chars("〇〇八"), 3)
        self.assertIsNone(count_valid_han_chars("3D打印"))
        self.assertIsNone(count_valid_han_chars("5G"))
        self.assertIsNone(count_valid_han_chars("大模型 "))

    def test_anti_cartesian_polyphone_guard(self) -> None:
        idx = CharReadingIndex(polyphone_ratio=0.05)
        # Unambiguous dominant reading: 的 de (10000) vs di (100) => ratio 0.01 <= 0.05
        idx.add("的", "de", 10000)
        idx.add("的", "di", 100)
        # Genuine polyphone: 长 chang (5000) vs zhang (4000) => ratio 0.80 > 0.05
        idx.add("长", "chang", 5000)
        idx.add("长", "zhang", 4000)
        idx.add("城", "cheng", 3000)
        idx.add("好", "hao", 8000)

        # strict-unambiguous allows unambiguous 的 + 好 -> single reading, never Cartesian
        syls, reason = idx.encode_word("好的", "strict-unambiguous")
        self.assertEqual(syls, ["hao", "de"])
        self.assertEqual(reason, "ok")

        # strict-unambiguous skips ambiguous 长城
        syls, reason = idx.encode_word("长城", "strict-unambiguous")
        self.assertIsNone(syls)
        self.assertEqual(reason, "skipped_ambiguous_polyphone")

        # dominant-only emits strictly 1 reading (never Cartesian product)
        syls, reason = idx.encode_word("长城", "dominant-only")
        self.assertEqual(syls, ["chang", "cheng"])
        self.assertEqual(reason, "ok")

    def test_recursive_import_columns_dedup_and_calibration(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "cn_dicts").mkdir()
            (root / "root.dict.yaml").write_text(
                "---\n"
                "name: root\n"
                "import_tables:\n"
                "  - cn_dicts/chars\n"
                "  - cn_dicts/base\n"
                "  - cn_dicts/nocode\n"
                "...\n"
                "A\tA\n"
                "3D打印\n",
                encoding="utf-8",
            )
            (root / "cn_dicts/chars.dict.yaml").write_text(
                "---\nname: chars\n...\n"
                "预\tyu\t5000\n"
                "制\tzhi\t5000\n"
                "菜\tcai\t5000\n"
                "长\tchang\t5000\n"
                "长\tzhang\t4000\n",
                encoding="utf-8",
            )
            (root / "cn_dicts/base.dict.yaml").write_text(
                "---\nname: base\n...\n"
                "大模型\tda mo xing\t500\n"
                "大模型\tda mo xing\t1000\n"
                "战略\tzhan lue\t200\n"
                "我们\two men\t999999\n"
                "坏词\tcei huai\t100\n",
                encoding="utf-8",
            )
            (root / "cn_dicts/nocode.dict.yaml").write_text(
                "---\nname: nocode\ncolumns:\n  - text\n  - weight\n...\n"
                "预制菜\t100\n"
                "长预制\t100\n"
                "大模型\t100\n",
                encoding="utf-8",
            )

            tables, entries = load_rime_tables_recursive(root / "root.dict.yaml")
            self.assertEqual(tables, ["root", "cn_dicts/chars", "cn_dicts/base", "cn_dicts/nocode"])

            cal = CalibrationConfig(b_oov=2.25, lam=0.35, alpha=10.0, f_ref=100.0, b_min=1.80, b_max=3.10)
            rows, stats = convert_entries(
                entries,
                CharReadingIndex(polyphone_ratio=0.05),
                cal,
                min_chars=2,
                exclude_words={"我们"},
                lm_vocab={"战略"},
            )
            by_word = {w: (py, sc) for w, py, sc in rows}
            # Excluded base word "我们" must not appear
            self.assertNotIn("我们", by_word)
            # Invalid syllable "cei" skipped
            self.assertNotIn("坏词", by_word)
            # Ambiguous polyphone missing-code "长预制" skipped
            self.assertNotIn("长预制", by_word)
            # In-LM word "战略" gets 0.0 bonus and normalized lve
            self.assertEqual(by_word["战略"], ("zhan'lve", 0.0))
            # Unambiguous missing-code "预制菜" encoded cleanly at f=100 -> b=2.25
            self.assertEqual(by_word["预制菜"][0], "yu'zhi'cai")
            self.assertAlmostEqual(by_word["预制菜"][1], 2.25, places=5)
            # Duplicate "大模型": base (max 1000) beats nocode (100) -> higher calibrated score
            self.assertEqual(by_word["大模型"][0], "da'mo'xing")
            self.assertGreater(by_word["大模型"][1], by_word["预制菜"][1])
            self.assertLessEqual(by_word["大模型"][1], 3.10)
            self.assertEqual(stats["excluded_in_base"], 1)
            self.assertEqual(stats["skipped_ambiguous_polyphone"], 1)


if __name__ == "__main__":
    unittest.main()
