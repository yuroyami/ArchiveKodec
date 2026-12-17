# Stage 3: the physical module split

Issue #154, Stage 3. Stage 1 drew the boundaries inside one artifact and split out `base`,
`flate`, `archive-api` and `unix`. Stage 3 splits out the rest, so a consumer carries only the
codecs and formats it uses.

**Done when**, all in CI:

1. Staged consumers resolve the expected artifacts: a plain JVM zlib app has no archive parser
   on its classpath, and a basic ZIP app has no brotli, PPMd or LZMA classes.
2. The linked sizes of the empty, zlib, ZIP and facade profiles stay under budgets, and changing
   a budget needs a before and after report.
3. An unused Kotlin/JS dependency costs nothing over the empty baseline, a reader-only profile
   registers no encoder, and a TAR-only registry runs no ZIP probe.
4. The full ZIP profile reads fixtures for all seven methods and encrypted archives, and the
   basic profile reports the exact missing module.

## Where it is

- Seven library modules: `base`, `flate`, `archive-api`, `unix`, the core `archivekodec`
  (every other codec and format, and the facade), `io` and `crypto` (platform crypto).
- Packages already map one to one onto the target modules (`ModuleMapTest` holds the table), so
  a split is a move of directories, not of files between packages.
- Each `module.yaml` is about 200 lines, nearly all of it per-platform module names that repeat
  the artifact name. The `jvm-module`, `abi-check` and `dokka` plugin settings repeat the
  dependency list.

## Design

### D1. One manifest

`modules.toml` at the root lists each published library module: its directory, artifact id,
description, POM name, Android namespace, JVM module name, dependencies (with `exported`), and
the packages it holds. `scripts/modules.py` generates each `module.yaml` from it and the
template, and `--check` fails when a generated file is stale (run in CI). `ModuleMapTest` reads
the package and dependency tables from the manifest instead of holding its own copy. The
umbrella, `io`, `crypto` and `js` stay hand-written where they carry settings the generator does
not model, but their dependency lists come from the manifest too.

### D2. The modules

| Artifact | Packages (`io.github.yuroyami.archivekodec.` omitted) | Depends on |
|---|---|---|
| `archivekodec-document` | `codec.lzw`, `codec.packbits`, `codec.palmdoc`, `codec.huffcdic` | base |
| `archivekodec-brotli` | `codec.brotli` | base, flate (the static dictionary) |
| `archivekodec-brotli-encoder` (Stage 4, D5) | `codec.brotli.encoder` | base, flate, brotli |
| `archivekodec-zstd` | `codec.zstd` | base |
| `archivekodec-bzip2` | `codec.bzip2` | base |
| `archivekodec-ppmd` | `codec.ppmd` | base |
| `archivekodec-lzma` | `codec.lzma` | base |
| `archivekodec-fast` | `codec.lz4`, `codec.snappy`, `codec.lzo` | base |
| `archivekodec-crypto-builtin` | `crypto.builtin` (with its platform sources) | base |
| `archivekodec-zip` | `archive.zip` | archive-api, flate, crypto-builtin |
| `archivekodec-sevenzip` | `archive.sevenzip` | archive-api, lzma, crypto-builtin |
| `archivekodec-rar` | `archive.rar`, `codec.rar` | archive-api, ppmd, crypto-builtin |
| `archivekodec-iso` | `archive.iso` | archive-api, flate |
| `archivekodec-cab-wim` | `archive.cab`, `archive.wim`, `codec.cabwim`, `codec.lzms`, `codec.lznt1` (Stage 6), `codec.lzx`, `codec.quantum`, `codec.xpress` | archive-api, flate |
| `archivekodec-squashfs` | `archive.squashfs` | archive-api, flate, lzma, fast, zstd |
| `archivekodec-lzfse` (Stage 7, step 10) | `codec.lzfse` | base |
| `archivekodec-xar` (Stage 7, step 10) | `archive.xar` | archive-api, flate, bzip2, lzma, lzfse |
| `archivekodec-lha` (Stage 7, step 10) | `archive.lha` | archive-api |
| `archivekodec-rpm` (Stage 7, step 10) | `archive.rpm` | archive-api, unix (the cpio stream parser), flate, bzip2, lzma, zstd |
| `archivekodec-dmg` (Stage 7, step 10) | `archive.dmg` (UDIF and HFS+) | archive-api, flate, bzip2, lzma, lzfse |
| `archivekodec` (umbrella) | root package: `ArchiveKodec`, `Codecs`, `Formats`, `Magic`, layers | all of the above, exported |

The umbrella keeps its coordinates and exports every module, so today's consumers see no
change. Where a compile error shows an edge the table lacks, the fix is a contract from Stage 1
(a registry, a method binding, a format spec) or an `@InternalArchiveKodecApi` helper moved
down to `base`, never a new edge, unless the edge is recorded here with its reason.

### D3. Failure names the module

A reader that meets a method its registry lacks lists the entry and throws
`ArchiveUnsupportedException` on read. Its message names the format, the method and the
artifact to add (`io.github.yuroyami:archivekodec-zstd`), from one table in `base`
(`MethodModules`) keyed by codec id, and says "not implemented" for a method no module
implements. ZIP, 7z, SquashFS and CAB already route through registries; their missing-method
messages move to the table.

### D4. Composition

Lean consumers build registries from the module objects, in Kotlin and in Java alike:
`CodecRegistry.EMPTY.withDecoder(ZstdDecoding)`, `FormatRegistry.of(ZipReader.FORMAT)`, and
each format module exposes a `METHODS` registry and a `FORMAT` spec. A Java test composes a
ZIP-and-zstd reader through those static members, with no reflection and no DSL. Each codec
module gets a `<Name>Codecs` object listing its decoders and encoders, for registry building.

### D5. Versions

- Every module publishes from one revision under one version (the template already does).
- `archivekodec-bom`: a POM-only artifact whose `dependencyManagement` pins every module, if the
  toolchain publishes POM-only modules; else generated by `scripts/modules.py` and published
  from CI.
- `docs/` gets a version catalog example.
- CI builds a consumer with a deliberately mixed version (one module one release behind) and
  checks the umbrella's metadata pins exact sibling versions, so the mix is resolved upward or
  rejected, never silently linked.

### D6. Proof

- Each new module gets the Stage 1 proof test: its classpath reaches no class of a module it
  does not depend on, and its own parts work.
- `size-probes` gains a basic-ZIP profile and budgets per profile in a checked-in file; the
  existing 5% growth check reads them, and the report prints before and after.
- A JVM test runs the basic ZIP profile (`archivekodec-zip` alone) over the seven-method
  fixtures and checks each missing method names its artifact; the full profile reads them all.
- The module-path integration test covers every jar.

## Plan

1. **Manifest and generator** (D1). Generate today's seven modules' YAML byte-for-byte
   equivalent (no behavior change), switch `ModuleMapTest` to the manifest.
2. **Codec modules** (D2): document, bzip2, zstd, ppmd, lzma, fast, brotli, crypto-builtin, one
   commit each where possible, each with its proof test and ABI dump.
3. **Format modules** (D2): iso, rar, cab-wim, squashfs, sevenzip, zip.
4. **Failure and composition** (D3, D4), with the Java test.
5. **Versions** (D5): BOM, catalog example, mixed-version check.
6. **Proof** (D6): staged classpaths, size budgets, basic and full ZIP profiles.

### Progress

- **Step 1 is done.** `modules.toml` holds the package and dependency tables, and the directory,
  POM name, JVM module name and description of each split module. `scripts/modules.py` writes
  the four split modules' YAML byte-for-byte as it was, and the umbrella's dependency list and
  `requires`; `--check` runs in the portable CI lane. `ModuleMapTest` reads the manifest (a
  negative run, brotli without `flate`, fails as it should). The CI, Android-device,
  module-path, fuzz and publish scripts take their module lists from the manifest too, so a new
  module is one manifest table plus `project.yaml`. The step generates five files, not seven: the
  umbrella's own settings, `io`, `crypto` and `js` stay hand-written, as D1 allows.

- **Step 2 is done.** `archivekodec-document`, `-brotli`, `-zstd`, `-bzip2`, `-ppmd`, `-lzma` and
  `-fast` hold their packages, with a proof test each: no other module's class is reachable,
  every codec round-trips through the module's object and a registry built from it, and the jar
  describes its JVM module. `crypto-builtin`, the one codec-layer module with platform sources,
  moves first in step 3, beside its two users, ZIP and 7z.

  Decisions:
  - D4's per-module objects came with the move, not in step 4, because without them a module on
    its own has no public way in: the codec objects are `@InternalArchiveKodecApi`. They are
    `DocumentCodecs` (in a new `codec.document` package), `BrotliCodecs`, `ZstdCodecs`,
    `Bzip2Codecs`, `PpmdCodecs`, `LzmaCodecs`, `FastCodecs` (in `codec.fast`) and, for the
    module split in Stage 1, `FlateCodecs`. `ModuleCodecsTest` checks they are the `Codecs`
    members.
  - RAR drives PPMd var.H through a narrow `RarPpmd`/`RarPpmdCoder` pair, so the model, its heap
    and its coders stay internal to `archivekodec-ppmd`. The PPMd tests observe restarts and
    cut-offs through a `PpmdModelStats` interface, not the heap.
  - The umbrella's tests keep testing the codecs: the helpers they reach are
    `@InternalArchiveKodecApi` public, like Stage 1's.

- **Step 3 is done.** `archivekodec-crypto-builtin` (with its platform sources), `-zip`,
  `-sevenzip`, `-rar` (with `codec.rar`), `-iso`, `-cab-wim` (CAB, WIM, LZX, XPRESS) and
  `-squashfs` hold their packages. The umbrella keeps only the root package. Each module has a
  proof test: no module outside its closure is reachable, its readers run alone (ZIP round-trips
  an AES archive through `FormatRegistry.of(ZipReader.FORMAT)`; the read-only formats detect and
  list nothing in junk, since no fixture travels with them) and its jar describes its JVM module.

  Decisions:
  - The core's tests stay where they are, with their fixtures. The helpers they reach
    (`ZipCrypto`, `ZipFormat`, `ConstantTimeAes`, `HmacSha1`, `SevenZipAes`) are
    `@InternalArchiveKodecApi` public, as Stage 1 did. `folderDecodes` on the CAB and 7z readers
    is `@InternalArchiveKodecApi` with a private setter. Two exceptions, to keep internals
    internal: RAR's VM switch is a one-property `RarVmTesting` object rather than an open
    `RarFilter`, and the AES layer tests (S-box, inverse layers) moved into
    `archivekodec-crypto-builtin`'s own tests.

Out of reach here: moving ImageKodec and KitePDF onto the new modules (other repositories), and
running the size probes for Apple targets.

- **Step 4 is done.** `MethodModules` in `base` maps each codec id to its artifact and module
  object; ZIP (`ZipReader` and `ZipStreamReader`) and 7z build their missing-method messages
  from it, and a method no module implements stays "not supported". SquashFS and CAB need no
  message: their modules depend on every codec they bind, so their registries are never short.
  Each `<Name>Codecs` object gained `register(registry)`, which adds its codecs with the ZIP, 7z
  and SquashFS bindings the umbrella had, and `Codecs.REGISTRY` is now STORE folded through the
  eight registrations. Tests: `ModuleCodecsTest` checks each registration binds exactly the
  umbrella's wire methods for its codecs and that together they cover all of them;
  `ZipMethodModulesTest` checks the message for each of the five methods outside the ZIP
  module, in both ZIP readers, and that adding the registration reads the member; `SevenZipTest`
  does the same for DEFLATE, Deflate64, bzip2 and PPMd coders; `ZipAloneTest` checks the
  message on the ZIP module's own classpath; and `JavaInteropSmoke.moduleComposition` builds a
  ZIP-and-zstd reader from `ZstdCodecs.register(ZipReader.METHODS)` in Java.

- **Step 5 is done.** The toolchain has no POM-only module (its product types are libraries and
  apps), so `scripts/bom.py` writes `archivekodec-bom`: a POM whose `dependencyManagement` pins
  each published module and each platform artifact (460 entries, from `modules.toml` and each
  module's platform list), with the POM details from the module template. `install` signs it into
  Maven Local; `central` signs it and uploads it through the Central Portal API, and the
  `Publish` workflow runs both. `docs/index.md` gains a version catalog example and the Maven
  setup.

  Decisions:
  - The published metadata asks for siblings with a plain `requires` (Gradle) and a plain
    version (Maven); the toolchain offers no `strictly`. Gradle resolves a mix upward. Maven
    takes the nearest version, so a module pinned older in the consumer's POM would win
    silently; the docs tell Maven users to import the BOM and add `requireUpperBoundDeps`, and
    the check proves that rule rejects the mix. That is D5's "resolved upward or rejected".
  - No earlier release has split modules, so the "one release behind" module is synthetic:
    `archivekodec-zstd` copied as 0.0.1 with its dependencies left at the release.
  - The check runs in its own CI job, `versions`, not the portable lane: publishing every module
    builds every platform's artifacts, sources and docs, which would overrun the lane's 45
    minutes. Verified here by publishing from a copy without the Android target (this machine
    has no accepted Android SDK license): 438 artifacts pinned, Gradle with and without the BOM
    upward, Maven with the BOM at one version across 19 modules, and the enforcer rejecting
    zstd 0.0.1 beside the umbrella; a POM edited to ask for an older sibling fails the check.


- **Step 6 is done.** Every module from steps 2 and 3 has its proof test. `size-probes` has a
  basic-zip probe, a consumer of `archivekodec-zip` alone; `baseline.json` holds the budget of
  every probe on every platform, the growth check reads it, and the report prints the baseline's
  size before the new one. The basic-zip probe also runs with `-verbose:class` and fails when a
  class comes from outside `archivekodec-zip` and the modules it uses. `ZipAloneTest` is the basic
  ZIP profile: STORE and DEFLATE read, and each of the five methods of other modules names its
  artifact and registration; `ZipMethodModulesTest` and `ZipStreamedMethodsTest` are the full
  profile. The module-path check now puts every published jar on the path (20 named modules and
  the crypto jar, with kotlinx-io and coroutines for io) and checks each named module from the
  manifest; it had still expected `BuiltInCryptoProvider` in the core.

  Decisions:
  - The first measurement showed the split costing the zip probe 9.8 KB of dex: `MethodModules`
    built its table with `buildMap`, which brought Kotlin's map builder into every ZIP consumer.
    A `when` replaced it; the cost is now 1.8 KB, the message strings. Measured against the
    commit before the split (153dc8f), full is within 1% (547,940 then, 552,452 now); the rest
    of its growth over the Stage 1 baseline is Stage 2's streaming. The baseline was recorded
    again with that note in `size-probes/README.md`.

  - Done-when 3 had no check of its own. `ModuleCodecsTest.readerOnlyProfilesRegisterNoEncoder`
    checks that the ZIP and 7z readers' own registries hold decoders and no encoder, and the size
    probes build `unused-js` (depends on the umbrella, never calls it) and `none-js` (no
    dependency) and fail unless they match: 2,005 gzipped bytes each. The TAR-only registry
    check is Stage 1's `FormatCompositionTest`.

Stage 3 is done, except moving ImageKodec and KitePDF to the lean modules, which happens in
those repositories.
