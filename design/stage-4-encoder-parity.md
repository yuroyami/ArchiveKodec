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

### Step 3 in detail: LZMA, LZMA2, xz and lzip

Today's encoder is a hash chain of depth 48 with one step of lazy matching, and LZMA2 resets the
state at every chunk. The gap to `xz -6` is 15% on Canterbury.

1. **LZMA2 keeps its state** across chunks (control 0x80), as liblzma does, and resets it
   (0xA0) only after a chunk stored uncompressed.
2. **Match finders** behind one interface that returns every match at a position, shortest
   distance per length, in rising length: `hc4` (a hash chain of 2-, 3- and 4-byte heads) and
   `bt4` (a binary tree of the window, 8 bytes per window byte), each with a depth and a nice
   length.
3. **The optimal parser** of the LZMA SDK's design: prices in 1/16 bit from each probability,
   tables for lengths, distance slots and the align bits refreshed as the model adapts, and a
   forward search of up to 4096 positions over literal, short rep, rep 0 to 3, match, and the
   two-step choices (literal then rep 0, rep then literal then rep 0, match then literal then
   rep 0). A match of the nice length or longer is taken at once.
4. **`LzmaOptions`** in `archivekodec-lzma`: `level` 0 to 9 and `extreme`, xz's presets.
   Levels 0 to 3 use `hc4` with depths 4, 8, 24 and 48 and the parser of today (xz's fast
   mode); 4 to 9 `bt4` and the optimal parser, nice lengths 16, 32, 64, 64, 64, 64 (273 when
   extreme); dictionaries 256 KiB, 1, 2, 4, 4, 8, 8, 16, 32 and 64 MiB, never larger than the
   input rounded up. LZMA, LZMA2, xz and lzip take it, and `LevelOptions`.
5. **Memory**: `compress` holds the input and the finder (`bt4`: 8 bytes per byte of the
   dictionary). The default sessions stay within Stage 2's bound: a 4 MiB window with `hc4`
   and the optimal parser. A session made with `LzmaOptions` uses its preset, and its memory is
   documented: about 11 times the dictionary for `bt4`.
6. **Done when** each level of xz, LZMA and lzip is within 1% of `xz -N`/`lzip -N` on Canterbury
   (levels 0 to 3 are recorded with their gap if xz's fast mode is not reached), the golden table
   and ratio targets are updated, and the small-heap job still streams 128 MiB in 40 MiB.

### Step 4 in detail: zstd

Today's encoder writes raw literals and LZ77 sequences with the predefined FSE tables, no
repeat offsets, from a hash chain of depth 32 with one step of lazy matching: 1.575 of
`zstd -3` on Canterbury. Each sub-step keeps every frame standard and the gate green.

1. **Entropy stage.** Literals: Huffman code lengths of at most 11 bits from the block's
   histogram, the weights written directly or FSE-compressed (whichever is smaller), one stream
   below 256 bytes and four above, raw or RLE literals when those are smaller, and the previous
   block's tree reused (treeless) when that costs less. Sequences: for each of the literal-
   length, match-length and offset codes, the cheapest of predefined, RLE, an FSE table
   normalized from the block's histogram, or the previous block's table (repeat mode), by the
   bits each would cost.
2. **Repeat offsets**, with the shift when the literal length is 0, in the parser and the coder.
3. **Parsers and `ZstdOptions`.** `level` -7 to 22 (and `LevelOptions`). A hash-table parser
   for the negative and low levels (zstd's fast and dfast), a hash chain with lazy matching of
   1 or 2 steps for the middle ones (greedy, lazy, lazy2), and an optimal parser over the
   entropy stage's prices for the high ones (btopt, btultra), as zstd's level table lays out;
   each level's depth, window and target length are tuned until its row meets its target.
   Windows stay within 8 MiB, the most RFC 8878 asks a decoder to support, so levels above 19
   differ from zstd only in inputs larger than that.
4. **Done when** every level from -7 to 22 is within 1% of `zstd -N` on Canterbury (a level that
   cannot be is recorded with its gap), the default stays level 3 output once level 3 meets its
   target, and the speed gate holds for the default.

### Step 5 in detail: brotli

Today's encoder is one hash chain of depth 16 over 1 MiB meta-blocks with one prefix code per
category: no context modeling, block switching or static dictionary, 1.505 of `brotli -q 11`
on Canterbury and 1.004 of `-q 1`. The step ports the reference encoder (brotli 1.1.0, MIT)
quality by quality, so each quality makes the choices `brotli -q N` makes. Each sub-step keeps
every stream standard, the golden table updated and the gate green.

The reference: the command-line tool shrinks the window to the input (the smallest `lgwin`
from 10 whose maximum distance covers the size, 24 at most) and passes the size as a hint,
which picks the hasher (quality 4 and 5 to 9 switch to H54 and H6 from 1 MiB, and 5 to 9 to the
forgetful chains H40, H41 and H42 at `lgwin` 16 or less). `compress` does the same from the
input size; a session, whose size is unknown, uses window 22 and no hint, as the tool does on a
pipe. Large windows (`lgwin` over 24) stay out, as in issue #154's codec gaps.

1. **The shared writer.** Commands with their insert-and-copy and distance codes, the distance
   parameters (postfix bits and direct codes), the length-limited Huffman builder of
   `entropy_encode.c` (depth 15, counts doubled until it fits), run-length optimization of
   counts, the tree written with simple or complex prefix codes, context maps with move-to-front
   and zero runs, block-switch codes, and the meta-block writers: fast (quality 2, static-ish
   codes from the commands), trivial (quality 3, one histogram per category), and full (block
   splits and context maps). The uncompressed fallback where a meta-block would not shrink.
   `FastLog2` and the bit costs use `Double` only, with a log2 of our own for values of 256 and
   more (the table below that is brotli's), so the output is the same on the JVM, JS, Wasm and
   Native, where libm's `log2` and JS's `Float` would differ.
2. **Qualities 0 and 1**: `compress_fragment.c` (one pass, the command code built from the first
   block and updated per block) and `compress_fragment_two_pass.c` (commands first, then codes
   from their histograms), with their hash tables of 2^15 and 2^17 entries.
3. **Qualities 2 to 4 and the static dictionary**: the quick hashers H2, H3, H4 and H54, the
   dictionary lookup on the 4-byte hash with brotli's `kStaticDictionaryHashWords/Lengths`
   (packed and inflated on first use, as the decoder's dictionary is), the backward-reference
   loop with lazy matching, the literal spree that skips positions after 64 (512 at quality 9)
   literals, and the last-distance cache. Quality 4 adds the greedy block splitter and
   histogram optimization.
4. **Qualities 5 to 9**: H5, H6 and the forgetful chains H40, H41, H42 with brotli's bucket and
   block bits per quality, and literal context modeling: the UTF-8 or signed context mode, the
   decision between one, two (quality 5 and 6) or up to 13 (quality 7 and more, by entropy)
   literal context clusters, and the greedy meta-block builder over them.
5. **Qualities 10 and 11**: the binary-tree hasher H10 (window of 2^`lgwin`, 128-byte matches),
   all static dictionary matches through `static_dict_lut.h` (packed like the hash), the Zopfli
   cost model and shortest path (quality 10 one pass, one candidate, 150-byte nice length;
   quality 11 two passes, five candidates, 325), and the HQ meta-block builder: the block
   splitter of `block_splitter.c`, histogram clustering of `cluster.c`, and the search over
   distance parameters.
6. **`BrotliOptions`** in `archivekodec-brotli`: `quality` 0 to 11 and `window` (`lgwin`, 10 to
   24, default from the input as above), and `LevelOptions` as the quality. The default without
   options stays quality 1 until step 8, so the speed gate holds it; a session made with options
   streams in meta-blocks of the reference's size, its memory documented per quality (the
   hashers' tables are fixed: up to 32 MiB for H5 at quality 9; H10 holds 8 bytes per window
   byte).
7. **Done when** each quality 0 to 11 is within 2% of `brotli -q N` on Canterbury, and the
   session within 2% of `brotli -q N` on a pipe (a quality that cannot be is recorded with its
   gap); every output decodes with `brotli -d`; the golden table holds on every platform; and
   the module's size is measured under D5: if the brotli jar passes twice its Stage 3 size,
   qualities 2 to 11 move to an add-on artifact, `archivekodec-brotli-encoder`, that the
   umbrella depends on.

### Step 6 in detail: DEFLATE

Today's levels 1 to 9 are zlib's (greedy and lazy hash chains) and match `gzip -N` within 1%.
On Canterbury `gzip -9` gives 731,667 bytes; `libdeflate-gzip` (1.19, the reference CI installs)
gives 679,192, 676,000 and 675,348 at `-10`, `-11` and `-12`, and `zopfli` (1.0.3, 15
iterations) 670,392.

1. **Levels 10 to 12**, ported from libdeflate's `deflate_compress_near_optimal` (MIT): the
   binary-tree match finder (`bt_matchfinder.h`) caching every match per position over a block,
   costs in fixed-point bits from the previous pass's Huffman codes (the first pass from
   libdeflate's default literal and match costs), the minimum-cost path, up to 2, 4 and 10
   passes with libdeflate's stop rule, block boundaries chosen by its block-split statistics,
   and each block written dynamic, static or stored, whichever is smallest. Search depth and
   nice length 35/75, 100/150 and 300/258 as libdeflate. Integer costs, so the output is the
   same on every platform. Levels 1 to 9 keep today's output.
2. **Zopfli** (`DeflateOptions.iterations`: 0, the default, is off; Zopfli's own default is
   15), ported from Zopfli 1.0.3 (Apache 2.0, its notice kept with the
   file): the longest-match cache, the squeeze's iterated cost model with its random
   perturbation (Zopfli's own deterministic generator), the block splitter over LZ77 costs,
   and the length-limited Huffman of `katajainen.c`. Zopfli's entropy uses `log`; ours is a
   log of our own built from + - * / so the output is the same on every platform. `iterations`
   applies to DEFLATE, zlib and gzip, and to ZIP entries written with these options.
3. **Options**: `DeflateOptions.level` takes 0 to 12; `Deflate.levels` and `LevelOptions` reach
   12 for DEFLATE, zlib and gzip, and ZIP entries take them through `deflateOptions` (the
   writer leaves the general-purpose level bits unset at every level, as today). The platform
   deflater is never used
   for 10 to 12 or Zopfli. Sessions: levels 10 to 12 and Zopfli buffer the input in blocks of
   libdeflate's size (Zopfli: its 1 MB master blocks) and keep the 32 KiB window.
4. **Done when** levels 10 to 12 are each within 1% of `libdeflate-gzip -N` and Zopfli at 15
   iterations within 1% of `zopfli` on Canterbury; every output decodes with `gzip -d`; the golden
   table holds on every platform; and the ratio gate and CI's differential job have
   `libdeflate-tools` and `zopfli` installed.

### Step 7 in detail: bzip2 and PPMd

bzip2 already meets its target: levels 1 to 9 are 0.989 to 1.000 of `bzip2 -N` and gated since
step 1, so this step only checks that the gate covers every level. PPMd writes ZIP's var.I at a
fixed order 6 with the model sized by the input (1.004 to 1.014 of 7-Zip), and has no var.H
encoder. 7-Zip 23.01's choices, read from the archives it writes:

| Level | ZIP var.I order, memory, restore | 7z var.H order, memory |
|---|---|---|
| 1 to 9 | 3 + level, 2^(level - 1) MiB, restart below 7 and cut-off from 7 | 4, 4, 5, 5, 6, 8, 16, 24, 32; 2^(19 + level) bytes |

Both shrink the memory for small inputs: var.I to the smallest power of two MiB of at least 16
times the input, var.H to the smallest 2^i (i from 16) of at least 16 times the input.

1. **`PpmdOptions`** in `archivekodec-ppmd`: `level` 1 to 9 (and `LevelOptions`), with `order`
   (2 to 16 for var.I), `memoryMiB` (1 to 256) and `restore` (`RESTART` or `CUT_OFF`)
   overriding the level's choice; unset, they follow the table and the reduction above. Without
   options the default stays today's until step 8, which moves it to level 5 as 7-Zip's.
   Sessions with options hold the first sixteenth of the level's memory before choosing the
   memory, as the default session holds its first MiB, so they give `compress`'s output.
2. **var.H encoder** (`Ppmd7.encodeSymbol` and the 7z range encoder, after 7-Zip's
   `Ppmd7Enc.c`), as `Ppmd7z.compress(data, options)` and its 5-byte coder properties, marked
   internal API for the 7z writer of a later stage. The ratio script wraps its stream in a
   minimal 7z archive (one folder, one PPMd coder) so `7z t` checks it and sizes compare with
   `7z a -m0=PPMd -mx=N`.
3. **Done when** var.I at every level is within 1% of `7z a -tzip -mm=PPMd -mx=N` and var.H within
   1% of `7z a -m0=PPMd -mx=N` on Canterbury, both decode with 7-Zip, and the golden table holds.

### Step 8 in detail: close

Issue #154 also lists items the steps above left out: xz's multi-block output and its filters on
write, and zstd's long-distance matching with the target on Silesia. They land here, before the
defaults move, so the defaults move once.

1. **xz filters on write.** `LzmaOptions.filters`, a list of `XzFilter` applied before LZMA2 in
   the order given (at most three, as the format allows): `Delta(distance)` 1 to 256 and the
   branch filters `X86`, `PowerPc`, `Ia64`, `Arm`, `ArmThumb`, `Sparc` and `Arm64`, each with a
   start offset, ported from liblzma's `simple/*.c` (public domain), the encoders of the
   decoders in `Bcj.kt`. xz and 7z (Stage 6) take them; LZMA, LZMA2 and lzip reject a filter.
   Done when `xz -d` decodes every filter's output and `--x86 -6` on an x86-64 binary is within
   1% of `xz --x86 -6`.
2. **xz blocks.** `LzmaOptions.blockSize` (`xz --block-size`): the input is cut into blocks of
   that size, each with the sizes in its header and LZMA2 reset at its start, so blocks decode
   on their own (Stage 5's parallel module splits on them). Null keeps one block.
3. **zstd long-distance matching.** `ZstdOptions.longDistance` (`zstd --long`, window 2^27):
   the LDM of `zstd_ldm.c` (a gear rolling hash, buckets of 4, a minimum match of 64, its hash
   rate from the window) feeding the level's parser as zstd does, so frames name the large
   window. Done when `--long` at levels 1, 3, 9 and 19 is within 1% of `zstd --long -N` on
   Silesia.
4. **Silesia.** `compression-ratios.py --corpus silesia` over every codec and level, the
   targets written for Silesia as for Canterbury, and `docs/compression.md` regenerated from it.
   zstd within 1% of `zstd -N` at each level on Silesia as well; a level that is not is
   recorded with its gap.
5. **Defaults.** The no-options default of each encoder becomes its reference tool's default:
   xz, LZMA, LZMA2 and lzip preset 6, brotli quality 11, PPMd level 5 (7-Zip's), and the rest
   as they are (DEFLATE 6, zstd 3, bzip2 9, LZ4 1). The golden table and the ratio targets move
   with them, and `CHANGELOG.md` says so, since output changes.
6. **Speed baseline and sizes.** The smoke baseline is re-recorded on all four platforms once,
   with the new defaults, and each module's size is checked against D5.

### Progress

- Step 1 (groundwork) is done. `LevelOptions` and `Encoder.levels` are in `base`: DEFLATE, zlib
  and gzip take 0 to 9 and bzip2 1 to 9 today. `EncoderLevelsTest` holds the CRC-64 of 59
  outputs (each encoder's default and each level) and passes on the JVM and Kotlin/JS; CI runs
  it on every platform. `compression-ratios.py --corpus canterbury --check` gates 49 pairs
  against `benchmarks/ratio-targets.json` in the differential lane. Canterbury ratios today
  (ArchiveKodec / reference): gzip and bzip2 at every level 0.989 to 1.000, PPMd 1.004 to 1.014,
  compress 1.007, LZ4 0.987 vs `-1` and 1.288 vs `-9`, LZMA/xz/lzip 1.14 to 1.15, zstd 1.456 vs
  `-1` and 1.575 vs `-3`, brotli 1.505 vs `-q 11`, Deflate64 1.084, LZO 1.033 vs `-3`.
- Step 2 (LZ4HC) is done. `Lz4Options.level` 1 to 12; 3 to 9 parse with a hash chain of
  4 to 256 candidates and LZ4HC's look-ahead for wider matches, 10 to 12 with a windowed optimal
  parser over byte prices (96, 512 and 16384 candidates; 64, 128 and 4096 bytes taken at once).
  Canterbury, ArchiveKodec / `lz4 -N`: levels 3 to 9 1.000, 10 1.006, 11 1.002, 12 1.000.
- Step 3 (LZMA and xz) is done. LZMA2 keeps the state across chunks; `hc4` and `bt4` finders;
  the optimal parser of the LZMA SDK's design over prices refreshed as the model adapts; xz's
  fast parser for levels 0 to 3; `LzmaOptions` (`level`, `extreme`) for LZMA, LZMA2, xz and lzip,
  lzip with lzip's own presets. Canterbury, ArchiveKodec / reference: xz 0.946 to 1.006 at every
  level (levels 1 to 3 1.000, 6 1.006), lzip 0.991 to 1.002. The default without options is
  preset 3 until step 8, since preset 6 encodes about 7 times slower than the old encoder and
  the speed gate holds the default; the small-heap job still streams 128 MiB in 40 MiB.
- Step 4 (zstd) is done. The encoder is rewritten after zstd 1.5.5's design: Huffman literals
  (package-merge code lengths of at most 11 bits, direct or FSE-compressed weights, one or four
  streams, the last tree reused when cheaper), each sequence field coded predefined, RLE, with a
  new normalized table or the last one by its cost in bits, repeat offsets, raw and RLE blocks
  that leave the decoder state as it was, and zstd's parsers with its four parameter tables by
  input size: fast and dfast, greedy/lazy/lazy2 on a hash chain, btlazy2 on a binary tree, and
  the optimal parser (btopt, btultra, btultra2 with its first-block statistics pass). Canterbury,
  ArchiveKodec / `zstd -N`: -7 0.996, -5 0.990, -3 0.992, -1 0.999, 1 to 15 0.993 to 0.9995,
  16 1.008, 17 1.009, 18 to 22 1.003. Every output decodes with `zstd -d`, frames over 8 MiB
  with `--memory=8MB`. Integer costs only, so the golden table holds on every platform.
  The speed gate's `zstd.decode` rows on 100 B and 1 KiB of text are 10.9 and 2.8 times the
  baseline: those blocks now carry Huffman literals and, at 1 KiB, FSE tables, the same layout
  `zstd -3` gives them (checked block by block), where the old encoder wrote raw literals. The
  baseline is re-recorded once, in step 8, after every encoder of this stage has landed.
- Step 5 (brotli) is done. The encoder ports brotli 1.1.0's, quality by quality, with
  `BrotliOptions` (`quality` 0 to 11, `window` 10 to 24) and `LevelOptions`; the old
  single-chain encoder is gone, so the default without options is now quality 1 through the
  port (it was 1.004 of `brotli -q 1`; it is the same bytes now). Canterbury, in bytes, each the
  same bytes as `brotli -q N` file by file: 0 856,194, 1 736,300, 2 663,603, 3 663,968,
  4 634,667, 5 565,444, 6 555,299, 7 548,742, 8 545,625, 9 543,522, 10 506,916, 11 490,664. A
  session is the tool on a pipe at window 22 (no size hint; qualities 0 and 1 in 512 KiB reads):
  the same bytes as `brotli -q N -w 22` from stdin at every quality and any write size, and as
  `cat f | brotli -q N` on Canterbury, whose files are under the default window; flushes match
  the library's `BROTLI_OPERATION_FLUSH` from quality 2 (0 and 1 compress the buffered piece,
  where the library compresses each call's input). Encoding Canterbury in one cold JVM against
  the C tool: 0.1 s against 0.04 s at qualities 0 and 1, 0.35 to 0.64 s against 0.06 to 0.30 s
  at 2 to 9, 4.7 s against 2.1 s at 10 and 9.5 s against 5.0 s at 11. The costs that decide
  between choices are doubles, with `float` steps rounded as C's: `FastLog2` of values from 256
  is a port of the log2 of ARM's optimized-routines (MIT) in the fused multiply-add build that
  glibc ships for x86-64, the libm the tool links, with the fused steps emulated exactly in
  `Double`. It matches glibc on every integer from 256 to 2^25; a correctly rounded log2
  differs from it in the last bit on some of them, which changed a clustering decision on
  `kennedy.xls` at quality 10. The golden
  table holds on the JVM and Kotlin/JS. D5: the `archivekodec-brotli` jar is 348,291 bytes,
  against 113,142 at Stage 3 (3.08 times), past the rule's twice, so qualities 2 to 11 moved
  to `archivekodec-brotli-encoder` (package `codec.brotli.encoder`, JVM module
  `io.github.yuroyami.archivekodec.brotli.encoder`; depends on base, flate and brotli), which
  the umbrella depends on and exports. `archivekodec-brotli` keeps the decoder, `BrotliOptions`,
  the fragment compressors of qualities 0 and 1 with the bit writer and prefix-code writer
  they share, and sessions at 0 and 1: its codec has `levels` 0..1, and `BrotliOptions` or
  `LevelOptions` of 2 or more throw `IllegalArgumentException` naming the add-on. The add-on's
  `BrotliEncoderCodecs.BROTLI` (the core's `Codecs.BROTLI` and the one in `Codecs.REGISTRY`)
  shares that decoder and takes 0 to 11; without options both write the same bytes. The pieces
  the add-on uses from `archivekodec-brotli` are `@InternalArchiveKodecApi public`. After the
  move the `archivekodec-brotli` jar is 170,118 bytes (1.50 times Stage 3; the rest over Stage
  3 is qualities 0 and 1) and `archivekodec-brotli-encoder` 196,027.
- Step 8, items 1 and 2 (xz filters and blocks) are done. `LzmaOptions.filters` takes up to
  three `XzFilter`s (delta and the seven branch filters the reader decodes, with start offsets)
  and `blockSize` cuts xz output into independent blocks, one-shot and streamed. `xz -d` decodes
  every filter and block layout (`XzFiltersInteropTest`); `--x86 -6` on bash, gcc and python3 is
  0.999 of `xz --x86 -6`. The RISC-V filter (Stage 7 step 1) joins them.
- Step 8, item 3 (zstd LDM) is done. `ZstdOptions.longDistance` ports zstd 1.5.5's
  `zstd_ldm.c` (buckets of 8, as 1.5.5 has, not 4) along its single-thread path. Silesia totals,
  ours / `zstd --long -N`: 0.998 at 1, 0.994 at 3, 0.995 at 9, 1.005 at 19 (the same 0.5% gap as
  without `--long`, from the btultra2 parser on mozilla). Without the option output is unchanged.
- Step 6 (DEFLATE) is done. Levels 10 to 12 port libdeflate 1.26's near-optimal parser and the
  Zopfli mode ports Zopfli 1.0.3 (`DeflateOptions.iterations`). On the Canterbury Corpus, gzip
  levels 10, 11 and 12 are 678,290, 675,102 and 674,452 bytes and `zopfli=15` 669,501: each is
  1.000 of `libdeflate-gzip -N` and `zopfli`, and levels 1 to 9 are unchanged. The gzip targets
  cover them, and CI installs `libdeflate-tools` and `zopfli`.
- Step 7 (bzip2 and PPMd) is done. bzip2's levels 1 to 9 were already gated. `PpmdOptions` takes
  7-Zip's levels for var.I with its memory reduction, and `Ppmd7z.compress` is the var.H encoder
  after `Ppmd7Enc.c`. Canterbury: every var.I level and every var.H level writes the same number
  of bytes as 7-Zip 23.01 (`7z a -tzip -mm=PPMd -mx=N`, `7z a -m0=PPMd -mx=N`), and 7-Zip decodes
  each output (var.H in a one-file 7z archive the ratio script writes). `--write-targets` now
  replaces only the targets of the codecs it ran.
- Step 8, item 5 (defaults) is done (`0499165`): without options, `compress` uses xz -6 for
  LZMA, LZMA2 and xz, lzip -6, brotli quality 11 and 7-Zip's PPMd level 5; streaming sessions
  without options keep bounded memory (LZMA preset 3, brotli quality 1), and the lean
  `archivekodec-brotli` uses quality 1, its highest. Golden tables and Canterbury targets moved.
- Step 8, item 4 (Silesia) is done (2026-12-18, at `d21d98f`): 154 rows over every codec and
  level, run one codec at a time, 3,389 cross-decodes byte-exact, `docs/compression.md`
  regenerated and the targets written to `benchmarks/ratio-targets-silesia.json`. Every level
  is within 1% of its reference except zstd 20 to 22 (1.3% to 1.4% larger: the 8 MiB window
  bound against the 32 to 128 MiB those levels take; they write what 19 does) and Deflate64
  (4.3%). zstd at 16 to 19 is 0.5% to 0.6% larger, 12 to 15 up to 0.9% smaller; LZMA, xz and
  lzip are within 0.1% at every preset; brotli and PPMd write the reference's bytes.
- Step 8, item 6 (2026-12-18). The smoke baseline is re-recorded on all four platforms
  (`benchmarks/baseline.json`, 2,325 measurements, at `1670665`, with the new defaults); the run
  needed reasons in `benchmarks/reference/manifest.json` for LZO1X, LZX, XPRESS Huffman and
  LZNT1, which Stage 6 added without one, and `docs/benchmarks.md` has the new table. The size
  probes hold their budgets on JS, Wasm and linuxX64 (full 521,749, 1,280,075 and 4,253,456
  bytes); the JVM probe needs the Android SDK, so `size-probes/baseline.json` is left to the
  owner. D5, the JVM jars against Stage 3's (`87a9395`, built for this check): brotli 175,127
  (1.55 times; its encoder is already the add-on), bzip2 53,301 (1.17), fast 120,489 (1.59),
  flate 215,221 (1.65), lzma 235,150 (1.65), ppmd 96,615 (1.35) and **zstd 167,825 (3.58
  times 46,938)**.
- **Awaiting the owner's decision: the zstd encoder add-on.** zstd is past D5's twice. Zipping
  subsets of today's classes shows where a cut can fall: the decoder with `ZstdOptions`,
  `ZstdDictionary` and the method bindings is 55,036 bytes (1.17 times); adding only the entropy
  writer and the fast parser (level 1 and below) is 91,559 (1.95, before the level driver), and
  fast plus dfast (levels up to 4) 110,770 (2.36). So the brotli pattern, a core that keeps its
  cheapest levels, does not fit: the cut that does leaves `archivekodec-zstd` decode-only, with
  every level, long-distance matching, the dictionary trainer and the ZIP, 7z and SquashFS
  method encoders in `archivekodec-zstd-encoder` (package `codec.zstd.encoder`), which the
  umbrella depends on and exports, as brotli's. `archivekodec-zstd` alone would then no longer
  encode: its `ZstdCodecs.ZSTD` would have to reject `compress` (today's `Encoder` contract
  names no exception for that) or the module expose a `Decoder` in place of a `Codec`, an API
  change. The other choice is to keep zstd whole and record it as the exception to D5, since
  the reader probes (R8) do not grow. Stage 4 closes once this is decided; every other item of
  step 8 is done. The
  speed baseline wants an idle machine (about 2 hours for the four platforms); size probes run
  with `python3 size-probes/run.py` (`--update-baseline` needs every platform).
