#!/usr/bin/env python3
"""Summarize a Nona diagnostic ZIP or pulled nona_diag directory locally."""

import argparse
from collections import Counter, defaultdict
from contextlib import nullcontext
import json
import math
from pathlib import Path
import sys
import zipfile


def load(path):
    with (nullcontext(None) if path.is_dir() else zipfile.ZipFile(path)) as archive:
        def read(name):
            if archive is not None:
                return archive.read(name) if name in archive.namelist() else None
            file = path / name
            return file.read_bytes() if file.is_file() else None

        def events(base):
            result = []
            for name in (base + ".1", base):
                data = read(name)
                if data is None:
                    continue
                for number, line in enumerate(data.splitlines(), 1):
                    try:
                        event = json.loads(line)
                        if not isinstance(event, dict):
                            raise ValueError
                        event["ev"] = event.get("ev", event.get("event", "?"))
                        result.append(event)
                    except (ValueError, UnicodeError):
                        print(f"Skipping malformed {name} line {number}", file=sys.stderr)
            return result

        meta = json.loads(read("device_meta.json") or b"{}")
        return meta, events("perf_log.jsonl"), events("input_replay.jsonl")


def duration(row):
    return row.get("total_ms", row.get("dur_ms", row.get("jni_ms", 0)))


def performance(rows):
    groups = defaultdict(list)
    spikes = []
    for row in rows:
        name = row["ev"]
        ms = duration(row)
        if name == "key_push":
            index = row.get("key_idx", 0)
            if index == 1:
                name += " cold-wake" if row.get("idle_gap_sec", 0) >= 60 else " warm"
            elif index >= 2:
                name += " steady"
        groups[name].append(ms)
        ui = row.get("ui", row["ev"] not in {"engine_init", "warmup_mmap", "neural_rescore"}
                     and not row.get("async", False))
        if ui and ms >= 16:
            spikes.append(row)

    print("\nLatency in ms (nearest rank)")
    print(f"{'Event':<22} {'Count':>7} {'P50':>9} {'P95':>9} {'P99':>9} {'Max':>9}")
    for name in ("app_create", "engine_init", "warmup_mmap", "start_input",
                 "key_push cold-wake", "key_push warm", "key_push steady",
                 "key_backspace", "candidate_select", "neural_rescore", "neural_apply",
                 "flush_user_store", "panel_open"):
        times = sorted(groups[name])
        n = len(times)
        values = [times[math.ceil(p * n / 100) - 1] for p in (50, 95, 99, 100)] if n else []
        print(f"{name:<22} {n:7d}" + "".join(f" {v:9.2f}" for v in values))

    print("\nSlowest UI events (>=16 ms, up to 10)")
    fields = ("idle_gap_sec", "since_warmup_ms", "warmup_in_flight", "jni_ms", "render_ms")
    print("ev total_ms", *fields)
    for row in sorted(spikes, key=duration, reverse=True)[:10]:
        print(row["ev"], f"{duration(row):.2f}", *(row.get(k, "-") for k in fields))


def replay(rows):
    picks = [row for row in rows if row["ev"] == "candidate_select"]
    commits = sum(row["ev"] == "commit" for row in rows)
    undos = sum(row["ev"] == "undo_commit" for row in rows)

    def rate(count, total):
        return f"{count / total:.1%} ({count}/{total})" if total else "n/a"

    print("\nLocal input replay")
    print("Top-1 selection rate", rate(sum(r.get("selected_idx") == 0 for r in picks), len(picks)))
    print("Expanded-panel usage rate", rate(sum(bool(r.get("from_expanded")) for r in picks), len(picks)))
    print("undo_commit rate per", "commit" if commits else "selection", rate(undos, commits or len(picks)))
    examples = Counter()
    for row in rows:
        if row["ev"] == "undo_commit":
            keys = ("ev", "raw_input", "committed_text")
        elif row["ev"] == "candidate_select" and row.get("selected_idx") != 0:
            keys = ("ev", "raw_input", "preedit", "top8", "selected_idx", "selected_text")
        else:
            continue
        examples[json.dumps({k: row[k] for k in keys if k in row}, ensure_ascii=False)] += 1
    print("Most frequent non-Top-1 and undo examples (up to 15)")
    for example, count in examples.most_common(15):
        print(f"{count}x {example}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path", type=Path)
    args = parser.parse_args()
    try:
        meta, perf, inputs = load(args.path)
    except (OSError, zipfile.BadZipFile, ValueError) as exc:
        parser.error(str(exc))
    print("Device and version", json.dumps(meta, ensure_ascii=False) if meta else "unavailable")
    performance(perf)
    if inputs:
        replay(inputs)


if __name__ == "__main__":
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(errors="backslashreplace")
    main()
