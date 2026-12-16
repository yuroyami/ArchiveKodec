# Stage 1: module boundaries inside the single artifact

Spec and implementation plan for the "Module boundaries" items of Stage 1 in the 1.0 roadmap
(issue 154). It covers the open boxes:

- one object per codec, with encoders and decoders registered separately;
- empty and format-local registries;
- wire-method bindings;
- format-owned dispatch;
- the package map;
- the first proof: `base`, `archive-api`, `flate` and `unix` compile as separate modules.

Stage 3 then finishes the split. This document fixes the contracts that cross the future module
boundaries, so Stage 3 moves files and does not redesign them.

## Where the code is today

Measured at `4c40301`:

- **Codecs.** Every built-in codec is already its own `internal object` (`DeflateCodec`,
  `ZstdCodec` and so on, in `codec/Codecs.kt`). Referencing one no longer initializes the others.
  But `Codec` carries both directions, so a reader that holds a `Codec` keeps its encoder.
  `CodecRegistry.DEFAULT` lists all 21 codecs in one initializer, and there is no empty registry.
- **Readers.** `ZipReader` and `ArchiveOpenOptions.codecs` default to `CodecRegistry.DEFAULT`,
  so a ZIP-only consumer keeps every codec.
- **Wire methods.** Only ZIP resolves methods through a registry, and even ZIP calls
  `Inflate`, `ZipLzma` and `PpmdZip` directly. The 7z, SquashFS, CAB and WIM readers call
  engine internals: `LzmaModel`, `RangeDecoder`, `Lzma2.decode`, `Inflate.Output`, `Bcj`,
  `Ppmd7z`, `Bzip2Decoder`, `Lzo1x`, `Lz4.blockDecompress` and others.
- **Dispatch.** `FormatRegistry.DEFAULT` imports every reader. Built-in specs match through the
  one `Magic.sniff`. The ZIP footer fallback and the list of compression layers live in
  `ArchiveKodec`. `unwrap` decodes through `Codecs.byFormat`, which ignores `options.codecs`.
- **Packages.** The root package, `codec`, `archive`, `crypto` and `checksum` each mix code that
  belongs to different future modules.

## Goals

1. A reader never reaches an encoder, and a format never reaches a codec it did not ask for.
2. Every cross-module call goes through a public contract. The contract is either a stable API
   or a public declaration marked with an opt-in annotation for internal use. Codec internals
   (range coders, models, Huffman tables) stay internal to their module.
3. Behavior through `ArchiveKodec.open` and the `Codecs` facade does not change.
4. Each step leaves the build and every test green, and can be released on its own.

## Non-goals

- Publication of more than one artifact. That is Stage 3's publication item. Step 5 is a
  build-only proof unless Stage 3 starts at the same time.
- Changing a codec's output or a reader's accepted inputs.
- Size budgets in CI. Those come from Stage 1's size probes.

## Design

### D1. Decoders and encoders

Two new interfaces in `base`, and `Codec` becomes their union:

```kotlin
@SubclassOptInRequired(ExperimentalArchiveImplementation::class)
public interface Decoder {
    public val id: CodecId
    public fun decompress(data: ByteArray, limits: ArchiveLimits = ArchiveLimits.DEFAULT): ByteArray
    public fun decompress(data: ByteArray, sink: ByteSink, limits: ArchiveLimits): Long      // default: buffer
    public fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long   // default: buffer
    public fun decompress(data: ByteArray): ByteArray
}

@SubclassOptInRequired(ExperimentalArchiveImplementation::class)
public interface Encoder {
    public val id: CodecId
    public fun compress(data: ByteArray): ByteArray
    public fun compress(data: ByteArray, options: CodecOptions): ByteArray
    public fun encoder(sink: ByteSink): EncoderSession
    public fun encoder(sink: ByteSink, options: CodecOptions): EncoderSession
}

public interface Codec : Decoder, Encoder
```

The existing methods keep their signatures and defaults, so every existing `Codec`
implementation and caller still compiles. On the JVM, an `invokeinterface Codec.decompress`
from older bytecode resolves to the inherited method.

Each built-in codec gets two objects in its own package, for example
`codec.deflate.DeflateDecoder` and `codec.deflate.DeflateEncoder`. The existing combined
object becomes a thin `Codec` that delegates to both. It is what the `Codecs` facade returns, so
`Codecs.DEFLATE` stays a `Codec`.

### D2. Registries

`CodecRegistry` holds three maps: decoders by id, encoders by id, and method bindings (D3).

| Member | Meaning |
|---|---|
| `EMPTY` | No codecs and no bindings |
| `decoder(id)`, `encoder(id)` | Lookups in one direction |
| `byId`, `byName` | Unchanged: a `Codec` registered as a whole |
| `with(codec, zipMethod)` | Unchanged; registers both directions and binds the ZIP method |
| `withDecoder(decoder)`, `withEncoder(encoder)` | Register one direction |
| `withMethod(format, method, binding)` | Bind a wire method (D3) |
| `method(format, method)` | Resolve a binding, or null |
| `plus(other)` | Merge; `other` wins on conflicts. Composes module sets |

`byFormat(ArchiveFormat)` makes `base` depend on archive types, so it moves to the `Codecs`
facade, which already has the same function. Method keys use the format's string id, not
`ArchiveFormat`.

`CodecRegistry.DEFAULT` keeps its meaning (every built-in codec and binding) until Step 4. It
then moves to the umbrella as `Codecs.REGISTRY`, because a class in `base` cannot list codecs
from modules that depend on `base`.

**Format-local defaults.** `ArchiveOpenOptions.codecs` becomes nullable, and null means "this
format's own methods". Each reader defines its own set from the modules it will depend on in
Stage 3:

| Reader | Own methods | Bound by the umbrella |
|---|---|---|
| ZIP | STORE, DEFLATE, Deflate64, ZipCrypto and WinZip AES | bzip2, LZMA, zstd, xz, PPMd |
| 7z | Copy, LZMA, LZMA2, BCJ and the branch filters, Delta, AES | DEFLATE, Deflate64, bzip2, PPMd |
| SquashFS | all six compressors (its Stage 3 dependencies include them) | none |
| CAB, WIM | MSZIP, LZX, XPRESS | none |
| TAR, cpio, ar, ISO, RAR | none needed | none |

`ArchiveKodec.open` and `FormatRegistry.DEFAULT` pass the full registry, so nothing changes
through the facade. A direct `ZipReader(source)` loses the umbrella's methods. A member that
uses one throws `ArchiveUnsupportedException`, which names the method and says to pass
`Codecs.REGISTRY` (later, which module to add). This is the Stage 3 "Failure" rule, applied
early. It is a behavior change and goes in the changelog.

### D3. Wire-method bindings

```kotlin
@SubclassOptInRequired(ExperimentalArchiveImplementation::class)
public interface MethodDecoder {
    /** Decode [input] into [sink] and return the number of bytes written. */
    public fun decode(input: MethodInput, sink: ByteSink): Long
}

public class MethodInput(
    public val format: String,          // "zip", "7z", "squashfs", "cab"
    public val method: String,          // the wire id as the format spells it: "14", "030101", "4", "mszip"
    public val properties: ByteArray,   // coder properties; empty when the format has none
    public val expectedSize: Long,      // -1 when unknown
    public val maxOutput: Long,         // a cap that is not a limits violation (preview reads, 7z sizes)
    public val limits: ArchiveLimits,
    public val source: ByteSource,
    public val blocks: IntArray?,       // compressed block sizes, for block-framed methods such as MSZIP
)
```

- The codec's module owns the binding for its wire framing. `lzma` provides ZIP method 14
  (today's `ZipLzma`) and 7z's LZMA, LZMA2, BCJ and Delta. `ppmd` provides ZIP method 98 and
  7z's PPMd var.H. `flate` provides DEFLATE, Deflate64 and CAB's MSZIP. And so on.
- Each module exposes its bindings as a public object, for example `LzmaMethods.ZIP_LZMA`, and a
  registry fragment that the umbrella and format modules combine with `plus`.
- A plain codec bound to a method gets an adapter binding that calls
  `Decoder.decompress(source, sink, limits)`. `with(codec, zipMethod)` keeps working this way.
- 7z filters (BCJ, Delta) take the whole input and return the same number of bytes. They use the
  same contract with `expectedSize` set.
- The reader keeps its framing and checks: CRCs, sizes and error offsets. Bindings throw
  `ArchiveException`s, and the reader wraps them with format context as it does today.
- Formats whose engine is in the same future module call it directly: CAB and WIM call LZX and
  XPRESS. RAR calls its own unpackers.
- CAB's MSZIP does not use the contract. CAB reads a folder's data blocks one at a time and
  stops at the last file it needs, and each block's stream continues the previous block's
  history. A binding would have to take every block first. `flate` gives CAB a small `Mszip`
  class instead, which inflates one block at a time, and CAB keeps its own checks.
- SquashFS takes no registry: its own methods are all six compressors.

### D4. Format-owned dispatch

- `FormatSpec` gets a public builder for header matchers, `FormatSpec(id, matches, open)`,
  which already exists. Each reader publishes its descriptor as a public field, for example
  `TarReader.FORMAT` and `ZipReader.FORMAT`. Its matcher is that format's part of today's
  `Magic.sniff`, moved next to the reader.
- `FormatSpec` gains an optional `fallback` matcher. A registry tries every header matcher,
  then every fallback. The ZIP footer search becomes ZIP's fallback.
- **Compression layers** become wrapper specs: `FormatSpec.layer(id, matches, codecId)`. Opening
  a layer decodes it with `options.codecs?.decoder(codecId)`, then the umbrella's registry. The
  one-layer rule stays.
- `FormatRegistry.EMPTY`, `FormatRegistry.of(vararg specs)` and `plus` compose registries.
  `FormatRegistry.DEFAULT` moves to the umbrella in Step 4 as `Formats.REGISTRY`.
- **Order.** Today `Magic.sniff` decides precedence: ISO before TAR, TAR before short
  signatures, then the rest. `FormatRegistry.DEFAULT` lists specs in that order, and every header
  matcher receives the same 512-byte header. A test asserts that the registry and `Magic.sniff`
  agree on every fixture in the test resources, and on a set of crafted collisions.
- `Magic.sniff` stays public and returns the same answers. It moves to the umbrella in Step 4.
- Nested opens already reuse the caller's `FormatRegistry`. Layer decoding now uses the caller's
  codecs too.

A TAR-only registry, `FormatRegistry.of(TarReader.FORMAT)`, then runs no ZIP probe and loads no
codec.

### D5. Package map

Rule: a package belongs to exactly one future module. Types that move get no compatibility
aliases in their old package, because an alias would split the package again. The umbrella's
root package gets deprecated Kotlin typealiases for the moved exception types, because those
appear in most callers' code.

| Future module | Packages (`io.github.yuroyami.archivekodec.` omitted) |
|---|---|
| `base` | `base` (the exceptions and `ExperimentalArchiveImplementation`, moved from the root), `codec` (contracts only), `codec.huffman`, `checksum`, `security`, `util`, `crypto` (API only: `CryptoProvider`, `ArchivePasswordProvider`, cipher types) |
| `flate` | `codec.deflate`, `wrapper` |
| `document` | `codec.lzw`, `codec.packbits`, `codec.palmdoc`, `codec.huffcdic` |
| `brotli`, `zstd`, `bzip2`, `ppmd` | `codec.brotli`, `codec.zstd`, `codec.bzip2`, `codec.ppmd` |
| `lzma` | `codec.lzma` |
| `fast` | `codec.lz4`, `codec.snappy`, `codec.lzo` |
| `crypto-builtin` | `crypto.builtin` (AES, HMAC-SHA1, PBKDF2, `BuiltInCryptoProvider`) |
| `archive-api` | `archive` (API only) |
| `unix` | `archive.tar`, `archive.cpio`, `archive.ar` |
| `zip` | `archive.zip` |
| `sevenzip` | `archive.sevenzip` |
| `rar` | `archive.rar`, `codec.rar` |
| `iso` | `archive.iso` |
| `cab-wim` | `archive.cab`, `archive.wim`, `codec.lzx`, `codec.xpress` |
| `squashfs` | `archive.squashfs` |
| umbrella | the root package (`ArchiveKodec`, `Codecs`, `Formats`, `Magic`) |

Moves this requires:

- The exceptions and `ExperimentalArchiveImplementation` move from the root to `base`.
- `Codecs` moves from `codec` to the root. Each codec adapter moves into its codec's package.
- `Magic` moves from `archive` to the root.
- The built-in crypto moves from `crypto` to `crypto.builtin`. `CryptoProvider.DEFAULT` moves to
  `BuiltInCryptoProvider`, and `ArchiveOpenOptions.crypto` becomes nullable: null means the
  built-in provider of the format that needs one.
- Snappy's `SnappyFraming` and LZOP's `isLzop` stop being called from `Magic` through internals.
  Each format's matcher uses a public, internal-marked check.

**Internal helpers across modules.** Helpers that several modules need, such as
`ByteArrayBuilder`, the little-endian readers, `LzOutput`, `SourceBuffer` and `DosTime`, become
public and are marked with a new `@InternalArchiveKodecApi` annotation (`RequiresOptIn`, level
ERROR). The ABI dumps list them, and the docs say they carry no compatibility promise.

### D6. First proof

- New modules `archivekodec-base`, `archivekodec-archive-api`, `archivekodec-flate` and
  `archivekodec-unix`, with the same 21 platforms as the core. `archivekodec` depends on them and
  keeps every other package.
- Every new module applies `library.module-template.yaml` and is published next to the core, so
  the core never depends on an unpublished artifact. Stage 3 then adds the BOM, the manifest and
  the mixed-version test.
- A JVM test resolves the classpath of a consumer of `archivekodec-flate` alone, and fails if any
  class from `archive`, `codec.zstd`, `codec.brotli` or the umbrella is reachable.

## Implementation plan

Each step is one or more commits with the full JVM suite green, the ABI dump updated, and a
changelog line.

**Step 1: decoders and encoders (D1, D2 without nullable options).**
1. Add `Decoder` and `Encoder`, and make `Codec` extend both.
2. Split each built-in into a decoder object and an encoder object in its codec package. Keep
   the combined objects for the facade.
3. `CodecRegistry`: add `EMPTY`, `decoder`, `encoder`, `withDecoder`, `withEncoder` and `plus`.
   Deprecate `byFormat` in favor of `Codecs.byFormat`.
4. Tests: registry semantics (`EMPTY`, `plus` precedence, a decoder-only registration has no
   encoder). A reflection test on the JVM checks that no decoder object references an encoder
   class.

**Step 2: format-local defaults and dispatch (D2, D4).**
1. Method bindings in `CodecRegistry` (`withMethod`, `method`), with codec adapters.
2. `ArchiveOpenOptions.codecs` becomes nullable. Each reader gets its own-method set.
   `FormatRegistry.DEFAULT` and `ArchiveKodec` pass the full registry.
3. Per-reader `FORMAT` descriptors with matchers carved out of `Magic`, a `fallback` slot for
   ZIP, and layer specs that decode through the caller's codecs.
4. `FormatRegistry.EMPTY`, `of` and `plus`.
5. Tests: registry and `Magic` agree on every fixture; a TAR-only registry never calls the ZIP
   matcher or footer search (a counting source); a direct `ZipReader` on an LZMA member names
   the missing method; a custom gzip decoder in `options.codecs` is used for the layer.

**Step 3: wire-method bindings (D3).**
1. Add `MethodDecoder` and `MethodInput`.
2. Move ZIP's direct calls (`Inflate` for spans and previews, `ZipLzma`, `PpmdZip`) behind
   bindings, keeping the streaming paths for stored and DEFLATE.
3. Move 7z's coder switch behind bindings keyed by the coder id.
4. Move SquashFS's compressor switch and CAB's MSZIP behind bindings.
5. Tests: every existing reader test still passes; a 7z with a re-bound LZMA method uses the
   replacement; a missing binding gives `ArchiveUnsupportedException` with the method id.

**Step 4: package map (D5).**
1. Add `@InternalArchiveKodecApi` and mark the shared helpers.
2. Move the packages in the D5 table with `git mv` and a scripted rewrite of `package` and
   `import` lines in every module, the tests, the docs, `fuzz/`, the benchmarks and the Swift and
   JS consumers.
3. Add the deprecated exception aliases in the root package.
4. Add a test that parses the source tree and fails if a package holds files mapped to two
   modules, using the D5 table as its data.

**Step 5: first proof (D6).**
1. Create the four modules and move their packages.
2. Fix each compile error by using a contract from D1 to D4, never by widening `internal` without
   the opt-in annotation.
3. Update `jvm-module` so that each module writes its own `module-info` with `requires` and
   `exports`.
4. Add the classpath test, the ABI dumps and the publication of the new modules.

## Step 4 as built

Step 4 found these, which the table above did not foresee:

- **Two more module edges.** Brotli inflates its static dictionary, which ships DEFLATE-packed,
  so `brotli` depends on `flate`. RAR 2.9 blocks may be PPMd var.H, which the RAR unpacker
  decodes with `Ppmd7`, so `rar` depends on `ppmd`. Both are small, and the alternative (a
  second copy of the dictionary or of the model) costs more than the edge.
- **The defaults moved in Step 4, not Step 5.** `CodecRegistry.DEFAULT` and
  `FormatRegistry.DEFAULT` named every module, so the package map could not hold while they
  stayed in `codec` and `archive`. They are now `Codecs.REGISTRY` and `Formats.REGISTRY`.
  `FormatSpec.withDefaultCodecs` is public, because the umbrella builds `Formats.REGISTRY` with
  it.
- **Shared helpers moved down.** `LzOutput` (used by LZMA, zstd, brotli and PPMd) moved to
  `util`, and `LengthLimitedHuffman` (used by DEFLATE, bzip2 and brotli) to `codec.huffman`.
- **Format-specific ciphers moved up.** ZipCrypto and WinZip AES moved to `archive.zip`, and 7z
  AES to `archive.sevenzip`. `crypto` keeps the provider API and two small helpers.
- **`PathGuard.isRootDirectory(entry)`** took an `ArchiveEntry`, so `PathGuard` (in `security`)
  named `archive`. `PathGuard` now takes the name and kind, and the entry form is an extension in
  `archive`.
- **Error mapping.** Adding entry context mapped `InflateException` to `ArchiveFormatException`
  by naming it. A marker interface in `base`, `MalformedInputFailure`, now carries that.
- **ZIP streaming.** ZIP streamed bzip2, zstd and xz members only through the built-in decoders,
  which it named. It now streams through whatever decoder the registry holds for the method,
  unless a method binding owns it. Output is still capped at the declared size and CRC-checked.
- `ModuleMapTest` (JVM) holds the package table and the dependency table and checks both on
  every test run.

## Step 5 as built

- `archivekodec-base`, `-flate`, `-archive-api` and `-unix` hold their packages, platform
  sources included. The core depends on them as exported dependencies, and still holds every
  test except each module's own proof test.
- Each new module has a JVM test that its own classpath reaches none of the other modules'
  classes, and that its own parts work. `archivekodec-flate`'s also reads its `module-info`.
  `integration-tests/module-path` starts Java with all of the jars on the module path, which
  Java refuses when two jars share a package.
- About 150 `internal` declarations crossed a module line. Each became public and marked
  `@InternalArchiveKodecApi`, never public alone. Their members got explicit visibility and
  types, as the explicit API mode requires.
- `ModuleMapTest` now also fails when a file sits in an artifact its package does not map to.
- The klib dumps of the new modules infer their Apple targets on Linux, from what every compiled
  target has. `./kotlin check klibAbi` on macOS confirms them.

## Risks

- **Detection drift.** Moving `Magic` apart could change which format wins on an ambiguous input.
  The agreement test covers the committed fixtures, and the crafted collisions cover ISO and TAR
  with a ZIP or gzip signature at offset 0.
- **ABI churn.** Steps 4 and 5 rewrite most of the dump. The klib dumps for Apple targets cannot
  be regenerated on Linux, so CI on macOS must run `./kotlin check klibAbi` before release.
- **Java callers.** The package moves break Java source with no alias. The changelog lists every
  moved type, old package to new.
