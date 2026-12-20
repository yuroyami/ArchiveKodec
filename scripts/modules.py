#!/usr/bin/env python3
"""Generates the module.yaml of every split library module from modules.toml.

    python3 scripts/modules.py          writes the files
    python3 scripts/modules.py --check  fails when a file differs from what it would write
    python3 scripts/modules.py --published
                                        prints the published library directories, one a line

Other scripts import it for the same lists: core() is the umbrella and the modules split from it,
published() adds the optional modules, jvm_names() maps each core directory to its JVM module.

It writes each module with a `dir` in full, and rewrites the dependency list and the JVM module
requirements of the umbrella (archivekodec/module.yaml) between their markers.
"""
import sys
import tomllib
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
GROUP = "io.github.yuroyami"

PLATFORMS = [
    "jvm", "android", "js", "wasmJs", "wasmWasi",
    "iosArm64", "iosSimulatorArm64", "iosX64", "macosArm64", "tvosArm64", "tvosSimulatorArm64",
    "watchosArm64", "watchosDeviceArm64", "watchosSimulatorArm64",
    "linuxX64", "linuxArm64", "mingwX64",
    "androidNativeArm32", "androidNativeArm64", "androidNativeX86", "androidNativeX64",
]
WEB = ["js", "wasmJs", "wasmWasi"]
NATIVE = [p for p in PLATFORMS if p not in ["jvm", "android"] + WEB]
KLIB = sorted(p for p in PLATFORMS if p not in ("jvm", "android"))
OPT_INS = "io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi, io.github.yuroyami.archivekodec.spi.ArchiveKodecSpi"


def load():
    with open(ROOT / "modules.toml", "rb") as f:
        modules = tomllib.load(f)
    for name, module in modules.items():
        for dependency in module.get("depends", []):
            if dependency not in modules:
                sys.exit(f"modules.toml: {name} depends on unknown module {dependency}")
            if "dir" in module and "dir" not in modules[dependency]:
                sys.exit(f"modules.toml: {name} has its own directory but depends on {dependency}, which has none")
    return modules


# The hand-written modules published beside the core: they depend on it, it does not depend on them.
OPTIONAL = ("archivekodec-io", "archivekodec-crypto", "archivekodec-parallel")
# Published modules that build for JavaScript alone: no JVM jar, no JVM tests.
JS_ONLY = ("archivekodec-accel-node",)
# Published modules that build for the Apple platforms alone: no JVM jar, tested in the Apple lane.
APPLE_ONLY = ("archivekodec-accel-apple",)
UMBRELLA_JVM = "io.github.yuroyami.archivekodec"


def core():
    """The umbrella directory, then each split module's, each after the modules it uses."""
    modules = load()
    return ["archivekodec"] + [modules[n]["dir"] for n in split_order(modules)]


def published():
    return core() + list(OPTIONAL) + list(JS_ONLY) + list(APPLE_ONLY)


def jvm_published():
    """The published modules that have a JVM jar."""
    return core() + list(OPTIONAL)


def closure(directory):
    """The directory of the split module in [directory] and of every module it uses, directly or not."""
    modules = load()
    by_dir = {m["dir"]: name for name, m in modules.items() if "dir" in m}
    seen, pending = set(), [by_dir[directory]]
    while pending:
        name = pending.pop()
        if name not in seen:
            seen.add(name)
            pending += modules[name].get("depends", [])
    return sorted(modules[name]["dir"] for name in seen)


def jvm_names():
    modules = load()
    names = {"archivekodec": UMBRELLA_JVM}
    names.update({m["dir"]: m["jvm"] for m in modules.values() if "dir" in m})
    return names


def module_yaml(name, modules):
    m = modules[name]
    artifact = m["dir"]
    short = artifact.replace("-", "_")
    test = f"{short}_test"
    deps = m.get("depends", [])
    out = ["product:", "  type: kmp/lib", "  platforms:"]
    out += [f"    - {p}" for p in PLATFORMS]
    out += ["", "description: >-", f"  {m['description']}", "", "apply:", "  - ../library.module-template.yaml", ""]
    if deps:
        out += ["dependencies:"] + [f"  - ../{modules[d]['dir']}: exported" for d in deps]
    else:
        out += ["# Intentionally no dependencies: kotlin-stdlib only."]
    out += [
        "", "settings:", "  kotlin:", f"    optIns: [ {OPT_INS} ]",
        "  android:", f"    namespace: {m.get('namespace', m['jvm'])}",
        "  publishing:", "    pom:", f"      name: {m['pom']}",
        "", "test-settings:", "  jvm:", "    release: 21", "",
        "# Each artifact names its klib after its Maven coordinates, as the core does.",
    ]
    for p in WEB:
        out += [f"settings@{p}:", "  kotlin:", f"    freeCompilerArgs: [ -Xir-module-name={GROUP}:{artifact} ]", ""]
    for p in NATIVE:
        out += [f"settings@{p}:", "  kotlin:", f"    freeCompilerArgs: [ -module-name={GROUP}:{artifact}, -Xshort-module-name={short} ]", ""]
    out += [
        "# Tests compile into their own klib, which needs a different name. The test blocks name the",
        "# same platforms as the blocks above, so the toolchain applies them last.",
    ]
    for p in WEB:
        out += [f"test-settings@{p}:", "  kotlin:", f"    freeCompilerArgs: [ -Xir-module-name={test} ]", ""]
    for p in NATIVE:
        out += [f"test-settings@{p}:", "  kotlin:", f"    freeCompilerArgs: [ -module-name={test}, -Xshort-module-name={test} ]", ""]
    requires = ", ".join(["kotlin.stdlib"] + [modules[d]["jvm"] for d in deps])
    out += [
        "plugins:", "  jvm-module:", "    enabled: true", f"    name: {m['jvm']}", f"    requires: [ {requires} ]",
        "  abi-check:", "    enabled: true", f"    klibPlatforms: [ {', '.join(KLIB)} ]",
        "  dokka:", "    enabled: true", f"    moduleName: {artifact}", "    includes: [ Module.md ]",
        "    customStyleSheets: [ ../docs/api-theme/kite.css ]", "    templatesDir: ../dokka-templates",
        "    footerMessage: Apache-2.0 · ArchiveKodec is part of the Kite family.",
        f"    sourceLinkUrl: https://github.com/yuroyami/ArchiveKodec/blob/main/{artifact}/src",
    ]
    return "\n".join(out) + "\n"


def split_order(modules):
    """The split modules, each after the modules it uses, in manifest order otherwise."""
    done, order = set(), []

    def visit(name):
        if name in done:
            return
        done.add(name)
        for d in modules[name].get("depends", []):
            visit(d)
        order.append(name)

    for name, m in modules.items():
        if "dir" in m:
            visit(name)
    return order


def umbrella_yaml(text, modules):
    split = split_order(modules)
    deps = "dependencies:\n" + "".join(f"  - ../{modules[n]['dir']}: exported\n" for n in split)
    start = text.index("dependencies:\n")
    end = text.index("\n\n", start) + 1
    text = text[:start] + deps + text[end:]
    requires = "    requires: [ " + ", ".join(["kotlin.stdlib"] + [modules[n]["jvm"] for n in split]) + " ]"
    anchor = text.index("  jvm-module:\n")
    line = text.index("    requires: [", anchor)
    line_end = text.index("\n", line)
    return text[:line] + requires + text[line_end:]


def main():
    if "--published" in sys.argv[1:]:
        print("\n".join(published()))
        return
    check = "--check" in sys.argv[1:]
    modules = load()
    files = {ROOT / m["dir"] / "module.yaml": module_yaml(n, modules) for n, m in modules.items() if "dir" in m}
    umbrella = ROOT / "archivekodec" / "module.yaml"
    files[umbrella] = umbrella_yaml(umbrella.read_text(), modules)
    project = (ROOT / "project.yaml").read_text()
    stale = []
    for path, text in files.items():
        if path.parent.name not in project:
            stale.append(f"{path.parent.name} is not listed in project.yaml")
        current = path.read_text() if path.exists() else None
        if current != text:
            if check:
                stale.append(f"{path.relative_to(ROOT)} is stale; run python3 scripts/modules.py")
            else:
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text)
                print(f"wrote {path.relative_to(ROOT)}")
    # Every jar and AAR carries the licence texts, as the code NOTICE records asks of binary copies.
    for module in jvm_published():
        for name in ("LICENSE", "NOTICE"):
            path = ROOT / module / "resources/META-INF" / name
            text = (ROOT / name).read_text()
            if (path.read_text() if path.exists() else None) != text:
                if check:
                    stale.append(f"{path.relative_to(ROOT)} is stale; run python3 scripts/modules.py")
                else:
                    path.parent.mkdir(parents=True, exist_ok=True)
                    path.write_text(text)
                    print(f"wrote {path.relative_to(ROOT)}")
    if stale:
        sys.exit("\n".join(stale))


if __name__ == "__main__":
    main()
