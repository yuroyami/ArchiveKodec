# Conformance corpora

Test files from other implementations, read by ArchiveKodec and compared with what the reference
tools make of them. They catch the cases a project's own tests do not think of: other encoders'
choices, malformed headers that other readers rejected on purpose, and formats' corners.

| File | What it is |
|---|---|
| `sets.json` | The sets: release archive URL, SHA-256, license, and which members are test files. Only BSD, MIT, Apache, PSF or public-domain sets are used. |
| `fetch.py` | Downloads each release once into `build/downloads`, checks its SHA-256, and unpacks the test files into `build/<set>/`, decoding `.uu` and `.base64` files. |
| `make_expected.py` | Runs the reference tools over every file and writes `expected.json` (and `expected.tsv`, the same for the test). |
| `expected.json`, `expected.tsv` | The reference outcome of each file: the SHA-256 of the decoded stream, or of every regular file an archive holds, or `error`. `skip` marks files the tools did not settle within 30 seconds or 256 MiB. |
| `status.tsv` | Every file where ArchiveKodec differs from the reference, with the reason. |

The reference tools are xz and lzip for `.xz`, `.lzma` and `.lz`, the `zstandard` Python module
(its libzstd is newer than the packaged tool; files in zstd's error folder fail by definition),
brotli, and bsdtar (libarchive) for every archive. `expected.json` records their versions.

## Running

```sh
python3 -I conformance/fetch.py
ARCHIVEKODEC_CONFORMANCE=$PWD/conformance ./kotlin test -m archivekodec -p jvm --include-classes 'io.github.yuroyami.archivekodec.ConformanceTest'
```

`ConformanceTest` gives each file a status: `match` (the same bytes, or both refuse it), `differs`,
`rejects-valid:<exception>`, `accepts-invalid`, or `crash:<throwable>` when anything other than an
`ArchiveException` escapes. It fails on any crash, and on any status that is not the one
`status.tsv` records, better or worse, so the record stays true: after a fix, rerun with
`ARCHIVEKODEC_CONFORMANCE_RECORD=1`, which rewrites `status.tsv` and keeps the reasons, and give a new
entry its reason. `ARCHIVEKODEC_CONFORMANCE_VERBOSE=1` prints what differs. CI runs it in the
`conformance` job. `make_expected.py` needs the reference tools and runs only when a set or a tool changes.

## Status

505 files are judged; 436 match.

| Set | Files | Match |
|---|---:|---:|
| xz | 95 | 93 |
| zstd | 6 | 6 |
| brotli | 21 | 21 |
| libarchive | 343 | 285 |
| go | 32 | 26 |
| cpython | 8 | 5 |

| Files | Reason they differ |
|---:|---|
| 15 | a compressed layer that ArchiveKodec.open does not remove (Stage 2: open removes any layer) |
| 8 | multi-volume RAR: one volume alone cannot be read |
| 5 | name charset: bsdtar keeps the bytes, ArchiveKodec decodes them |
| 4 | a name that is not UTF-8 is rejected; pass an ArchiveNameDecoder |
| 4 | libarchive refuses it and ArchiveKodec reads it: to investigate |
| 3 | mtree is not implemented |
| 2 | backslash separators: bsdtar turns them into '/', ArchiveKodec keeps the name as written |
| 2 | padding between entries: rejected |
| 2 | self-extracting archive: no search past the executable |
| 2 | to investigate |
| 1 | ARM64 filter with a start offset: not supported |
| 1 | WARC is not implemented |
| 1 | a file and a directory share a name; bsdtar keeps the directory |
| 1 | a file-version record (name ending ';1') is not listed |
| 1 | a signature header that declares 2^31 tags: rpm refuses it too |
| 1 | a very large PAX attribute: libarchive refuses, ArchiveKodec reads it |
| 1 | an entry with an empty name: libarchive refuses, ArchiveKodec reads it |
| 1 | data after the end-of-central-directory record: rejected |
| 1 | data before the ZIP (offsets not adjusted): rejected |
| 1 | hard-link entries carry no data in ArchiveKodec; bsdtar writes the linked file |
| 1 | invalid traditional end record before a ZIP64 one: rejected |
| 1 | lzip member followed by trailing data: rejected |
| 1 | modified PAX 1.0 sparse header: to investigate |
| 1 | name charset: a CP932 file name beside a UTF-16 directory name; bsdtar reads it as CP932, ArchiveKodec as CP437 unless given an ArchiveNameDecoder |
| 1 | name charset: bsdtar keeps the CP437 bytes, ArchiveKodec decodes CP437 |
| 1 | name charset: bsdtar reads LHA names as CP932, ArchiveKodec as UTF-8 or CP437 unless given an ArchiveNameDecoder |
| 1 | name charset: the reference keeps the bytes, ArchiveKodec decodes them |
| 1 | padding in the extra field: rejected; to investigate |
| 1 | the entry is named '-'; bsdtar does not write it |
| 1 | truncated central directory: bsdtar reads the local headers; ArchiveKodec needs the central directory |
| 1 | truncated comment: Go rejects it too; bsdtar reads the local headers |
| 1 | two entries ArchiveKodec lists that bsdtar does not write: to investigate |

## The differential lane

Its sibling, `archivekodec/test@jvm/.../DifferentialTest.kt`, runs the reference tools live
instead of reading committed files: each compressor and archiver writes over a table of its
options, and ArchiveKodec must read the same bytes back; each ArchiveKodec encoder and writer
writes, and the tools must read it back. CI's `differential` job installs the tools. Locally:

```bash
ARCHIVEKODEC_DIFFERENTIAL=1 ./kotlin test -m archivekodec -p jvm --include-classes 'io.github.yuroyami.archivekodec.DifferentialTest'
```

A row marked `known` must keep failing; remove the mark with the fix.
