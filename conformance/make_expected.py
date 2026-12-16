#!/usr/bin/env python3
"""Record what the reference tools make of every conformance file, in conformance/expected.json.

Streams (.xz, .lzma, .lz, .zst, .compressed) are decoded by xz, lzip, the zstandard Python module
(zstd's error folder fails by definition) and brotli; the outcome
is the SHA-256 and size of the output, or "error" when the tool fails. Archives are extracted by
bsdtar (libarchive) into an empty directory; the outcome is the SHA-256 of every regular file by
its path, or "error". Run conformance/fetch.py first. The reference tools' versions are recorded,
since a new version may change an outcome.
"""
import hashlib
import json
import os
from pathlib import Path
import resource
import signal
import subprocess
import tempfile

# A reference tool that runs this long, or writes a file this large, marks the input "skip": the test
# does not judge files the reference itself cannot settle.
TIMEOUT_SECONDS = 30
MAX_OUTPUT_BYTES = 256 * 1024 * 1024


def limit_output():
    resource.setrlimit(resource.RLIMIT_FSIZE, (MAX_OUTPUT_BYTES, MAX_OUTPUT_BYTES))


def run(command, **options):
    """Run a reference tool; None when it timed out or hit the output limit."""
    try:
        result = subprocess.run(command, preexec_fn=limit_output, timeout=TIMEOUT_SECONDS, **options)
    except subprocess.TimeoutExpired:
        return None
    return None if result.returncode == -signal.SIGXFSZ else result

HERE = Path(__file__).resolve().parent
BUILD = HERE / "build"
STREAMS = {".xz": ("xz", ["xz", "-dc"]), ".lzma": ("lzma", ["xz", "--format=lzma", "-dc"]),
           ".lz": ("lzip", ["lzip", "-dc"]), ".zst": ("zstd", ["zstd", "-dc"]),
           ".compressed": ("brotli", ["brotli", "-dc"])}
TOOLS = {"xz": ["xz", "--version"], "lzip": ["lzip", "--version"],
         "brotli": ["brotli", "--version"], "bsdtar": ["bsdtar", "--version"]}


def digest(data):
    return hashlib.sha256(data).hexdigest()


def zstd_stream(path):
    """zstd's own folders say which files must fail. The others decode with the zstandard module, whose libzstd
    is newer than the packaged tool, which predates some of these files."""
    if path.parent.name == "golden-decompression-errors":
        return {"outcome": "error"}
    import zstandard
    try:
        with zstandard.ZstdDecompressor().stream_reader(path.read_bytes(), read_across_frames=True) as reader:
            data = reader.read()
    except zstandard.ZstdError:
        return {"outcome": "error"}
    return {"outcome": "ok", "size": len(data), "sha256": digest(data)}


def stream(path, command):
    result = run(command + [str(path)], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    if result is None or len(result.stdout) > MAX_OUTPUT_BYTES:
        return {"outcome": "skip"}
    if result.returncode != 0:
        return {"outcome": "error"}
    return {"outcome": "ok", "size": len(result.stdout), "sha256": digest(result.stdout)}


def archive(path):
    with tempfile.TemporaryDirectory() as scratch:
        # No -P: bsdtar then refuses absolute paths and "..", so nothing is written outside scratch.
        result = run(["bsdtar", "-xf", str(path), "-C", scratch, "--no-same-owner", "--no-same-permissions"],
                     stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if result is None:
            return {"outcome": "skip"}
        if result.returncode != 0:
            return {"outcome": "error"}
        files = {}
        for folder, _, names in os.walk(scratch):
            for name in names:
                full = Path(folder) / name
                if full.is_symlink() or not full.is_file():
                    continue
                # Names that are not UTF-8 keep their bytes as \\xNN escapes; ArchiveKodec decodes them its own way,
                # so such a file reads as "differs" and its reason is recorded.
                name = os.fsencode(full.relative_to(scratch).as_posix()).decode("utf-8", "backslashreplace")
                files[name] = digest(full.read_bytes())
        return {"outcome": "ok", "files": dict(sorted(files.items()))}


def main():
    entries = {}
    for path in sorted(BUILD.glob("*/*/*")):
        if path.parent.parent.name == "downloads" or not path.is_file():
            continue
        key = path.relative_to(BUILD).as_posix()
        suffix = next((s for s in STREAMS if path.name.endswith(s)), None)
        if suffix:
            codec, command = STREAMS[suffix]
            outcome = zstd_stream(path) if codec == "zstd" else stream(path, command)
            entries[key] = {"kind": "stream", "codec": codec, **outcome}
        else:
            entries[key] = {"kind": "archive", **archive(path)}
    tools = {name: subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
             .stdout.strip().splitlines()[0] for name, command in TOOLS.items() if name != "zstd"}
    import zstandard
    tools["zstd"] = f"python zstandard {zstandard.__version__}, libzstd {'.'.join(map(str, zstandard.ZSTD_VERSION))}"
    (HERE / "expected.json").write_text(json.dumps({"version": 1, "tools": tools, "files": entries}, indent=1) + "\n")
    # The same outcomes as tab-separated lines, for the JVM test, which has no JSON parser.
    lines = []
    for key, entry in entries.items():
        if entry["kind"] == "stream":
            lines.append("\t".join([key, "stream", entry["codec"], entry["outcome"],
                                    str(entry.get("size", "-")), entry.get("sha256", "-")]))
        else:
            lines.append("\t".join([key, "archive", "-", entry["outcome"], "-", "-"]))
            for name, sha in entry.get("files", {}).items():
                lines.append("\t".join([key, "file", name, sha]))
    (HERE / "expected.tsv").write_text("\n".join(lines) + "\n")
    outcomes = {}
    for entry in entries.values():
        outcomes[(entry["kind"], entry["outcome"])] = outcomes.get((entry["kind"], entry["outcome"]), 0) + 1
    print(f"{len(entries)} files: {outcomes}")


if __name__ == "__main__":
    main()
