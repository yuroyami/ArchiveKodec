#!/usr/bin/env python3
"""Regenerate the reference-tool decoder inputs and their manifest.

The benchmark corpora are rebuilt here with the harness's own generator, then compressed by the
reference command-line tools, so the decoders are timed on streams they did not write. Run it
only when a corpus or a tool changes; the outputs and manifest.json are committed.
"""
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
import zlib

HERE = Path(__file__).resolve().parent
SIZE = 65536
CORPORA = ("text", "runs")
WORDS = ("the archive contains files with names and data every entry has a size "
         "read write stream buffer checksum block compressed bytes kotlin portable format").split(" ")

# codec id -> (command reading stdin and writing stdout, version command); None means Python's zlib.
TOOLS = {
    "gzip": (["gzip", "-6", "-n", "-c"], ["gzip", "--version"]),
    "bzip2": (["bzip2", "-9", "-c"], ["bzip2", "--help"]),
    "xz": (["xz", "-6", "-c"], ["xz", "--version"]),
    "lzma": (["xz", "--format=lzma", "-6", "-c"], ["xz", "--version"]),
    "lzip": (["lzip", "-6", "-c"], ["lzip", "--version"]),
    "zstd": (["zstd", "-3", "-q", "-c", "--no-progress"], ["zstd", "--version"]),
    "brotli": (["brotli", "-q", "11", "-c"], ["brotli", "--version"]),
    "lz4": (["lz4", "-1", "-c", "-q"], ["lz4", "--version"]),
    "lzop": (["lzop", "-3", "-c"], ["lzop", "--version"]),
    "compress": (["compress", "-c"], ["compress", "-V"]),
    "lzfse": (["lzfse", "-encode"], ["dpkg-query", "-W", "-f", "lzfse ${Version}", "lzfse"]),
    "deflate": (None, None),
    "zlib": (None, None),
}
# Codecs with no reference tool that writes their bare stream. Their decoders are timed on the core's output only.
NO_TOOL = {
    "deflate64": "no tool writes a bare Deflate64 stream",
    "lzma2": "no tool writes bare LZMA2 chunks",
    "ppmd": "7-Zip writes PPMd only inside a 7z container",
    "snappy": "no packaged command-line Snappy tool",
    "snappy-framed": "no packaged command-line Snappy tool",
    "lzw": "no tool writes a bare TIFF/PDF LZW stream",
    "packbits": "no tool writes a bare PackBits stream",
    "palmdoc": "no packaged PalmDoc compressor",
    "lzx": "no tool writes a bare LZX stream; CAB and WIM writers frame it",
    "xpress-huffman": "no tool writes a bare XPRESS Huffman stream; wimlib frames it in WIM chunks",
    "lznt1": "no tool writes a bare LZNT1 stream; it lives in NTFS compressed files",
    "lzo1x": "no tool writes bare LZO1X blocks; lzop's container is the lzop codec's reference",
    "lzvn": "the lzfse tool writes LZVN only inside an LZFSE stream",
}
WIM_SIZE = 1 << 20


def corpus(kind, size):
    """The harness's xorshift corpora, byte for byte."""
    state = 42

    def random():
        nonlocal state
        state ^= (state << 13) & 0xFFFFFFFF
        state ^= state >> 17
        state ^= (state << 5) & 0xFFFFFFFF
        return state & 0x7FFFFFFF

    if kind == "runs":
        return bytes([65]) * size
    if kind != "text":
        return bytes(random() & 0xFF for _ in range(size))
    out = bytearray()
    while len(out) < size:
        word = WORDS[random() % len(WORDS)]
        for char in word:
            if len(out) < size:
                out.append(ord(char))
        if len(out) < size:
            out.append(10 if random() % 12 == 0 else 32)
    return bytes(out)


def compress(codec, data):
    command = TOOLS[codec][0]
    if codec == "deflate":
        engine = zlib.compressobj(6, zlib.DEFLATED, -15)
        return engine.compress(data) + engine.flush()
    if codec == "zlib":
        return zlib.compress(data, 6)
    return subprocess.run(command, input=data, stdout=subprocess.PIPE, check=True).stdout


def version(codec):
    command = TOOLS[codec][1]
    if command is None:
        return f"Python zlib {zlib.ZLIB_RUNTIME_VERSION}"
    result = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    return result.stdout.strip().splitlines()[0]


def lzms_wim(data):
    """A WIM of one file in 32 KiB LZMS chunks, for the streams suite: no writer of the library makes LZMS."""
    with tempfile.TemporaryDirectory() as folder:
        tree, archive = Path(folder) / "tree", Path(folder) / "out.wim"
        tree.mkdir()
        (tree / "text.txt").write_bytes(data)
        subprocess.run(["wimlib-imagex", "capture", str(tree), str(archive), "--compress=LZMS", "--chunk-size=32768", "--no-acls"],
                       stdout=subprocess.DEVNULL, check=True)
        return archive.read_bytes()


def main():
    files = []
    for kind in CORPORA:
        data = corpus(kind, SIZE)
        for codec in sorted(TOOLS):
            name = f"{kind}.{codec}"
            encoded = compress(codec, data)
            (HERE / name).write_bytes(encoded)
            files.append(dict(file=name, codec=codec, corpus=kind, bytes=SIZE,
                              crc32=zlib.crc32(data), sha256=hashlib.sha256(encoded).hexdigest(),
                              command=" ".join(TOOLS[codec][0] or ["python3 zlib level 6"]),
                              tool=version(codec)))
    data = corpus("text", WIM_SIZE)
    encoded = lzms_wim(data)
    (HERE / "text.lzms.wim").write_bytes(encoded)
    tool = subprocess.run(["wimlib-imagex", "--version"], stdout=subprocess.PIPE, text=True, check=True).stdout.splitlines()[0]
    files.append(dict(file="text.lzms.wim", codec="wim-lzms", corpus="text", bytes=WIM_SIZE,
                      crc32=zlib.crc32(data), sha256=hashlib.sha256(encoded).hexdigest(),
                      command="wimlib-imagex capture tree out.wim --compress=LZMS --chunk-size=32768 --no-acls", tool=tool))
    manifest = dict(version=1, files=files, without_reference=NO_TOOL)
    (HERE / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"Wrote {len(files)} reference inputs")


if __name__ == "__main__":
    main()
