#!/usr/bin/env python3
"""
Build the frozen dual-domain + ambiguity + stress Chinese Pinyin/T9 benchmark dataset.
Output: benchmark/datasets/zh_t9_bench_v1.tsv & .meta.json
"""
import json
import random
import re
from pathlib import Path
from pypinyin import Style, load_phrases_dict, pinyin

try:
    from pypinyin_dict.phrase_pinyin_data import large_pinyin

    large_pinyin.load()
except ImportError:
    pass

# Fix high-frequency tech/daily polyphone phrases where default pypinyin errs
load_phrases_dict({
    "重写": [["chong"], ["xie"]],
    "重构": [["chong"], ["gou"]],
    "重建": [["chong"], ["jian"]],
    "重启": [["chong"], ["qi"]],
    "重装": [["chong"], ["zhuang"]],
    "重排": [["chong"], ["pai"]],
    "重算": [["chong"], ["suan"]],
    "重做": [["chong"], ["zuo"]],
    "命令行": [["ming"], ["ling"], ["hang"]],
    "换行": [["huan"], ["hang"]],
    "调优": [["tiao"], ["you"]],
    "调试": [["tiao"], ["shi"]],
    "调用": [["diao"], ["yong"]],
    "调度": [["diao"], ["du"]],
    "下载": [["xia"], ["zai"]],
    "加载": [["jia"], ["zai"]],
    "卸载": [["xie"], ["zai"]],
    "还差": [["hai"], ["cha"]],
    "差不多": [["cha"], ["bu"], ["duo"]],
    "会计": [["kuai"], ["ji"]],
    "便宜": [["pian"], ["yi"]],
})

ROOT = Path(__file__).resolve().parent
RAW_DIR = ROOT / "raw"
OUT_DIR = ROOT / "datasets"
OUT_DIR.mkdir(parents=True, exist_ok=True)

T9_MAP = {
    **{c: "2" for c in "abc"},
    **{c: "3" for c in "def"},
    **{c: "4" for c in "ghi"},
    **{c: "5" for c in "jkl"},
    **{c: "6" for c in "mno"},
    **{c: "7" for c in "pqrs"},
    **{c: "8" for c in "tuv"},
    **{c: "9" for c in "wxyz"},
}

HANZI_RUN_RE = re.compile(r"[\u4e00-\u9fff]+")
VALID_SYLLABLE_RE = re.compile(r"^[a-zv]+$")


def to_t9(qwerty: str) -> str:
    return "".join(T9_MAP[ch] for ch in qwerty)


def hanzi_to_pinyin(text: str):
    """Return (segmented_pinyin, qwerty, t9_digits) or None if non-standard syllable."""
    sylls = [item[0].lower().replace("ü", "v") for item in pinyin(text, style=Style.NORMAL, v_to_u=False, errors="ignore")]
    if len(sylls) != len(text):
        return None
    cleaned = []
    for s in sylls:
        if not s or not VALID_SYLLABLE_RE.match(s):
            return None
        # Only lv/nv/lve/nve use 'v' in libime; reject anomalous 'v' elsewhere
        if "v" in s and s not in {"lv", "nv", "lve", "nve"}:
            return None
        # Reject single-letter non-standard syllables other than a/e/o
        if len(s) == 1 and s not in {"a", "e", "o"}:
            return None
        cleaned.append(s)
    segmented = "'".join(cleaned)
    qwerty = "".join(cleaned)
    return segmented, qwerty, to_t9(qwerty)


def extract_clauses(raw_text: str):
    # Strip markdown links/images/urls
    text = re.sub(r"!\[[^\]]*\]\([^\)]*\)", " ", raw_text)
    text = re.sub(r"\[([^\]]+)\]\([^\)]+\)", r"\1", text)
    text = re.sub(r"https?://\S+", " ", text)
    seen = set()
    clauses = []
    for match in HANZI_RUN_RE.finditer(text):
        clause = match.group(0)
        if not (4 <= len(clause) <= 14):
            continue
        if clause in seen:
            continue
        res = hanzi_to_pinyin(clause)
        if res is None:
            continue
        seg, qwerty, t9 = res
        if not (10 <= len(qwerty) <= 42):
            continue
        seen.add(clause)
        clauses.append((clause, seg, qwerty, t9))
    return clauses


def stratified_sample(clauses, total: int, seed: int):
    """Stratify roughly into short (4-6 chars), medium (7-9 chars), long (10-14 chars)."""
    rng = random.Random(seed)
    buckets = {
        "short": [c for c in clauses if 4 <= len(c[0]) <= 6],
        "medium": [c for c in clauses if 7 <= len(c[0]) <= 9],
        "long": [c for c in clauses if 10 <= len(c[0]) <= 14],
    }
    for v in buckets.values():
        rng.shuffle(v)
    targets = {"short": total // 3, "medium": total // 3, "long": total - 2 * (total // 3)}
    picked = []
    leftovers = []
    for k in ("short", "medium", "long"):
        take = min(len(buckets[k]), targets[k])
        picked.extend(buckets[k][:take])
        leftovers.extend(buckets[k][take:])
    if len(picked) < total:
        rng.shuffle(leftovers)
        picked.extend(leftovers[: total - len(picked)])
    picked.sort(key=lambda x: (len(x[2]), x[0]))
    return picked


CURATED_AMBIGUITY = [
    # Plan anchors & long-sentence references
    ("测试模型性能", None),
    ("输入法性能测试", None),
    ("中国人民银行", None),
    ("今天天气真好我们去公园玩吧", None),
    # Classic syllable boundary collisions (xian vs xi'an, fangan vs fan'gan, etc.)
    ("西安古城墙", "xi'an'gu'cheng'qiang"),
    ("先去吃饭吧", "xian'qu'chi'fan'ba"),
    ("技术方案评审", "ji'shu'fang'an'ping'shen"),
    ("让人反感的话", "rang'ren'fan'gan'de'hua"),
    ("转账金额不对", "zhuan'zhang'jin'e'bu'dui"),
    ("进而影响结果", "jin'er'ying'xiang'jie'guo"),
    ("平安回家过年", "ping'an'hui'jia'guo'nian"),
    ("皮袄穿在身上", "pi'ao'chuan'zai'shen'shang"),
    ("雪花飘落下来", "xue'hua'piao'luo'xia'lai"),
    ("女儿今年五岁", "nv'er'jin'nian'wu'sui"),
    ("春天很暖和", "chun'tian'hen'nuan'huo"),
    ("情绪非常激昂", "qing'xu'fei'chang'ji'ang"),
    ("长江大桥通车", "chang'jiang'da'qiao'tong'che"),
    ("酷爱户外运动", "ku'ai'hu'wai'yun'dong"),
    ("快点过来看看", "kuai'dian'guo'lai'kan'kan"),
    # High T9 digit-collision phrases (ni/mi=64, hao/gao/han/gan=426, shi/rig, etc.)
    ("你好请问在吗", None),
    ("米饭好了没", None),
    ("明天早上开会", None),
    ("下午两点见面", None),
    ("手机电量不足", None),
    ("帮我发个定位", None),
    ("微信转账记录", None),
    ("人工智能大模型", None),
    ("新能源汽车销量", None),
    ("开源离线中文输入法", None),
    ("本地词库隐私保护", None),
    ("简繁体一键切换", None),
    ("剪贴板历史记录", None),
    # Common polyphones & near-homophones
    ("重要的问题重新讨论", "zhong'yao'de'wen'ti'chong'xin'tao'lun"),
    ("银行门口正在施工", "yin'hang'men'kou'zheng'zai'shi'gong"),
    ("步行十分钟就到了", "bu'xing'shi'fen'zhong'jiu'dao'le"),
    ("这段音乐让人快乐", "zhe'duan'yin'yue'rang'ren'kuai'le"),
    ("公司会计今天开会", "gong'si'kuai'ji'jin'tian'kai'hui"),
    ("孩子成长速度很快", "hai'zi'cheng'zhang'su'du'hen'kuai"),
    ("路径长度超过限制", "lu'jing'chang'du'chao'guo'xian'zhi"),
    ("策略调整效果明显", None),
]

# Adversarial / stress cases (hanzi empty when pure synthetic stress)
STRESS_CASES = [
    # High-collision repeated T9 keys (and overlapping QWERTY analogs)
    ("stress_rep2_12", "", "aaaaaaaaaaaa", "222222222222"),
    ("stress_rep2_20", "", "abababababababababab", "22222222222222222222"),
    ("stress_rep6_12", "", "monomonomono", "666666666666"),
    ("stress_rep6_20", "", "nomonomonomonomonomo", "66666666666666666666"),
    ("stress_rep7_12", "", "shishishishi", "744744744744"),
    ("stress_rep7_20", "", "psqrpsqrpsqrpsqrpsqr", "77777777777777777777"),
    ("stress_rep4_20", "", "ghighighighighighigh", "44444444444444444444"),
    # High-ambiguity overlapping short syllables
    ("stress_overlap_an_16", "", "anananananananan", "2626262626262626"),
    ("stress_overlap_xian_16", "", "xianxianxianxian", "9426942694269426"),
    ("stress_overlap_xing_20", "", "xingxingxingxingxing", "94649464946494649464"),
    # Trailing hanging initial stress (known spike trigger in baseline!)
    ("stress_trail_n_16", "", "ceshimoxingxingn", "2374466946494646"),
    ("stress_trail_m_23", "", "jintiantianqizhenhaowom", "54684268426749436426966"),
    # Ultra-long 36-59 key real sentences
    ("stress_long_39", "今天天气真好我们一起去公园散步", "", ""),
    ("stress_long_56", "我们需要在手机端实现低延迟离线九键输入", "", ""),
    ("stress_long_59", "开源输入法在不联网的前提下兼顾准确率和速度", "", ""),
    # Abbreviated pinyin stress (10-16 keys)
    ("stress_abbr_10", "", "zgrmyhqgrm", "9476947476"),
    ("stress_abbr_16", "", "rgznjsfzsdhksrfx", "7496573973457739"),
]


def main():
    written_raw = (RAW_DIR / "public_articles_2026-12-14.txt").read_text(encoding="utf-8")
    colloq_raw = (RAW_DIR / "zhihu_hotlist_2026-11-18.txt").read_text(encoding="utf-8")

    written_all = extract_clauses(written_raw)
    colloq_all = extract_clauses(colloq_raw)

    written_sample = stratified_sample(written_all, 150, seed=42)
    # Ensure no overlap between written and colloquial
    written_set = {c[0] for c in written_sample}
    colloq_filtered = [c for c in colloq_all if c[0] not in written_set]
    colloq_sample = stratified_sample(colloq_filtered, 150, seed=43)

    rows = []
    for i, (hz, seg, qw, t9) in enumerate(written_sample, 1):
        rows.append((f"written_{i:03d}", "written", hz, seg, qw, t9, len(hz), len(qw)))

    for i, (hz, seg, qw, t9) in enumerate(colloq_sample, 1):
        rows.append((f"colloquial_{i:03d}", "colloquial", hz, seg, qw, t9, len(hz), len(qw)))

    for i, (hz, override_seg) in enumerate(CURATED_AMBIGUITY, 1):
        if override_seg is not None:
            seg = override_seg
            qw = seg.replace("'", "")
            t9 = to_t9(qw)
        else:
            res = hanzi_to_pinyin(hz)
            assert res is not None, f"Failed pinyin for {hz}"
            seg, qw, t9 = res
        rows.append((f"ambiguity_{i:03d}", "ambiguity", hz, seg, qw, t9, len(hz), len(qw)))

    for cid, hz, qw, t9_override in STRESS_CASES:
        t9 = t9_override if t9_override else to_t9(qw)
        seg = ""
        if hz:
            res = hanzi_to_pinyin(hz)
            if res is not None:
                seg, qw, t9 = res
        rows.append((cid, "stress", hz, seg, qw, t9, len(hz), len(qw)))

    tsv_path = OUT_DIR / "zh_t9_bench_v1.tsv"
    with tsv_path.open("w", encoding="utf-8", newline="\n") as f:
        f.write("id\tdomain\thanzi\tsegmented_pinyin\tqwerty\tt9_digits\tchar_len\tkey_len\n")
        for r in rows:
            f.write("\t".join(map(str, r)) + "\n")

    meta = {
        "version": "zh_t9_bench_v1",
        "sources": {
            "written": "gaboolic/rime-schema-compare data/corpus/public_articles_2026-12-14.txt (Ruanyf Weekly #423)",
            "colloquial": "gaboolic/rime-schema-compare data/corpus/zhihu_hotlist_2026-11-18.txt",
            "ambiguity": "curated boundary/polyphone/T9-collision phrases",
            "stress": "PLAN.md Phase 4 adversarial & long-sentence cases",
        },
        "counts": {
            "total": len(rows),
            "written_pool": len(written_all),
            "colloquial_pool": len(colloq_all),
            "written": sum(1 for r in rows if r[1] == "written"),
            "colloquial": sum(1 for r in rows if r[1] == "colloquial"),
            "ambiguity": sum(1 for r in rows if r[1] == "ambiguity"),
            "stress": sum(1 for r in rows if r[1] == "stress"),
        },
        "key_len_distribution": {
            "1_10": sum(1 for r in rows if r[7] <= 10),
            "11_20": sum(1 for r in rows if 11 <= r[7] <= 20),
            "21_30": sum(1 for r in rows if 21 <= r[7] <= 30),
            "31_plus": sum(1 for r in rows if r[7] >= 31),
        },
    }
    meta_path = OUT_DIR / "zh_t9_bench_v1.meta.json"
    meta_path.write_text(json.dumps(meta, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(meta, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
