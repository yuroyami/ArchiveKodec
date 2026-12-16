#!/usr/bin/env python3
"""Download the conformance sets of conformance/sets.json into conformance/build and unpack their test files.

Each archive is checked against its SHA-256 before anything is read from it, and only regular files
under the listed member prefixes with the listed suffixes are written, flattened to one directory per
set. uuencoded (.uu) and base64 (.base64) files are decoded, so every file on disk is the test input.
Run it again any time; a cached archive with the right SHA-256 is not downloaded again.
"""
import base64
import binascii
import hashlib
import json
from pathlib import Path
import sys
import tarfile
import urllib.request

HERE = Path(__file__).resolve().parent
BUILD = HERE / "build"


def uudecode(text):
    """Decode a uuencoded file (the uu module left the standard library in Python 3.13)."""
    lines = text.splitlines()
    start = next((index for index, line in enumerate(lines) if line.startswith("begin ")), None)
    if start is None:
        return None  # begin-base64 files test libarchive's own uudecode filter, not an archive reader.
    output = bytearray()
    for line in lines[start + 1:]:
        if line.strip() == "end":
            break
        if not line:
            continue
        try:
            output += binascii.a2b_uu(line)
        except binascii.Error:
            # Some encoders pad lines with extra characters; decode the declared length only.
            count = (((ord(line[0]) - 32) & 63) * 4 + 5) // 3
            output += binascii.a2b_uu(line[:count])
    return bytes(output)


def download(entry):
    path = BUILD / "downloads" / entry["url"].rsplit("/", 1)[1]
    if path.exists() and hashlib.sha256(path.read_bytes()).hexdigest() == entry["sha256"]:
        return path
    path.parent.mkdir(parents=True, exist_ok=True)
    print(f"Downloading {entry['url']}", flush=True)
    with urllib.request.urlopen(entry["url"], timeout=300) as response:
        data = response.read()
    if hashlib.sha256(data).hexdigest() != entry["sha256"]:
        raise ValueError(f"{entry['url']} does not match its SHA-256 in conformance/sets.json")
    path.write_bytes(data)
    return path


def unpack(entry, archive):
    target = BUILD / entry["name"]
    target.mkdir(parents=True, exist_ok=True)
    count = 0
    with tarfile.open(archive) as bundle:
        for member in bundle.getmembers():
            if not member.isfile() or not any(member.name.startswith(prefix) for prefix in entry["members"]):
                continue
            name = member.name.rsplit("/", 1)[1]
            if not any(name.endswith(suffix) for suffix in entry["suffixes"]):
                continue
            data = bundle.extractfile(member).read()
            # A set may hold one name in two directories (zstd's golden and error files do not, but stay safe).
            folder = member.name.rstrip("/").rsplit("/", 2)[-2]
            if name.endswith(".uu"):
                data, name = uudecode(data.decode("latin-1")), name[:-3]
                if data is None:
                    continue
            elif name.endswith(".base64"):
                data, name = base64.b64decode(data), name[:-7]
            (target / folder).mkdir(exist_ok=True)
            (target / folder / name).write_bytes(data)
            count += 1
    return count


def main():
    sets = json.loads((HERE / "sets.json").read_text())["sets"]
    wanted = set(sys.argv[1:])
    for entry in sets:
        if wanted and entry["name"] not in wanted:
            continue
        print(f"{entry['name']}: {unpack(entry, download(entry))} files", flush=True)


if __name__ == "__main__":
    main()
