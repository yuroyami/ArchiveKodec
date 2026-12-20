# 1.0 release checklist

Every gate between `main` and 1.0, from the "Done when" of each stage in issue #154 and
design/stage-9-release.md, D7 ("this repository records the result in the release checklist").
Status lives in the issues: [#171](https://github.com/yuroyami/ArchiveKodec/issues/171) tracks them, in the milestones
[1.0.0-beta01](https://github.com/yuroyami/ArchiveKodec/milestone/1) and
[1.0.0](https://github.com/yuroyami/ArchiveKodec/milestone/2). This file says what each gate is and
links its issue; a gate is ticked when its issue closes. #154 is closed in favor of [#171](https://github.com/yuroyami/ArchiveKodec/issues/171).

## Before the beta

The first 1.0 beta, `1.0.0-beta01`, is published so ImageKodec and KitePDF can test against it
while the gates that take calendar time run.

| Item | Issue |
|---|---|
| CI passes on `main` (including the two Apple lanes for M1 and M3) | [#156](https://github.com/yuroyami/ArchiveKodec/issues/156) |
| The release workflow keeps a pre-release version a pre-release (npm `next`, GitHub pre-release) | [#157](https://github.com/yuroyami/ArchiveKodec/issues/157) |
| O8: release secrets | [#158](https://github.com/yuroyami/ArchiveKodec/issues/158) |
| O1: the zstd encoder decision, before the beta since a split changes the modules | [#159](https://github.com/yuroyami/ArchiveKodec/issues/159) |
| Release `1.0.0-beta01`: the first run of the release-candidate workflow (M4's Swift check runs in it) | [#160](https://github.com/yuroyami/ArchiveKodec/issues/160) |

## Waiting on the owner

These need a decision, a secret, a Mac, or someone outside the repository.

| # | Item | Why it waits | Where | Issue |
|---|---|---|---|---|
| O1 | Stage 4: split the zstd encoder into `archivekodec-zstd-encoder`, or accept zstd at 3.58 times its Stage 3 size | A product decision; the cut is measured | design/stage-4-encoder-parity.md, "Awaiting the owner's decision" | [#159](https://github.com/yuroyami/ArchiveKodec/issues/159) |
| O2 | Stage 7: accept the remaining "Refused on read" list as out of scope | Each lacks a permissive reference or a tool to check against, or is a policy choice | design/stage-7-read-everything.md, step 11 | [#166](https://github.com/yuroyami/ArchiveKodec/issues/166) |
| O3 | Stage 8: 30 nights of fuzzing with no open finding | Time; `fuzz.yml` runs nightly, on the 1.0 code from 2026-12-19, so 17 January 2027 at the earliest | design/stage-8-hardening.md | [#161](https://github.com/yuroyami/ArchiveKodec/issues/161) |
| O4 | Stage 8: the independent review, and its findings closed | Commissioned by the owner; `docs/review.md` is the package | docs/review.md | [#162](https://github.com/yuroyami/ArchiveKodec/issues/162) |
| O5 | Stage 8: submit to OSS-Fuzz | The owner's contact address replaces `OWNER_EMAIL` in `fuzz/oss-fuzz/project.yaml` | fuzz/oss-fuzz | [#163](https://github.com/yuroyami/ArchiveKodec/issues/163) |
| O6 | Stage 8: confirm `SECURITY.md`'s response times | They are proposals | SECURITY.md | [#164](https://github.com/yuroyami/ArchiveKodec/issues/164) |
| O7 | Mutation gates | After four stable weekly runs of `mutation.yml` (the fourth on 10 January 2027 at the earliest), set each target's gate in `scripts/mutation-gates.json` | docs/mutation.md | [#165](https://github.com/yuroyami/ArchiveKodec/issues/165) |
| O8 | Release secrets: `NPM_TOKEN`, and a `release` environment with the owner as reviewer | Repository settings | CONTRIBUTING.md, "Release candidates" | [#158](https://github.com/yuroyami/ArchiveKodec/issues/158) |
| O9 | First release-candidate runs: the beta, then `1.0.0-rc1` | Needs O8; the first run is Stage 9 step 6's evidence | .github/workflows/release-candidate.yml | [#160](https://github.com/yuroyami/ArchiveKodec/issues/160) (the beta), [#170](https://github.com/yuroyami/ArchiveKodec/issues/170) |
| O10 | ImageKodec and KitePDF build and pass against the candidate, on the lean modules | Their repositories | design/stage-9-release.md, D7 | [#169](https://github.com/yuroyami/ArchiveKodec/issues/169) |
| O11 | The go for 1.0 | After every line here | design/stage-9-release.md, step 8 | [#170](https://github.com/yuroyami/ArchiveKodec/issues/170) |

## Needs macOS

Linux cannot link Apple frameworks or produce the Apple klib dumps. CI's two Apple lanes and the
release-candidate workflow run on macOS; only M2's Compression framework part needs a Mac session.

| # | Item | Command | Issue |
|---|---|---|---|
| M1 | Apple klib ABI dumps checked, not inferred | `./kotlin check klibAbi` (the `apple` CI lane runs it) | [#156](https://github.com/yuroyami/ArchiveKodec/issues/156) |
| M2 | `archivekodec-accel-apple` (Stage 5). Its libz part is written and compiles on Linux (`platform.zlib`); its tests run in the `apple` CI lane. Its Compression framework part needs a Mac | design/stage-5-speed.md | [#168](https://github.com/yuroyami/ArchiveKodec/issues/168) |
| M3 | Swift package tests, including `testFailuresHaveTheirKind` | `swift test --package-path integration-tests/swift-package` (the `apple` CI lane) | [#156](https://github.com/yuroyami/ArchiveKodec/issues/156) |
| M4 | The Swift consumer of the candidate | `integration-tests/install-check/run.py swift` (in the candidate workflow) | [#160](https://github.com/yuroyami/ArchiveKodec/issues/160) |

## Done, with evidence

| Gate | Evidence |
|---|---|
| Stages 1 to 3, 5 and 6 | Closed in their design files (Stage 3 except O10, Stage 5 except M2) |
| Stage 8 steps 1 to 4 | design/stage-8-hardening.md progress; `extractTo` tests on JVM and linuxX64; `docs/mutation.md` with no surviving mutant in a limit check (bzip2, LZFSE, limits) |
| Stage 8: provenance action pinned | publish.yml and release-candidate.yml pin `actions/attest-build-provenance` to `e8998f9` (v2.4.0) |
| Stage 9 step 1, API frozen | `docs/api-stability.md`; `ArchiveKodecSpi` and `SpiVersion` |
| Stage 9 step 2, facades match | `docs/facades.md` from `facades.toml`, checked in CI; `FacadeParityTest`, `JsExportsTest`, the npm consumer |
| Stage 9 step 3, npm subpaths | `npm-bundles/run.py`: `archivekodec/zlib` alone 527 KiB against 3,871 KiB for the root, no ZIP or zstd code, one runtime for two subpaths |
| Stage 9 step 4, Swift products | Decided: `ArchiveKodecKit` and `ArchiveKodecIo` (see design/stage-9-release.md); custom-framework recipe in `docs/swift.md`; built only on a Mac (M3, M4) |
| Stage 9 step 5, docs | `docs/modules.md`, `docs/threads.md` with `Threads:` lines in the KDoc, `docs/migrating.md`, `docs/speed.md` |
| Stage 9 step 6, install checks | The workflow and `install-check/run.py`; the npm consumer passes against the packed module; the run itself is O9 |
| Info-ZIP's piped ZIP64 archives ([#167](https://github.com/yuroyami/ArchiveKodec/issues/167)) | Kept refused, as by `unzip`, 7-Zip, bsdtar, Python and `java.util.zip`; documented in `docs/formats.md` |
| M5, size-probe JVM row | Recorded again on 2026-12-19 (15d3132) from CI run 50448272510, R8 against `android-37.2`'s `android.jar`; the same sizes measured locally |
| Tests at the branch head | JVM 1,668 (umbrella, io, parallel); JS 1,451; wasmJs 1,405; wasmWasi 1,440 on Node 26 |
