#!/usr/bin/env python3
"""Fuzz the core's decoders and readers with Jazzer on the JVM.

Builds the core's JVM jar, downloads a pinned Jazzer and checks its SHA-256, compiles the
harnesses in fuzz/src, and runs one target. Inputs that make a harness throw anything but an
ArchiveException, or use more memory than the limits allow, are saved as crash-* files in the
output folder; keep each one as a test fixture once it is fixed.

  python3 scripts/fuzz.py archive                    # every archive format, detected
  python3 scripts/fuzz.py archive --format zip       # one format, chosen by id
  python3 scripts/fuzz.py codec --codec zstd --seconds 3600
  python3 scripts/fuzz.py stream --format tar        # a streaming reader: zip, tar, ar or cpio
  python3 scripts/fuzz.py list                       # every target, as a CI matrix in JSON
  python3 scripts/fuzz.py classpath                  # the harnesses' class path, for fuzz/oss-fuzz/build.sh
"""
import importlib.util
import json
import argparse
import hashlib
import http.client
import os
from pathlib import Path
import random
import shutil
import subprocess
import sys
import time
import urllib.request

ROOT = Path(__file__).resolve().parents[1]


def _modules():
    """scripts/modules.py, which reads the module manifest, modules.toml."""
    spec = importlib.util.spec_from_file_location("modules", ROOT / "scripts/modules.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


JAZZER_VERSION = "0.24.0"
JAZZER = {
    "jazzer": "5b04a75bfd3dedd1ef38366561d0182e6cfb9bf4aed2dd3dc811fa6922ddc8bb",
    "jazzer-api": "71f8492434a612bb4d6be26b1fcd408d284204637df8dd5570805fca48968da4",
}
# Only the jars: a full build also resolves the test dependencies of every platform. The core
# exports the modules split from it, so the harnesses need all of their jars.
CORE_MODULES = tuple(_modules().core())
CORE_TASKS = tuple(f":{module}:jarJvm" for module in CORE_MODULES)
CORE_JARS = tuple(ROOT / f"build/tasks/_{module}_jarJvm/{module}-jvm.jar" for module in CORE_MODULES)
WORK = ROOT / "build/fuzz"


def run(*args, **kwargs):
    """Run a command; its output and this progress line go to stderr, so `list` keeps stdout for JSON."""
    print("Running " + " ".join(str(a) for a in args[:4]) + (" ..." if len(args) > 4 else ""), file=sys.stderr, flush=True)
    kwargs.setdefault("stdout", sys.stderr)
    return subprocess.run([str(a) for a in args], check=True, **kwargs)


def download(url, attempts=5):
    """The bytes at url. A rate limit, a server error or a network error is tried again."""
    for attempt in range(1, attempts + 1):
        try:
            with urllib.request.urlopen(url, timeout=60) as response:
                return response.read()
        except (OSError, http.client.HTTPException) as error:
            # The nightly jobs start together, and Maven Central answers some of them with HTTP 429.
            status = getattr(error, "code", None)
            if attempt == attempts or (status is not None and status != 429 and status < 500):
                raise
            headers = getattr(error, "headers", None)
            retry_after = headers.get("Retry-After", "") if headers is not None else ""
            wait = min(max(int(retry_after) if retry_after.isdigit() else 0, 10 * 2 ** (attempt - 1)), 120)
            wait += random.uniform(0, 5)
            print(f"Download of {url} failed ({error}); trying again in {wait:.0f} seconds", flush=True)
            time.sleep(wait)


def jazzer_jar(name):
    """A pinned Jazzer jar. A kept copy is used only if its SHA-256 matches."""
    path = WORK / "jazzer" / f"{name}-{JAZZER_VERSION}.jar"
    if path.is_file() and hashlib.sha256(path.read_bytes()).hexdigest() == JAZZER[name]:
        return path
    url = f"https://repo1.maven.org/maven2/com/code-intelligence/{name}/{JAZZER_VERSION}/{name}-{JAZZER_VERSION}.jar"
    data = download(url)
    digest = hashlib.sha256(data).hexdigest()
    if digest != JAZZER[name]:
        raise RuntimeError(f"{name} {JAZZER_VERSION} has SHA-256 {digest}, expected {JAZZER[name]}")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    return path


def kotlin_stdlib():
    """The newest kotlin-stdlib jar the toolchain resolved for the build."""
    home = Path.home()
    caches = [home / ".cache", home / "Library/Caches", home / "AppData/Local"]
    stdlib = "JetBrains/Kotlin/.m2.cache/org/jetbrains/kotlin/kotlin-stdlib"
    jars = [
        jar
        for cache in caches
        for jar in (cache / stdlib).glob("*/kotlin-stdlib-*.jar")
        # Not the sources, nor the "-all" jar, which holds the metadata of the common code only.
        if jar.name == f"kotlin-stdlib-{jar.parent.name}.jar"
    ]
    if not jars:
        raise RuntimeError(f"No kotlin-stdlib jar in the Kotlin Toolchain cache; run ./kotlin task :archivekodec:jarJvm first")

    def version(jar):
        return [int(part) if part.isdigit() else -1 for part in jar.parent.name.replace("-", ".").split(".")]

    return max(jars, key=version)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("target", choices=("archive", "codec", "stream", "list", "classpath"))
    parser.add_argument("--format", help="archive: a format id such as zip or 7z (default: detect); stream: zip, tar, ar or cpio")
    parser.add_argument("--codec", default="deflate", help="codec: a codec id such as zstd (default: deflate)")
    parser.add_argument("--seconds", type=int, default=600, help="how long to run (default: 600)")
    parser.add_argument("--seeds", type=Path, action="append", default=[], help="a folder of seed inputs; repeatable")
    parser.add_argument("--skip-build", action="store_true", help="use the existing core jar")
    args = parser.parse_args()

    if not args.skip_build:
        kotlin = ROOT / ("kotlin.bat" if sys.platform == "win32" else "kotlin")
        run(kotlin, "task", *CORE_TASKS, cwd=ROOT)
    missing = [jar for jar in CORE_JARS if not jar.is_file()]
    if missing:
        raise RuntimeError(f"No jar at {missing[0]}. Run without --skip-build.")
    stdlib = kotlin_stdlib()
    jazzer, api = jazzer_jar("jazzer"), jazzer_jar("jazzer-api")

    classes = WORK / "classes"
    shutil.rmtree(classes, ignore_errors=True)
    classes.mkdir(parents=True)
    sources = sorted((ROOT / "fuzz/src").glob("*.java"))
    run("javac", "-d", classes, "-cp", os.pathsep.join(map(str, (*CORE_JARS, stdlib, api))), *sources)

    if args.target == "classpath":
        # The jars and the compiled harnesses, without Jazzer, which OSS-Fuzz supplies.
        print(os.pathsep.join(map(str, (*CORE_JARS, stdlib, classes))))
        return

    if args.target == "list":
        listed = subprocess.run(["java", "-cp", os.pathsep.join(map(str, (*CORE_JARS, stdlib, classes))), "Targets"],
                                check=True, capture_output=True, text=True).stdout.split()
        targets = [{"target": "archive", "id": "any"}]
        targets += [{"target": target, "id": id} for target, id in zip(listed[::2], listed[1::2])]
        print(json.dumps({"include": targets}))
        return

    if args.target == "stream" and args.format not in ("zip", "tar", "ar", "cpio"):
        raise RuntimeError("stream needs --format zip, tar, ar or cpio")
    name = {"archive": f"archive-{args.format or 'any'}", "codec": f"codec-{args.codec}", "stream": f"stream-{args.format}"}[args.target]
    corpus = WORK / "corpus" / name
    output = WORK / "findings" / name
    corpus.mkdir(parents=True, exist_ok=True)
    output.mkdir(parents=True, exist_ok=True)
    properties = [f"-Dfuzz.format={args.format or 'any'}"]
    if args.target == "codec":
        properties = [f"-Dfuzz.codec={args.codec}"]
    target_class = {"archive": "ArchiveFuzzer", "codec": "CodecFuzzer", "stream": "StreamReaderFuzzer"}[args.target]
    # Jazzer started this way ignores --cp and --jvm_args, so the classes go on the JVM class path
    # and the properties are options of java itself.
    run(
        "java", *properties, "-cp", os.pathsep.join(map(str, (jazzer, api, *CORE_JARS, stdlib, classes))),
        "com.code_intelligence.jazzer.Jazzer",
        f"--target_class={target_class}",
        "--instrumentation_includes=io.github.yuroyami.archivekodec.**",
        f"-max_total_time={args.seconds}",
        "-rss_limit_mb=4096",
        f"-artifact_prefix={output}/",
        corpus, *(seeds.resolve() for seeds in args.seeds),
        cwd=WORK,
    )


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as error:
        print(f"The fuzzer stopped with exit code {error.returncode}; see the findings folder", file=sys.stderr)
        sys.exit(1)
    except (RuntimeError, OSError, http.client.HTTPException) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
