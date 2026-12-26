#!/usr/bin/env python3
"""Install a release candidate the way a user would, into empty caches, and run a smoke test.

Each consumer starts from nothing: Gradle with its own empty
GRADLE_USER_HOME, Maven with its own empty local repository, npm with its own empty cache. Each
resolves ArchiveKodec only from the repository it is given, and everything else (the Kotlin
standard library, the build plugins, the bundler) from the public registries.

    run.py maven --repo URL [--token-env NAME] [--version V]
        A Gradle and a Maven project, both importing the BOM, one on the umbrella and one on
        the lean modules (archivekodec-flate and archivekodec-zstd), compile and run a Java
        smoke test. A Kotlin Multiplatform project compiles and runs a Kotlin one from the KARs, on
        Node and, on a Linux host, as a linuxX64 program. URL is a Maven repository: the Central
        Portal's staged-deployment download URL, or a file:// copy of Maven Local. With --token-env, the bearer token in that
        environment variable authenticates the requests to URL.
    run.py npm --spec SPEC
        An npm project installs SPEC (`archivekodec@next`, a packed tarball, or the package
        folder, which is packed first: installing a folder would link to it),
        runs the root and two subpaths in Node, and bundles a subpath with esbuild.
    run.py swift --url URL --checksum SHA256 [--product ArchiveKodecKit|ArchiveKodecIo]
        A SwiftPM project with the XCFramework zip of a GitHub pre-release as a binary target
        builds and runs a smoke test. macOS only.

The version defaults to the one in library.module-template.yaml.
"""
import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
GROUP = "io.github.yuroyami"
ESBUILD = "esbuild@0.25.0"
# The oldest Kotlin Gradle plugin that reads a KAR.
KOTLIN = "2.5.0"
# Google's copy of Maven Central. Central answers 429 to the shared addresses of the CI runners at busy times.
MIRROR = "https://maven-central.storage-download.googleapis.com/maven2/"

JAVA_SMOKE = """\
import io.github.yuroyami.archivekodec.codec.zstd.ZstdCodecs;
import io.github.yuroyami.archivekodec.wrapper.Gzip;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public class Smoke {
    public static void main(String[] args) throws Exception {
        byte[] data = "install check ".repeat(200).getBytes(StandardCharsets.UTF_8);
        if (!Arrays.equals(data, Gzip.decompress(Gzip.compress(data)))) throw new AssertionError("gzip");
        if (!Arrays.equals(data, ZstdCodecs.getZSTD().decompress(ZstdCodecs.getZSTD().compress(data)))) throw new AssertionError("zstd");
%(extra)s        System.out.println("install check: %(name)s ok");
    }
}
"""

# What only the umbrella adds: format detection and the archive readers.
UMBRELLA_SMOKE = """\
        byte[] zip = io.github.yuroyami.archivekodec.archive.zip.ZipWriter.write(
            java.util.Collections.singletonList(io.github.yuroyami.archivekodec.archive.EntrySpec.file("a.txt", data)));
        io.github.yuroyami.archivekodec.archive.ArchiveReader reader = io.github.yuroyami.archivekodec.ArchiveKodec.open(zip);
        if (!Arrays.equals(data, reader.read(reader.entries().get(0)))) throw new AssertionError("zip");
        reader.close();
        System.out.println("ArchiveKodec " + io.github.yuroyami.archivekodec.ArchiveKodec.getVERSION());
"""

LEAN = ("archivekodec-flate", "archivekodec-zstd")


def fail(message):
    raise RuntimeError(message)


def run(*args, cwd, env=None):
    print("Running " + " ".join(str(a) for a in args[:3]) + " ...", flush=True)
    result = subprocess.run([str(a) for a in args], cwd=cwd, env=env, text=True, capture_output=True)
    if result.returncode != 0:
        fail(f"{' '.join(str(a) for a in args)} failed:\n{result.stdout[-4000:]}\n{result.stderr[-4000:]}")
    return result.stdout


def unlink_links(folder):
    """Remove every symbolic link below [folder] without following it (CONTRIBUTING.md,
    "Symbolic links in tests"): npm puts links in node_modules/.bin, and the folder is deleted next."""
    for directory, folders, files in os.walk(folder, followlinks=False):
        for name in folders + files:
            path = Path(directory, name)
            if path.is_symlink():
                path.unlink()


def version():
    text = (ROOT / "library.module-template.yaml").read_text()
    return re.search(r"(?m)^\s+version:\s*([^\s#]+)", text.split("publishing:", 1)[1]).group(1)


def smoke_source(project, name, umbrella):
    source = project / "src/main/java/Smoke.java"
    source.parent.mkdir(parents=True)
    source.write_text(JAVA_SMOKE % {"name": name, "extra": UMBRELLA_SMOKE if umbrella else ""})


def repositories(repo, token):
    """The Gradle block that takes ArchiveKodec from [repo] alone and everything else from Maven Central's mirror, or Central."""
    credentials = ""
    if token:
        credentials = """
        credentials(HttpHeaderCredentials::class) { name = "Authorization"; value = "Bearer " + System.getenv("INSTALL_CHECK_TOKEN") }
        authentication { create<HttpHeaderAuthentication>("header") }"""
    return f"""repositories {{
    maven {{
        url = uri("{repo}"){credentials}
        content {{ includeGroup("{GROUP}") }}
    }}
    maven {{ url = uri("{MIRROR}"); content {{ excludeGroup("{GROUP}") }} }}
    mavenCentral {{ content {{ excludeGroup("{GROUP}") }} }}
}}"""


def gradle_consumer(scratch, repo, token, release, umbrella):
    name = "gradle-" + ("umbrella" if umbrella else "lean")
    project = scratch / name
    smoke_source(project, name, umbrella)
    modules = ["archivekodec"] if umbrella else list(LEAN)
    (project / "settings.gradle.kts").write_text(f'rootProject.name = "{name}"\n')
    (project / "build.gradle.kts").write_text(f"""plugins {{ application }}
{repositories(repo, token)}
dependencies {{
    implementation(platform("{GROUP}:archivekodec-bom:{release}"))
{"".join(f'    implementation("{GROUP}:{m}")' + chr(10) for m in modules)}}}
application {{ mainClass = "Smoke" }}
""")
    env = dict(os.environ, GRADLE_USER_HOME=str(scratch / "gradle-home"))
    if token:
        env["INSTALL_CHECK_TOKEN"] = token
    output = run("gradle", "--no-daemon", "--quiet", "run", cwd=project, env=env)
    if f"install check: {name} ok" not in output:
        fail(f"{name} did not finish its smoke test:\n{output}")
    print(output.strip(), flush=True)


KOTLIN_SMOKE = """\
import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.Codecs

fun main() {
    val data = "install check ".repeat(200).encodeToByteArray()
    check(ArchiveKodec.decompress(Codecs.GZIP.compress(data)).contentEquals(data)) { "gzip" }
    check(ArchiveKodec.decompress(Codecs.ZSTD.compress(data)).contentEquals(data)) { "zstd" }
    println("install check: multiplatform ok, ArchiveKodec ${ArchiveKodec.VERSION}")
}
"""


def multiplatform_consumer(scratch, repo, token, release):
    """JS and native, which come from the KAR alone: the other consumers run on the JVM artifacts."""
    project = scratch / "gradle-multiplatform"
    (project / "src/commonMain/kotlin").mkdir(parents=True)
    (project / "src/commonMain/kotlin/Smoke.kt").write_text(KOTLIN_SMOKE)
    native = sys.platform.startswith("linux")
    (project / "settings.gradle.kts").write_text(f"""pluginManagement {{ repositories {{ maven {{ url = uri("{MIRROR}") }}; gradlePluginPortal() }} }}
rootProject.name = "multiplatform"
""")
    (project / "build.gradle.kts").write_text(f"""plugins {{ kotlin("multiplatform") version "{KOTLIN}" }}
{repositories(repo, token)}
kotlin {{
    js {{ nodejs(); binaries.executable() }}
    {"linuxX64 { binaries.executable() }" if native else ""}
    sourceSets.commonMain.dependencies {{ implementation("{GROUP}:archivekodec:{release}") }}
}}
""")
    tasks = ["jsNodeProductionRun"] + (["runReleaseExecutableLinuxX64"] if native else [])
    env = dict(os.environ, GRADLE_USER_HOME=str(scratch / "gradle-home"))
    if token:
        env["INSTALL_CHECK_TOKEN"] = token
    output = run("gradle", "--no-daemon", "--quiet", *tasks, cwd=project, env=env)
    if output.count("install check: multiplatform ok") != len(tasks):
        fail(f"the multiplatform consumer did not finish its smoke test:\n{output}")
    print(output.strip(), flush=True)


def maven_consumer(scratch, repo, token, release, umbrella):
    name = "maven-" + ("umbrella" if umbrella else "lean")
    project = scratch / name
    smoke_source(project, name, umbrella)
    modules = ["archivekodec"] if umbrella else list(LEAN)
    dependencies = "".join(
        f"    <dependency><groupId>{GROUP}</groupId><artifactId>{m}-jvm</artifactId></dependency>\n" for m in modules)
    (project / "pom.xml").write_text(f"""<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>check</groupId><artifactId>{name}</artifactId><version>1</version>
  <properties><maven.compiler.release>11</maven.compiler.release></properties>
  <repositories><repository><id>candidate</id><url>{repo}</url></repository></repositories>
  <dependencyManagement><dependencies>
    <dependency><groupId>{GROUP}</groupId><artifactId>archivekodec-bom</artifactId><version>{release}</version>
      <type>pom</type><scope>import</scope></dependency>
  </dependencies></dependencyManagement>
  <dependencies>
{dependencies}  </dependencies>
</project>
""")
    settings = scratch / f"{name}-settings.xml"
    server = ""
    if token:
        server = """<servers><server><id>candidate</id><configuration><httpHeaders><property>
      <name>Authorization</name><value>Bearer ${env.INSTALL_CHECK_TOKEN}</value>
    </property></httpHeaders></configuration></server></servers>"""
    mirror = f"<mirrors><mirror><id>mirror</id><mirrorOf>central</mirrorOf><url>{MIRROR}</url></mirror></mirrors>"
    settings.write_text(f'<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">{server}{mirror}</settings>\n')
    env = dict(os.environ)
    if token:
        env["INSTALL_CHECK_TOKEN"] = token
    common = ("-B", "-q", "-s", settings, f"-Dmaven.repo.local={scratch / 'maven-repository'}")
    run("mvn", *common, "compile", "dependency:build-classpath", f"-Dmdep.outputFile={project / 'classpath.txt'}",
        cwd=project, env=env)
    classpath = os.pathsep.join([str(project / "target/classes"), (project / "classpath.txt").read_text().strip()])
    output = run("java", "-cp", classpath, "Smoke", cwd=project)
    if f"install check: {name} ok" not in output:
        fail(f"{name} did not finish its smoke test:\n{output}")
    print(output.strip(), flush=True)


def maven(args):
    for tool in ("gradle", "mvn", "java"):
        if not shutil.which(tool):
            fail(f"{tool} is not on PATH")
    token = os.environ.get(args.token_env) if args.token_env else None
    if args.token_env and not token:
        fail(f"{args.token_env} is empty")
    release = args.version or version()
    with tempfile.TemporaryDirectory() as scratch:
        for umbrella in (True, False):
            gradle_consumer(Path(scratch), args.repo, token, release, umbrella)
            maven_consumer(Path(scratch), args.repo, token, release, umbrella)
        multiplatform_consumer(Path(scratch), args.repo, token, release)
    print("install check, Gradle and Maven: ok")


NODE_SMOKE = """\
import { gzip, gunzip, open, zip, ZipMember } from "archivekodec";
import { compress, decompress } from "archivekodec/zstd";
import * as tar from "archivekodec/tar";

const data = new Uint8Array(5000).fill(5);
if (gunzip(gzip(data)).length !== 5000) throw new Error("gzip");
if (decompress(compress(data)).length !== 5000) throw new Error("zstd");
const archive = open(zip([new ZipMember("a.bin", data)]));
if (archive.read("a.bin").length !== 5000) throw new Error("zip");
if (tar.open(tar.write([new tar.ZipMember("t", data)])).read("t").length !== 5000) throw new Error("tar");
try {
  gunzip(gzip(data), 10);
  throw new Error("no limit");
} catch (error) {
  if (error.kind !== "limit") throw error;
}
console.log("install check: npm ok");
"""


def npm(args):
    node = shutil.which("node")
    npm_command = shutil.which("npm")
    if not node or not npm_command:
        fail("node and npm must be on PATH")
    with tempfile.TemporaryDirectory() as scratch:
        try:
            project = Path(scratch) / "consumer"
            project.mkdir()
            (project / "package.json").write_text('{"name": "install-check", "version": "1.0.0", "private": true, "type": "module"}\n')
            cache = Path(scratch) / "npm-cache"
            spec = args.spec
            if Path(spec).is_dir():
                packed = run(npm_command, "pack", "--cache", cache, "--pack-destination", scratch, Path(spec).resolve(), cwd=scratch)
                spec = str(Path(scratch) / packed.strip().splitlines()[-1])
            elif Path(spec).is_file():
                spec = str(Path(spec).resolve())
            run(npm_command, "install", "--no-audit", "--no-fund", "--cache", cache, spec, ESBUILD, cwd=project)
            (project / "smoke.mjs").write_text(NODE_SMOKE)
            print(run(node, "smoke.mjs", cwd=project).strip(), flush=True)
            (project / "bundled.mjs").write_text(
                'import { compress, decompress } from "archivekodec/zlib";\n'
                'if (decompress(compress(new Uint8Array(100), 9)).length !== 100) throw new Error("zlib");\n'
                'console.log("install check: bundle ok");\n')
            run(project / "node_modules/.bin/esbuild", "bundled.mjs", "--bundle", "--format=esm", "--platform=node",
                "--outfile=out.mjs", "--log-level=warning", cwd=project)
            print(run(node, "out.mjs", cwd=project).strip(), flush=True)
        finally:
            unlink_links(scratch)
    print("install check, npm: ok")


SWIFT_SMOKE = """\
import {product}
import Foundation

let kodec = ArchiveKodec.shared
let data = Data(repeating: 7, count: 5000)
let packed = try kodec.compress(codec: Codecs.shared.GZIP, data: data)
guard try kodec.decompress(codec: Codecs.shared.GZIP, data: packed) == data else { fatalError("gzip") }
print("install check: swift ok, {product}, ArchiveKodec \\(ArchiveKodec.shared.VERSION)")
"""


def swift(args):
    if sys.platform != "darwin":
        fail("the Swift install check runs on macOS only")
    with tempfile.TemporaryDirectory() as scratch:
        project = Path(scratch) / "SwiftCheck"
        (project / "Sources/SwiftCheck").mkdir(parents=True)
        (project / "Sources/SwiftCheck/main.swift").write_text(SWIFT_SMOKE.replace("{product}", args.product))
        (project / "Package.swift").write_text(f"""// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "SwiftCheck",
    platforms: [.macOS(.v12)],
    targets: [
        .binaryTarget(name: "{args.product}", url: "{args.url}", checksum: "{args.checksum}"),
        // SwiftPM's Swift Build engine gives an executable no rpath to the frameworks beside it.
        .executableTarget(name: "SwiftCheck", dependencies: ["{args.product}"], linkerSettings: [
            .unsafeFlags(["-Xlinker", "-rpath", "-Xlinker", "@executable_path"]),
        ]),
    ]
)
""")
        env = dict(os.environ, SWIFTPM_CACHE_DIR=str(Path(scratch) / "swiftpm-cache"))
        run("swift", "build", "--cache-path", Path(scratch) / "swiftpm-cache", cwd=project, env=env)
        print(run("swift", "run", "--skip-build", "SwiftCheck", cwd=project, env=env).strip(), flush=True)
    print("install check, Swift: ok")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    maven_parser = commands.add_parser("maven")
    maven_parser.add_argument("--repo", required=True)
    maven_parser.add_argument("--token-env")
    maven_parser.add_argument("--version")
    commands.add_parser("npm").add_argument("--spec", required=True)
    swift_parser = commands.add_parser("swift")
    swift_parser.add_argument("--url", required=True)
    swift_parser.add_argument("--checksum", required=True)
    swift_parser.add_argument("--product", default="ArchiveKodecKit", choices=("ArchiveKodecKit", "ArchiveKodecIo"))
    args = parser.parse_args()
    {"maven": maven, "npm": npm, "swift": swift}[args.command](args)


if __name__ == "__main__":
    try:
        main()
    except (subprocess.CalledProcessError, RuntimeError, OSError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
