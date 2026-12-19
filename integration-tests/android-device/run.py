#!/usr/bin/env python3
"""Run the core's common tests on an Android device or emulator (design/stage-1-measurement.md, S4).

The host JVM runs the Android unit tests, but not Android's runtime (ART), its core library or
its 32-bit devices. This script takes the common tests as the JVM build compiles them, dexes
them with the library, kotlin-test and the JUnit 5 annotations for API 21 with D8, pushes the
result to the device that adb sees, and runs Runner.java there with dalvikvm.

    python3 integration-tests/android-device/run.py           # on the device adb sees
    python3 integration-tests/android-device/run.py --host    # the same classes on this JVM

Only common tests run: the JVM-only ones use JDK APIs that Android lacks.
"""
import argparse
import importlib.util
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
WORK = ROOT / "build/android-device"

def _modules():
    """scripts/modules.py, which reads the module manifest, modules.toml."""
    spec = importlib.util.spec_from_file_location("modules", ROOT / "scripts/modules.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


MODULES = tuple(_modules().core())
TEST_CLASSES = ROOT / "build/artifacts/CompiledJvmArtifact/archivekodecjvmTest/kotlin-output"
COMMON_TESTS = ROOT / "archivekodec/test"
CACHE = Path.home() / ".cache/JetBrains/Kotlin/.m2.cache"
# The test libraries, by Maven path under the Kotlin Toolchain cache; the newest version found is used.
TEST_LIBRARIES = (
    "org/jetbrains/kotlin/kotlin-stdlib",
    "org/jetbrains/kotlin/kotlin-test",
    "org/jetbrains/kotlin/kotlin-test-junit5",
    "org/junit/jupiter/junit-jupiter-api",
    "org/junit/platform/junit-platform-commons",
    "org/opentest4j/opentest4j",
    "org/apiguardian/apiguardian-api",
)
DEVICE_DIR = "/data/local/tmp/archivekodec-tests"
# Tests that need more than the device run's 512 MiB heap, the top of an Android app's. LZMA's levels
# 7 to 9 need 170 to 600 MiB (docs/compression.md), so apps use level 6 or lower; --host runs them.
SKIPPED_ON_DEVICE = ("EncoderLevelsTest.largeLzmaLevels",)


def run(*args, **kwargs):
    print("Running " + " ".join(str(a) for a in args[:4]) + (" ..." if len(args) > 4 else ""), flush=True)
    return subprocess.run([str(a) for a in args], check=True, **kwargs)


def newest(maven_path):
    name = maven_path.rsplit("/", 1)[1]

    def version(path):
        return [int(p) if p.isdigit() else -1 for p in re.split(r"[.-]", path.parent.name)]

    jars = [jar for jar in (CACHE / maven_path).glob(f"*/{name}-*.jar")
            if not jar.name.endswith(("-sources.jar", "-javadoc.jar"))]
    if not jars:
        sys.exit(f"No {name} jar under {CACHE}; build the JVM tests first")
    return max(jars, key=version)


def common_test_classes():
    """The test classes declared in the common test sources: those with a @Test."""
    names = []
    for source in sorted(COMMON_TESTS.rglob("*.kt")):
        text = source.read_text()
        if "@Test" not in text:
            continue
        package = re.search(r"^package\s+([\w.]+)", text, re.M)
        prefix = package.group(1) + "." if package else ""
        for match in re.finditer(r"^(?:internal\s+|open\s+)*class\s+(\w+)", text, re.M):
            names.append(prefix + match.group(1))
    return names


def r8_jar():
    """The R8 jar (it holds D8) that size-probes/run.py pins and fetches."""
    spec = importlib.util.spec_from_file_location("size_probes", ROOT / "size-probes/run.py")
    probes = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(probes)
    pinned = probes.versions()
    r8, _ = probes.fetch_tools(pinned)
    return r8, probes.android_jar(pinned["android_platform"])


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--host", action="store_true", help="run the runner on this JVM instead of a device")
    parser.add_argument("--skip-build", action="store_true")
    args = parser.parse_args()

    if not args.skip_build:
        run(ROOT / "kotlin", "task", ":archivekodec:compileJvmTest", *(f":{m}:jarJvm" for m in MODULES), cwd=ROOT)
    shutil.rmtree(WORK, ignore_errors=True)
    WORK.mkdir(parents=True)
    jars = [ROOT / f"build/tasks/_{m}_jarJvm/{m}-jvm.jar" for m in MODULES] + [newest(p) for p in TEST_LIBRARIES]
    classes = common_test_classes()
    missing = [c for c in classes if not (TEST_CLASSES / (c.replace(".", "/") + ".class")).exists()]
    if missing:
        sys.exit(f"Not compiled for the JVM: {', '.join(missing[:5])}")
    (WORK / "classes.txt").write_text("\n".join(classes) + "\n")
    (WORK / "skipped.txt").write_text("\n".join(SKIPPED_ON_DEVICE) + "\n")
    print(f"{len(classes)} common test classes", flush=True)

    runner = WORK / "runner"
    runner.mkdir()
    run("javac", "--release", "8", "-d", runner, HERE / "Runner.java")
    # The common test classes only, with the helpers they use: every class of the test output
    # that is not a JVM-only test. Unused helpers do no harm.
    tests = WORK / "tests.jar"
    run("jar", "cf", tests, "-C", TEST_CLASSES, ".")

    if args.host:
        classpath = os.pathsep.join(map(str, [runner, tests, *jars]))
        run("java", "-cp", classpath, "Runner", WORK / "classes.txt")
        return

    r8, android = r8_jar()
    dex = WORK / "tests.zip"
    run("java", "-cp", r8, "com.android.tools.r8.D8", "--release", "--min-api", "21", "--lib", android,
        "--output", dex, runner / "Runner.class", tests, *jars)
    adb = shutil.which("adb") or str(Path(os.environ.get("ANDROID_HOME", "")) / "platform-tools/adb")
    run(adb, "shell", "rm", "-rf", DEVICE_DIR)
    run(adb, "shell", "mkdir", "-p", DEVICE_DIR)
    run(adb, "push", dex, f"{DEVICE_DIR}/tests.zip")
    run(adb, "push", WORK / "classes.txt", f"{DEVICE_DIR}/classes.txt")
    run(adb, "push", WORK / "skipped.txt", f"{DEVICE_DIR}/skipped.txt")
    # adb shell does not pass the exit status on old devices, so the runner's count decides.
    # 512 MiB, the top of an Android app's heap. With -Xmx1g, API 36's dalvikvm crashed on start.
    result = subprocess.run([adb, "shell", f"cd {DEVICE_DIR} && dalvikvm -Xmx512m -cp tests.zip Runner classes.txt skipped.txt"],
                            capture_output=True, text=True)
    # Each test prints a "Running" line; show the failures, the summary and the last lines.
    lines = result.stdout.splitlines()
    print("\n".join([l for l in lines if not l.startswith("Running ")] + ["Last lines:"] + lines[-5:]), result.stderr[-4000:], flush=True)
    summary = re.search(r"^(\d+) passed, (\d+) failed", result.stdout, re.M)
    if not summary or int(summary.group(1)) == 0 or int(summary.group(2)) > 0:
        if not summary:
            # The runtime stopped before the summary: its own log says why.
            log = subprocess.run([adb, "logcat", "-d", "-t", "150"], capture_output=True, text=True)
            print("Device log:\n" + log.stdout[-15000:], flush=True)
        sys.exit("The device tests failed")


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as error:
        print(f"Command failed with exit code {error.returncode}", file=sys.stderr)
        sys.exit(1)
