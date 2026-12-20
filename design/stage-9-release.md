# Stage 9: API, distribution and release

Issue #154, Stage 9. Done when 1.0 is released: the API is frozen, the facades match, every
distribution channel installs cleanly from its real registry, the consumers build against the
release candidate, and the docs cover every module.

## Where it is

- Published to Maven Central (0.2.0) with a BOM (`scripts/bom.py`); a Swift package
  (`integration-tests/swift-package`) and an npm package built from `archivekodec-js`, both
  checked locally but not published.
- `Codec`, `Encoder`, `Decoder` and `ArchiveReader` are `@SubclassOptInRequired(
  ExperimentalArchiveImplementation::class)`: callers use them freely, implementers opt in.
  Cross-module contracts (`MethodDecoder`, the registry, `LzOutput`) are
  `@InternalArchiveKodecApi` and published, since modules ship separately.
- Facades: Kotlin (`ArchiveKodec`), Java (`docs/java.md`), Swift (`docs/swift.md`), JS
  (`archivekodec-js/src/JsExports.kt`, `docs/javascript.md`). They were written at different
  times and differ in names, defaults and error types.
- JVM ABI dumps in `api/`, klib dumps checked in (with hand-edited entries for Apple targets,
  so `klibAbi` must be checked on macOS).

## Design

### D1. What 1.0 freezes

- **Stable:** everything public without an opt-in annotation, in every published module. From
  1.0, binary compatibility is checked by the ABI dumps on every PR, and a removal or signature
  change needs a major version.
- **Implementation interfaces:** `Codec`, `Encoder`, `Decoder` and `ArchiveReader` keep
  `@SubclassOptInRequired`, renamed `ArchiveKodecImplementationApi`, with the rule written in
  its KDoc: calling is stable; implementing may need source changes in a minor version, because
  members are added with defaults. This is the "state what remains experimental" branch of the
  issue, chosen because adding members to these interfaces is how new options land.
- **Cross-module contracts:** `@InternalArchiveKodecApi` declarations become a versioned
  surface, `ArchiveKodecSpi` (annotation and package `io.github.yuroyami.archivekodec.spi`):
  stable within a major version for modules of the same release, documented for third-party
  codecs in `docs/extending.md`, and covered by the ABI dumps like the rest. Modules of
  different versions are not mixed; the BOM pins them, and each module checks at registration
  that its SPI version matches `base`'s and fails with both versions named.
- **Experimental:** anything still marked `@ExperimentalArchiveKodecApi` at 1.0 is listed in
  `docs/api-stability.md` with the reason and the target version.

### D2. Facade parity

A table in `docs/facades.md`, generated from a single `facades.toml`, of every operation
(compress, decompress, stream encode and decode, sniff, list, read entry, extract, write each
format, options and limits) with its name in each facade. A test per facade
(`FacadeParityTest` on JVM for Kotlin and Java, `web-tests` for JS, the Swift package tests)
reads the same TOML and calls each operation on the same fixtures, checking the same results
and the same error kinds (format, unsupported, limit, password, I/O). The rules that differ
by language (exceptions vs JS errors with a `kind`, Swift `throws` with an `ArchiveKodecError`
enum) are mapped one to one.

### D3. npm

One package, `archivekodec`, ESM only, with subpath exports generated from `modules.toml`:
`archivekodec/zlib`, `/gzip`, `/zip`, `/tar`, `/zstd`, `/brotli`, ... Each subpath imports its
module's compiled JS directly, never the umbrella, and the root re-exports everything. Kotlin/JS
emits one file per module (`per-module` granularity) so the subpaths share one Kotlin runtime
file. Bundle tests (esbuild and Rollup) check that (a) importing `archivekodec/zlib` alone
bundles no zip or zstd code, by size and by a marker string, and (b) importing two subpaths
includes the runtime once. TypeScript declarations per subpath.

### D4. Swift

Two SwiftPM products from XCFrameworks attached to the GitHub release: `ArchiveKodec` (all
modules) and `ArchiveKodecCodecs` (codecs only). Each is one Kotlin framework, since two Kotlin
frameworks cannot share a runtime; `docs/swift.md` gives the recipe for building a custom
framework from chosen modules with an `export` list.

### D5. Docs

- `docs/modules.md`: which artifacts for which job, with the size of each profile from the
  size probes.
- Migration guides: `java.util.zip`, Apache Commons Compress, pako, fflate, JSZip,
  ZIPFoundation, each mapping their common calls to ours.
- Performance and size pages per platform (`docs/speed.md` from Stage 5, size probes from
  Stage 3).
- Thread safety and ownership per public type, in KDoc and a summary page: codecs and readers
  are stateless or immutable and shareable; sessions, stream readers and writers are
  single-threaded and own what they open; sources passed in remain the caller's.

### D6. Install checks

A release-candidate workflow publishes to Maven Central staging (not released) and a GitHub
pre-release with the XCFrameworks, then a clean consumer for each (Gradle and Maven projects
using the BOM, an npm project with Node and a bundler, a SwiftPM project per XCFramework)
resolves only from those, with `~/.m2` and the npm cache empty, and runs a smoke test. The npm
consumer installs the packed tarball itself, because npm never accepts a version twice: a
candidate staged on the registry would use up its version if a check failed. Promotion to the
release happens only after all pass, and publishes that same tarball.

### D7. Consumers

ImageKodec and KitePDF build and pass their tests against the release candidate, using the
lean modules they need (`flate` and `document` for KitePDF; `flate`, `fast` and the LZW codecs
for ImageKodec). Their branches live in their own repositories; this repository records the
result in the release checklist.

## Plan

1. **API audit** (M): every public declaration reviewed for name, nullability, defaults and
   KDoc; the SPI annotation and package moves (D1); `docs/api-stability.md`.
2. **Facade parity** (M): `facades.toml`, the generated page, the parity tests, the fixes.
3. **npm subpaths** (M): per-module JS output, generated exports, bundle tests (D3).
4. **Swift products** (M): two XCFrameworks, the release asset workflow, the recipe (D4).
5. **Docs** (M): D5.
6. **Install checks** (M): the release-candidate workflow (D6), run against a `1.0.0-rc1`.
7. **Consumer checks** (S): D7, by the owner or in those repositories.
8. **Release 1.0**: owner's go, after Stages 0 to 8 are closed on their evidence.

## Progress

- **Step 1** (this branch): `ArchiveKodecSpi` and `SpiVersion` in `archivekodec-base`,
  `ArchiveKodecImplementationApi`, each registrar's version check, `docs/api-stability.md`.
- **Step 2** (this branch): `facades.toml` and `scripts/facades.py`, which renders
  `docs/facades.md` and checks it in the portable CI lane. `ArchiveException.kind`
  (`ArchiveErrorKind`) is the one mapping of failures; the JavaScript exports copy it onto the
  thrown `Error` as a lower-case string. The parity checks: `FacadeParityTest` (JVM: every
  `jvm` member resolves, the kinds match the enum, the fixtures fail with the same kinds),
  `JsExportsTest` and the npm consumer (every `js` name is exported, the same fixtures), and
  `DataTests.testFailuresHaveTheirKind` in the Swift package, which needs a Mac to run.
  Swift uses the exported Kotlin enum rather than a separate `ArchiveKodecError`, so the kinds
  cannot drift. Gaps the table records: JavaScript has no streaming, `readEach` or folder
  extraction; `extractTo` is a suspending Kotlin call.
- **Step 3** (this branch): the subpaths are the `npm` names in `modules.toml`, each with a
  facade file in `archivekodec-js/src/subpaths` (package `js.subpath.<name>`: an exported
  package named like a root function clashes with it). Kotlin/JS already writes one ES module
  per source file, so `scripts/js_package.py` only writes each subpath's entry and its line of
  `exports`, and makes each per-file `.d.mts` stand alone (imports of `Archive`, `Entry` and
  `ZipMember`, and `export {}` so the helper types stay private). `npm-bundles/run.py`, in the
  portable lane: with esbuild 0.25.0 and Rollup 4.30.1, `archivekodec/zlib` alone is 527 and
  570 KiB against 3,871 and 4,169 KiB for the root, holds no `ZIP: ` or `zstd: ` string, and
  `zlib` with `zstd` has one Kotlin runtime. `SubpathsTest` (Kotlin/JS) and the npm consumer
  check each subpath.
- **Step 6** (this branch, not yet run): `.github/workflows/release-candidate.yml`,
  `scripts/stage.py` (a `USER_MANAGED` Central deployment: bundle, upload, publish, drop) and
  `integration-tests/install-check/run.py` (Gradle and Maven with the BOM, npm with esbuild,
  SwiftPM). The npm consumer passes here against the packed module; the Gradle and Maven
  consumers run in CI's `versions` job against Maven Local, since publishing needs the Android
  SDK; the Swift consumer and the workflow itself need a Mac and the owner's secrets
  (`NPM_TOKEN` is new) and `release` environment. The first run against `1.0.0-rc1` is the
  step's evidence.
- **Step 4** (decided; built only on a Mac): the 1.0 products stay `ArchiveKodecKit`
  (everything) and `ArchiveKodecIo` (everything plus `archivekodec-io`), in place of D4's
  `ArchiveKodec` and `ArchiveKodecCodecs`. A Swift module named `ArchiveKodec` is hidden by the
  `ArchiveKodec` type it holds (docs/swift.md), and a codecs-only product needs a module that
  depends on every codec module and nothing else; it can come in a minor release without
  breaking anyone, and `docs/swift.md` gives the recipe for any such framework meanwhile.
  `release-candidate.yml` attaches both zips. design/release-checklist.md lists the Mac checks.
- **Step 5**: `docs/modules.md` (with the size-probe numbers), `docs/threads.md` and its
  `Threads:` line in the KDoc of each shared or single-threaded type, and `docs/migrating.md`
  (java.util.zip, Commons Compress, pako, fflate, JSZip, ZIPFoundation). Speed per platform
  stays `docs/speed.md` from Stage 5.
