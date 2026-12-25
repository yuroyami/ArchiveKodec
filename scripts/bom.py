#!/usr/bin/env python3
"""The ArchiveKodec BOM, io.github.yuroyami:archivekodec-bom.

The Kotlin Toolchain has no POM-only module, so this script writes the BOM, a POM whose
dependencyManagement pins every published module, and each module's platform artifacts, to the
release version. It reads the modules from modules.toml and the version and POM details from
library.module-template.yaml.

    scripts/bom.py write DIR        write archivekodec-bom-<version>.pom into DIR
    scripts/bom.py install          sign it and install it in ~/.m2, beside `kotlin publish mavenLocal`
    scripts/bom.py central          sign it and upload it to Maven Central through the Portal API

Signing uses KOTLIN_TOOLCHAIN_SIGNING_KEY and KOTLIN_TOOLCHAIN_SIGNING_KEY_PASSPHRASE, the
variables the toolchain signs with; the upload uses KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_USERNAME and
KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_PASSWORD, a Central Portal user token. Standard library only.
"""

import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
import hashlib
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.request
import uuid
import zipfile
from pathlib import Path
from xml.sax.saxutils import escape

sys.path.insert(0, str(Path(__file__).resolve().parent))
import modules  # noqa: E402

ROOT = modules.ROOT
GROUP = modules.GROUP
ARTIFACT = "archivekodec-bom"
TEMPLATE = ROOT / "library.module-template.yaml"
PORTAL = "https://central.sonatype.com/api/v1/publisher"

# The artifact suffix the toolchain publishes each platform under, as `kotlin publish` names them.
SUFFIX = {"wasmJs": "wasm-js", "wasmWasi": "wasm-wasi"}


def version():
    text = TEMPLATE.read_text()
    match = re.search(r"^  publishing:\n(?:    .*\n|\s*\n)*?    version: (\S+)", text, re.M)
    if not match:
        sys.exit(f"no settings.publishing.version in {TEMPLATE}")
    return match.group(1)


def pom_details():
    """The url, licenses, developers and scm of the template's `pom:` block, as POM XML."""
    text = TEMPLATE.read_text()
    block = re.search(r"^    pom:\n((?:      .*\n)+)", text, re.M).group(1)

    def value(key, within=block):
        match = re.search(rf"^\s*-?\s*{key}: (\S+)$", within, re.M)
        return match.group(1) if match else None

    def items(name):
        section = re.search(rf"^      {name}:\n((?:        .*\n)+)", block, re.M).group(1)
        return [chunk for chunk in re.split(r"^        - ", section, flags=re.M) if chunk.strip()]

    licenses = "".join(
        f"    <license>\n      <name>{escape(re.search(r'name: (.+)', item).group(1).strip())}</name>\n"
        f"      <url>{escape(value('url', item))}</url>\n    </license>\n" for item in items("licenses"))
    developers = "".join(
        f"    <developer>\n      <id>{escape(value('id', item))}</id>\n      <name>{escape(value('name', item))}</name>\n"
        f"      <url>{escape(value('url', item))}</url>\n    </developer>\n" for item in items("developers"))
    scm = re.search(r"^      scm:\n((?:        .*\n)+)", block, re.M).group(1)
    return {
        "url": value("url", block.split("licenses:")[0]),
        "licenses": licenses,
        "developers": developers,
        "scm": (f"    <url>{escape(value('url', scm))}</url>\n"
                f"    <connection>{escape(value('connection', scm))}</connection>\n"
                f"    <developerConnection>{escape(value('developerConnection', scm))}</developerConnection>\n"),
    }


def platforms(module):
    """The platforms in [module]'s `product.platforms` list."""
    text = (ROOT / module / "module.yaml").read_text()
    block = re.search(r"^  platforms:\n((?:    - .*\n)+)", text, re.M)
    if not block:
        sys.exit(f"{module}/module.yaml has no product.platforms list")
    return re.findall(r"^    - (\S+)", block.group(1), re.M)


def artifacts():
    """Every artifact the release publishes: each module's root artifact and its platform artifacts."""
    out = []
    for module in modules.published():
        out.append(module)
        out += [f"{module}-{SUFFIX.get(p, p.lower())}" for p in platforms(module)]
    return out


def pom(release):
    details = pom_details()
    managed = "".join(
        f"      <dependency>\n        <groupId>{GROUP}</groupId>\n        <artifactId>{artifact}</artifactId>\n"
        f"        <version>{release}</version>\n      </dependency>\n" for artifact in artifacts())
    return f"""<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>
  <groupId>{GROUP}</groupId>
  <artifactId>{ARTIFACT}</artifactId>
  <version>{release}</version>
  <packaging>pom</packaging>
  <name>ArchiveKodec BOM</name>
  <description>Pins every ArchiveKodec module, and each of its platform artifacts, to version {release}. Import it to keep the modules at one version.</description>
  <url>{escape(details["url"])}</url>
  <licenses>
{details["licenses"]}  </licenses>
  <developers>
{details["developers"]}  </developers>
  <scm>
{details["scm"]}  </scm>
  <dependencyManagement>
    <dependencies>
{managed}    </dependencies>
  </dependencyManagement>
</project>
"""


def write(directory, release):
    directory.mkdir(parents=True, exist_ok=True)
    path = directory / f"{ARTIFACT}-{release}.pom"
    path.write_text(pom(release))
    return path


def sign(*paths):
    """Write an .asc file beside each of [paths] with the toolchain's signing key, in throwaway GnuPG homes."""
    key = os.environ.get("KOTLIN_TOOLCHAIN_SIGNING_KEY")
    if not key:
        sys.exit("KOTLIN_TOOLCHAIN_SIGNING_KEY is not set; every artifact of a release is signed")
    # One gpg-agent signs one file at a time, so each worker has a home, and with it an agent, of its own.
    workers = min(4, len(paths))
    with ThreadPoolExecutor(max_workers=max(1, workers)) as pool:
        for done in [pool.submit(sign_in_own_home, key, paths[worker::workers]) for worker in range(workers)]:
            done.result()


def sign_in_own_home(key, paths):
    passphrase = os.environ.get("KOTLIN_TOOLCHAIN_SIGNING_KEY_PASSPHRASE", "")
    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as home:
        os.chmod(home, 0o700)
        env = dict(os.environ, GNUPGHOME=home)
        try:
            subprocess.run(["gpg", "--batch", "--quiet", "--import"], input=key.encode(), env=env, check=True)
            for path in paths:
                subprocess.run(["gpg", "--batch", "--quiet", "--yes", "--pinentry-mode", "loopback", "--passphrase-fd", "0",
                                "--armor", "--detach-sign", "--output", f"{path}.asc", str(path)],
                               input=passphrase.encode(), env=env, check=True)
        finally:
            subprocess.run(["gpgconf", "--kill", "gpg-agent"], env=env, check=False)


def checksums(path):
    for algorithm in ("md5", "sha1", "sha256", "sha512"):
        Path(f"{path}.{algorithm}").write_text(hashlib.new(algorithm, path.read_bytes()).hexdigest())


def layout(release):
    return Path(*GROUP.split(".")) / ARTIFACT / release


def install(release):
    directory = Path.home() / ".m2/repository" / layout(release)
    path = write(directory, release)
    sign(path)
    checksums(path)
    print(f"Installed {GROUP}:{ARTIFACT}:{release} in {directory}")


def central(release, dry_run):
    if release.endswith("-SNAPSHOT"):
        sys.exit(f"{release} is a snapshot version; Maven Central takes releases only")
    with tempfile.TemporaryDirectory() as scratch:
        base = Path(scratch)
        path = write(base / layout(release), release)
        sign(path)
        checksums(path)
        bundle = io.BytesIO()
        with zipfile.ZipFile(bundle, "w") as archive:
            for file in sorted((base / layout(release)).iterdir()):
                archive.write(file, str(file.relative_to(base)))
        names = sorted(p.name for p in (base / layout(release)).iterdir())
        print(f"Bundle for {GROUP}:{ARTIFACT}:{release}: {', '.join(names)}")
        if dry_run:
            print("Dry run: nothing uploaded")
            return
        user = os.environ.get("KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_USERNAME")
        password = os.environ.get("KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_PASSWORD")
        if not user or not password:
            sys.exit("KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_USERNAME and _PASSWORD must hold a Central Portal user token")
        token = base64.b64encode(f"{user}:{password}".encode()).decode()
        boundary = uuid.uuid4().hex
        body = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"bundle\"; filename=\"bundle.zip\"\r\n"
                f"Content-Type: application/octet-stream\r\n\r\n").encode() + bundle.getvalue() + f"\r\n--{boundary}--\r\n".encode()
        request = urllib.request.Request(
            f"{PORTAL}/upload?publishingType=AUTOMATIC&name={ARTIFACT}-{release}", data=body, method="POST",
            headers={"Authorization": f"Bearer {token}", "Content-Type": f"multipart/form-data; boundary={boundary}"})
        with urllib.request.urlopen(request) as response:
            deployment = response.read().decode().strip()
        print(f"Uploaded; deployment {deployment}")
        # Wait until Central has validated the bundle: a rejected BOM fails the release.
        for _ in range(120):
            status = urllib.request.Request(f"{PORTAL}/status?id={deployment}", data=b"", method="POST",
                                            headers={"Authorization": f"Bearer {token}"})
            with urllib.request.urlopen(status) as response:
                state = json.load(response)
            print(f"Deployment state: {state.get('deploymentState')}", flush=True)
            if state.get("deploymentState") in ("PUBLISHING", "PUBLISHED"):
                return
            if state.get("deploymentState") == "FAILED":
                sys.exit(f"Central rejected the BOM: {json.dumps(state.get('errors'), indent=2)}")
            time.sleep(30)
        sys.exit("Central did not validate the BOM within an hour")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("write").add_argument("directory", type=Path)
    commands.add_parser("install")
    commands.add_parser("central").add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    release = version()
    if args.command == "write":
        print(write(args.directory, release))
    elif args.command == "install":
        install(release)
    else:
        central(release, args.dry_run)


if __name__ == "__main__":
    main()
