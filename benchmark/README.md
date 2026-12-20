# `zh_t9_bench_v1`：中文全拼 / 九键（T9）离线基准评测套件

面向 `libime` 与 `fcitx5-android` 独立九键改版的**精度 + 延迟 + 缓存一致性**联合评测基准。同一份语料同时包含标准全拼（`qwerty`）与确定性映射后的九键数字串（`t9_digits`），便于直接以同语料 26 键结果作为九键解码的精度与延迟上界对照。

---

## 1. 数据集组成（`datasets/zh_t9_bench_v1.tsv`，共 357 条）

由 [build_corpus.py](./build_corpus.py) 固定随机种子确定性生成（元信息见 [zh_t9_bench_v1.meta.json](./datasets/zh_t9_bench_v1.meta.json)）：

| 分桶（`domain`） | 数量 | 来源与覆盖重点 |
| :--- | :---: | :--- |
| `written` | 150 | `gaboolic/rime-schema-compare` 开源语料 `public_articles_2026-12-14.txt`（阮一峰科技爱好者周刊第 423 期），按 4–6 / 7–9 / 10–14 字分层抽样（10–42 键） |
| `colloquial` | 150 | `gaboolic/rime-schema-compare` 开源语料 `zhihu_hotlist_2026-11-18.txt`（真实日常口语与社区讨论），与 `written` 去重并按同长度分层抽样 |
| `ambiguity` | 40 | 人工精选音节边界碰撞（`西安/先`、`方案/反感`、`金额/进而`、`皮袄/飘`、`女儿/暖` 等）、九键高碰撞短语、常见多音字及计划锚点句 |
| `stress` | 17 | 对抗与长句压测：连续高碰撞键（`2`/`6`/`7`/`4`×12–20）、高重叠短音节串、尾部悬空声母尖刺串、39–59 键超长句及 10–16 键纯简拼串 |

---

## 2. 评测口径

- **精度指标**（覆盖全部 340 条带参考汉字的非对抗句，并分 `written` / `colloquial` / `ambiguity` 输出）：
  - `Sent@1`：首候选整句完全匹配率；
  - `Sent@5`：前 5 候选中出现完全匹配整句的召回率；
  - `CharAcc@1`：按 UTF-8 码点编辑距离计算的微平均字准确率（`1 - sum(edit_dist) / sum(ref_chars)`）。
- **延迟指标**（热态逐键增量输入与逐键回删，同时按分桶与键长区间 `01_10` / `11_20` / `21_30` / `31_plus` 统计）：
  - `type`、`parse_only`、`backspace` 的 `P50 / P95 / P99 / Max`（ms）；
  - 记录 Top-15 最慢单次按键前缀与耗时，用于定位尾延迟根因。
- **正确性守卫**：
  - `backspace_consistency`：每条语料打完后逐键回删至空，逐格校验回删后的 `ctx.sentence()` 与正向输入对应前缀的结果完全一致（零不一致）。

---

## 3. 复现命令（WSL2）

```bash
# 重新生成冻结语料（可选）
python3 /mnt/d/local_workspace/1218_fcitx-android-t9/benchmark/build_corpus.py

# 运行 26 键基线评测并输出 JSON 报告
bash /mnt/d/local_workspace/1218_fcitx-android-t9/native-bench/run_bench_wsl.sh \
  --mode qwerty --warmup 1 --iters 2 \
  --json-out /mnt/d/local_workspace/1218_fcitx-android-t9/benchmark/results/baseline_qwerty_scdict.json

# 横向对比多份 JSON 报告
python3 /mnt/d/local_workspace/1218_fcitx-android-t9/benchmark/compare_results.py \
  benchmark/results/baseline_qwerty_scdict.json \
  benchmark/results/<other_run>.json
```
