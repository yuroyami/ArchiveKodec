#!/usr/bin/env python3
"""Run the shared JVM/Node CPU-time harness and check its versioned smoke baseline."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
BASELINE = ROOT / "benchmarks/baseline.json"
REFERENCE = ROOT / "benchmarks/reference"
RESULT_PREFIX = "BENCHMARK_RESULT "
META_PREFIX = "BENCHMARK_META "
CALIBRATION_PREFIX = "BENCHMARK_CALIBRATION "
CHECKSUMS = {"crc32", "crc32c", "adler32", "crc64", "xxhash32"}
JDK_OPERATIONS = {"jdk.deflate.decode", "jdk.crc32", "jdk.crc32c", "jdk.adler32",
                  "jdk.deflate.encode.1", "jdk.deflate.encode.6"}
# Codecs the umbrella registry must keep. The harness reports the ones it found in its metadata;
# a codec dropped from the registry fails here instead of disappearing from the report.
REQUIRED_CODECS = {"deflate", "deflate64", "bzip2", "lzma", "lzma2", "xz", "lzip", "zstd", "brotli", "ppmd",
                   "gzip", "zlib", "lz4", "snappy", "snappy-framed", "lzw", "packbits", "palmdoc", "compress", "lzop"}
SCHEMA = 2
# The crypto suite has no committed baseline. Throughput cases report MB/s, key derivations ms per call.
CRYPTO_THROUGHPUT = {"aes128.ecb", "aes256.ecb", "aes256.cbc.decrypt", "hmac.sha1",
                     "winzip.aes256.write", "winzip.aes256.read"}
CRYPTO_JDK = {"jdk.aes256.ecb", "jdk.hmac.sha1"}
CRYPTO_PER_CALL = {"pbkdf2.sha1.1000", "sevenzip.aes.open"}


def key(row):
    return row["platform"], row["operation"], row["corpus"], row["bytes"]


def operations(codecs, rows, target):
    """The operations one platform must report: every checksum, and a decoder and at least one encoder level per codec."""
    found = {row["operation"] for row in rows if row["platform"] == target}
    expected = set(CHECKSUMS) | (JDK_OPERATIONS if target == "jvm" else set())
    for codec in codecs:
        levels = {name for name in found if name.startswith(codec + ".encode.")}
        if not levels:
            raise ValueError(f"No encoder results for {codec} on {target}")
        expected |= levels | {codec + ".decode"}
    return expected


def validate(report):
    """Reject partial runs, duplicate measurements, invalid timers or corpus drift."""
    profile = report["profile"]
    if profile not in ("smoke", "full"):
        raise ValueError(f"Unknown profile: {profile}")
    if report["schema"] != SCHEMA or report["corpus_version"] != 1:
        raise ValueError("Unknown report or corpus version")
    codec_lists = {tuple(meta["codecs"]) for meta in report["runtimes"]}
    if len(codec_lists) != 1:
        raise ValueError(f"JVM and Node registries differ: {sorted(codec_lists)}")
    codecs = set(next(iter(codec_lists)))
    if not REQUIRED_CODECS <= codecs:
        raise ValueError(f"Codecs missing from the registry: {sorted(REQUIRED_CODECS - codecs)}")
    sizes = (100, 1024, 65536) if profile == "smoke" else (100, 1024, 65536, 4194304)
    rows = report["results"]
    expected = set()
    for target in ("jvm", "js"):
        names = operations(codecs, rows, target)
        for size in sizes:
            for corpus in ("text", "random", "runs"):
                expected.update((target, operation, corpus, size) for operation in names)
            expected.add((target, "deflate.decode", "stored", size))
            if target == "jvm":
                expected.add((target, "jdk.deflate.decode", "stored", size))
    manifest = json.loads((REFERENCE / "manifest.json").read_text())
    for entry in manifest["files"]:
        if entry["codec"] in codecs and entry["bytes"] in sizes:
            for target in ("jvm", "js"):
                expected.add((target, entry["codec"] + ".decode.reference", entry["corpus"], entry["bytes"]))
    if not codecs <= {entry["codec"] for entry in manifest["files"]} | set(manifest["without_reference"]):
        raise ValueError("Every codec needs a reference input or a reason in benchmarks/reference/manifest.json")
    if ({name for _, name, _, _ in expected if not name.startswith("jdk.")}
            != {name for platform, name, _, _ in expected if platform == "js"}):
        raise ValueError("JVM and Node measured different operations")
    actual = {key(row) for row in rows}
    if len(actual) != len(rows) or actual != expected:
        raise ValueError(f"Incomplete or duplicate results: {len(rows)} rows, expected {len(expected)}; "
                         f"missing {sorted(expected - actual)}, unexpected {sorted(actual - expected)}")
    digests = {}
    warmup_ns = 100_000_000 if profile == "smoke" else 250_000_000
    for row in rows:
        speed = row["mb_per_second"]
        times = row["cpu_ns_per_call"]
        allocated = row["allocated_bytes_per_call"]
        output = row["output_bytes"]
        if (not math.isfinite(speed) or speed <= 0 or row["iterations"] < 1
                or not math.isfinite(row["warmup_cpu_ns"])
                or row["warmup_cpu_ns"] < warmup_ns
                # Warm-up needs its minimum calls, unless it ran for ten times its time first.
                or (row["warmup_calls"] < max(8, min(20000, 4194304 // row["bytes"]))
                    and row["warmup_cpu_ns"] < 10 * warmup_ns)
                or len(times) != (3 if profile == "smoke" else 5)
                or any(not math.isfinite(value) or value <= 0 for value in times)
                or not math.isclose(speed, row["bytes"] * 1000 / min(times), rel_tol=1e-9)
                or (allocated is None) != (row["platform"] == "js") or (allocated is not None and allocated < 0)
                or (output is None) != (row["operation"].split(".")[0] in CHECKSUMS or row["operation"] in
                                        {"jdk.crc32", "jdk.crc32c", "jdk.adler32"})
                or (row["operation"].endswith(".decode") and output != row["bytes"])):
            raise ValueError(f"Invalid measurement: {key(row)}")
        corpus_key = row["corpus"], row["bytes"]
        previous = digests.setdefault(corpus_key, row["crc32"])
        if previous != row["crc32"]:
            raise ValueError(f"JVM/Node corpora differ: {corpus_key}")
    return {key(row): row for row in rows}


def calibration(report, target):
    """The platform's calibration time: the mean of the best samples before and after the suite."""
    runs = [min(row["cpu_ns_per_call"]) for row in report["calibration"] if row["platform"] == target]
    if len(runs) != 2 or any(not math.isfinite(value) or value <= 0 for value in runs):
        raise ValueError(f"Missing or invalid calibration on {target}")
    return sum(runs) / 2


def slowdowns(report, baseline):
    """Per operation, how much slower it is than the baseline, after dividing both by their calibration."""
    current = validate(report)
    previous = validate(baseline)
    if report["profile"] != baseline["profile"]:
        raise ValueError("The report and baseline profiles differ")
    if current.keys() != previous.keys():
        raise ValueError(f"The operations differ from the baseline; record a new one. Missing "
                         f"{sorted(previous.keys() - current.keys())}, new {sorted(current.keys() - previous.keys())}")
    scale = {target: calibration(report, target) / calibration(baseline, target) for target in ("jvm", "js")}
    result = {}
    for identity, row in current.items():
        old = previous[identity]
        if row["crc32"] != old["crc32"]:
            raise ValueError(f"Corpus changed without a new baseline: {identity}")
        result[identity] = min(row["cpu_ns_per_call"]) / min(old["cpu_ns_per_call"]) / scale[identity[0]]
    return result


def failures(ratios, baseline):
    """Operations over their platform's limit, and the platforms whose geometric mean is over its limit."""
    limits, mean_limits = baseline["max_slowdown"], baseline["max_mean_slowdown"]
    for target in ("jvm", "js"):
        if not 0 < mean_limits[target] <= limits[target]:
            raise ValueError("Baseline limits must satisfy 0 < max_mean_slowdown <= max_slowdown for each platform")
    slow = sorted(identity for identity, ratio in ratios.items() if ratio > 1 + limits[identity[0]])
    means = {}
    for target in ("jvm", "js"):
        values = [ratio for identity, ratio in ratios.items() if identity[0] == target]
        means[target] = math.exp(sum(math.log(ratio) for ratio in values) / len(values))
    return slow, means, sorted(target for target, mean in means.items() if mean > 1 + mean_limits[target])


def compare(report, baseline):
    """Fail on an operation slower than its platform's max_slowdown allows, or on a platform whose geometric mean is
    slower than its max_mean_slowdown allows. Returns the geometric mean slowdown of each platform."""
    ratios = slowdowns(report, baseline)
    slow, means, slow_means = failures(ratios, baseline)
    messages = [f"{'/'.join(map(str, identity))}: {ratios[identity]:.3f}x the baseline time, "
                f"limit {1 + baseline['max_slowdown'][identity[0]]:.2f}x" for identity in slow]
    messages += [f"{target} geometric mean: {means[target]:.3f}x the baseline time, "
                 f"limit {1 + baseline['max_mean_slowdown'][target]:.2f}x" for target in slow_means]
    if messages:
        raise ValueError("Benchmark regression:\n" + "\n".join(messages))
    return means


def validate_crypto(report):
    """Reject a crypto run with missing operations or invalid timings."""
    sizes = (65536,) if report["profile"] == "smoke" else (65536, 4194304)
    expected = set()
    for target in ("jvm", "js"):
        throughput = CRYPTO_THROUGHPUT | (CRYPTO_JDK if target == "jvm" else set())
        expected.update((target, operation, size) for operation in throughput for size in sizes)
        expected.update((target, operation, 0) for operation in CRYPTO_PER_CALL)
    rows = report["results"]
    actual = {(row["platform"], row["operation"], row["bytes"]) for row in rows}
    if len(actual) != len(rows) or actual != expected:
        raise ValueError(f"Incomplete or duplicate crypto results: missing {sorted(expected - actual)}, "
                         f"unexpected {sorted(actual - expected)}")
    for row in rows:
        value = row.get("mb_per_second") if row["bytes"] else row.get("ms_per_call")
        if value is None or not math.isfinite(value) or value <= 0:
            raise ValueError(f"Invalid crypto measurement: {row['platform']} {row['operation']}")


def print_crypto(report):
    rows = {(row["platform"], row["operation"], row["bytes"]): row for row in report["results"]}
    print(f"{'Operation':<22}{'Bytes':>9}  {'JVM':>14}  {'Node':>14}")
    for operation, size in sorted({(o, b) for _, o, b in rows}, key=lambda item: (item[1] == 0, item[1], item[0])):
        cells = []
        for target in ("jvm", "js"):
            row = rows.get((target, operation, size))
            if row is None:
                cells.append("-")
            elif size:
                cells.append(f"{row['mb_per_second']:.1f} MB/s")
            else:
                cells.append(f"{row['ms_per_call']:.2f} ms")
        print(f"{operation:<22}{size if size else '-':>9}  {cells[0]:>14}  {cells[1]:>14}")


def node():
    """Node from PATH, else the one the Kotlin Toolchain downloaded."""
    found = shutil.which("node")
    if found:
        return found
    cache = Path.home() / ("Library/Caches/JetBrains/Kotlin" if sys.platform == "darwin" else ".cache/JetBrains/Kotlin")
    downloaded = sorted(cache.glob("extract.cache/*node-v*/bin/node"))
    if downloaded:
        return str(downloaded[-1])
    raise RuntimeError(f"No node executable on PATH or in {cache}")


def check_references():
    """Refuse to time reference inputs that differ from benchmarks/reference/manifest.json."""
    for entry in json.loads((REFERENCE / "manifest.json").read_text())["files"]:
        digest = hashlib.sha256((REFERENCE / entry["file"]).read_bytes()).hexdigest()
        if digest != entry["sha256"]:
            raise ValueError(f"benchmarks/reference/{entry['file']} differs from manifest.json; run make.py")


def run_harness(kotlin, environment):
    """Run the JVM and then the Node harness; return their results, metadata and calibration lines."""
    runs = {
        "JVM": [kotlin, "run", "-m", "benchmarks-jvm", "--jvm-args=-Xmx2g"],
        "Node": [node(), str(ROOT / "build/artifacts/CompiledWebArtifact/benchmarks-jsjsrelease/kotlin-output/benchmarks-js.mjs")],
    }
    results, metadata, calibrations = [], [], []
    for name, command in runs.items():
        with subprocess.Popen(command, cwd=ROOT, env=environment, stdout=subprocess.PIPE,
                              stderr=subprocess.STDOUT, text=True, bufsize=1) as process:
            for line in process.stdout:
                print(line, end="", flush=True)
                if line.startswith(RESULT_PREFIX):
                    results.append(json.loads(line[len(RESULT_PREFIX):]))
                elif line.startswith(META_PREFIX):
                    metadata.append(json.loads(line[len(META_PREFIX):]))
                elif line.startswith(CALIBRATION_PREFIX):
                    calibrations.append(json.loads(line[len(CALIBRATION_PREFIX):]))
            if process.wait():
                raise RuntimeError(f"The {name} benchmarks failed with exit code {process.returncode}")
    return results, metadata, calibrations


def merge_rerun(report, rerun_results, rerun_calibration):
    """Replace each re-run operation with its second run when that one is faster after calibration."""
    merged = json.loads(json.dumps(report))
    scale = {}
    for target in ("jvm", "js"):
        runs = [min(row["cpu_ns_per_call"]) for row in rerun_calibration if row["platform"] == target]
        if runs:
            scale[target] = (sum(runs) / len(runs)) / calibration(report, target)
    rows = {key(row): index for index, row in enumerate(merged["results"])}
    for row in rerun_results:
        index = rows[key(row)]
        old = merged["results"][index]
        if min(row["cpu_ns_per_call"]) / scale[row["platform"]] < min(old["cpu_ns_per_call"]):
            # Express the second run in the first run's calibration, so one report has one machine speed.
            factor = 1 / scale[row["platform"]]
            adjusted = dict(row, cpu_ns_per_call=[value * factor for value in row["cpu_ns_per_call"]])
            adjusted["mb_per_second"] = adjusted["bytes"] * 1000 / min(adjusted["cpu_ns_per_call"])
            adjusted["rerun"] = True
            merged["results"][index] = adjusted
    return merged


def rerun_slow(kotlin, environment, slow, report, baseline):
    only = ",".join(f"{operation}|{corpus}|{size}" for _, operation, corpus, size in slow)
    results, _, calibrations = run_harness(kotlin, dict(environment, BENCHMARK_ONLY=only))
    wanted = set(slow)
    return merge_rerun(report, [row for row in results if key(row) in wanted], calibrations)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--profile", choices=("smoke", "full"), default="smoke")
    parser.add_argument("--suite", choices=("codecs", "crypto"), default="codecs",
                        help="codecs (the default, with the committed baseline) or crypto (encryption costs, no baseline)")
    parser.add_argument("--check", action="store_true", help="Compare smoke results with the committed baseline")
    parser.add_argument("--record-baseline", action="store_true", help="Deliberately replace the smoke baseline")
    parser.add_argument("--output", type=Path, help="Where to save the report (default: benchmarks/build/<suite>.json, "
                                                     "or results.json for the codecs suite)")
    args = parser.parse_args()
    if args.output is None:
        args.output = ROOT / ("benchmarks/build/results.json" if args.suite == "codecs" else f"benchmarks/build/{args.suite}.json")
    if args.suite != "codecs" and (args.check or args.record_baseline):
        parser.error("Only the codecs suite has a baseline")
    if args.profile != "smoke" and (args.check or args.record_baseline):
        parser.error("Baseline checks and updates require the smoke profile")
    if args.check and args.record_baseline:
        parser.error("Checking and replacing the baseline are separate operations")
    check_references()
    kotlin = str(ROOT / ("kotlin.bat" if sys.platform == "win32" else "kotlin"))
    environment = dict(os.environ, BENCHMARK_PROFILE=args.profile, BENCHMARK_SUITE=args.suite,
                       BENCHMARK_REFERENCE_DIR=str(REFERENCE), KOTLIN_CLI_NO_WELCOME_BANNER="1")
    # Finish both builds before timing, then run each runtime on its own,
    # so neither measures CPU contention from the compiler or the other runtime.
    subprocess.run([kotlin, "build", "-m", "benchmarks-jvm"], cwd=ROOT, env=environment, check=True)
    subprocess.run([kotlin, "task", ":benchmarks-js:linkJs"], cwd=ROOT, env=environment, check=True)
    results, metadata, calibrations = run_harness(kotlin, environment)
    if ({row["platform"] for row in metadata} != {"jvm", "js"} or len(metadata) != 2
            or any(row["profile"] != args.profile or row["corpus_version"] != 1 for row in metadata)):
        raise ValueError("Missing or inconsistent JVM/Node run metadata")
    report = {
        "schema": SCHEMA, "corpus_version": 1, "profile": args.profile,
        "recorded_at": datetime.now(timezone.utc).isoformat(),
        "os": platform.platform(), "machine": platform.machine(),
        "revision": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
        "dirty": bool(subprocess.check_output(["git", "status", "--porcelain"], cwd=ROOT, text=True)),
        "runtimes": metadata, "results": results, "calibration": calibrations,
    }
    if args.suite == "crypto":
        report["suite"] = "crypto"
        validate_crypto(report)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(report, indent=2) + "\n")
        print(f"Saved {len(results)} measurements to {args.output}")
        print_crypto(report)
        return
    validate(report)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2) + "\n")
    print(f"Saved {len(results)} measurements to {args.output}")
    if args.check:
        baseline = json.loads(BASELINE.read_text())
        slow, _, _ = failures(slowdowns(report, baseline), baseline)
        if slow:
            # Shared runners stall now and then. Time the failing operations once more, with fresh
            # calibration, and keep the faster of the two runs for each.
            print(f"Re-running {len(slow)} operations over the limit: {slow}")
            rerun = rerun_slow(kotlin, environment, slow, report, baseline)
            args.output.write_text(json.dumps(rerun, indent=2) + "\n")
            report = rerun
        means = compare(report, baseline)
        print("Smoke baseline passed; geometric mean " +
              ", ".join(f"{target} {mean:.3f}x" for target, mean in means.items()) + " the baseline time")
    if args.record_baseline:
        # Measured on shared cloud runners: after one re-run, single operations still vary up to 1.8x on the
        # JVM and 2.2x on Node between identical runs, while each platform's geometric mean stays within 8%.
        report["max_slowdown"] = {"jvm": 1.0, "js": 1.5}
        report["max_mean_slowdown"] = {"jvm": 0.10, "js": 0.10}
        BASELINE.write_text(json.dumps(report, indent=2) + "\n")
        print(f"Replaced {BASELINE}; review and document these measurements before committing")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, RuntimeError, KeyError, subprocess.SubprocessError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
