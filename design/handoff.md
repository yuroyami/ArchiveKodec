# Handoff: road to 1.0 (19 December 2026, 19:50 UTC)

Read `CLAUDE.md` and `CONTRIBUTING.md` first, above all "Symbolic links in tests". Before deleting
anything, check it for links with `find -type l`, then delete with `find -type f -delete` and
remove the empty directories. Never use `rm -rf` or `File.deleteRecursively()` on a directory that
may hold links.

## Where things stand

- **Tracking:** issue #171 has the checklist, with milestones `1.0.0-beta01` and `1.0.0`.
  `design/release-checklist.md` links each gate to its issue. #154 is closed.
- **Branches:** `main` and `claude/zealous-feynman-svk7bp` match at `fd1ee5e`, plus this file on
  the branch only. The owner asked to push straight to `main` as fast-forwards, with no pull
  requests, and to keep the branch in sync.
- **CI:** run 14 (`50530280096`, at `fd1ee5e`) is the first run with every fix. Watching it is
  issue #156.

## Run 14: what to check

Run 12 (`ef51637`) passed 13 of 16 jobs. Run 14 should show:

| Job | Expected | If it fails |
|---|---|---|
| Android API 21 emulator | Run 14: API 21 **aborted** (dalvikvm "Aborted", no message) right after the WIM golden test printed. The runner now prints `Running <Class.method>` before each test, and `run.py` shows the last lines plus `adb logcat` when no summary appears, so run 15 names the test and the reason. Likely a native stack overflow or out-of-memory abort in ART 5.0. | Fix the named test or the runner, not the heap. |
| Android API latest emulator | Passed in run 14 at 512 MiB, skipping `EncoderLevelsTest.largeLzmaLevels` | `integration-tests/android-device/run.py` (`SKIPPED_ON_DEVICE`) and `Runner.java`. API 36's dalvikvm crashes on start with `-Xmx1g`, so don't raise the heap. |
| Apple builds, klib ABI and Swift consumers (`apple-swift`) | The Swift consumer runs first, about 30 minutes in | `scripts/apple_frameworks.py` now re-exports every repository module (`"export": ["*"]`). This has never been linked. Possible problems: Objective-C name clashes between modules, which change the Swift names used in `integration-tests/swift-consumer/CoreSmoke.swift` and `IoSmoke.swift`; `verify_header` selectors; header size. After that come 21 platform builds (about 105 minutes), `klibAbi`, the release frameworks, `swift-package/package.py` and `swift test`, none of which has passed on CI yet. |
| Apple tests in macOS and the simulators (`apple`) | Pass in about 2 hours 15 minutes (180-minute limit) | All of these tests passed in runs 10 and 12. |
| Everything else | Pass, as in run 12 | Benchmarks: the gate is in `benchmarks/run.py`; see `docs/benchmarks.md`. |

How to read a failure:

```bash
gh api "repos/yuroyami/archivekodec/actions/runs/<run>/jobs?per_page=100" --jq '.jobs[] | "\(.id) \(.conclusion) \(.name)"'
gh api repos/yuroyami/archivekodec/actions/jobs/<job>/logs > <scratchpad>/<job>.log
```

`ci.yml` runs one CI run at a time. A push replaces the pending run, but not the one in progress.
When the running run carries a fault that a newer commit already fixes, cancel it:
`gh api -X POST repos/yuroyami/archivekodec/actions/runs/<id>/cancel`. Commits for CI fixes say
`Refs #156`. Close #156 when one run on `main` is green.

## Open issues

- **Beta (`1.0.0-beta01`):**
  - #156: CI green, in progress.
  - #158: the owner adds the `NPM_TOKEN` secret and a `release` environment with a required reviewer.
  - #159: the owner decides whether to split the zstd encoder into its own module.
  - #160: release the beta once those three are done. Run the `Release candidate` workflow with
    `1.0.0-beta01`. A version with a `-` stays a pre-release (npm `next`, GitHub pre-release).
    The npm name `archivekodec` is still unclaimed.
- **1.0:**
  - #161: 30 nights of fuzzing, 17 January 2027 at the earliest.
  - #165: the mutation gates, 10 January 2027 at the earliest; `scripts/mutation.py`.
  - The owner's: #162 (external review; `docs/review.md`), #163 (OSS-Fuzz; `OWNER_EMAIL` in
    `fuzz/oss-fuzz/project.yaml` is the owner's to fill in), #164 (`SECURITY.md` response times),
    #166 (Stage 7's out-of-scope list).
  - #168: `archivekodec-accel-apple`. Its zlib part is merged and its 5 tests pass on macOS and
    the simulators. The Compression framework part needs a Mac session.
  - #169: ImageKodec and KitePDF on the beta.
  - #170: release 1.0.0.
  - #157 and #167 are closed. Piped ZIP64 archives (`zip -fz -`) stay refused; see `docs/formats.md`.

## Rules for the next session

- No pull requests. Comment on GitHub only when the owner asks; posts end with the Claude Code
  footer. Don't @mention anyone.
- Commits end with the `Co-Authored-By` and `Claude-Session` lines the session gives. Put no
  model names in commits, issues or code.
- Leave #159 and #166 to the owner.
- Port only permissive code, and record it in `reference/REFERENCES.md` and `NOTICE`. Never read
  UnRAR, 7-Zip's RAR code or libarchive's RAR5 reader.
- Don't accept Android SDK licenses.
- Builds (`./kotlin`, Amper): one at a time, never edit sources while one runs, run long ones in
  the background, and watch disk and memory. This container can't build Apple targets.
- `python3 benchmarks/test_runner.py` (from the repository root) runs the benchmark-gate tests.
  `./kotlin test -m archivekodec -p jvm --include-classes '<class>'` runs one test class.
- Update `CHANGELOG.md` under `## 0.2.1 - unreleased` with each change.

## Notes

- The Apple lane is two jobs, `apple` and `apple-swift`, in `integration-tests/ci/run.py`. Only
  `apple-swift` and `portable` save the toolchain cache (key prefix `kotlin-toolchain-v2-`).
- `check_readme_version` accepts the latest release (0.2.0, from the dated `CHANGELOG.md`
  heading), the snapshot, or the release in progress. A page that names two versions fails.
- Chromium tests: a 50-minute page limit and a 90-minute job limit, and they report the slowest
  tests.
