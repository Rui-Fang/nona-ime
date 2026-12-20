#!/usr/bin/env python3
"""Compare two or more benchmark JSON reports produced by libime_bench."""
import json
import sys
from pathlib import Path


def load(path: str):
    p = Path(path)
    data = json.loads(p.read_text(encoding="utf-8"))
    return p.stem, data


def main():
    if len(sys.argv) < 2:
        print("Usage: compare_results.py <report1.json> [report2.json ...]", file=sys.stderr)
        sys.exit(2)

    runs = [load(p) for p in sys.argv[1:]]
    headers = ["Metric"] + [name for name, _ in runs]
    print("| " + " | ".join(headers) + " |")
    print("| " + " | ".join(["---"] * len(headers)) + " |")

    def row(label, fn):
        vals = [fn(d) for _, d in runs]
        print("| " + " | ".join([label] + vals) + " |")

    row("Mode", lambda d: d["mode"])
    row("Sent@1 (%)", lambda d: f"{d['overall_accuracy']['sent1_pct']:.2f}%")
    row("Sent@5 (%)", lambda d: f"{d['overall_accuracy']['sent5_pct']:.2f}%")
    row("CharAcc@1 (%)", lambda d: f"{d['overall_accuracy']['char_acc1_pct']:.2f}%")
    for dom in ("written", "colloquial", "ambiguity"):
        row(
            f"  {dom} Sent@1",
            lambda d, k=dom: f"{d['by_domain'][k]['sent1_pct']:.2f}%" if k in d["by_domain"] else "-",
        )
        row(
            f"  {dom} CharAcc@1",
            lambda d, k=dom: f"{d['by_domain'][k]['char_acc1_pct']:.2f}%" if k in d["by_domain"] else "-",
        )
    row("Type P50 (ms)", lambda d: f"{d['latency_ms']['all_type']['p50']:.3f}")
    row("Type P95 (ms)", lambda d: f"{d['latency_ms']['all_type']['p95']:.3f}")
    row("Type P99 (ms)", lambda d: f"{d['latency_ms']['all_type']['p99']:.3f}")
    row("Type Max (ms)", lambda d: f"{d['latency_ms']['all_type']['max']:.3f}")
    row("Parse-only P95 (ms)", lambda d: f"{d['latency_ms']['all_parse_only']['p95']:.3f}")
    row("Back P95 (ms)", lambda d: f"{d['latency_ms']['all_backspace']['p95']:.3f}")
    row(
        "Stress Type P95 / Max (ms)",
        lambda d: (
            f"{d['by_domain']['stress']['type_ms']['p95']:.3f} / "
            f"{d['by_domain']['stress']['type_ms']['max']:.3f}"
        )
        if "stress" in d["by_domain"]
        else "-",
    )
    row(
        "Backspace Mismatches",
        lambda d: f"{d['backspace_consistency']['mismatches']}/{d['backspace_consistency']['checks']}",
    )


if __name__ == "__main__":
    main()
