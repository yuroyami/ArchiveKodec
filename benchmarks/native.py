#!/usr/bin/env python3
"""Measure each codec against its native library and write docs/speed.md.

Builds benchmarks/native/bench.c against the system's libraries (zlib, libzstd, liblzma, libbrotli,
liblz4, libbz2, libsnappy), times each codec at the levels of design/stage-5-speed.md D2 on the
corpora, then runs the Kotlin harness's speed suite (benchmarks/run.py --suite speed) on the same
inputs and levels, decoding the streams the native libraries wrote. The report gives MB/s per
platform and the ratio of native's speed to ours, and marks rows over the bar: decode more than
2 times slower, or encode more than 3 times, on the JVM or linuxX64.

    python3 benchmarks/native.py [--platforms jvm,linuxX64,js,wasmJs] [--profile full|smoke]
                                 [--codecs zstd,lz4] [--no-write]
    python3 benchmarks/native.py --from-saved

Needs the development packages of those libraries and a C compiler (on Debian and Ubuntu:
zlib1g-dev libzstd-dev liblzma-dev libbrotli-dev liblz4-dev libbz2-dev libsnappy-dev).
"""
import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import platform
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import run  # noqa: E402  (fetch_corpora, PLATFORMS)

ROOT = Path(__file__).resolve().parents[1]
WORK = ROOT / "benchmarks/build/speed"
REPORT = ROOT / "docs/speed.md"
REASONS = ROOT / "benchmarks/speed-reasons.json"

# The levels D2 judges, per codec; 0 is the codec's default (it has no levels).
CASES = [
    ("deflate", [6, 9]), ("zstd", [1, 3, 19]), ("xz", [6]), ("brotli", [1, 5, 11]),
    ("lz4", [1, 9]), ("bzip2", [9]), ("snappy", [0]), ("crc32", [0]), ("adler32", [0]),
]
LIBRARIES = {"deflate": "zlib", "crc32": "zlib", "adler32": "zlib", "zstd": "libzstd", "xz": "liblzma",
             "brotli": "libbrotli", "lz4": "liblz4", "bzip2": "libbz2", "snappy": "libsnappy"}
PACKAGES = ["zlib1g", "libzstd1", "liblzma5", "libbrotli1", "liblz4-1", "libbz2-1.0", "libsnappy1v5"]
BARRED = ("jvm", "linuxX64")
BAR = {"decode": 2.0, "encode": 3.0}


def build_bench():
    WORK.mkdir(parents=True, exist_ok=True)
    binary = WORK / "bench"
    subprocess.run(["cc", "-O2", "-o", str(binary), str(ROOT / "benchmarks/native/bench.c"),
                    "-lz", "-lzstd", "-llzma", "-lbrotlienc", "-lbrotlidec", "-llz4", "-lbz2", "-lsnappy"], check=True)
    return binary


def inputs(profile):
    """One file per corpus: the Canterbury Corpus concatenated, and with --profile full the large Canterbury files and,
    if ARCHIVEKODEC_SILESIA is set, the Silesia Corpus, each concatenated in its manifest's order."""
    files = run.fetch_corpora(profile)
    groups = {"canterbury": [path for path in files if "testResources" in str(path)]}
    large = [path for path in files if path.name in ("E.coli", "bible.txt", "world192.txt")]
    if large:
        groups["canterbury-large"] = large
    silesia = [path for path in files if path not in groups["canterbury"] and path not in large]
    if silesia:
        groups["silesia"] = silesia
    result = {}
    for name, paths in groups.items():
        target = WORK / f"{name}.bin"
        target.write_bytes(b"".join(path.read_bytes() for path in paths))
        result[name] = target
    return result


def timing(profile):
    return ("100", "50", "3") if profile == "smoke" else ("250", "100", "5")


def native_rows(binary, corpora, cases, profile):
    rows, lines = [], []
    for corpus, path in corpora.items():
        for codec, levels in cases:
            for level in levels:
                stream = WORK / f"{corpus}.{codec}.{level}"
                output = subprocess.run([str(binary), codec, str(level), str(path), str(stream), corpus, *timing(profile)],
                                        check=True, capture_output=True, text=True).stdout
                for line in output.splitlines():
                    if line.startswith(run.RESULT_PREFIX):
                        row = json.loads(line[len(run.RESULT_PREFIX):])
                        rows.append(row)
                        print(f"native {corpus:<18}{row['operation']:<22}{row['mb_per_second']:>10.1f} MB/s", flush=True)
                lines.append("\t".join([codec, str(level), corpus, str(path), str(stream)]))
    return rows, lines


def kotlin_rows(lines, platforms, profile):
    output = WORK / "kotlin.json"
    environment = dict(os.environ, BENCHMARK_SPEED_CASES="\n".join(lines))
    subprocess.run([sys.executable, str(ROOT / "benchmarks/run.py"), "--suite", "speed", "--profile", profile,
                    "--platforms", ",".join(platforms), "--output", str(output)], check=True, env=environment, cwd=ROOT)
    report = json.loads(output.read_text())
    return report["results"], report["runtimes"]


def versions():
    found = subprocess.run(["dpkg-query", "-W", "-f", "${Package} ${Version}\n", *PACKAGES],
                           capture_output=True, text=True).stdout.strip()
    return found.replace("\n", ", ") if found else "unknown"


def cpu():
    try:
        for line in Path("/proc/cpuinfo").read_text().splitlines():
            if line.startswith("model name"):
                return line.split(":", 1)[1].strip()
    except OSError:
        pass
    return platform.processor() or platform.machine()


def write_report(native, kotlin, runtimes, platforms, profile, recorded=None):
    reasons = json.loads(REASONS.read_text()) if REASONS.exists() else {}
    speed = {(row["platform"], row["corpus"], row["operation"]): row["mb_per_second"] for row in native + kotlin}
    corpora = list(dict.fromkeys(row["corpus"] for row in native))
    sizes = {row["corpus"]: row["bytes"] for row in native}
    over = []
    out = ["# Speed against native", "",
           "Generated by `benchmarks/native.py`; do not edit by hand. Each row times one operation, single thread, CPU",
           "time, best of the samples after a warm-up, on the same input on every side. Decoders decode the stream the",
           "native library encoded. A ratio is native's speed over ours (2.0 is half native's speed). The bar of",
           "[design/stage-5-speed.md](https://github.com/yuroyami/ArchiveKodec/blob/main/design/stage-5-speed.md) D2: decode within 2 times native and encode within 3",
           f"times on the JVM and linuxX64; a row over it is marked **over** and has its reason below.", "",
           recorded or (
               f"Recorded {datetime.now(timezone.utc).strftime('%Y-%m-%d')} on {cpu()}, {platform.platform()}, profile `{profile}`, at "
               f"{subprocess.check_output(['git', 'rev-parse', '--short', 'HEAD'], cwd=ROOT, text=True).strip()}."),
           f"Native libraries: {versions()}.",
           "Runtimes: " + "; ".join(f"{row['platform']} {row['runtime']}" for row in runtimes) + ".", ""]
    for corpus in corpora:
        out += [f"## {corpus} ({sizes[corpus]:,} bytes)", "",
                "| Operation | Native MB/s | " + " | ".join(f"{target} MB/s | ratio" for target in platforms) + " |",
                "| --- | ---: | " + " | ".join("---: | ---:" for _ in platforms) + " |"]
        operations = list(dict.fromkeys(row["operation"] for row in native if row["corpus"] == corpus))
        for operation in operations:
            reference = speed[("native", corpus, operation)]
            cells = []
            for target in platforms:
                ours = speed.get((target, corpus, operation))
                if ours is None:
                    cells += ["-", "-"]
                    continue
                ratio = reference / ours
                kind = "decode" if ".decode" in operation else "encode" if ".encode" in operation else "decode"
                mark = ""
                if target in BARRED and ratio > BAR[kind]:
                    mark = " **over**"
                    over.append((corpus, operation, target, ratio))
                cells += [f"{ours:,.1f}", f"{ratio:.2f}{mark}"]
            label = operation if operation in ("crc32", "adler32") else operation.replace(".0", " (default)") if operation.endswith(".0") else operation
            out.append(f"| {label} ({LIBRARIES[operation.split('.')[0]]}) | {reference:,.1f} | " + " | ".join(cells) + " |")
        out.append("")
    out += ["## Rows over the bar", ""]
    if not over:
        out.append("None.")
    for corpus, operation, target, ratio in over:
        reason = reasons.get(operation, "Not yet explained: a Stage 5 step works on it.")
        out.append(f"- {corpus}, {operation}, {target}: {ratio:.2f} times native. {reason}")
    out.append("")
    REPORT.write_text("\n".join(out))
    print(f"Wrote {REPORT}: {len(over)} rows over the bar")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--platforms", default=",".join(run.PLATFORMS))
    parser.add_argument("--profile", choices=("smoke", "full"), default="full")
    parser.add_argument("--codecs", default=None, help="Comma-separated subset of the codecs")
    parser.add_argument("--no-write", action="store_true", help="Print the measurements without writing docs/speed.md")
    parser.add_argument("--from-saved", action="store_true",
                        help="Write docs/speed.md again from the last run's saved measurements, keeping its Recorded line "
                             "(after a change to benchmarks/speed-reasons.json)")
    args = parser.parse_args()
    platforms = [target for target in run.PLATFORMS if target in args.platforms.split(",")]
    if args.from_saved:
        report = json.loads((WORK / "kotlin.json").read_text())
        recorded = next(line for line in REPORT.read_text().splitlines() if line.startswith("Recorded "))
        saved = list(dict.fromkeys(row["platform"] for row in report["results"]))
        write_report(json.loads((WORK / "native.json").read_text()), report["results"], report["runtimes"],
                     [target for target in run.PLATFORMS if target in saved], recorded.split(" profile `")[1].split("`")[0], recorded)
        return
    cases = CASES if args.codecs is None else [case for case in CASES if case[0] in args.codecs.split(",")]
    binary = build_bench()
    corpora = inputs(args.profile)
    native, lines = native_rows(binary, corpora, cases, args.profile)
    kotlin, runtimes = kotlin_rows(lines, platforms, args.profile)
    (WORK / "native.json").write_text(json.dumps(native, indent=2) + "\n")
    if not args.no_write:
        write_report(native, kotlin, runtimes, platforms, args.profile)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, RuntimeError, KeyError, subprocess.SubprocessError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
