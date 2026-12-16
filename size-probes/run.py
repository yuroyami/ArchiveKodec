#!/usr/bin/env python3
"""Build the size probes four ways and compare their sizes with the baseline.

The probes (design/stage-1-measurement.md, M4) are four small programs over the public API;
see README.md. Each is built as a JVM app shrunk by R8 to dex, a Kotlin/JS app bundled and
minified by esbuild (gzip size), a wasmJs app optimized by Binaryen's wasm-opt -Oz, and a
linuxX64 release executable, stripped. Tool versions are pinned in versions.json.

    python3 size-probes/run.py                  # build, measure, compare with baseline.json
    python3 size-probes/run.py --update-baseline
    python3 size-probes/run.py --platforms jvm,js

It also runs the zlib probe on a plain JVM with -verbose:class and fails when a class it loads
comes from an ArchiveKodec module other than archivekodec-base and archivekodec-flate.
"""

import argparse
import gzip
import hashlib
import json
import os
import shutil
import subprocess
import sys
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
HERE = ROOT / "size-probes"
BUILD = HERE / "build"
TOOLS = BUILD / "tools"
PROBES = ("empty", "zlib", "zip", "full")
PLATFORMS = ("jvm", "js", "wasm", "native")
# Growth over 5%, or over 4 KiB when that is larger, fails.
MAX_GROWTH = 0.05
MIN_GROWTH_BYTES = 4096
# The modules the zlib probe may load classes from.
ZLIB_MODULES = ("archivekodec-base", "archivekodec-flate")
MAIN_CLASS = "io.github.yuroyami.archivekodec.sizeprobes.MainKt"


def versions():
    return json.loads((HERE / "versions.json").read_text())


def fetch_tools(pinned):
    """R8 from Google's Maven (checked by SHA-256), esbuild and Binaryen from npm."""
    TOOLS.mkdir(parents=True, exist_ok=True)
    r8 = TOOLS / f"r8-{pinned['r8']['version']}.jar"
    if not r8.exists():
        version = pinned["r8"]["version"]
        url = f"https://dl.google.com/android/maven2/com/android/tools/r8/{version}/r8-{version}.jar"
        with urllib.request.urlopen(url) as response:
            data = response.read()
        digest = hashlib.sha256(data).hexdigest()
        if digest != pinned["r8"]["sha256"]:
            sys.exit(f"r8 {version}: SHA-256 {digest} is not the pinned {pinned['r8']['sha256']}")
        r8.write_bytes(data)
    packages = [f"esbuild@{pinned['esbuild']}", f"binaryen@{pinned['binaryen']}"]
    marker = TOOLS / "npm.lock"
    if not marker.exists() or marker.read_text() != " ".join(packages):
        subprocess.run(["npm", "install", "--silent", "--no-audit", "--no-fund", "--prefix", str(TOOLS), *packages], check=True)
        marker.write_text(" ".join(packages))
    return r8, TOOLS / "node_modules" / ".bin"


def android_jar():
    """The newest android.jar of the Android SDK, the library R8 compiles against."""
    for variable in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(variable):
            sdk = Path(os.environ[variable])
            break
    else:
        sdk = Path.home() / "Android" / "Sdk"
    jars = sorted((sdk / "platforms").glob("android-*/android.jar"))
    if not jars:
        sys.exit(f"No android.jar under {sdk}/platforms; set ANDROID_HOME")
    return jars[-1]


def tasks(platform):
    return {
        "jvm": lambda probe: f":{probe}-jvm:executableJarJvm",
        "js": lambda probe: f":{probe}-js:linkJs",
        "wasm": lambda probe: f":{probe}-wasm:buildWasmJsAppWasmJsRelease",
        "native": lambda probe: f":{probe}-native:linkLinuxX64Release",
    }[platform]


def build(platforms):
    names = [tasks(platform)(probe) for platform in platforms for probe in PROBES]
    subprocess.run([str(ROOT / "kotlin"), "task", *names], cwd=ROOT, check=True, stdout=subprocess.DEVNULL)


def jvm_libraries(probe):
    """The jars of the probe's executable jar: the app, its modules and the standard library."""
    jar = ROOT / f"build/tasks/_{probe}-jvm_executableJarJvm/{probe}-jvm-jvm-executable.jar"
    out = BUILD / "jvm" / probe / "lib"
    shutil.rmtree(out, ignore_errors=True)
    out.mkdir(parents=True)
    with zipfile.ZipFile(jar) as archive:
        for name in archive.namelist():
            if name.startswith("BOOT-INF/lib/") and name.endswith(".jar"):
                (out / Path(name).name).write_bytes(archive.read(name))
    return sorted(out.glob("*.jar"))


def measure_jvm(probe, r8, library):
    jars = jvm_libraries(probe)
    out = BUILD / "jvm" / probe / "dex"
    shutil.rmtree(out, ignore_errors=True)
    out.mkdir(parents=True)
    rules = BUILD / "jvm" / "keep.pro"
    rules.write_text(f"-keep class {MAIN_CLASS} {{ public static void main(java.lang.String[]); }}\n")
    subprocess.run(["java", "-cp", str(r8), "com.android.tools.r8.R8", "--release", "--min-api", "26",
                    "--output", str(out), "--lib", str(library), "--pg-conf", str(rules), *map(str, jars)],
                   check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return sum(path.stat().st_size for path in out.glob("classes*.dex"))


def measure_js(probe, bin_dir):
    entry = ROOT / f"build/artifacts/CompiledWebArtifact/{probe}-jsjsrelease/kotlin-output/{probe}-js.mjs"
    out = BUILD / "js" / f"{probe}.mjs"
    out.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run([str(bin_dir / "esbuild"), str(entry), "--bundle", "--minify", "--format=esm",
                    "--platform=node", "--log-level=error", f"--outfile={out}"], check=True)
    return len(gzip.compress(out.read_bytes(), compresslevel=9, mtime=0))


def measure_wasm(probe, bin_dir):
    module = ROOT / f"build/artifacts/CompiledWebArtifact/{probe}-wasmwasmJsrelease/kotlin-output/{probe}-wasm.wasm"
    out = BUILD / "wasm" / f"{probe}.wasm"
    out.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run([str(bin_dir / "wasm-opt"), "-Oz", "--all-features", str(module), "-o", str(out)], check=True)
    return out.stat().st_size


def measure_native(probe):
    executable = ROOT / f"build/tasks/_{probe}-native_linkLinuxX64Release/{probe}-native.kexe"
    out = BUILD / "native" / probe
    out.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(executable, out)
    subprocess.run(["strip", str(out)], check=True)
    return out.stat().st_size


def check_zlib_classes():
    """Run the zlib probe with -verbose:class; every ArchiveKodec class must come from base or flate."""
    jars = jvm_libraries("zlib")
    result = subprocess.run(["java", "-verbose:class", "-cp", os.pathsep.join(map(str, jars)), MAIN_CLASS],
                            check=True, capture_output=True, text=True)
    outside = set()
    seen = set()
    for line in result.stdout.splitlines():
        if "source: " not in line or "io.github.yuroyami.archivekodec" not in line:
            continue
        name = line.split("]", 2)[-1].split(" source: ")[0].strip()
        source = Path(line.split(" source: ")[1].strip()).name
        seen.add(source)
        if source.startswith("archivekodec") and not source.startswith(ZLIB_MODULES):
            outside.add(f"{name} ({source})")
    if not any(source.startswith("archivekodec-flate") for source in seen):
        sys.exit("The zlib probe loaded no class from archivekodec-flate; -verbose:class output changed?")
    return sorted(outside)


def growth_failures(sizes, baseline):
    failures = []
    for key, size in sorted(sizes.items()):
        before = baseline.get(key)
        if before is None:
            failures.append(f"{key}: {size} bytes, not in the baseline")
            continue
        allowed = max(before * MAX_GROWTH, MIN_GROWTH_BYTES)
        if size - before > allowed:
            failures.append(f"{key}: {size} bytes, {size - before:+} over the baseline's {before} (allowed {allowed:.0f})")
    return failures


def table(sizes, baseline):
    lines = ["| Probe | " + " | ".join(PLATFORM_TITLES[p] for p in PLATFORMS) + " |",
             "|---|" + "---:|" * len(PLATFORMS)]
    for probe in PROBES:
        cells = []
        for platform in PLATFORMS:
            key = f"{probe}.{platform}"
            if key not in sizes:
                cells.append("")
                continue
            before = baseline.get(key)
            change = f" ({sizes[key] - before:+})" if before is not None and sizes[key] != before else ""
            cells.append(f"{sizes[key]:,}{change}")
        lines.append(f"| {probe} | " + " | ".join(cells) + " |")
    return "\n".join(lines)


PLATFORM_TITLES = {"jvm": "JVM, R8 dex", "js": "JS, esbuild gzip", "wasm": "wasmJs, wasm-opt -Oz", "native": "linuxX64, stripped"}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--platforms", default=",".join(PLATFORMS), help="comma-separated subset of " + ",".join(PLATFORMS))
    parser.add_argument("--update-baseline", action="store_true", help="write the measured sizes to baseline.json")
    parser.add_argument("--skip-build", action="store_true", help="measure the outputs of an earlier build")
    args = parser.parse_args()
    platforms = [p for p in args.platforms.split(",") if p]
    unknown = set(platforms) - set(PLATFORMS)
    if unknown:
        sys.exit(f"Unknown platforms: {', '.join(sorted(unknown))}")
    if args.update_baseline and set(platforms) != set(PLATFORMS):
        sys.exit("--update-baseline measures every platform")

    pinned = versions()
    r8, bin_dir = fetch_tools(pinned)
    if not args.skip_build:
        build(platforms)
    sizes = {}
    library = android_jar() if "jvm" in platforms else None
    for platform in platforms:
        for probe in PROBES:
            if platform == "jvm":
                sizes[f"{probe}.jvm"] = measure_jvm(probe, r8, library)
            elif platform == "js":
                sizes[f"{probe}.js"] = measure_js(probe, bin_dir)
            elif platform == "wasm":
                sizes[f"{probe}.wasm"] = measure_wasm(probe, bin_dir)
            else:
                sizes[f"{probe}.native"] = measure_native(probe)

    baseline_path = HERE / "baseline.json"
    baseline = json.loads(baseline_path.read_text())["sizes"] if baseline_path.exists() else {}
    report = table(sizes, baseline)
    print(report)
    (BUILD / "sizes.md").write_text(report + "\n")
    (BUILD / "sizes.json").write_text(json.dumps(sizes, indent=2, sort_keys=True) + "\n")

    failures = []
    if "jvm" in platforms:
        outside = check_zlib_classes()
        if outside:
            failures.append("the zlib probe loads classes outside archivekodec-base and archivekodec-flate:\n  "
                            + "\n  ".join(outside))
        else:
            print("The zlib probe loads ArchiveKodec classes from archivekodec-base and archivekodec-flate only.")
    if args.update_baseline:
        baseline_path.write_text(json.dumps({"versions": pinned, "sizes": sizes}, indent=2, sort_keys=True) + "\n")
        print(f"Wrote {baseline_path.relative_to(ROOT)}")
    else:
        failures += growth_failures(sizes, baseline)
    if failures:
        print("\nSize check failed:\n" + "\n".join(failures), file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
