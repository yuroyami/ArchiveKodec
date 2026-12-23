#!/usr/bin/env python3
"""Run the same verification commands locally and in the hosted platform lanes."""
import argparse
import importlib.util
import io
import json
from pathlib import Path
import re
import subprocess
import sys
import tomllib
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[2]

def _modules():
    """scripts/modules.py, which reads the module manifest, modules.toml."""
    spec = importlib.util.spec_from_file_location("modules", ROOT / "scripts/modules.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


TESTED = tuple(_modules().jvm_published())
# The Apple lane also tests the modules that build for Apple alone.
APPLE_TESTED = TESTED + tuple(_modules().APPLE_ONLY)
KOTLIN = ROOT / ("kotlin.bat" if sys.platform == "win32" else "kotlin")


def platforms(*names):
    return [arg for name in names for arg in ("-p", name)]


# Built a group at a time. One build of all eleven compiles them side by side, and on a 16 GB
# runner it ran out of memory and the runner went down with a "shutdown signal". Measured alone,
# the largest group, two androidNative targets, peaks at 7.5 GB.
PORTABLE_BUILD_GROUPS = (("jvm", "android"), ("js", "wasmJs", "wasmWasi"), ("linuxX64", "linuxArm64"),
                         ("androidNativeArm32", "androidNativeArm64"), ("androidNativeX86", "androidNativeX64"))
PORTABLE_BUILD = tuple(name for group in PORTABLE_BUILD_GROUPS for name in group)
# linuxX64 tests run only on a Linux host. The CI runs this lane on Linux.
# wasmJs runs in Node with the JS and wasmWasi tests, in integration-tests/web-tests/run.py: the toolchain gives
# a module 30 seconds in all in Chrome, and the archivekodec tests timed out there on CI.
PORTABLE_TESTS = ("jvm", "android") + (("linuxX64",) if sys.platform.startswith("linux") else ())
# The macOS lane builds every platform, for the klib ABI check, one at a time: a macOS runner has
# about 7 GB, and one build of all of them thrashed until the job passed its time limit.
APPLE_BUILD_GROUPS = (("jvm", "android"), ("js",), ("wasmJs",), ("wasmWasi",), ("linuxX64",), ("linuxArm64",),
                      ("mingwX64",), ("androidNativeArm32",), ("androidNativeArm64",), ("androidNativeX86",),
                      ("androidNativeX64",), ("macosArm64",), ("iosArm64",), ("iosSimulatorArm64",), ("iosX64",),
                      ("tvosArm64",), ("tvosSimulatorArm64",), ("watchosArm64",),
                      ("watchosDeviceArm64",), ("watchosSimulatorArm64",))
APPLE_TESTS = ("iosSimulatorArm64", "macosArm64")
# Kotlin Toolchain 0.13.0 starts only the iOS simulator tests through simctl. It starts the tvOS and
# watchOS test programs on the Mac itself, where dyld stops them, so this script starts them instead.
SIMULATOR_TESTS = {"tvosSimulatorArm64": "tvOS", "watchosSimulatorArm64": "watchOS"}
PASSED = re.compile(r"(?m)^\[  PASSED  \] (\d+) tests?\.")
APPLE_DEBUG_FRAMEWORKS = ("iosSimulatorArm64", "iosArm64", "iosX64")
CANARY = ROOT / "archivekodec/test@jvm/io/github/yuroyami/archivekodec/CiFailureCanaryTest.kt"
CANARY_SOURCE = """package io.github.yuroyami.archivekodec
import kotlin.test.Test
import kotlin.test.fail
class CiFailureCanaryTest {
    @Test fun deliberateFailure() { fail("Deliberate CI gate canary") }
}
"""
# Java 8, the floor of kotlin-stdlib and kotlinx-io. See Install in docs/index.md.
MAX_CLASS_MAJOR = 52
MODULE_NAMES = {**_modules().jvm_names(), "archivekodec-io": "io.github.yuroyami.archivekodec.io",
                "archivekodec-parallel": "io.github.yuroyami.archivekodec.parallel"}


def run(*args):
    print("Running " + " ".join(Path(str(a)).name if i == 0 else str(a) for i, a in enumerate(args)), flush=True)
    subprocess.run([str(a) for a in args], cwd=ROOT, check=True)


def kotlin(*args):
    run(KOTLIN, *args)


def script(path, *args):
    run(sys.executable, ROOT / path, *args)


REPORT_TEST_FOLDERS = {
    "jvm": ("test", "test@jvm", "test@jvmAndAndroid"),
    "android": ("test", "test@android", "test@jvmAndAndroid"),
}


def has_tests_for(module, target):
    """Whether module has a test source folder that the toolchain runs on target."""
    return any((ROOT / module / folder).is_dir() for folder in REPORT_TEST_FOLDERS[target])


def verify_reports(targets):
    """Fail when a JVM or Android test report is missing, has a failure, or has no passing test.

    The toolchain writes JUnit XML reports for these two platforms only. For the others, the exit
    code of `./kotlin test` is the gate.
    """
    for module in TESTED:
        for target in targets:
            if not has_tests_for(module, target):
                print(f"{module} {target}: no tests for this platform", flush=True)
                continue
            files = list((ROOT / "build/reports" / module / target).glob("TEST-*.xml"))
            if not files:
                raise RuntimeError(f"No test reports for {module} {target}")
            suites = [ET.parse(path).getroot() for path in files]
            totals = {key: sum(int(suite.get(key, "0")) for suite in suites)
                      for key in ("tests", "failures", "errors", "skipped")}
            if totals["failures"] or totals["errors"] or totals["tests"] <= totals["skipped"]:
                raise RuntimeError(f"No passing test execution for {module} {target}: {totals}")
            print(f"{module} {target}: {totals}", flush=True)


def simctl_json(*args):
    output = subprocess.run(["xcrun", "simctl", "list", "-j", *args], check=True, capture_output=True, text=True)
    return json.loads(output.stdout)


def simulator(os_name):
    """The UDID of an available simulator on the newest installed runtime of os_name, created if none exists."""
    runtimes = [r for r in simctl_json("runtimes", "available")["runtimes"]
                if r.get("platform") == os_name and r.get("isAvailable")]
    if not runtimes:
        raise RuntimeError(f"No {os_name} simulator runtime is installed")
    runtime = max(runtimes, key=lambda r: tuple(int(part) for part in r["version"].split(".")))
    devices = simctl_json("devices", "available")["devices"].get(runtime["identifier"], [])
    if devices:
        return devices[0]["udid"]
    device_type = runtime["supportedDeviceTypes"][0]["identifier"]
    created = subprocess.run(["xcrun", "simctl", "create", f"ArchiveKodec {os_name}", device_type,
                              runtime["identifier"]], check=True, capture_output=True, text=True)
    return created.stdout.strip()


# Test source folders that reach the tvOS and watchOS simulators: common tests and the aliases that
# hold those targets (module.yaml's aliases). A module with only test@jvm has no test program there.
SIMULATOR_TEST_FOLDERS = ("test", "test@native", "test@apple", "test@appleAndLinux", "test@appleMobile")


def simulator_tested():
    """The modules of APPLE_TESTED that have tests for the simulators, so a linked test program."""
    return [module for module in APPLE_TESTED if any((ROOT / module / folder).is_dir() for folder in SIMULATOR_TEST_FOLDERS)]


def simulator_tests():
    """Link the tvOS and watchOS test programs, then run each one in a simulator of its OS."""
    modules = simulator_tested()
    for target, os_name in SIMULATOR_TESTS.items():
        link = f"link{target[0].upper()}{target[1:]}TestDebug"
        kotlin("task", *[f":{module}:{link}" for module in modules])
        device = simulator(os_name)
        for module in modules:
            program = ROOT / f"build/tasks/_{module}_{link}/{module}_test.kexe"
            print(f"Running {program.name} for {target} in simulator {device}", flush=True)
            result = subprocess.run(["xcrun", "simctl", "spawn", "--standalone", device, str(program)],
                                    cwd=ROOT, capture_output=True, text=True)
            print(result.stdout + result.stderr, flush=True)
            passed = PASSED.search(result.stdout)
            if result.returncode != 0 or not passed or int(passed.group(1)) == 0:
                raise RuntimeError(f"{module} {target} tests failed with exit code {result.returncode}")


def latest_release():
    """The newest version CHANGELOG.md gives a release date, which is on Maven Central."""
    released = re.search(r"(?m)^## (\S+) - \d{4}-\d{2}-\d{2}$", (ROOT / "CHANGELOG.md").read_text())
    return released.group(1) if released else None


def check_readme_version():
    """Fail when the README or any page of the docs names an artifact version other than the release in progress or
    the latest release, which is what people can install until the next one is out."""
    template = (ROOT / "library.module-template.yaml").read_text()
    version = re.search(r"(?m)^\s+version:\s*([^\s#]+)", template.split("publishing:", 1)[1]).group(1)
    release = version.removesuffix("-SNAPSHOT")
    published = latest_release()
    coordinate = re.compile(r"""io\.github\.yuroyami:(archivekodec[a-z-]*):([0-9][^"\s)`]*)""")
    pages = [ROOT / "README.md", *sorted((ROOT / "docs").glob("*.md"))]
    for page in pages:
        found = coordinate.findall(page.read_text())
        if not found:
            # README and the docs' front page must show how to depend on the library; other pages may not.
            if page.name in ("README.md", "index.md"):
                raise RuntimeError(f"{page.name} names no archivekodec coordinates")
            continue
        # Between releases the pages name the latest release; a release commit moves them to its version.
        stale = [item for item in found if item[1] not in (release, version, published)]
        if stale:
            raise RuntimeError(f"{page.name} coordinates {stale} do not name {version}, release {release} or the "
                               f"latest release {published}")
        if len({item[1] for item in found}) > 1:
            raise RuntimeError(f"{page.name} names more than one version: {sorted({item[1] for item in found})}")
        print(f"{page.name}: {len(found)} coordinates name {found[0][1]}", flush=True)


def class_majors(files):
    """(name, class file major version) for each class, read from (name, bytes reader) pairs."""
    for name, read in files:
        if name.endswith(".class") and not name.endswith("module-info.class"):
            header = read()[:8]
            if header[:4] != b"\xca\xfe\xba\xbe":
                raise RuntimeError(f"{name} is not a class file")
            yield name, int.from_bytes(header[6:8], "big")


def verify_bytecode():
    """Fail when a JVM or Android class is newer than Java 8, or a jar lacks its module descriptor."""
    for module, module_name in MODULE_NAMES.items():
        jar_path = ROOT / f"build/tasks/_{module}_jarJvm/{module}-jvm.jar"
        with zipfile.ZipFile(jar_path) as jar:
            descriptor = jar.read("module-info.class")
            if module_name.encode() not in descriptor:
                raise RuntimeError(f"{jar_path.name} has no module-info.class for {module_name}")
            checked = {"jvm": list(class_majors((n, lambda n=n: jar.read(n)) for n in jar.namelist()))}
        android = ROOT / f"build/artifacts/CompiledJvmArtifact/{module}androiddebug/kotlin-output"
        files = [path for path in android.rglob("*.class")]
        checked["android"] = list(class_majors((str(p.relative_to(android)), p.read_bytes) for p in files))
        for target, majors in checked.items():
            if not majors:
                raise RuntimeError(f"No classes in the {module} {target} binary")
            newest = max(majors, key=lambda item: item[1])
            if newest[1] > MAX_CLASS_MAJOR:
                raise RuntimeError(f"{module} {target}: {newest[0]} has class major {newest[1]}, "
                                   f"above the Java 8 floor ({MAX_CLASS_MAJOR})")
            print(f"{module} {target}: {len(majors)} classes, newest major {newest[1]}", flush=True)


def portable():
    if "linuxX64" not in PORTABLE_TESTS:
        print("Skipping the linuxX64 tests: they run only on a Linux host", flush=True)
    for group in PORTABLE_BUILD_GROUPS:
        kotlin("build", *platforms(*group))
    kotlin("test", *[arg for module in TESTED for arg in ("-m", module)], *platforms(*PORTABLE_TESTS))
    verify_reports(("jvm", "android"))
    script("integration-tests/web-tests/run.py")
    script("scripts/modules.py", "--check")
    script("scripts/facades.py", "--check")
    # The nightly fuzz run compiles these programs; an API change must fail here first.
    script("scripts/fuzz.py", "classpath")
    kotlin("check", "abi", "version")
    check_readme_version()
    verify_bytecode()
    script("integration-tests/module-path/run.py")
    script("integration-tests/js-consumer/run.py")
    script("integration-tests/npm-bundles/run.py", "--skip-build")


# The Apple work is two lanes that CI runs side by side: together they took over four hours.
def apple():
    kotlin("test", *[arg for module in APPLE_TESTED for arg in ("-m", module)], *platforms(*APPLE_TESTS))
    simulator_tests()


def apple_swift():
    # The Swift consumer first: it builds only the iOS platforms, so it reports in about 30 minutes.
    script("integration-tests/swift-consumer/run.py")
    # The klib ABI check reads the klibs of every platform, and only macOS builds the Apple ones.
    for group in APPLE_BUILD_GROUPS:
        kotlin("build", *platforms(*group))
    kotlin("check", "klibAbi")
    script("scripts/apple_frameworks.py", "--build-type", "release")
    script("integration-tests/swift-package/package.py")
    run("swift", "test", "--package-path", ROOT / "integration-tests/swift-package")


def windows():
    kotlin("test", *[arg for module in TESTED for arg in ("-m", module)], *platforms("mingwX64"))


def check_stable_libraries():
    """Fail when a final release (no pre-release part, such as 1.0.0) would depend on a library's
    pre-release (-rc, -beta, -alpha, -M, -dev): a consumer's Gradle would resolve to it. A beta or
    release candidate of ArchiveKodec may still use one."""
    template = (ROOT / "library.module-template.yaml").read_text()
    match = re.search(r"^  publishing:\n(?:    .*\n)*?    version: (\S+)", template, re.M)
    version = match.group(1) if match else ""
    if not version or "-" in version:
        return
    with open(ROOT / "libs.versions.toml", "rb") as f:
        versions = tomllib.load(f)["versions"]
    unstable = {k: v for k, v in versions.items() if re.search(r"-(rc|beta|alpha|m|dev|eap)", v, re.I)}
    if unstable:
        sys.exit(f"release {version} would depend on pre-release libraries: {unstable}; use stable versions in libs.versions.toml")


def release():
    # What the Publish workflow runs before it signs: every platform built, then the checks that
    # read the binaries. The tests run in the three CI lanes.
    check_stable_libraries()
    for group in APPLE_BUILD_GROUPS:
        kotlin("build", *platforms(*group))
    kotlin("check", "abi", "klibAbi", "version")
    check_readme_version()


LANES = {"portable": portable, "apple": apple, "apple-swift": apple_swift, "windows": windows, "release": release}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("lane", choices=LANES)
    parser.add_argument("--failure-canary", action="store_true")
    args = parser.parse_args()
    if args.failure_canary and args.lane != "portable":
        parser.error("The failure canary runs in the portable lane")
    inserted = False
    try:
        if args.failure_canary:
            # Exclusive creation protects an existing local file; never commit this fixture.
            with CANARY.open("x") as output:
                inserted = True
                output.write(CANARY_SOURCE)
        LANES[args.lane]()
        if args.failure_canary:
            raise RuntimeError("The deliberate failing test was not rejected by the gate")
    finally:
        if inserted:
            CANARY.unlink()


if __name__ == "__main__":
    try:
        main()
    except (subprocess.CalledProcessError, RuntimeError, OSError, KeyError, ET.ParseError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
