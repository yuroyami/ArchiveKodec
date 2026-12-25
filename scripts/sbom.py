#!/usr/bin/env python3
"""Write the CycloneDX SBOM of a release.

    python3 scripts/sbom.py [--output build/sbom/archivekodec-<version>.cdx.json]

One component per published module, each with the modules and libraries it depends on, read
from its module.yaml and libs.versions.toml. The core depends on the Kotlin standard library
alone; the optional modules add kotlinx and cryptography-kotlin. Each library's own compile and
runtime dependencies are read from its POM on Maven Central, so the graph holds the libraries a
consumer resolves too (pass --offline to list the direct ones alone). The file has no timestamp or
serial number, so the same commit always gives the same bytes.
"""
import argparse
import json
import re
import sys
import time
import tomllib
import urllib.error
import urllib.request
import xml.etree.ElementTree as ElementTree
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import bom  # noqa: E402
import modules  # noqa: E402

ROOT = modules.ROOT
# Licenses of the libraries the modules depend on, as their POMs declare them.
LICENSES = {
    "org.jetbrains": "Apache-2.0",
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
        # A library is a "group:name:version" string, or a table with a module and a version.ref.
        if isinstance(library, str):
            out[key] = tuple(library.split(":"))
            continue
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
    # A module is written `../archivekodec-x` (the form scripts/modules.py generates) or `//archivekodec-x`.
    inner = [e[3:] if e.startswith("../") else e[2:] for e in entries if e.startswith(("../", "//"))]
    return inner, [e[len("$libs."):].replace(".", "-") for e in entries if e.startswith("$libs.")]


CENTRAL = "https://repo1.maven.org/maven2"
POM = "{http://maven.apache.org/POM/4.0.0}"


def unpurl(ref):
    """The (group, name, version) of a Maven purl."""
    path, version = ref[len("pkg:maven/"):].rsplit("@", 1)
    group, name = path.split("/")
    return group, name, version


def version_key(version):
    """Orders versions like 2.3.0 < 2.3.20 < 2.5.0, a pre-release (1.12.0-rc01) before its release."""
    release, _, pre = version.partition("-")
    return [int(p) if p.isdigit() else 0 for p in release.split(".")], 0 if pre else 1, pre


def pom_dependencies(group, name, version):
    """The compile and runtime dependencies [group]:[name]:[version]'s POM declares, with versions."""
    url = f"{CENTRAL}/{group.replace('.', '/')}/{name}/{version}/{name}-{version}.pom"
    for attempt in range(6):
        try:
            with urllib.request.urlopen(url, timeout=60) as response:
                root = ElementTree.fromstring(response.read())
            break
        except OSError as e:
            # Central answers 429 to bursts; anything else, or a sixth failure, ends the run.
            if attempt == 5 or not (isinstance(e, urllib.error.HTTPError) and (e.code == 429 or e.code >= 500)):
                sys.exit(f"cannot read {url}: {e}; pass --offline to list the direct libraries alone")
            time.sleep(10 * 2 ** attempt)
    out = []
    for dependency in root.iterfind(f"{POM}dependencies/{POM}dependency"):
        def field(tag):
            node = dependency.find(f"{POM}{tag}")
            return node.text.strip() if node is not None and node.text else None
        if field("scope") not in (None, "compile", "runtime") or field("optional") == "true" or not field("version"):
            continue
        out.append((field("groupId"), field("artifactId"), field("version")))
    return out


def umbrella_modules():
    """The split modules modules.toml gives a directory, which the umbrella depends on."""
    with open(ROOT / "modules.toml", "rb") as f:
        return {m["dir"] for m in tomllib.load(f).values() if "dir" in m}


def sbom(offline=False):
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
    # The libraries' own dependencies, to the end of the graph.
    pending, seen, edges = sorted(external), set(), {}
    while pending and not offline:
        library = pending.pop()
        if library in seen:
            continue
        seen.add(library)
        edges[library] = sorted(set(pom_dependencies(*library)))
        for dependency in edges[library]:
            external.add(dependency)
            pending.append(dependency)
    # A library several others ask for resolves to its highest version, as Gradle resolves it.
    newest = {}
    for group, name, version in external:
        if (group, name) not in newest or version_key(version) > version_key(newest[(group, name)]):
            newest[(group, name)] = version
    resolved = {lib: (lib[0], lib[1], newest[(lib[0], lib[1])]) for lib in external}
    graph = [{"ref": g["ref"], "dependsOn": sorted({purl(*resolved.get(lib, lib)) for lib in map(unpurl, g["dependsOn"])})}
             for g in graph]
    for library, needed in list(edges.items()):
        if resolved[library] != library:
            del edges[library]
        else:
            edges[library] = sorted({resolved[d] for d in needed})
    external = {resolved[lib] for lib in external}
    for group, name, version in sorted(external):
        ref = purl(group, name, version)
        component = {"type": "library", "bom-ref": ref, "group": group, "name": name, "version": version, "purl": ref}
        if group in LICENSES:
            component["licenses"] = [{"license": {"id": LICENSES[group]}}]
        components.append(component)
        if edges.get((group, name, version)):
            graph.append({"ref": ref, "dependsOn": [purl(*d) for d in edges[(group, name, version)]]})
    # The umbrella bundles every module modules.toml lists, so its edges must name them all.
    umbrella = next((g for g in graph if g["ref"] == purl(modules.GROUP, "archivekodec", release)), None)
    if umbrella is not None:
        missing = sorted(m for m in umbrella_modules() & set(published)
                         if purl(modules.GROUP, m, release) not in umbrella["dependsOn"])
        if missing:
            sys.exit(f"the SBOM's archivekodec component misses modules.toml's {', '.join(missing)}")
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
    parser.add_argument("--offline", action="store_true", help="list the direct libraries alone, without reading their POMs")
    args = parser.parse_args()
    document = sbom(args.offline)
    output = args.output or ROOT / f"build/sbom/archivekodec-{document['metadata']['component']['version']}.cdx.json"
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(document, indent=2) + "\n")
    print(f"Wrote {output}: {len(document['components'])} components")


if __name__ == "__main__":
    main()
