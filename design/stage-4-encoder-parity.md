# Stage 4: encoder size parity

Issue #154, Stage 4. Make each encoder close to its reference tool's size at each level.

**Done when:** the ratio report shows each target met, the differential lane decodes every level
with the reference tool, and the Stage 3 size budgets still hold.

## Where it is

Measured on five Silesia files (dickens, mr, xml, ooffice, samba; 53,266,882 bytes) with
`scripts/compression-ratios.py` at 87a9395. ArchiveKodec / reference:

| Codec | Setting | vs reference | Gap |
|---|---|---|---:|
| gzip | levels 1 to 9 | `gzip -1` to `-9` | 0.998 |
| bzip2 | levels 1 and 9 | `bzip2 -1`, `-9` | 1.000 |
| PPMd (ZIP) | o=6, 16 MiB | `7z -mm=PPMd:o=6:mem=16m` | 1.000 |
| LZ4 | default | `lz4 -1` / `lz4 -9` | 0.994 / 1.306 |
| xz | default | `xz -6` / `xz -9` | 1.194 / 1.196 |
| zstd | default | `zstd -1` / `-3` / `-19` | 1.024 / 1.147 / 1.419 |
| brotli | default (quality 1-ish) | none in the script | |

Every encoder takes one setting today except DEFLATE (levels 0 to 9), bzip2 (block size 1 to
9) and LZ4 (frame options). There is no common way to ask any encoder for a level.

## Design

### D1. One level option

`base` gains `LevelOptions(level: Int) : CodecOptions`. Every encoder accepts it, mapped onto its
own options with the reference tool's numbering, and rejects a level outside its range with
`IllegalArgumentException` naming the range. Each codec with levels keeps or gains its own
options class with a `level` property, so `DeflateOptions { level = 9 }` and
`LevelOptions(9)` are the same request:

| Codec | Levels | Default | Reference |
|---|---|---|---|
| DEFLATE, zlib, gzip | 0 to 12 | 6 | zlib (0 to 9), libdeflate (10 to 12) |
| Deflate64 | 0 to 9 | 6 | 7-Zip |
| bzip2 | 1 to 9 | 9 | bzip2 |
| LZMA, LZMA2, xz, lzip | 0 to 9 | 6 | xz presets |
| zstd | -7 to 22 | 3 | zstd |
| brotli | 0 to 11 | 11 | brotli (its CLI default is 11) |
| LZ4 | 1 to 12 | 1 | lz4 (3 to 12 are LZ4HC) |
| PPMd | 1 to 9 | 6 | 7-Zip's PPMd levels (order and memory) |

An encoder without levels (Snappy, LZW, PackBits, PalmDoc, compress, LZO, Deflate64 until it
gains them) reports `Encoder.levels` (a new `IntRange?`) as null and rejects `LevelOptions`, so a
caller looping over a registry learns which encoders have levels before asking for one. Each
codec's range grows to the table's as its step lands; until then it is the levels the encoder
has today.

Changing a default changes output sizes, so the defaults move to the reference's only once
that level meets its target; until then the default stays as today's output and is named.

### D2. Deterministic output

The pure encoders give the same bytes on every platform for the same options. A common test
holds the CRC-64 of each codec's output at each level on a fixed 256 KiB mixed input (text,
binary, runs) and runs on every platform. A change of output is a deliberate update of that
table, in the same commit as the encoder change, with the ratio report.

### D3. The ratio gate

`scripts/compression-ratios.py` gains `--corpus canterbury`, the committed corpus, which runs in
about a minute, and brotli's reference (`brotli -q N`). Pairs cover every level of D1 that has
a reference. `benchmarks/ratio-targets.json` holds, per codec and level, the largest allowed
ArchiveKodec / reference ratio: the target where it is met, today's value where it is not yet,
so the gate stops regressions from the first commit and each step tightens its codec's rows.
CI runs the Canterbury gate in the differential job, where the reference tools are installed;
the Silesia report stays a manual run published in `docs/compression.md`.

### D4. Targets

From the issue: zstd within 1% of `zstd` at each level, brotli within 2%, LZMA and xz within
1% of `xz`; LZ4HC levels 3 to 12, DEFLATE 10 to 12 and Zopfli, bzip2 1 to 9, and PPMd orders 2
to 16 with a memory option at parity (within 1%). Ratios are on the sum over the corpus. A
target that proves out of reach for a level is recorded here with the measured gap and why,
not silently relaxed.

### D5. Where the code lives

Encoders stay in their codec modules. If a heavier encoder grows a decode-only consumer, the
zlib and basic-zip probes catch it (R8 drops unused encoders, so the probes measure what is
reached). The issue's rule on add-on encoder artifacts applies only if a module's jar grows
past twice its Stage 3 size; that is measured at the end of each codec's step.

## Plan

1. **Groundwork** (D1, D2, D3): `LevelOptions`, `Codec.levels`, level properties on every
   options class with today's behavior, determinism table, Canterbury ratio gate with targets
   at today's values.
2. **LZ4HC** (M): levels 3 to 12 with a hash chain and, from 10, an optimal parser, as LZ4HC
   does. Target: within 1% of `lz4 -N`.
3. **LZMA and xz** (L): a binary-tree match finder (bt4), the optimal parser over prices from
   the range coder's probabilities, presets 0 to 9 (and `extreme`), dictionary sizes as `xz`.
4. **zstd** (XL), in sub-steps that each keep the gate green: Huffman-coded literals;
   FSE-compressed sequence tables and repeat-table modes; repeat offsets; the level table
   (fast, dfast, greedy, lazy, lazy2, btlazy2, btopt, btultra, btultra2) with negative levels;
   long-distance matching for the high levels.
5. **brotli** (XL): qualities 0 to 11; quality 2 to 9 hash chains with block splitting and
   context modeling; 10 and 11 with the Zopfli-style parser and the static dictionary.
6. **DEFLATE** (L): levels 10 to 12 with libdeflate's near-optimal parser, and a Zopfli mode
   (`DeflateOptions.iterations`).
7. **bzip2 and PPMd** (M): bzip2 levels 2 to 8 checked against `bzip2 -N`; PPMd orders 2 to 16
   and memory sizes, and the var.H encoder 7z needs.
8. **Close**: defaults moved to the references', `docs/compression.md` regenerated on Silesia,
   module sizes checked against D5.

### Progress

- Step 1 (groundwork) is done. `LevelOptions` and `Encoder.levels` are in `base`: DEFLATE, zlib
  and gzip take 0 to 9 and bzip2 1 to 9 today. `EncoderLevelsTest` holds the CRC-64 of 59
  outputs (each encoder's default and each level) and passes on the JVM and Kotlin/JS; CI runs
  it on every platform. `compression-ratios.py --corpus canterbury --check` gates 49 pairs
  against `benchmarks/ratio-targets.json` in the differential lane. Canterbury ratios today
  (ArchiveKodec / reference): gzip and bzip2 at every level 0.989 to 1.000, PPMd 1.004 to 1.014,
  compress 1.007, LZ4 0.987 vs `-1` and 1.288 vs `-9`, LZMA/xz/lzip 1.14 to 1.15, zstd 1.456 vs
  `-1` and 1.575 vs `-3`, brotli 1.505 vs `-q 11`, Deflate64 1.084, LZO 1.033 vs `-3`.
