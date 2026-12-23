#!/usr/bin/env python3
"""Mutation testing of the codec modules with PIT, on the JVM.

Compiles the core and its JVM tests, downloads a pinned PIT and checks its SHA-256, and runs
PIT's command line over one module's classes with the umbrella's tests. Each run writes
build/mutation/<target>/mutations.xml and a summary; `report` turns the summaries into
docs/mutation.md.

  python3 scripts/mutation.py run deflate            # one target
  python3 scripts/mutation.py run all                # every target, one after the other
  python3 scripts/mutation.py list                   # the targets, as a CI matrix in JSON
  python3 scripts/mutation.py report                 # docs/mutation.md from build/mutation/*/summary.json
  python3 scripts/mutation.py run limits --gate      # fail if a gated score fell

A target's gate, in scripts/mutation-gates.json, is set by hand once its score has held for
four weekly runs: the score minus two points.
"""
import argparse
import hashlib
import http.client
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
import urllib.request
import xml.etree.ElementTree as ElementTree

ROOT = Path(__file__).resolve().parents[1]
WORK = ROOT / "build/mutation"
CLASSES = ROOT / "build/artifacts/CompiledJvmArtifact"
GATES = ROOT / "scripts/mutation-gates.json"
PACKAGE = "io.github.yuroyami.archivekodec"
MAVEN = "https://repo1.maven.org/maven2"

# PIT's command line, its JUnit 5 runner, and what its XML report needs, pinned by SHA-256.
PIT_JARS = {
    "org/pitest/pitest/1.30.2/pitest-1.30.2.jar": "8f142c43e6f5f2d26baae4f317fc6c37a4b4b765b30481f21db721b89f15ee81",
    "org/pitest/pitest-entry/1.30.2/pitest-entry-1.30.2.jar": "775ccf7d2d99f5fa99baecd3fa9fd84fecf14132d63cfef22ff81e409d73a34c",
    "org/pitest/pitest-command-line/1.30.2/pitest-command-line-1.30.2.jar": "e2bbe643656f87893c1568809f1cb343a3816bfe3c367bd83bc181de9532ccbc",
    "org/pitest/pitest-junit5-plugin/1.2.3/pitest-junit5-plugin-1.2.3.jar": "d3e2fcc8db5fd52c0c4ac2fe0d937e64da3df39b657093a1581b5fd463f9be64",
    "org/apache/commons/commons-text/1.14.0/commons-text-1.14.0.jar": "121fce2282910c8f0c3ba793a5436b31beb710423cbe2d574a3fb7a73c508e92",
    "org/apache/commons/commons-lang3/3.18.0/commons-lang3-3.18.0.jar": "4eeeae8d20c078abb64b015ec158add383ac581571cddc45c68f0c9ae0230720",
}

# The test runtime, from the Kotlin Toolchain's cache: the newest version of each.
TEST_ARTIFACTS = (
    "org/jetbrains/kotlin/kotlin-stdlib", "org/jetbrains/kotlin/kotlin-test", "org/jetbrains/kotlin/kotlin-test-junit5",
    "org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm", "org/jetbrains/kotlinx/kotlinx-coroutines-test-jvm",
    "org/jetbrains/kotlinx/kotlinx-io-core-jvm", "org/jetbrains/kotlinx/kotlinx-io-bytestring-jvm",
    "org/junit/jupiter/junit-jupiter-api", "org/junit/jupiter/junit-jupiter-engine",
    "org/junit/platform/junit-platform-launcher", "org/junit/platform/junit-platform-commons",
    "org/junit/platform/junit-platform-engine", "org/opentest4j/opentest4j", "org/apiguardian/apiguardian-api",
)

# id: (module, classes to mutate, tests to run). The umbrella's tests are named after their
# codec, whatever package they sit in, so tests are chosen by name; the corpus round trips and
# the decoder memory checks cover every codec.
def _tests(*names):
    return [f"{PACKAGE}.*{name}*" for name in (*names, "CorpusSlice", "DecoderMemory")]


TARGETS = {
    "deflate": ("archivekodec-flate", [f"{PACKAGE}.codec.deflate.*", f"{PACKAGE}.wrapper.*"],
                _tests("Deflate", "Inflate", "Gzip", "Zlib")),
    "zstd": ("archivekodec-zstd", [f"{PACKAGE}.codec.zstd.*"], _tests("Zstd")),
    "lzma": ("archivekodec-lzma", [f"{PACKAGE}.codec.lzma.*"], _tests("Lzma", "Xz", "Lzip", "Bcj")),
    "bzip2": ("archivekodec-bzip2", [f"{PACKAGE}.codec.bzip2.*"], _tests("Bzip2")),
    "brotli": ("archivekodec-brotli", [f"{PACKAGE}.codec.brotli.*"], _tests("Brotli")),
    "fast": ("archivekodec-fast", [f"{PACKAGE}.codec.{p}.*" for p in ("fast", "lz4", "lzo", "snappy")],
             _tests("Lz4", "Snappy", "Lzo", "Fast")),
    "ppmd": ("archivekodec-ppmd", [f"{PACKAGE}.codec.ppmd.*"], _tests("Ppmd")),
    "lzfse": ("archivekodec-lzfse", [f"{PACKAGE}.codec.lzfse.*"], _tests("Lzfse", "Lzvn")),
    # The limit checks and path guards every reader relies on.
    "limits": ("archivekodec-base", [f"{PACKAGE}.security.*"],
               [f"{PACKAGE}.security.*", f"{PACKAGE}.*Limit*", f"{PACKAGE}.*Bomb*", f"{PACKAGE}.*Budget*"]),
}
# Test classes share their packages with the code; they are never mutated.
EXCLUDED = "*Test,*Test$*,*Tests,*Tests$*"
# A method whose name says it checks a limit: its surviving mutants are missing tests (D4).
LIMIT_WORDS = ("check", "limit", "declare", "budget", "guard", "sanitize", "resolve", "max")


def run(*args, **kwargs):
    print("Running " + " ".join(str(a) for a in args[:4]) + (" ..." if len(args) > 4 else ""), file=sys.stderr, flush=True)
    return subprocess.run([str(a) for a in args], check=True, **kwargs)


def download(path, sha256, attempts=5):
    target = WORK / "jars" / Path(path).name
    if target.is_file() and hashlib.sha256(target.read_bytes()).hexdigest() == sha256:
        return target
    target.parent.mkdir(parents=True, exist_ok=True)
    for attempt in range(attempts):
        try:
            with urllib.request.urlopen(f"{MAVEN}/{path}", timeout=60) as response:
                data = response.read()
            break
        except (OSError, http.client.HTTPException) as error:
            if attempt == attempts - 1:
                raise
            print(f"Download failed ({error}); retrying", file=sys.stderr)
            time.sleep(2 ** attempt)
    digest = hashlib.sha256(data).hexdigest()
    if digest != sha256:
        raise RuntimeError(f"{path}: SHA-256 {digest}, expected {sha256}")
    target.write_bytes(data)
    return target


def test_runtime():
    home = Path.home()
    caches = [home / ".cache", home / "Library/Caches", home / "AppData/Local"]
    jars = []
    for artifact in TEST_ARTIFACTS:
        name = artifact.rsplit("/", 1)[1]
        # The exact name: next to it lie the sources and, for the standard library, a metadata-only "-all" jar.
        found = [jar for cache in caches for jar in (cache / "JetBrains/Kotlin/.m2.cache" / artifact).glob(f"*/{name}-*.jar")
                 if jar.name == f"{name}-{jar.parent.name}.jar"]
        if not found:
            raise RuntimeError(f"No {name} jar in the Kotlin Toolchain cache; run without --skip-build")

        def version(jar):
            return [int(part) if part.isdigit() else -1 for part in jar.parent.name.replace("-", ".").split(".")]

        jars.append(max(found, key=version))
    return jars


def class_path():
    """Every library module's classes, the umbrella's test classes and resources, and the test runtime."""
    folders = sorted(path / "kotlin-output" for path in CLASSES.glob("archivekodec*jvm") if (path / "kotlin-output").is_dir())
    tests = CLASSES / "archivekodecjvmTest/kotlin-output"
    if not tests.is_dir():
        raise RuntimeError(f"No test classes at {tests}; run without --skip-build")
    return [*folders, tests, ROOT / "archivekodec/testResources@jvm", *test_runtime()]


def summarize(target, report):
    """Counts by status, the score, and the surviving mutants of limit checks."""
    mutations = list(ElementTree.parse(report).getroot())
    counts = {}
    limit_survivors = []
    for mutation in mutations:
        status = mutation.get("status")
        counts[status] = counts.get(status, 0) + 1
        method = mutation.findtext("mutatedMethod") or ""
        if status == "SURVIVED" and any(word in method.lower() for word in LIMIT_WORDS):
            limit_survivors.append({
                "class": mutation.findtext("mutatedClass"), "method": method,
                "line": int(mutation.findtext("lineNumber") or 0), "mutation": mutation.findtext("description"),
            })
    total = len(mutations)
    killed = counts.get("KILLED", 0) + counts.get("TIMED_OUT", 0) + counts.get("MEMORY_ERROR", 0)
    covered = total - counts.get("NO_COVERAGE", 0)
    return {
        "target": target, "mutants": total, "killed": killed, "counts": counts,
        "score": round(100 * killed / total, 1) if total else 0.0,
        "strength": round(100 * killed / covered, 1) if covered else 0.0,
        "limit_survivors": limit_survivors,
    }


def run_target(target, threads, gate):
    module, mutate, tests = TARGETS[target]
    output = WORK / target
    shutil.rmtree(output, ignore_errors=True)
    output.mkdir(parents=True)
    pit = [download(path, sha) for path, sha in PIT_JARS.items()]
    run(
        "java", "-cp", os.pathsep.join(map(str, (*pit, *class_path()))),
        "org.pitest.mutationtest.commandline.MutationCoverageReport",
        "--reportDir", output,
        "--sourceDirs", ROOT / module / "src",
        "--targetClasses", ",".join(mutate),
        "--excludedClasses", EXCLUDED,
        "--mutableCodePaths", CLASSES / f"{module}jvm/kotlin-output",
        "--targetTests", ",".join(tests),
        "--threads", str(threads),
        "--outputFormats", "XML",
        "--timestampedReports=false",
        cwd=output,
        # PIT keeps relaunching its workers if its own process fails late, so cap the run.
        timeout=4 * 3600,
    )
    summary = summarize(target, output / "mutations.xml")
    (output / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
    print(f"{target}: {summary['mutants']} mutants, score {summary['score']}%, test strength {summary['strength']}%, "
          f"{len(summary['limit_survivors'])} surviving in limit checks", file=sys.stderr)
    if gate:
        minimum = json.loads(GATES.read_text()).get(target)
        if minimum is not None and summary["score"] < minimum:
            raise SystemExit(f"{target}: score {summary['score']}% is under its gate of {minimum}%")


def report():
    summaries = [json.loads(path.read_text()) for path in sorted(WORK.glob("*/summary.json"))]
    if not summaries:
        raise SystemExit("No summaries in build/mutation; run a target first")
    gates = json.loads(GATES.read_text())
    commit = subprocess.run(["git", "rev-parse", "--short", "HEAD"], cwd=ROOT, capture_output=True, text=True).stdout.strip()
    lines = [
        "# Mutation testing", "",
        "PIT changes one operation at a time in a module's compiled classes (a `<` into `<=`, a",
        "removed call, a return value) and runs the tests that reach it. A mutant the tests catch is",
        "killed; one they miss survived. The score is the share killed; test strength leaves out",
        "mutants no test reaches. `scripts/mutation.py` runs it on the JVM, weekly in CI",
        "(`.github/workflows/mutation.yml`).", "",
        f"Recorded at commit `{commit}` with PIT 1.30.2.", "",
        "| Target | Mutants | Killed | Score | Test strength | Gate |",
        "|---|---:|---:|---:|---:|---:|",
    ]
    for s in summaries:
        gate = gates.get(s["target"])
        lines.append(f"| {s['target']} | {s['mutants']} | {s['killed']} | {s['score']}% | {s['strength']}% | "
                     f"{f'{gate}%' if gate is not None else '—'} |")
    lines += [
        "", "A target gets a gate once its score has held for four weekly runs: that score minus two",
        "points, in `scripts/mutation-gates.json`. Kotlin's generated code (data class methods,",
        "default-argument bridges) adds mutants no test can sensibly kill, so scores stay well under",
        "100%.", "", "## Surviving mutants in limit checks", "",
        "Methods whose names say they check a limit, a path or a budget. Each survivor is a missing",
        "test, to be written, or a mutant shown equivalent here.", "",
    ]
    survivors = [(s["target"], m) for s in summaries for m in s["limit_survivors"]]
    if survivors:
        lines += ["| Target | Class | Method | Line | Mutation |", "|---|---|---|---:|---|"]
        for target, m in survivors:
            lines.append(f"| {target} | `{m['class'].rsplit('.', 1)[-1]}` | `{m['method']}` | {m['line']} | {m['mutation']} |")
    else:
        lines.append("None.")
    (ROOT / "docs/mutation.md").write_text("\n".join(lines) + "\n")
    print("Wrote docs/mutation.md", file=sys.stderr)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("action", choices=("run", "list", "report"))
    parser.add_argument("target", nargs="?", default="all", help="a target id, or all (default)")
    parser.add_argument("--threads", type=int, default=os.cpu_count() or 2)
    parser.add_argument("--skip-build", action="store_true", help="use the classes already compiled")
    parser.add_argument("--gate", action="store_true", help="fail when a score is under its gate")
    args = parser.parse_args()

    if args.action == "list":
        print(json.dumps({"target": list(TARGETS)}))
        return
    if args.action == "report":
        report()
        return
    targets = list(TARGETS) if args.target == "all" else [args.target]
    unknown = [t for t in targets if t not in TARGETS]
    if unknown:
        raise SystemExit(f"Unknown target {unknown[0]}; the targets are {', '.join(TARGETS)}")
    if not args.skip_build:
        kotlin = ROOT / ("kotlin.bat" if sys.platform == "win32" else "kotlin")
        run(kotlin, "task", ":archivekodec:compileJvmTest", cwd=ROOT)
    for target in targets:
        run_target(target, args.threads, args.gate)


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as error:
        raise SystemExit(f"PIT stopped with exit code {error.returncode}")
