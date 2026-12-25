#!/usr/bin/env python3
"""Gather the files of a release for the build provenance attestation, in equal folders.

    scripts/attest_parts.py --parts 5 [FILE...]

One attestation takes at most 1024 files, and a release has more. This copies every jar, AAR, klib,
module file and POM of this version in Maven Local, and each FILE, into build/attest/1,
build/attest/2 and so on. The workflow attests each folder in a step of its own. The script fails
when a folder would pass the limit: raise --parts, and add an attest step.
"""
import argparse
from pathlib import Path
import shutil
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import bom  # noqa: E402

LIMIT = 1024
SUFFIXES = (".jar", ".aar", ".klib", ".module", ".pom")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--parts", type=int, required=True, help="how many folders the workflow attests")
    parser.add_argument("files", nargs="*", type=Path, help="more files to attest")
    args = parser.parse_args()
    group = Path.home() / ".m2/repository" / bom.GROUP.replace(".", "/")
    files = sorted(p for p in group.glob(f"*/{bom.version()}/*") if p.name.endswith(SUFFIXES)) + args.files
    names = {file.name for file in files}
    if len(names) != len(files):
        sys.exit("two files to attest have the same name")
    if not args.parts <= len(files) <= args.parts * LIMIT:
        sys.exit(f"{len(files)} files do not fit in {args.parts} parts of 1 to {LIMIT}; "
                 "change the attest steps of the workflow and --parts")
    parts = [files[number::args.parts] for number in range(args.parts)]
    output = bom.ROOT / "build/attest"
    shutil.rmtree(output, ignore_errors=True)
    for number, part in enumerate(parts, 1):
        folder = output / str(number)
        folder.mkdir(parents=True)
        for file in part:
            shutil.copy2(file, folder)
        print(f"build/attest/{number}: {len(part)} files")


if __name__ == "__main__":
    main()
