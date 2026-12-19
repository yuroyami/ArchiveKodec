#!/usr/bin/env python3
"""Build and run independent Swift consumers against the iOS simulator frameworks."""
import argparse
import json
import os
from pathlib import Path
import platform
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent


def run(*args, capture=False, env=None):
    print("Running " + " ".join(str(a) for a in args[:3]), flush=True)
    return subprocess.run([str(a) for a in args], cwd=ROOT, check=True, text=True,
                          stdout=subprocess.PIPE if capture else None, env=env).stdout


DECLARATION = re.compile(r"^(\s*)((?:@\w+(?:\([^)]*\))?\s+)*)(?:(?:public|internal|private|sealed|abstract|data|value|open|enum|fun|annotation|inner|expect|actual)\s+)*"
                         r"(?:(companion) object|(?:class|object|interface)\s+(\w+))")


def spi_classes():
    """Objective-C names, without the framework prefix, of the @ArchiveKodecSpi classes and of the
    classes nested in them. The SPI is public, so Kotlin/Native exports it, but it is not the API
    whose NSError bridges the header check guards: an SPI checksum's update(data:) does not throw."""
    names = set()
    for source in ROOT.glob("archivekodec*/src*/**/*.kt"):
        stack = []  # (indent, Objective-C name, is SPI)
        lines = source.read_text().splitlines()
        for i, line in enumerate(lines):
            match = DECLARATION.match(line)
            if not match:
                continue
            indent = len(match.group(1))
            while stack and stack[-1][0] >= indent:
                stack.pop()
            annotations = match.group(2)
            j = i - 1
            while j >= 0 and lines[j].strip().startswith("@"):
                annotations += lines[j]
                j -= 1
            name = (stack[-1][1] if stack else "") + (match.group(4) or "Companion")
            spi = "@ArchiveKodecSpi" in annotations or bool(stack and stack[-1][2])
            stack.append((indent, name, spi))
            if spi:
                names.add(name)
    return names


def api_lines(text, spi):
    """The header's lines outside the @interface and @protocol blocks of SPI classes, each with
    the block it is in."""
    # Kotlin/Native abbreviates the framework name to prefix its classes (AKK for ArchiveKodecKit)
    # and names its root class <prefix>Base.
    prefix = re.search(r"^@interface (\w+)Base : NSObject", text, re.M).group(1)
    kept, block, skipping = [], "", False
    for line in text.splitlines():
        match = re.match(r"@(?:interface|protocol) " + re.escape(prefix) + r"(\w+)\b", line)
        if match and not line.rstrip().endswith(";"):  # not a forward declaration
            block, skipping = line.strip(), match.group(1) in spi
        elif line.startswith("@end"):
            block, skipping = "", False
        elif not skipping:
            kept.append((block, line))
    return kept


def verify_header(path, selectors, boolean_selectors=(), spi=frozenset()):
    """Check the header and return its missing or wrong bridges, so one run reports them all."""
    text = path.read_text()
    lines = api_lines(text, spi)
    # Hidden from Objective-C so ArchiveReader.close keeps its NSError contract. The SPI's types
    # (ArchiveKodecSpi) are visible, as they are public on the JVM: Swift has no opt-in marker, and
    # Kotlin/Native refuses to hide a class that public API classes extend.
    for helper in ("asAutoCloseable",):
        if helper in text:
            raise RuntimeError(f"Internal Kotlin helper {helper} unexpectedly exported to Objective-C in {path}")
    policy = re.search(r"@interface \w+ArchiveLimits : [^\n]+\n(.*?)\n@end", text, re.S)
    if policy and re.search(r"^[-+] .*\b(?:init\w*|component\d+|doCopyMax\w*)\b", policy.group(1), re.M):
        raise RuntimeError(f"Field-list policy construction or data-class methods exported in {path}")
    file_spec = re.search(r"@interface \w+ZipWriterFileSpec : [^\n]+\n(.*?)\n@end", text, re.S)
    if path.name == "ArchiveKodecKit.h" and not file_spec:
        raise RuntimeError(f"Missing immutable file model in {path}")
    if file_spec:
        body = file_spec.group(1)
        if re.search(r"^[-+] .*\b(?:component\d+|doCopyName)\b|^@property.*\b(?:codec|payload)\b", body, re.M):
            raise RuntimeError(f"Legacy or mutable file model API exported in {path}")
        constructors = [line for line in body.splitlines() if line.startswith("- (instancetype")]
        if len(constructors) != 2 or any("NSError" not in line or "initWithName:" not in line for line in constructors):
            raise RuntimeError(f"Missing throwing file model constructors in {path}")
        print(f"Verified 1 throwing constructor selector group in {path.name}", flush=True)
    problems = []
    for selector in selectors:
        # Every NSError bridge has an error: part, so the selector is followed by a colon. That
        # keeps out an object's shared-instance accessor, such as CompressCodec's + compressCodec.
        methods = [(block, line) for block, line in lines
                   if re.match(r"^[-+] \([^)]*\)" + re.escape(selector) + r":", line)]
        if not methods:
            problems.append(f"{path.name}: no method {selector}")
        problems += [f"{path.name}: no NSError bridge in {block or '(top level)'}: {line.strip()}"
                     for block, line in methods if "(NSError *" not in line]
    for selector in boolean_selectors:
        methods = [(block, line) for block, line in lines
                   if re.match(r"^[-+] \(BOOL\)" + re.escape(selector) + r"(?:\b|:)", line)]
        if not methods:
            problems.append(f"{path.name}: no Boolean method {selector}")
        problems += [f"{path.name}: a throwing Boolean bridge in {block or '(top level)'}: {line.strip()}"
                     for block, line in methods if "NSError" in line]
    if not problems:
        print(f"Verified {len(selectors)} throwing selector groups in {path.name}", flush=True)
        if boolean_selectors:
            print(f"Verified {len(boolean_selectors)} non-throwing Boolean selectors in {path.name}", flush=True)
    return problems


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--skip-build", action="store_true")
    args = parser.parse_args()
    if platform.system() != "Darwin" or platform.machine() != "arm64":
        raise RuntimeError("Swift consumer execution requires macOS arm64 with an iOS simulator runtime")
    if not args.skip_build:
        platforms = ("iosSimulatorArm64", "iosArm64", "iosX64")
        run(ROOT / "kotlin", "build", *[arg for p in platforms for arg in ("-p", p)])
        run(sys.executable, ROOT / "scripts/apple_frameworks.py", "--build-type", "debug",
            "--platforms", ",".join(platforms), "--no-xcframework")
    core = ROOT / "archivekodec/build/bin/iosSimulatorArm64/debugFramework"
    io = ROOT / "archivekodec-io/build/bin/iosSimulatorArm64/debugFramework"
    core_selectors = [
        "openSource", "sniffSource", "entriesAndReturnError", "closeAndReturnError", "readEntry", "readOffset", "readFully",
        "compressData", "decompressData", "decompressInput", "inflateInput", "encodeData",
        "frameDecompressInput", "frameCompressData",
        "decompressSrc", "sanitizeEntryName", "checkOutputSizeBytes", "checkRatioCompressedBytes",
        "checkEntryCountCount", "writeFiles", "updateData", "hashData", "decodeBytes",
        "doCopyAndReturnError", "buildAndReturnError", "invokeAndReturnError",
        "invokeName", "openData", "compressCodec", "decompressCodec", "bytesData", "readReader",
    ]
    io_selectors = ["readAllBytes", "toRandomAccessSource", "compress", "decompress"]
    spi = spi_classes()
    problems = []
    for target in ("iosSimulatorArm64", "iosArm64", "iosX64"):
        problems += verify_header(ROOT / f"archivekodec/build/bin/{target}/debugFramework/ArchiveKodecKit.framework/Headers/ArchiveKodecKit.h", core_selectors,
                      boolean_selectors=("isRootDirectoryEntry",), spi=spi)
        problems += verify_header(ROOT / f"archivekodec-io/build/bin/{target}/debugFramework/ArchiveKodecIo.framework/Headers/ArchiveKodecIo.h", io_selectors, spi=spi)
    problems = list(dict.fromkeys(problems))  # the three targets mostly repeat each other
    for problem in problems:
        print(problem, flush=True)
    # The Swift consumers still build and run, so one CI run reports the header and Swift together.
    sdk = run("xcrun", "--sdk", "iphonesimulator", "--show-sdk-path", capture=True).strip()
    output = ROOT / "build/swift-consumer"
    output.mkdir(parents=True, exist_ok=True)
    closing_source = output / "ClosingSource.o"
    run("xcrun", "--sdk", "iphonesimulator", "clang", "-isysroot", sdk,
        "-target", "arm64-apple-ios15.0-simulator", "-fobjc-arc", "-Wall", "-Werror",
        "-F", core, "-c", HERE / "ClosingSource.m", "-o", closing_source)
    for name, framework in (("CoreSmoke", core), ("IoSmoke", io)):
        extra = ["-import-objc-header", HERE / "ClosingSource.h", closing_source] if name == "CoreSmoke" else []
        run("xcrun", "--sdk", "iphonesimulator", "swiftc", "-sdk", sdk,
            "-target", "arm64-apple-ios15.0-simulator", "-warnings-as-errors",
            "-F", framework, "-Xlinker", "-rpath", "-Xlinker", framework,
            *extra, HERE / (name + ".swift"), "-o", output / name)
    runtimes = json.loads(run("xcrun", "simctl", "list", "runtimes", "-j", capture=True))["runtimes"]
    available = [r for r in runtimes if r.get("isAvailable") and ".iOS-" in r["identifier"]]
    if not available:
        raise RuntimeError("No available iOS simulator runtime")
    runtime = max(available, key=lambda r: tuple(int(p) for p in r["version"].split(".")))
    device_type = next(d["identifier"] for d in runtime["supportedDeviceTypes"] if d["productFamily"] == "iPhone")
    device = run("xcrun", "simctl", "create", "ArchiveKodec Swift consumer", device_type,
                 runtime["identifier"], capture=True).strip()
    try:
        run("xcrun", "simctl", "boot", device)
        run("xcrun", "simctl", "bootstatus", device, "-b")
        for name in ("CoreSmoke", "IoSmoke"):
            run("xcrun", "simctl", "spawn", device, output / name)
    finally:
        subprocess.run(["xcrun", "simctl", "shutdown", device], check=False, stdout=subprocess.DEVNULL)
        run("xcrun", "simctl", "delete", device)
    if problems:
        raise RuntimeError(f"The Swift consumers ran, but the headers have {len(problems)} problems, listed above")
    print("Swift consumer gate passed", flush=True)


if __name__ == "__main__":
    try:
        main()
    except (subprocess.CalledProcessError, RuntimeError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
