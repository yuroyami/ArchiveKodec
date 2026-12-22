// TypeScript against the generated declarations, compiled with --strict and then run.
import { Archive, Entry, ZipMember, gunzip, gzip, open, zip } from "./ArchiveKodec-KMP-archivekodec.mjs";
import * as zstd from "./zstd.mjs";
import * as tar from "./tar.mjs";

const hello: Uint8Array = new Uint8Array([104, 101, 108, 108, 111]);
const packed: Uint8Array = gzip(hello, 9);
const unpacked: Uint8Array = gunzip(packed, 1024);
if (unpacked.join() !== hello.join()) throw new Error("gzip round trip failed");

const archive: Archive = open(zip([new ZipMember("a.txt", hello)]), "zip");
const entries: Entry[] = archive.entries;
const size: number = entries[0].size;
const modified: number | null | undefined = entries[0].lastModified;
const link: string | null | undefined = entries[0].linkTarget;
if (size !== 5 || link != null || (modified != null && !(new Date(modified).getTime() > 0))) {
    throw new Error("unexpected entry metadata");
}
if (archive.read("a.txt").join() !== hello.join()) throw new Error("zip read failed");
archive.close();

const locked: Uint8Array = zip([new ZipMember("a.txt", hello)], "secret", 192);
if (open(locked, null, "secret").read("a.txt").join() !== hello.join()) throw new Error("WinZip AES read failed");

// Compiled only, never called: each line must be a type error.
export function rejected(): void {
    // @ts-expect-error: bytes are a Uint8Array, not a string.
    gzip("hello");
    // @ts-expect-error: entries are created by the library only.
    new Entry();
    // @ts-expect-error: sizes are numbers, not bigints or Kotlin Longs.
    const wide: bigint = archive.entries[0].size;
    // @ts-expect-error: the key size is a number of bits, not a string.
    zip([], "secret", "256");
}

// The subpaths, typed: archivekodec/zstd and archivekodec/tar.
const sample: Uint8Array = new Uint8Array(400).fill(3);
const zstdRound: Uint8Array = zstd.decompress(zstd.compress(sample, 19), 400);
if (zstdRound.length !== 400) throw new Error("zstd round trip failed");
const tarred: Uint8Array = tar.write([new tar.ZipMember("t.bin", sample)]);
const untarred: tar.Archive = tar.open(tarred);
if (untarred.entries.map((e: tar.Entry) => e.name).join() !== "t.bin") throw new Error("tar listing failed");
untarred.close();

console.log("typed.mts: ok");
