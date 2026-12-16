#!/usr/bin/env python3
"""Check that the published modules hold together at one version (design/stage-3-module-split.md, D5).

Run it after `./kotlin publish mavenLocal` of every published module (`scripts/modules.py
--published`), with the signing variables set as for that command. It

1. installs the BOM (`scripts/bom.py install`) and checks that it lists exactly the artifacts in
   Maven Local, and that every POM and Gradle module file there asks for its siblings at the
   release version, never another;
2. adds a synthetic older release of archivekodec-zstd, 0.0.1, beside the real one;
3. resolves a Gradle consumer of the umbrella that also asks for archivekodec-zstd 0.0.1, with
   and without the BOM, and checks that every module resolves to the release (upward);
4. resolves a Maven consumer that imports the BOM and names modules without versions, and
   checks that every module resolves to the release; and runs the maven-enforcer
   requireUpperBoundDeps rule, which docs/index.md recommends, on a Maven consumer that pins
   archivekodec-zstd 0.0.1, and checks that it rejects the mix.

Gradle and Maven come from PATH (GitHub's Ubuntu runners have both); both download the Kotlin
standard library and the Maven plugins from Maven Central.
"""

import json
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ElementTree
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
import bom  # noqa: E402

GROUP = bom.GROUP
REPOSITORY = Path.home() / ".m2/repository" / Path(*GROUP.split("."))
OLD = "0.0.1"
POM = "{http://maven.apache.org/POM/4.0.0}"


def fail(message):
    sys.exit(f"versions: {message}")


def run(*args, cwd, check=True):
    print("$", " ".join(str(a) for a in args), flush=True)
    result = subprocess.run([str(a) for a in args], cwd=cwd, capture_output=True, text=True)
    if check and result.returncode != 0:
        print(result.stdout, result.stderr, sep="\n")
        fail(f"{args[0]} exited with {result.returncode}")
    return result


def pom_dependencies(path):
    """(artifactId, version) of each dependency of [path] in GROUP."""
    root = ElementTree.parse(path).getroot()
    return [(d.findtext(f"{POM}artifactId"), d.findtext(f"{POM}version"))
            for d in root.iter(f"{POM}dependency") if d.findtext(f"{POM}groupId") == GROUP]


def module_dependencies(path):
    """(module, version request) of each dependency on GROUP in every variant of the Gradle module file [path]."""
    data = json.loads(path.read_text())
    out = []
    for variant in data.get("variants", []):
        for dependency in variant.get("dependencies", []):
            if dependency["group"] == GROUP:
                out.append((dependency["module"], dependency.get("version", {})))
        if "available-at" in variant:
            out.append((variant["available-at"]["module"], {"requires": variant["available-at"]["version"]}))
    return out


def check_metadata(release):
    """The BOM lists what was published, and everything published pins its siblings to [release]."""
    listed = set(bom.artifacts())
    published = {p.parent.parent.name for p in REPOSITORY.glob(f"*/{release}/*-{release}.pom")} - {bom.ARTIFACT}
    if listed != published:
        fail(f"the BOM and Maven Local differ: only in the BOM {sorted(listed - published)}, "
             f"only published {sorted(published - listed)}")
    for artifact in sorted(published):
        directory = REPOSITORY / artifact / release
        for name, version in pom_dependencies(directory / f"{artifact}-{release}.pom"):
            if version != release:
                fail(f"{artifact}'s POM asks for {name} {version}, not {release}")
        module = directory / f"{artifact}-{release}.module"
        if module.exists():
            for name, version in module_dependencies(module):
                if version != {"requires": release}:
                    fail(f"{artifact}'s Gradle module file asks for {name} {version}, not exactly {release}")
    print(f"versions: {len(published)} artifacts, each pinning its siblings to {release}, all in the BOM")


def add_old_release(release):
    """A copy of archivekodec-zstd and its JVM artifact as version OLD, whose dependencies stay at [release]."""
    for artifact in ("archivekodec-zstd", "archivekodec-zstd-jvm"):
        source = REPOSITORY / artifact / release
        target = REPOSITORY / artifact / OLD
        shutil.rmtree(target, ignore_errors=True)
        target.mkdir(parents=True)
        for file in source.iterdir():
            if not file.name.startswith(f"{artifact}-{release}") or file.suffix in (".asc", ".md5", ".sha1", ".sha256", ".sha512"):
                continue
            copy = target / file.name.replace(f"-{release}", f"-{OLD}")
            if file.suffix == ".pom":
                text = file.read_text()
                # The project's own version, and the root's dependency on its JVM artifact.
                text = re.sub(rf"(<artifactId>archivekodec-zstd(?:-jvm)?</artifactId>\s*<version>){re.escape(release)}<",
                              rf"\g<1>{OLD}<", text)
                copy.write_text(text)
            elif file.suffix == ".module":
                data = json.loads(file.read_text())
                data["component"]["version"] = OLD
                for variant in data.get("variants", []):
                    at = variant.get("available-at")
                    if at and at["module"] == "archivekodec-zstd-jvm":
                        at["version"] = OLD
                        at["url"] = at["url"].replace(release, OLD)
                copy.write_text(json.dumps(data, indent=2))
            else:
                shutil.copy(file, copy)
    print(f"versions: added archivekodec-zstd {OLD} beside {release}")


GRADLE_BUILD = """
plugins {{ `java-library` }}
repositories {{ mavenLocal(); mavenCentral() }}
dependencies {{
{platform}    implementation("{group}:archivekodec:{release}")
    implementation("{group}:archivekodec-zstd:{old}")
}}
tasks.register("versions") {{
    val result = configurations.runtimeClasspath.get().incoming.resolutionResult.rootComponent
    doLast {{
        val seen = mutableSetOf<org.gradle.api.artifacts.result.ResolvedComponentResult>()
        fun walk(component: org.gradle.api.artifacts.result.ResolvedComponentResult) {{
            if (!seen.add(component)) return
            println("RESOLVED " + component.moduleVersion)
            component.dependencies.filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>().forEach {{ walk(it.selected) }}
        }}
        walk(result.get())
    }}
}}
"""


def resolved_versions(lines):
    """Module name to version for GROUP's modules in `RESOLVED group:module:version` lines."""
    out = {}
    for line in lines:
        match = re.match(rf"RESOLVED {re.escape(GROUP)}:([^:]+):(\S+)", line)
        if match:
            out[match.group(1)] = match.group(2)
    return out


def gradle(release, scratch):
    for with_bom in (False, True):
        project = scratch / ("gradle-bom" if with_bom else "gradle")
        project.mkdir()
        (project / "settings.gradle.kts").write_text('rootProject.name = "versions-consumer"\n')
        platform = f'    implementation(platform("{GROUP}:{bom.ARTIFACT}:{release}"))\n' if with_bom else ""
        (project / "build.gradle.kts").write_text(GRADLE_BUILD.format(platform=platform, group=GROUP, release=release, old=OLD))
        output = run("gradle", "--no-daemon", "--quiet", "versions", cwd=project).stdout.splitlines()
        versions = resolved_versions(output)
        stale = {m: v for m, v in versions.items() if v != release and m != bom.ARTIFACT}
        if "archivekodec-zstd" not in versions or stale:
            fail(f"Gradle{' with the BOM' if with_bom else ''} resolved {versions}; expected every module at {release}")
        print(f"versions: Gradle{' with the BOM' if with_bom else ''} resolves archivekodec-zstd {OLD} up to {release}")


MAVEN_POM = """<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>consumer</groupId>
  <artifactId>versions-consumer</artifactId>
  <version>1</version>
  <properties><maven.compiler.release>8</maven.compiler.release></properties>
{management}
  <dependencies>
    <dependency><groupId>{group}</groupId><artifactId>archivekodec-jvm</artifactId>{umbrella_version}</dependency>
    <dependency><groupId>{group}</groupId><artifactId>archivekodec-zstd-jvm</artifactId>{zstd_version}</dependency>
  </dependencies>
{build}
</project>
"""

BOM_IMPORT = """  <dependencyManagement><dependencies><dependency>
    <groupId>{group}</groupId><artifactId>{bom}</artifactId><version>{release}</version><type>pom</type><scope>import</scope>
  </dependency></dependencies></dependencyManagement>"""

ENFORCER = """  <build><plugins><plugin>
    <groupId>org.apache.maven.plugins</groupId><artifactId>maven-enforcer-plugin</artifactId><version>3.6.2</version>
    <executions><execution><id>versions</id><goals><goal>enforce</goal></goals>
      <configuration><rules><requireUpperBoundDeps/></rules></configuration></execution></executions>
  </plugin></plugins></build>"""


def maven(release, scratch):
    # The BOM, with no version on the modules: everything at the release.
    project = scratch / "maven-bom"
    project.mkdir()
    (project / "pom.xml").write_text(MAVEN_POM.format(
        group=GROUP, management=BOM_IMPORT.format(group=GROUP, bom=bom.ARTIFACT, release=release),
        umbrella_version="", zstd_version="", build=""))
    listing = project / "dependencies.txt"
    run("mvn", "--batch-mode", "--quiet", "dependency:list", f"-DoutputFile={listing}", "-DexcludeTransitive=false", cwd=project)
    found = dict(re.findall(rf"{re.escape(GROUP)}:([^:]+):jar:([^:\s]+)", listing.read_text()))
    stale = {m: v for m, v in found.items() if v != release}
    if "archivekodec-zstd-jvm" not in found or "archivekodec-base-jvm" not in found or stale:
        fail(f"Maven with the BOM resolved {found}; expected every module at {release}")
    print(f"versions: Maven with the BOM resolves {len(found)} modules at {release}")

    # A pinned older module beside a newer one: requireUpperBoundDeps rejects it.
    project = scratch / "maven-mixed"
    project.mkdir()
    (project / "pom.xml").write_text(MAVEN_POM.format(
        group=GROUP, management="", umbrella_version=f"<version>{release}</version>",
        zstd_version=f"<version>{OLD}</version>", build=ENFORCER))
    result = run("mvn", "--batch-mode", "validate", cwd=project, check=False)
    if result.returncode == 0 or "RequireUpperBoundDeps" not in result.stdout + result.stderr:
        print(result.stdout[-4000:])
        fail("requireUpperBoundDeps did not reject archivekodec-zstd 0.0.1 beside a module that needs " + release)
    print(f"versions: Maven's requireUpperBoundDeps rejects archivekodec-zstd {OLD} beside {release}")


def main():
    release = bom.version()
    for tool in ("gradle", "mvn"):
        if not shutil.which(tool):
            fail(f"{tool} is not on PATH")
    if not (REPOSITORY / "archivekodec" / release).is_dir():
        fail(f"{GROUP}:archivekodec:{release} is not in Maven Local; run ./kotlin publish mavenLocal first")
    bom.install(release)
    check_metadata(release)
    add_old_release(release)
    with tempfile.TemporaryDirectory() as directory:
        scratch = Path(directory)
        gradle(release, scratch)
        maven(release, scratch)
    print("versions: all checks passed")


if __name__ == "__main__":
    main()
