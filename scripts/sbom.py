#!/usr/bin/env python3
"""Write the CycloneDX SBOM of a release (design/stage-8-hardening.md D6).

    python3 scripts/sbom.py [--output build/sbom/archivekodec-<version>.cdx.json]

One component per published module, each with the modules and libraries it depends on, read
from its module.yaml and libs.versions.toml. The core depends on the Kotlin standard library
alone; the optional modules add kotlinx and cryptography-kotlin. The file has no timestamp or
serial number, so the same commit always gives the same bytes.
"""
import argparse
import json
import re
import sys
import tomllib
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import bom  # noqa: E402
import modules  # noqa: E402

ROOT = modules.ROOT
# Licenses of the libraries the modules depend on, as their POMs declare them.
LICENSES = {
    "org.jetbrains.kotlin": "Apache-2.0",
    "org.jetbrains.kotlinx": "Apache-2.0",
    "dev.whyoleg.cryptography": "Apache-2.0",
}


def purl(group, name, version):
    return f"pkg:maven/{group}/{name}@{version}"


def kotlin_version():
    match = re.search(r"^  kotlin:\n(?:    #.*\n)*    version: (\S+)", (ROOT / "library.module-template.yaml").read_text(), re.M)
    if not match:
        sys.exit("no settings.kotlin.version in library.module-template.yaml")
    return match.group(1)


def libraries():
    catalog = tomllib.loads((ROOT / "libs.versions.toml").read_text())
    out = {}
    for key, library in catalog["libraries"].items():
        group, name = library["module"].split(":")
        out[key] = (group, name, catalog["versions"][library["version"]["ref"]])
    return out


def dependencies(module):
    """The `dependencies:` entries of [module]'s module.yaml: module names and library keys."""
    text = (ROOT / module / "module.yaml").read_text()
    block = re.search(r"^dependencies:\n((?:  - .*\n)+)", text, re.M)
    if not block:
        return [], []
    entries = [line.strip()[2:].split(":")[0].strip() for line in block.group(1).splitlines()]
    return [e[2:] for e in entries if e.startswith("//")], [e[len("$libs."):].replace(".", "-") for e in entries if e.startswith("$libs.")]


def sbom():
    release = bom.version()
    stdlib = ("org.jetbrains.kotlin", "kotlin-stdlib", kotlin_version())
    catalog = libraries()
    published = modules.published()
    components, graph, external = [], [], {stdlib}
    for module in published:
        inner, libs = dependencies(module)
        used = [catalog[key] for key in libs]
        external.update(used)
        ref = purl(modules.GROUP, module, release)
        components.append({
            "type": "library", "bom-ref": ref, "group": modules.GROUP, "name": module, "version": release,
            "purl": ref, "licenses": [{"license": {"id": "Apache-2.0"}}],
        })
        graph.append({"ref": ref, "dependsOn": sorted(
            [purl(modules.GROUP, m, release) for m in inner if m in published] + [purl(*lib) for lib in [stdlib, *used]])})
    for group, name, version in sorted(external):
        ref = purl(group, name, version)
        component = {"type": "library", "bom-ref": ref, "group": group, "name": name, "version": version, "purl": ref}
        if group in LICENSES:
            component["licenses"] = [{"license": {"id": LICENSES[group]}}]
        components.append(component)
    root = purl(modules.GROUP, bom.ARTIFACT, release)
    return {
        "bomFormat": "CycloneDX",
        "specVersion": "1.5",
        "version": 1,
        "metadata": {"component": {
            "type": "library", "bom-ref": root, "group": modules.GROUP, "name": "archivekodec", "version": release,
            "purl": root, "licenses": [{"license": {"id": "Apache-2.0"}}],
        }},
        "components": components,
        "dependencies": [{"ref": root, "dependsOn": [c["bom-ref"] for c in components[:len(published)]]}] + graph,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    document = sbom()
    output = args.output or ROOT / f"build/sbom/archivekodec-{document['metadata']['component']['version']}.cdx.json"
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(document, indent=2) + "\n")
    print(f"Wrote {output}: {len(document['components'])} components")


if __name__ == "__main__":
    main()
