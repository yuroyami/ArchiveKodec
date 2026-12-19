# 1.0 release checklist

Every gate between this branch and 1.0, from the "Done when" of each stage in issue #154 and
design/stage-9-release.md, D7 ("this repository records the result in the release checklist").
Each line says where it stands, the evidence, and who or what it waits on. Tick a line by
replacing its status with the date and the evidence.

Status at commit `a6545cf` and after, branch `claude/zealous-feynman-svk7bp`.

## Waiting on the owner

These need a decision, a secret, a Mac, or someone outside the repository.

| # | Item | Why it waits | Where |
|---|---|---|---|
| O1 | Stage 4: split the zstd encoder into `archivekodec-zstd-encoder`, or accept zstd at 3.58 times its Stage 3 size | A product decision; the cut is measured | design/stage-4-encoder-parity.md, "Awaiting the owner's decision" |
| O2 | Stage 7: accept the remaining "Refused on read" list as out of scope | Each lacks a permissive reference or a tool to check against, or is a policy choice | design/stage-7-read-everything.md, step 11 |
| O3 | Stage 8: 30 nights of fuzzing with no open finding | Time; `fuzz.yml` runs nightly | design/stage-8-hardening.md |
| O4 | Stage 8: the independent review, and its findings closed | Commissioned by the owner; `docs/review.md` is the package | docs/review.md |
| O5 | Stage 8: submit to OSS-Fuzz | The owner's contact address replaces `OWNER_EMAIL` in `fuzz/oss-fuzz/project.yaml` | fuzz/oss-fuzz |
| O6 | Stage 8: confirm `SECURITY.md`'s response times | They are proposals | SECURITY.md |
| O7 | Mutation gates | After four stable weekly runs of `mutation.yml`, set each target's gate in `scripts/mutation-gates.json` | docs/mutation.md |
| O8 | Release secrets: `NPM_TOKEN`, and a `release` environment with the owner as reviewer | Repository settings | CONTRIBUTING.md, "Release candidates" |
| O9 | First release-candidate run, `1.0.0-rc1` | Needs O8; its run is Stage 9 step 6's evidence | .github/workflows/release-candidate.yml |
| O10 | ImageKodec and KitePDF build and pass against the candidate, on the lean modules | Their repositories | design/stage-9-release.md, D7 |
| O11 | The go for 1.0 | After every line here | design/stage-9-release.md, step 8 |

## Needs a Mac

Linux cannot link Apple frameworks or produce the Apple klib dumps.

| # | Item | Command |
|---|---|---|
| M1 | Apple klib ABI dumps checked, not inferred | `./kotlin check klibAbi` (the `apple` CI lane runs it) |
| M2 | `archivekodec-accel-apple` (Stage 5) | design/stage-5-speed.md |
| M3 | Swift package tests, including `testFailuresHaveTheirKind` | `swift test --package-path integration-tests/swift-package` |
| M4 | The Swift consumer of the candidate | `integration-tests/install-check/run.py swift` (in the candidate workflow) |
| M5 | `size-probes/baseline.json` JVM row re-recorded | Needs the Android SDK as well |

## Done on this branch, with evidence

| Gate | Evidence |
|---|---|
| Stages 1 to 3, 5 and 6 | Closed in their design files (Stage 3 except O10, Stage 5 except M2) |
| Stage 8 steps 1 to 4 | design/stage-8-hardening.md progress; `extractTo` tests on JVM and linuxX64; `docs/mutation.md` with no surviving mutant in a limit check (bzip2, LZFSE, limits) |
| Stage 8: provenance action pinned | publish.yml pins `actions/attest-build-provenance` to `e8998f9` (v2.4.0) |
| Stage 9 step 1, API frozen | `docs/api-stability.md`; `ArchiveKodecSpi` and `SpiVersion` |
| Stage 9 step 2, facades match | `docs/facades.md` from `facades.toml`, checked in CI; `FacadeParityTest`, `JsExportsTest`, the npm consumer |
| Stage 9 step 3, npm subpaths | `npm-bundles/run.py`: `archivekodec/zlib` alone 527 KiB against 3,871 KiB for the root, no ZIP or zstd code, one runtime for two subpaths |
| Stage 9 step 4, Swift products | Decided: `ArchiveKodecKit` and `ArchiveKodecIo` (see design/stage-9-release.md); custom-framework recipe in `docs/swift.md`; built only on a Mac (M3, M4) |
| Stage 9 step 5, docs | `docs/modules.md`, `docs/threads.md` with `Threads:` lines in the KDoc, `docs/migrating.md`, `docs/speed.md` |
| Stage 9 step 6, install checks | The workflow and `install-check/run.py`; the npm consumer passes against the packed module; the run itself is O9 |
| Tests at the branch head | JVM 1,668 (umbrella, io, parallel); JS 1,451; wasmJs 1,405; wasmWasi 1,440 on Node 26 |
