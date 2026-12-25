#!/usr/bin/env python3
"""Stage a release candidate on Maven Central without releasing it.

    scripts/stage.py bundle OUT.zip     zip every file of this version in Maven Local (the modules
                                        and the BOM), adding missing signatures and checksums
    scripts/stage.py upload OUT.zip     upload it as a USER_MANAGED deployment, wait until
                                        Central has validated it, and print its id
    scripts/stage.py publish ID         release a validated deployment, and wait for it
    scripts/stage.py drop ID            delete a deployment that will not be released

A validated deployment is not on Maven Central, but a consumer with the same Portal token can
resolve it from DOWNLOAD (integration-tests/install-check/run.py maven --repo ... --token-env).
Nothing in Maven Local is signed but the BOM, so `bundle` signs with the key of scripts/bom.py. The
token is KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_USERNAME and _PASSWORD.
When run in GitHub Actions, `upload` also writes `deployment=<id>` to GITHUB_OUTPUT.
"""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import sys
import time
import urllib.request
import uuid
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import bom  # noqa: E402
import modules  # noqa: E402

PORTAL = bom.PORTAL
DOWNLOAD = f"{PORTAL}/deployments/download/"
CHECKSUMS = ("md5", "sha1", "sha256", "sha512")
# What a module publishes. Maven Local also holds its own bookkeeping files, and the toolchain unpacks a KAR there.
PUBLISHED = (".kar.xz", ".jar", ".aar", ".module", ".pom", ".json")


def token():
    user = os.environ.get("KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_USERNAME")
    password = os.environ.get("KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_PASSWORD")
    if not user or not password:
        sys.exit("KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_USERNAME and _PASSWORD must hold a Central Portal user token")
    return base64.b64encode(f"{user}:{password}".encode()).decode()


def call(url, method="POST", data=b"", headers=None, timeout=120):
    request = urllib.request.Request(url, data=data if method != "DELETE" else None, method=method,
                                     headers={"Authorization": f"Bearer {token()}", **(headers or {})})
    # A stalled connection fails after the timeout instead of holding the job to its own limit.
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return response.read().decode()


def bundle(output, release):
    base = Path.home() / ".m2/repository"
    group = base / bom.GROUP.replace(".", "/")
    required = [group / name / release / f"{name}-{release}.pom" for name in [*bom.artifacts(), bom.ARTIFACT]]
    required += [group / name / release / f"{name}-{release}.kar.xz" for name in modules.published()]
    missing = [path.name for path in required if not path.is_file()]
    if missing:
        sys.exit(f"not in {group}: {', '.join(missing)}; "
                 "run ./kotlin do publishKarToMavenLocal and scripts/bom.py install first")
    files = [path for name in sorted([*bom.artifacts(), bom.ARTIFACT])
             for path in sorted((group / name / release).glob(f"{name}-{release}*"))
             if path.is_file() and path.name.endswith(PUBLISHED)]
    unsigned = [path for path in files if not Path(f"{path}.asc").is_file()]
    if unsigned:
        bom.sign(*unsigned)
    count = 0
    with zipfile.ZipFile(output, "w", zipfile.ZIP_DEFLATED) as archive:
        for file in files:
            name = file.relative_to(base).as_posix()
            archive.write(file, name)
            archive.write(f"{file}.asc", f"{name}.asc")
            for algorithm in CHECKSUMS:
                archive.writestr(f"{name}.{algorithm}", hashlib.new(algorithm, file.read_bytes()).hexdigest())
            count += 2 + len(CHECKSUMS)
    print(f"Wrote {output}: {len(bom.artifacts()) + 1} artifacts, {count} files, {len(unsigned)} signed now")


def wait(deployment, wanted):
    for _ in range(180):
        state = json.loads(call(f"{PORTAL}/status?id={deployment}"))
        current = state.get("deploymentState")
        print(f"Deployment {deployment}: {current}", flush=True)
        if current in wanted:
            return
        if current == "FAILED":
            sys.exit(f"Central rejected deployment {deployment}: {json.dumps(state.get('errors'), indent=2)}")
        time.sleep(20)
    sys.exit(f"deployment {deployment} did not reach {' or '.join(wanted)} within an hour")


def upload(path, release):
    boundary = uuid.uuid4().hex
    body = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"bundle\"; filename=\"bundle.zip\"\r\n"
            f"Content-Type: application/octet-stream\r\n\r\n").encode() + Path(path).read_bytes() + f"\r\n--{boundary}--\r\n".encode()
    deployment = call(f"{PORTAL}/upload?publishingType=USER_MANAGED&name=archivekodec-{release}", data=body,
                      headers={"Content-Type": f"multipart/form-data; boundary={boundary}"}, timeout=900).strip()
    print(f"Uploaded; deployment {deployment}", flush=True)
    # Recorded before the wait, so the drop job deletes a deployment that fails or times out validation.
    if "GITHUB_OUTPUT" in os.environ:
        with open(os.environ["GITHUB_OUTPUT"], "a") as output:
            output.write(f"deployment={deployment}\n")
    wait(deployment, ("VALIDATED",))
    print(deployment)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("bundle").add_argument("output", type=Path)
    commands.add_parser("upload").add_argument("bundle", type=Path)
    commands.add_parser("publish").add_argument("deployment")
    commands.add_parser("drop").add_argument("deployment")
    args = parser.parse_args()
    release = bom.version()
    if args.command == "bundle":
        bundle(args.output, release)
    elif args.command == "upload":
        upload(args.bundle, release)
    elif args.command == "publish":
        call(f"{PORTAL}/deployment/{args.deployment}")
        wait(args.deployment, ("PUBLISHING", "PUBLISHED"))
    else:
        call(f"{PORTAL}/deployment/{args.deployment}", method="DELETE")
        print(f"Dropped deployment {args.deployment}")


if __name__ == "__main__":
    main()
