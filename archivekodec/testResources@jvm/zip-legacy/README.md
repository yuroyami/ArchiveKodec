# ZIP legacy-method fixtures

Shrink (1), Reduce (2 to 5) and Implode (6) members, used unmodified. `expected.tsv` lists every
member and raw stream with its method, general purpose flags, size, CRC-32 and the SHA-256 of
its contents as Info-ZIP UnZip 6.00 and 7-Zip 23.01 extract them (both agree on every member;
neither reads Reduce, whose expected contents come from the sources below).

From Apache Commons Compress, `src/test/resources` at commit 17572acc5620 (Apache-2.0,
Copyright The Apache Software Foundation; see NOTICE):

| File | Contents |
|---|---|
| `SHRUNK.ZIP` | two Shrink members (version made by 1.1, MS-DOS) |
| `imploding-4Kdict-2trees.zip` | Implode, 4 KiB window, no literal tree (flags 0) |
| `imploding-8Kdict-3trees.zip` | Implode, 8 KiB window, literal tree (flags 6) |
| `lorem-ipsum-implode.zip` | Implode (flags 6), 144 KB of text |
| `moby-imploded.zip` | 134 Implode members and one Shrink member, made on Unix (version made by 0.8, host 3; version needed 1.1) |

From the Rust `zip` crate (zip-rs/zip2), `tests/data` at commit 701736bfebad (MIT, Copyright (c)
2014 Mathijs van de Nes; see NOTICE). Its sources say the raw `reduce_*` streams were written by
PKZIP 0.92 (`pkzip -ea4`, factor 4) and `shrink_full_table.zip` by hwzip 2.4 (a Shrink stream
that fills the code table and clears it):

| File | Contents |
|---|---|
| `implode.zip`, `reduce.zip`, `shrink.zip` | `first.txt` (the crate's `tests/data/folder/first.txt`, also here) as Implode, Reduce factor 4 and Shrink |
| `shrink_full_table.zip` | the first 26001 bytes of `seq 1 60000`, Shrink |
| `reduce_hamlet_2048.bin` | a raw Reduce stream (factor 4) of `implode_hamlet_2048.out`, 2048 bytes of Hamlet |
| `reduce_zero_reduced.bin` | a raw Reduce stream (factor 4) of those 2048 bytes and 1024 zero bytes, whose matches reach before the start |
| `implode_hamlet_256.bin` | a raw Implode stream (flags 0) of `implode_hamlet_256.out` |

The Commons Compress and zip-rs fixtures together cover Implode's flags 0 and 6 only; flags 2 and
4, every Reduce factor and Shrink's early clears are covered by `ZipLegacyCompressor`'s output.
