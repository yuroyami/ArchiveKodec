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
import tarfile
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
BASELINE = ROOT / "benchmarks/baseline.json"
REFERENCE = ROOT / "benchmarks/reference"
RESULT_PREFIX = "BENCHMARK_RESULT "
META_PREFIX = "BENCHMARK_META "
CALIBRATION_PREFIX = "BENCHMARK_CALIBRATION "
CHECKSUMS = {"crc32", "crc32c", "adler32", "crc64", "xxhash32"}
JDK_OPERATIONS = {"jdk.deflate.decode", "jdk.crc32", "jdk.crc32c", "jdk.adler32",
                  "jdk.deflate.encode.1", "jdk.deflate.encode.6"}
# On the JVM these checksums hand off to java.util.zip, whose speed is the CPU's CRC instructions:
# one runner measured them 4 times slower than another, relative to the calibration loop, with the
# JDK's own references just as slow. The gate holds each to its JDK reference in the same run
# instead, which catches a lost hand-off; the JDK references themselves measure the JDK, not
# ArchiveKodec, so neither counts against the baseline.
JVM_DELEGATED = {"crc32": "jdk.crc32", "adler32": "jdk.adler32", "crc32c": "jdk.crc32c"}
# Codecs the umbrella registry must keep. The harness reports the ones it found in its metadata;
# a codec dropped from the registry fails here instead of disappearing from the report.
REQUIRED_CODECS = {"deflate", "deflate64", "bzip2", "lzma", "lzma2", "xz", "lzip", "zstd", "brotli", "ppmd",
                   "gzip", "zlib", "lz4", "snappy", "snappy-framed", "lzw", "packbits", "palmdoc", "compress", "lzop",
                   "lzfse", "lzvn"}
# The streams suite: archive reads and writes beside the four rows of every codec.
STREAM_LIMITS = ROOT / "benchmarks/stream-limits.json"
RAR_FILE = ROOT / "archivekodec/testResources@jvm/rar4/ppmd_lzss_conversion.rar"
STREAM_OPERATIONS = {"zstd.window27.decode.stream", "7z.ppmd.read", "7z.aes.read", "zip.aes.read", "cab.lzx.read", "wim.lzx.read",
                     "wim.lzms.read", "lha.lh5.read", "rar.read", "zip.small.read", "tar.small.read", "zip.small.write",
                     "tar.small.write"}
# Times are compared after dividing by the calibration loop, across machines and architectures, so the limit is wide.
MAX_STREAM_SLOWDOWN = 3.0
# An encoder session may write this much more than the array call.
MAX_SESSION_GROWTH = 1.02
SCHEMA = 2
# The codec suite runs on all four; the crypto suite on the JVM and Node.
PLATFORMS = ("jvm", "js", "wasmJs", "linuxX64")
CRYPTO_PLATFORMS = ("jvm", "js")
# Limits measured on a shared cloud worker over two pairs of identical runs. After one re-run, single operations
# still varied up to 1.9x on the JVM, 1.6x native and 2.2x on Kotlin/Wasm. Kotlin/JS inputs of 1 KiB and less
# were bimodal, 0.2x to 5x, as V8 tiers code differently from one process to the next, so those count only in the
# mean; its 64 KiB cases varied up to 2x. Each platform's geometric mean stayed within 9%.
MAX_SLOWDOWN = {target: 1.5 for target in PLATFORMS}
MAX_MEAN_SLOWDOWN = {target: 0.15 for target in PLATFORMS}
MAX_SINGLE_SLOWDOWN = {target: 9.0 for target in PLATFORMS}
PER_OPERATION_MIN_BYTES = {"jvm": 0, "js": 65536, "wasmJs": 0, "linuxX64": 0}
# The crypto suite has no committed baseline. Throughput cases report MB/s, key derivations ms per call.
CRYPTO_THROUGHPUT = {prefix + name for prefix in ("", "kotlin.")
                     for name in ("aes128.ecb", "aes256.ecb", "aes256.cbc.decrypt", "hmac.sha1", "hmac.sha256")
                     } | {"winzip.aes256.write", "winzip.aes256.read"}
CRYPTO_JDK = {"jdk.aes256.ecb", "jdk.hmac.sha1"}
CRYPTO_PER_CALL = {"pbkdf2.sha1.1000", "kotlin.pbkdf2.sha1.1000", "pbkdf2.sha256.32800",
                   "kotlin.pbkdf2.sha256.32800", "sevenzip.aes.open"}


def key(row):
    return row["platform"], row["operation"], row.get("corpus"), row["bytes"]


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


def platforms(report):
    return tuple(target for target in PLATFORMS if any(meta["platform"] == target for meta in report["runtimes"]))


def validate(report):
    """Reject partial runs, duplicate measurements, invalid timers or corpus drift."""
    profile = report["profile"]
    if profile not in ("smoke", "full"):
        raise ValueError(f"Unknown profile: {profile}")
    if report["schema"] != SCHEMA or report["corpus_version"] != 1:
        raise ValueError("Unknown report or corpus version")
    codec_lists = {tuple(meta["codecs"]) for meta in report["runtimes"]}
    if len(codec_lists) != 1:
        raise ValueError(f"The platforms' registries differ: {sorted(codec_lists)}")
    codecs = set(next(iter(codec_lists)))
    if not REQUIRED_CODECS <= codecs:
        raise ValueError(f"Codecs missing from the registry: {sorted(REQUIRED_CODECS - codecs)}")
    sizes = (100, 1024, 65536) if profile == "smoke" else (100, 1024, 65536, 4194304)
    rows = report["results"]
    expected = set()
    targets = platforms(report)
    if not targets or len(targets) != len(report["runtimes"]):
        raise ValueError("Unknown, duplicate or no platforms")
    for target in targets:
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
            for target in targets:
                expected.add((target, entry["codec"] + ".decode.reference", entry["corpus"], entry["bytes"]))
    if not codecs <= {entry["codec"] for entry in manifest["files"]} | set(manifest["without_reference"]):
        raise ValueError("Every codec needs a reference input or a reason in benchmarks/reference/manifest.json")
    common = {name for _, name, _, _ in expected if not name.startswith("jdk.")}
    if any(common != {name for platform, name, _, _ in expected if platform == target and not name.startswith("jdk.")}
           for target in targets):
        raise ValueError("The platforms measured different operations")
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
                or (allocated is None) != (row["platform"] != "jvm") or (allocated is not None and allocated < 0)
                or (output is None) != (row["operation"].split(".")[0] in CHECKSUMS or row["operation"] in
                                        {"jdk.crc32", "jdk.crc32c", "jdk.adler32"})
                or (row["operation"].endswith(".decode") and output != row["bytes"])):
            raise ValueError(f"Invalid measurement: {key(row)}")
        corpus_key = row["corpus"], row["bytes"]
        previous = digests.setdefault(corpus_key, row["crc32"])
        if previous != row["crc32"]:
            raise ValueError(f"The platforms' corpora differ: {corpus_key}")
    return {key(row): row for row in rows}


def calibration(report, target):
    """The platform's calibration time: the mean of the best samples before and after the suite."""
    runs = [min(row["cpu_ns_per_call"]) for row in report["calibration"] if row["platform"] == target]
    if len(runs) != 2 or any(not math.isfinite(value) or value <= 0 for value in runs):
        raise ValueError(f"Missing or invalid calibration on {target}")
    return sum(runs) / 2


def slowdowns(report, baseline):
    """Per operation, how much slower it is than the baseline, after dividing both by their calibration."""
    if not set(platforms(report)) <= set(platforms(baseline)):
        raise ValueError(f"The report covers {platforms(report)}, the baseline only {platforms(baseline)}")
    if platforms(report) != platforms(baseline):
        # A run of some platforms (--platforms) is compared with those platforms of the baseline.
        kept = set(platforms(report))
        baseline = dict(baseline, runtimes=[meta for meta in baseline["runtimes"] if meta["platform"] in kept],
                        results=[row for row in baseline["results"] if row["platform"] in kept],
                        calibration=[row for row in baseline["calibration"] if row["platform"] in kept])
    current = validate(report)
    previous = validate(baseline)
    if report["profile"] != baseline["profile"]:
        raise ValueError("The report and baseline profiles differ")
    if current.keys() != previous.keys():
        raise ValueError(f"The operations differ from the baseline; record a new one. Missing "
                         f"{sorted(previous.keys() - current.keys())}, new {sorted(current.keys() - previous.keys())}")
    scale = {target: calibration(report, target) / calibration(baseline, target) for target in platforms(report)}
    result = {}
    for identity, row in current.items():
        old = previous[identity]
        if row["crc32"] != old["crc32"]:
            raise ValueError(f"Corpus changed without a new baseline: {identity}")
        result[identity] = min(row["cpu_ns_per_call"]) / min(old["cpu_ns_per_call"]) / scale[identity[0]]
    return result


def failures(ratios, baseline):
    """The measurements to time again, the platforms' geometric means, the platforms over their mean limit, and a
    message for each operation over its limit.

    An operation is judged by its geometric mean over its inputs (each corpus and size at or above
    per_operation_min_bytes), against max_slowdown: a slower codec shows on all of them, while a shared runner's JIT
    or cache stalls one at a time (see docs/benchmarks.md). A single input fails on its own only above
    max_single_slowdown, which catches a slow path that only one input reaches.
    """
    limits, mean_limits = baseline["max_slowdown"], baseline["max_mean_slowdown"]
    single_limits = baseline.get("max_single_slowdown", MAX_SINGLE_SLOWDOWN)
    targets = sorted({identity[0] for identity in ratios})
    for target in targets:
        if not 0 < mean_limits[target] <= limits[target] <= single_limits[target]:
            raise ValueError("Baseline limits must satisfy 0 < max_mean_slowdown <= max_slowdown <= max_single_slowdown"
                             " for each platform")
    minimum = baseline.get("per_operation_min_bytes", {})
    groups = {}
    for identity, ratio in ratios.items():
        if identity[3] >= minimum.get(identity[0], 0):
            groups.setdefault(identity[:2], []).append(identity)
    slow, messages = set(), []
    for (target, operation), identities in sorted(groups.items()):
        mean = math.exp(sum(math.log(ratios[identity]) for identity in identities) / len(identities))
        worst = max(identities, key=ratios.get)
        if mean > 1 + limits[target]:
            slow.update(identities)
            messages.append(f"{target}/{operation}: {mean:.3f}x the baseline time over {len(identities)} inputs, "
                            f"limit {1 + limits[target]:.2f}x; slowest {'/'.join(map(str, worst[2:]))} at "
                            f"{ratios[worst]:.3f}x")
        for identity in identities:
            if ratios[identity] > 1 + single_limits[target]:
                slow.add(identity)
                messages.append(f"{'/'.join(map(str, identity))}: {ratios[identity]:.3f}x the baseline time, "
                                f"limit {1 + single_limits[target]:.2f}x for a single input")
    means = {}
    for target in targets:
        values = [ratio for identity, ratio in ratios.items() if identity[0] == target]
        means[target] = math.exp(sum(math.log(ratio) for ratio in values) / len(values))
    slow_means = sorted(target for target, mean in means.items() if mean > 1 + mean_limits[target])
    return sorted(slow), means, slow_means, messages


def outside_baseline(identity):
    """Whether [identity] is left out of the baseline comparison (see JVM_DELEGATED)."""
    return identity[0] == "jvm" and (identity[1] in JDK_OPERATIONS or identity[1] in JVM_DELEGATED)


def delegation_failures(report, baseline):
    """Each JVM_DELEGATED operation slower than its JDK reference in the same run allows."""
    rows = validate(report)
    limit = 1 + baseline["max_slowdown"]["jvm"]
    messages = []
    for (target, operation, corpus, size), row in sorted(rows.items()):
        reference = rows.get((target, JVM_DELEGATED.get(operation), corpus, size)) if target == "jvm" else None
        if reference is None:
            continue
        ratio = min(row["cpu_ns_per_call"]) / min(reference["cpu_ns_per_call"])
        if ratio > limit:
            messages.append(f"jvm/{operation}/{corpus}/{size}: {ratio:.3f}x the time of {reference['operation']} "
                            f"in the same run, limit {limit:.2f}x")
    return messages


def compare(report, baseline):
    """Fail on an operation slower than its platform's max_slowdown allows, or on a platform whose geometric mean is
    slower than its max_mean_slowdown allows. Returns the geometric mean slowdown of each platform."""
    ratios = {identity: ratio for identity, ratio in slowdowns(report, baseline).items() if not outside_baseline(identity)}
    _, means, slow_means, messages = failures(ratios, baseline)
    messages += delegation_failures(report, baseline)
    messages += [f"{target} geometric mean: {means[target]:.3f}x the baseline time, "
                 f"limit {1 + baseline['max_mean_slowdown'][target]:.2f}x" for target in slow_means]
    if messages:
        raise ValueError("Benchmark regression:\n" + "\n".join(messages))
    return means


CORPORA = ROOT / "benchmarks/corpora.json"
CORPUS_DIR = ROOT / "benchmarks/build/corpora"
CORPORA_PLATFORMS = ("jvm", "js")
SMALL_ENTRY_OPERATIONS = {("entries/zip", "zip.read.all"), ("entries/zip", "zip.write"),
                          ("entries/tar", "tar.read.all"), ("entries/tar", "tar.write")}
CONSUMER_OPERATIONS = {("consumer/png-idat", "zlib.decode"), ("consumer/pdf-content", "pdf.flate.decode"),
                       ("consumer/pdf-content", "pdf.lzw.decode"), ("consumer/pdf-scan", "pdf.runlength.decode")}


def fetch_corpora(profile):
    """The corpus files the profile needs, as paths: committed ones in place, downloaded ones checked and unpacked."""
    manifest = json.loads(CORPORA.read_text())
    paths = []
    for archive in manifest["archives"]:
        if archive.get("profile", "smoke") == "full" and profile != "full":
            continue
        if "path" in archive:
            paths += [ROOT / archive["path"] / name for name in archive["files"]]
            continue
        CORPUS_DIR.mkdir(parents=True, exist_ok=True)
        path = CORPUS_DIR / (archive["name"] + ".tar.gz")
        if not path.exists() or hashlib.sha256(path.read_bytes()).hexdigest() != archive["sha256"]:
            print(f"Downloading {archive['url']}")
            with urllib.request.urlopen(archive["url"], timeout=120) as response:
                data = response.read()
            if hashlib.sha256(data).hexdigest() != archive["sha256"]:
                raise ValueError(f"{archive['url']} does not match its SHA-256 in benchmarks/corpora.json")
            path.write_bytes(data)
        with tarfile.open(path) as bundle:
            for name in archive["files"]:
                member = bundle.getmember(name)
                if not member.isfile():
                    raise ValueError(f"{name} in {path.name} is not a regular file")
                (CORPUS_DIR / name).write_bytes(bundle.extractfile(member).read())
                paths.append(CORPUS_DIR / name)
    # The Silesia corpus is opt-in, as for the corpus tests: its files are larger and not redistributable.
    silesia = os.environ.get("ARCHIVEKODEC_SILESIA")
    if silesia:
        paths += sorted(path for path in Path(silesia).iterdir() if path.is_file())
    if len({path.name for path in paths}) != len(paths):
        raise ValueError("Two corpus files share a name")
    return paths


def validate_corpora(report, files):
    """Every platform has every file's codec cases, the small-entry cases and the consumer streams."""
    codecs = set(next(iter({tuple(meta.get("codecs", ())) for meta in report["runtimes"]})))
    rows = report["results"]
    actual = {(row["platform"], row["corpus"], row["operation"]) for row in rows}
    expected = set()
    for target in platforms(report):
        for path in files:
            for codec in codecs:
                expected |= {(target, "file/" + path.name, codec + ".decode"),
                             (target, "file/" + path.name, codec + ".encode.default")}
        expected |= {(target, corpus, operation) for corpus, operation in SMALL_ENTRY_OPERATIONS | CONSUMER_OPERATIONS}
    if len(actual) != len(rows) or actual != expected:
        raise ValueError(f"Incomplete or duplicate corpora results: missing {sorted(expected - actual)}, "
                         f"unexpected {sorted(actual - expected)}")
    for row in rows:
        if not math.isfinite(row["mb_per_second"]) or row["mb_per_second"] <= 0:
            raise ValueError(f"Invalid corpora measurement: {row['platform']} {row['corpus']} {row['operation']}")


def print_corpora(report):
    """Decode and encode MB/s per Canterbury file, the mean over the codecs, and the other cases."""
    for target in platforms(report):
        rows = [row for row in report["results"] if row["platform"] == target]
        print(f"\n{target}: {'Corpus':<34}{'Operation':<28}{'MB/s':>10}{'us/entry':>10}")
        for row in sorted(rows, key=lambda row: (row["corpus"], row["operation"])):
            if row["corpus"].startswith("file/") and not row["operation"].startswith(("zstd.", "deflate.", "lz4.")):
                continue
            per_entry = f"{row['us_per_entry']:.2f}" if "us_per_entry" in row else ""
            print(f"{'':{len(target) + 2}}{row['corpus']:<34}{row['operation']:<28}{row['mb_per_second']:>10.1f}{per_entry:>10}")


def validate_crypto(report):
    """Reject a crypto run with missing operations or invalid timings."""
    sizes = (65536,) if report["profile"] == "smoke" else (65536, 4194304)
    expected = set()
    for target in CRYPTO_PLATFORMS:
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


def stream_costs(report):
    """Each stream operation's time per byte, in units of the platform's calibration loop, for the operations of a full run."""
    costs = {}
    for target in platforms(report):
        rows = {row["operation"]: row for row in report["results"] if row["platform"] == target}
        codecs = {name[:-len(".decode.array")] for name in rows if name.endswith(".decode.array")}
        expected = STREAM_OPERATIONS | {f"{codec}.{kind}" for codec in codecs
                                        for kind in ("decode.array", "decode.stream", "encode.array", "encode.session")}
        if not REQUIRED_CODECS <= codecs or set(rows) != expected:
            raise ValueError(f"Incomplete stream results on {target}: {sorted(expected ^ set(rows))}, "
                             f"codecs missing {sorted(REQUIRED_CODECS - codecs)}")
        scale = calibration(report, target)
        for operation, row in rows.items():
            best = min(row["cpu_ns_per_call"])
            if not math.isfinite(best) or best <= 0:
                raise ValueError(f"Invalid stream measurement: {target} {operation}")
            costs.setdefault(target, {})[operation] = best / row["bytes"] / (scale / (1 << 20))
    return costs


def slow_streams(report, limits):
    """The stream operations over their limit, as keys."""
    costs = stream_costs(report)
    return [key(row) for row in report["results"]
            if costs[row["platform"]][row["operation"]]
            > limits["costs"].get(row["platform"], {}).get(row["operation"], math.inf) * limits["max_slowdown"]]


def check_streams(report, limits):
    """Fail on an operation far slower than recorded, or a session whose output is larger than the array call's."""
    messages = []
    for target, costs in stream_costs(report).items():
        recorded = limits["costs"].get(target)
        if recorded is None:
            raise ValueError(f"No stream costs are recorded for {target}")
        if set(recorded) != set(costs):
            raise ValueError(f"The stream operations on {target} differ from the recorded ones: {sorted(set(recorded) ^ set(costs))}")
        for operation, cost in sorted(costs.items()):
            if cost > recorded[operation] * limits["max_slowdown"]:
                messages.append(f"{target}/{operation}: {cost / recorded[operation]:.2f}x the recorded cost, limit {limits['max_slowdown']}x")
        sizes = {row["operation"]: row["output_bytes"] for row in report["results"] if row["platform"] == target}
        for operation, size in sorted(sizes.items()):
            if operation.endswith(".encode.session"):
                whole = sizes[operation.replace(".session", ".array")]
                if size > whole * MAX_SESSION_GROWTH + 64:
                    messages.append(f"{target}/{operation}: {size} bytes, the array call writes {whole}")
    if messages:
        raise ValueError("Stream benchmark regression:\n" + "\n".join(messages))


def print_streams(report):
    rows = {(row["platform"], row["operation"]): row for row in report["results"]}
    targets = platforms(report)
    print(f"{'Operation':<32}" + "".join(f"{target:>16}" for target in targets))
    for operation in dict.fromkeys(row["operation"] for row in report["results"]):
        print(f"{operation:<32}" + "".join(f"{rows[target, operation]['mb_per_second']:>11.1f} MB/s" for target in targets))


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


BUILDS = {
    "jvm": ["build", "-m", "benchmarks-jvm"],
    "js": ["task", ":benchmarks-js:linkJs"],
    "wasmJs": ["task", ":benchmarks-wasm:buildWasmJsAppWasmJsRelease"],
    "linuxX64": ["task", ":benchmarks-native:linkLinuxX64Release"],
}


def build(kotlin, environment, targets):
    for target in targets:
        subprocess.run([kotlin, *BUILDS[target]], cwd=ROOT, env=environment, check=True)


def run_harness(kotlin, environment, targets):
    """Run each platform's harness in turn; return their results, metadata and calibration lines."""
    commands = {
        "jvm": [kotlin, "run", "-m", "benchmarks-jvm", "--jvm-args=-Xmx2g"],
        "js": [node(), str(ROOT / "build/artifacts/CompiledWebArtifact/benchmarks-jsjsrelease/kotlin-output/benchmarks-js.mjs")],
        "wasmJs": [node(), str(ROOT / "build/artifacts/CompiledWebArtifact/benchmarks-wasmwasmJsrelease/kotlin-output/benchmarks-wasm.mjs")],
        "linuxX64": [str(ROOT / "build/tasks/_benchmarks-native_linkLinuxX64Release/benchmarks-native.kexe")],
    }
    results, metadata, calibrations = [], [], []
    for name in targets:
        command = commands[name]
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
    for target in platforms(report):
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


def rerun_slow(kotlin, environment, slow, report):
    # The rows of the streams suite have no corpus, and their operation alone names them.
    only = ",".join(operation if corpus is None else f"{operation}|{corpus}|{size}" for _, operation, corpus, size in slow)
    targets = [target for target in PLATFORMS if any(identity[0] == target for identity in slow)]
    results, _, calibrations = run_harness(kotlin, dict(environment, BENCHMARK_ONLY=only), targets)
    wanted = set(slow)
    return merge_rerun(report, [row for row in results if key(row) in wanted], calibrations)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--profile", choices=("smoke", "full"), default="smoke")
    parser.add_argument("--suite", choices=("codecs", "corpora", "crypto", "speed", "streams"), default="codecs",
                        help="codecs (the default, with the committed baseline), corpora (Canterbury, small entries and "
                             "consumer streams, no baseline), crypto (encryption costs, no baseline), speed (the "
                             "Kotlin half of docs/speed.md; run it through benchmarks/native.py) or streams (sources, "
                             "sinks, encoder sessions and archives, with the limits of benchmarks/stream-limits.json)")
    parser.add_argument("--check", action="store_true", help="Compare smoke results with the committed baseline")
    parser.add_argument("--record-baseline", action="store_true", help="Deliberately replace the smoke baseline")
    parser.add_argument("--platforms", default=None,
                        help=f"Comma-separated platforms for the codecs suite (default: {','.join(PLATFORMS)}); "
                             "the crypto suite runs on the JVM and Node")
    parser.add_argument("--output", type=Path, help="Where to save the report (default: benchmarks/build/<suite>.json, "
                                                     "or results.json for the codecs suite)")
    args = parser.parse_args()
    if args.output is None:
        args.output = ROOT / ("benchmarks/build/results.json" if args.suite == "codecs" else f"benchmarks/build/{args.suite}.json")
    if args.suite not in ("codecs", "streams") and (args.check or args.record_baseline):
        parser.error("Only the codecs and streams suites have a baseline")
    if args.profile != "smoke" and (args.check or args.record_baseline):
        parser.error("Baseline checks and updates require the smoke profile")
    if args.check and args.record_baseline:
        parser.error("Checking and replacing the baseline are separate operations")
    defaults = {"codecs": PLATFORMS, "corpora": CORPORA_PLATFORMS, "crypto": CRYPTO_PLATFORMS, "speed": PLATFORMS,
                "streams": PLATFORMS}[args.suite]
    targets = defaults if args.platforms is None or args.suite == "crypto" else tuple(args.platforms.split(","))
    if not targets or not set(targets) <= set(PLATFORMS):
        parser.error(f"--platforms takes any of {', '.join(PLATFORMS)}")
    if args.record_baseline and args.suite == "codecs" and set(targets) != set(PLATFORMS):
        parser.error("A baseline covers every platform")
    targets = tuple(target for target in PLATFORMS if target in targets)
    check_references()
    kotlin = str(ROOT / ("kotlin.bat" if sys.platform == "win32" else "kotlin"))
    environment = dict(os.environ, BENCHMARK_PROFILE=args.profile, BENCHMARK_SUITE=args.suite,
                       BENCHMARK_REFERENCE_DIR=str(REFERENCE), BENCHMARK_RAR_FILE=str(RAR_FILE), KOTLIN_CLI_NO_WELCOME_BANNER="1")
    corpus_files = fetch_corpora(args.profile) if args.suite == "corpora" else []
    environment["BENCHMARK_CORPUS_FILES"] = "\n".join(str(path) for path in corpus_files)
    # Finish every build before timing, then run each runtime on its own,
    # so none measures CPU contention from the compiler or another runtime.
    build(kotlin, environment, targets)
    results, metadata, calibrations = run_harness(kotlin, environment, targets)
    if (tuple(row["platform"] for row in metadata) != targets
            or any(row["profile"] != args.profile or row["corpus_version"] != 1 for row in metadata)):
        raise ValueError("Missing or inconsistent run metadata")
    report = {
        "schema": SCHEMA, "corpus_version": 1, "profile": args.profile,
        "recorded_at": datetime.now(timezone.utc).isoformat(),
        "os": platform.platform(), "machine": platform.machine(),
        "revision": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
        "dirty": bool(subprocess.check_output(["git", "status", "--porcelain"], cwd=ROOT, text=True)),
        "runtimes": metadata, "results": results, "calibration": calibrations,
    }
    if args.suite == "corpora":
        report["suite"] = "corpora"
        validate_corpora(report, corpus_files)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(report, indent=2) + "\n")
        print(f"Saved {len(results)} measurements to {args.output}")
        print_corpora(report)
        return
    if args.suite == "speed":
        report["suite"] = "speed"
        if not results or any(not math.isfinite(row["mb_per_second"]) or row["mb_per_second"] <= 0 for row in results):
            raise ValueError("Missing or invalid speed measurements")
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(report, indent=2) + "\n")
        print(f"Saved {len(results)} measurements to {args.output}")
        return
    if args.suite == "streams":
        report["suite"] = "streams"
        costs = stream_costs(report)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(report, indent=2) + "\n")
        print(f"Saved {len(results)} measurements to {args.output}")
        print_streams(report)
        if args.check:
            limits = json.loads(STREAM_LIMITS.read_text())
            slow = slow_streams(report, limits)
            if slow:
                # As for the codecs suite: a second run tells a stall from a slowdown.
                print(f"Re-running {len(slow)} operations over the limit: {slow}")
                report = rerun_slow(kotlin, environment, slow, report)
                args.output.write_text(json.dumps(report, indent=2) + "\n")
            check_streams(report, limits)
            print("Stream limits passed")
        if args.record_baseline:
            # A run of some platforms replaces those and keeps the others.
            kept = json.loads(STREAM_LIMITS.read_text())["costs"] if STREAM_LIMITS.exists() else {}
            rounded = {target: {name: float(f"{cost:.3g}") for name, cost in sorted(of.items())} for target, of in costs.items()}
            STREAM_LIMITS.write_text(json.dumps({"max_slowdown": MAX_STREAM_SLOWDOWN, "costs": {**kept, **rounded}}, indent=2) + "\n")
            print(f"Replaced {STREAM_LIMITS}; review these measurements before committing")
        return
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
        ratios = {identity: ratio for identity, ratio in slowdowns(report, baseline).items()
                  if not outside_baseline(identity)}
        slow = failures(ratios, baseline)[0]
        if slow:
            # Shared runners stall now and then. Time the failing operations once more, with fresh
            # calibration, and keep the faster of the two runs for each.
            print(f"Re-running {len(slow)} operations over the limit: {slow}")
            rerun = rerun_slow(kotlin, environment, slow, report)
            args.output.write_text(json.dumps(rerun, indent=2) + "\n")
            report = rerun
        means = compare(report, baseline)
        print("Smoke baseline passed; geometric mean " +
              ", ".join(f"{target} {mean:.3f}x" for target, mean in means.items()) + " the baseline time")
    if args.record_baseline:
        # Measured on shared cloud runners: after one re-run, single operations still vary up to 1.8x on the
        # JVM and 2.2x on Node between identical runs, while each platform's geometric mean stays within 8%.
        report["max_slowdown"] = {target: MAX_SLOWDOWN[target] for target in platforms(report)}
        report["max_mean_slowdown"] = {target: MAX_MEAN_SLOWDOWN[target] for target in platforms(report)}
        report["max_single_slowdown"] = {target: MAX_SINGLE_SLOWDOWN[target] for target in platforms(report)}
        report["per_operation_min_bytes"] = {target: PER_OPERATION_MIN_BYTES[target] for target in platforms(report)}
        BASELINE.write_text(json.dumps(report, indent=2) + "\n")
        print(f"Replaced {BASELINE}; review and document these measurements before committing")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, RuntimeError, KeyError, subprocess.SubprocessError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
