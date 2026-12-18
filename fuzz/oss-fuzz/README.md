# OSS-Fuzz

The files of an OSS-Fuzz project for ArchiveKodec (design/stage-8-hardening.md D5), ready to
copy to `projects/archivekodec/` in [google/oss-fuzz](https://github.com/google/oss-fuzz).
Submitting them is the owner's step: it needs a Google account for the project's contact and
acceptance of OSS-Fuzz's terms.

- `project.yaml`: the project, JVM, libFuzzer with the address sanitizer. Replace
  `OWNER_EMAIL` with the contact that receives the reports.
- `Dockerfile`: the JVM base image and a clone of this repository.
- `build.sh`: builds the core's JVM jars and the Jazzer harnesses of `fuzz/src` through
  `scripts/fuzz.py classpath`, and writes one fuzz target per archive format and per decoder,
  the same list the nightly workflow fuzzes (`scripts/fuzz.py list`).

To try it locally, from a clone of google/oss-fuzz with this folder copied in:

```bash
python3 infra/helper.py build_image archivekodec
python3 infra/helper.py build_fuzzers archivekodec
python3 infra/helper.py run_fuzzer archivekodec codec_zstd_fuzzer
```
