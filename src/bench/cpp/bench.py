#!/usr/bin/env python3
"""Runs the C++ benchmark, one configuration at a time, each in two processes. The same cases as the JMH benchmarks.

bench.py [--smoke] [--mixed] [--safe] [VERSION...]    writes build/results/cpp.json and prints p50, p99 and p99.9 in ns

With versions named, measures only those and writes build/results/cpp-some.json instead.
--mixed measures only the mixed rules as written, and also writes cpp-some.json.
--safe turns on the safety limits, and also writes cpp-some.json.
"""
import json
import pathlib
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parents[3]
VERSIONS = ["INTERPRETED", "WASM_OWN", "WASM_SHARED", "WASM_PER_RULE", "HANDWRITTEN", "WASM_BATCHED", "WASM_BATCHED_SAMPLED",
            "NATIVE_SHARED", "NATIVE_BATCHED", "NATIVE_BATCHED_SAMPLED"]
CONDITIONS = ["SMALL FIRST_FAILS", "SMALL FIRES", "MEDIUM FIRST_FAILS", "MEDIUM ALL_EVALUATED", "MEDIUM FIRES",
              "LARGE FIRST_FAILS", "LARGE ALL_EVALUATED", "LARGE FIRES"]
smoke = "--smoke" in sys.argv
only_mixed = "--mixed" in sys.argv
safe = "--safe" in sys.argv
some = [a for a in sys.argv[1:] if a not in ("--smoke", "--mixed", "--safe")]
if unknown := set(some) - set(VERSIONS):
    sys.exit(f"unknown: {unknown}")

# name, size and data, rules, instruments, updates per sample, measured ms. One rule is timed in batches, as in Java.
cases = [("one", "MEDIUM ALL_EVALUATED", 1, 1, 256, 500),
         ("scale 10000x1", "MEDIUM ALL_EVALUATED", 10000, 1, 1, 2000),
         ("scale 10000x100", "MEDIUM ALL_EVALUATED", 10000, 100, 1, 1000)]
cases += [("conditions " + c, c, 100, 1, 1, 500) for c in CONDITIONS]

# Rules of eight shapes with different numbers, from the files that the Java tests write.
cases += [(f"mixed {n}x{i}", f"MIXED {ROOT / 'build/golden'}", n, i, 1, 1000) for n, i in ((100, 1), (10000, 1), (10000, 100))]
cases += [("reversed " + c[0], c[1].replace("MIXED", "MIXED_REVERSED"), *c[2:]) for c in cases if c[0].startswith("mixed")]

if only_mixed:
    cases = [c for c in cases if c[0].startswith("mixed")]


def percentile(histogram, p):
    n = sum(c for _, c in histogram)
    if n * (1 - p) < 10:  # too few samples beyond it
        return None
    seen = 0
    for value, count in histogram:
        seen += count
        if seen >= p * n:
            return value


results = []
for name, rule, rules, instruments, batch, ms in cases:
    for version in some or VERSIONS:
        # Only the mixed rules have a choice that a sample can help with. Handwritten rules are the same when reversed.
        if "mixed" not in name and version.endswith("_SAMPLED") or "reversed" in name and version == "HANDWRITTEN":
            continue
        runs = []
        for _ in range(1 if smoke else 2):
            command = [ROOT / "build/cpp" / ("wasm_bench" if version.startswith("WASM") else "rules_bench"), version, *rule.split(" ", 1), rules, instruments, batch,
                       20 if smoke else 200, 20 if smoke else ms] + ["safe"] * safe
            runs.append(json.loads(subprocess.run([str(c) for c in command], check=True, capture_output=True, text=True).stdout))
        merged = {}
        for r in runs:
            for value, count in r["histogram"]:
                merged[value] = merged.get(value, 0) + count
        histogram = sorted(merged.items())
        row = {"case": name, "version": version, "p50": percentile(histogram, .5), "p99": percentile(histogram, .99),
               "p99.9": percentile(histogram, .999), "samples": sum(merged.values()),
               "p50 per process": [percentile(r["histogram"], .5) for r in runs], "compileMs": runs[0]["compileMs"]}
        results.append(row)
        print(f"{name:32} {version:22} {row['p50']!s:>9} {row['p99']!s:>9} {row['p99.9']!s:>9}"
              f"  n={row['samples']:<9} p50 per process {row['p50 per process']}  compile {row['compileMs']} ms", flush=True)

if not smoke:
    out = ROOT / ("build/results/cpp-some.json" if some or only_mixed or safe else "build/results/cpp.json")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(results, indent=1))
