# Fuzz regressions

Inputs the fuzzers found (`scripts/fuzz.py`, the nightly and pull-request fuzz workflows), kept
once the bug is fixed. Each lives in a folder named for its target, as `fuzz.py` names them:
`codec-<id>/` for a decoder of `Codecs.REGISTRY`, `archive-<id>/` for a format of
`Formats.REGISTRY`, `archive-any/` for detection. Name the file for the bug, not `crash-<hash>`.

`FuzzRegressionsFileTest` embeds every file here into
`archivekodec/test/.../FuzzRegressions.kt`, and `FuzzRegressionTest` runs each one on every
platform: it must return within the fuzzers' limits or throw an `ArchiveException`. After adding
a file, regenerate:

```bash
ARCHIVEKODEC_FUZZ_REGRESSIONS_WRITE=1 ./kotlin test -m archivekodec -p jvm --include-classes 'io.github.yuroyami.archivekodec.FuzzRegressionsFileTest'
```

Keep each file under 64 KiB; minimize it first (`-minimize_crash=1` in Jazzer).
