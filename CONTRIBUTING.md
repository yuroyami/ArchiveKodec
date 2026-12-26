# Contributing to ArchiveKodec

Open work is in [GitHub Issues](https://github.com/yuroyami/ArchiveKodec/issues). Report vulnerabilities privately, as
[SECURITY.md](SECURITY.md) describes. The library
documentation is in [docs/](docs/index.md).

## Build

The build uses the [Kotlin Toolchain](https://github.com/JetBrains/kotlin-toolchain).
`./kotlin` (or `kotlin.bat` on Windows) downloads the toolchain, the JDKs, Kotlin/Native, Node
and Chrome on first use. `project.yaml` lists the modules, each module has a `module.yaml`,
and the published modules share `library.module-template.yaml`.

`modules.toml` is the module manifest: the packages of each library module and the modules it may
use. `python3 scripts/modules.py` generates the `module.yaml` of each module split out of the
umbrella, and the umbrella's dependency list, from it; edit the manifest, not those files, and
run the script. CI runs it with `--check`, and `ModuleMapTest` checks the sources against it.

You need the Android SDK. Set `ANDROID_HOME` to it, because the toolchain does not read
`local.properties`.

```bash
./kotlin build                                   # all modules, all platforms this host can build
./kotlin test -p jvm -p android                  # some platforms; -m archivekodec for one module
./kotlin check abi klibAbi version               # the ABI and version checks
python3 integration-tests/web-tests/run.py       # the JS, wasmJs and wasmWasi tests in Node
python3 integration-tests/swift-consumer/run.py  # macOS arm64: compile and run the Swift consumers
```

`./kotlin build` does not compile the source sets that several platforms share, such as `src@posix`,
on their own. Only publishing does. After a change there, compile them with

```bash
./kotlin task :archivekodec-io:assembleMetadata
```

The local plugins in `build-plugins/` add what the toolchain does not do by itself:

| Plugin | What it adds |
| --- | --- |
| `abi-check` | The `abi` and `klibAbi` checks, and the `updateAbi` and `updateKlibAbi` commands |
| `dokka` | The `dokka` and `dokkaSite` commands, which write the API reference to `build/dokka/html` |
| `jvm-module` | A `module-info.class` in the JVM jar of every module but `archivekodec-crypto`, named as docs/java.md lists |
| `kar-publish` | The `publishKarToMavenLocal` command, which publishes each module as a Kotlin Archive (KAR): one file for the common code and every JS, Wasm and native platform. It is a copy of [kar-publish](https://github.com/yuroyami/kar-publish) 0.1.0. Do not edit the copy |
| `version-constant` | The `version` check and the `updateVersion` command for `ArchiveKodec.VERSION` |

Two scripts build what no plugin can make. `scripts/apple_frameworks.py` links the Apple
frameworks and XCFrameworks, and `scripts/js_package.py` assembles the JavaScript module.
[Swift](docs/swift.md) and [JavaScript and TypeScript](docs/javascript.md) show how to use
them.

## Tests

The common tests run on every platform that can run them: the JVM, the Android host, Node.js,
Linux, Windows, macOS and the iOS, tvOS and watchOS simulators. The Android tests run on the
host JVM against the Android target's compiled code, not on an emulator or a device.

`integration-tests/web-tests/run.py` links the JS, wasmJs and wasmWasi tests and runs them in
Node. `./kotlin test` cannot run the JS and wasmWasi tests. `./kotlin test -p wasmJs` runs the
wasmJs tests in headless Chrome, but the toolchain stops a module's run after 30 seconds in
all, which is too short for the core's tests. The script uses the Node on `PATH`, and the Node
that the toolchain downloaded when `PATH` has none. Node 22 cannot run the wasmWasi tests; CI
uses Node 26.

The JVM tests also check interoperability with the JDK:

- `ZlibInteropTest` and `WrapperDecodeInteropTest` exchange raw DEFLATE, zlib and gzip with
  `java.util.zip` in both directions.
- `ZipInteropTest` exchanges ZIP files with `java.util.zip`, including a ZIP64 archive of
  70,000 entries.
- `JavaInteropTest` compiles and runs Java source against the public API.

### Symbolic links in tests

Tests that make symbolic links, for archivers to capture or for readers to compare with, can
destroy the machine they run on. `java.io.File.deleteRecursively()` and `rm -rf` follow a link to
a directory, so cleaning up a temporary tree that holds a link to `/` deletes the whole file
system when the tests run as root, as they do in CI containers. This has happened: one test with
a `root -> /` link wiped two development containers.

- Never clean up a tree that holds symbolic links with `File.deleteRecursively()`. Use a deletion
  that does not follow links: `Files.walk(dir.toPath()).sorted(Comparator.reverseOrder())
  .forEach(Files::delete)` (`Files.walk` does not follow links by default), or
  `kotlin.io.path.deleteRecursively()`.
- Never link to `/` or to any real directory outside the test's temporary directory. For an
  absolute target, use a path that does not exist, such as `/nonexistent/target`. Links to
  directories stay inside the tree.
- The same applies to scripts: no `rm -rf` over trees holding links that point outside them.

### Corpora

`CorpusSliceTest` runs on every target over slices of four Canterbury Corpus files. Every
encoder must round-trip them, and every encoder except STORE and raw Snappy must make them
smaller. On the JVM, `CorpusRoundTripTest` does the same over the whole Canterbury Corpus,
committed under `archivekodec/testResources@jvm/canterbury` with SHA-256 sums. It also checks
our DEFLATE, zlib and gzip against `java.util.zip` at levels 1, 6 and 9, and holds our size
within 0.5% of zlib's.

The 212 MB Silesia Corpus is too large to commit, so it runs on request:

```bash
scripts/fetch-silesia.sh /tmp/silesia
ARCHIVEKODEC_SILESIA=/tmp/silesia ./kotlin test -m archivekodec -p jvm --include-classes='*CorpusRoundTripTest'
```

### Benchmarks

The unpublished `benchmarks` module measures fixed corpora on the JVM and Node, with JDK
references. Run `python3 benchmarks/run.py --check` for the smoke comparison.
[Benchmarks](docs/benchmarks.md) describes the method and the baseline.

### Mutation testing

`python3 scripts/mutation.py run <target>` runs PIT over one codec module (or `limits`, the
checks in `security`) with the umbrella's JVM tests; `report` writes
[Mutation testing](docs/mutation.md). The `Mutation` workflow runs every target each week. A
mutant that survives in a limit check is a missing test: add one that kills it.

## ABI references

Each published module keeps its ABI references in its own `api/` folder: a JVM dump and a
merged klib dump of every other platform. The Android artifact holds the JVM classes, so it has
no reference of its own. The klib check reads the klibs of all platforms, so run
`./kotlin build` on macOS first.

```bash
./kotlin do updateAbi        # rewrite the JVM dumps; review and commit the diff
./kotlin do updateKlibAbi    # rewrite the klib dumps
```

Update a reference only with an intended API change, and name that change in the commit and
in `CHANGELOG.md`. [api/README.md](api/README.md) describes the references and the frozen 0.1.0
record.

## Version and release

The version is `publishing.version` in `library.module-template.yaml`. The same file repeats
it as the `archivekodec.expectedVersion` test property, which `VersionTest` compares with
`ArchiveKodec.VERSION`. A development build carries a `-SNAPSHOT` suffix.

- `./kotlin do updateVersion` writes `ArchiveKodec.VERSION` from the template.
- `./kotlin check version` fails when the two differ.
- The portable lane fails unless every coordinate in `README.md` and `docs/index.md` names the
  same release.

A release takes four steps:

1. Remove the suffix from `publishing.version` and `archivekodec.expectedVersion`.
2. Run `./kotlin do updateVersion`, then `./kotlin check version` and the tests, and commit.
3. Publish a GitHub release whose tag is the version, with or without a leading `v`. The
   `Publish` workflow then builds every platform, runs the ABI and version checks, and packs every
   module as a KAR. `scripts/bom.py` writes `archivekodec-bom`, which pins every module and its JVM
   and Android artifacts to the release: the toolchain has no POM-only module. `scripts/stage.py`
   signs all of it and uploads it to Maven Central as one deployment.
4. Set the next `-SNAPSHOT` in both places, run `./kotlin do updateVersion`, and update the
   coordinates in `README.md` and `docs/index.md` in the same commit.

A release on Maven Central cannot be removed, and the workflow releases the deployment as soon as
Central has validated it. To test a release first, run the `Publish`
workflow by hand with `dry_run` on. A dry run builds into Maven Local, lists the files
and uploads nothing.

The workflow reads four repository secrets:

| Secret | Value |
| --- | --- |
| `MAVEN_CENTRAL_USERNAME` | The name of a user token of the Central Portal |
| `MAVEN_CENTRAL_PASSWORD` | The password of that user token |
| `SIGNING_KEY` | An ASCII-armored private PGP key |
| `SIGNING_KEY_PASSWORD` | The passphrase of that key |

To publish from a Mac instead, run `python3 integration-tests/ci/run.py release`, because
publishing runs no checks by itself. Then run `./kotlin do publishKarToMavenLocal`,
`python3 scripts/bom.py install`, `python3 scripts/stage.py bundle build/central-bundle.zip`,
`python3 scripts/stage.py upload build/central-bundle.zip` and `python3 scripts/stage.py publish <ID>`,
with the ID that the upload prints. Do not use `./kotlin publish mavenCentral`: it uploads the standard
format, not the KAR. Set the same four values in `KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_USERNAME`,
`KOTLIN_TOOLCHAIN_MAVEN_CENTRAL_PASSWORD`, `KOTLIN_TOOLCHAIN_SIGNING_KEY` and
`KOTLIN_TOOLCHAIN_SIGNING_KEY_PASSPHRASE`.

### Release candidates

From 1.0 on, a release goes through the `Release candidate` workflow
instead of steps 3 and 4 of the `Publish` route. Set the version (a beta or candidate such as
`1.0.0-beta01` or `1.0.0-rc1`, or the release itself) as in steps 1 and 2, push it to `main`, wait
for CI's `Verification` to pass on that commit, then run the workflow by hand from `main`. It:

1. refuses any other branch, and a commit whose `Verification` has not passed, unless
   `skip_verification` is on;
2. builds the JVM jars twice and stops if they differ, then builds every platform on one Mac,
   signs and bundles every module and the BOM, packs the npm module, zips the two
   XCFrameworks with LICENSE and NOTICE, writes their `Package.swift` and the SBOM, and attests
   the provenance of every artifact;
3. uploads the Maven bundle to the Central
   Portal as a `USER_MANAGED` deployment, which Central validates but does not release
   (`scripts/stage.py`), and creates a GitHub pre-release `v<version>` with the XCFramework zips,
   their checksums, the `Package.swift`, the SBOM and the licence texts. `Publish` skips
   pre-releases;
4. installs each into a clean consumer (`integration-tests/install-check/run.py`): a Kotlin Multiplatform
   project that runs on Node and Linux from the KAR; Gradle and Maven projects that import the BOM, resolving ArchiveKodec only from the staged deployment
   with empty caches; an npm project with Node and esbuild, from the packed tarball itself; and
   a SwiftPM project for each of the two XCFrameworks, from the pre-release's zips;
5. publishes the very bytes it checked on Central when every check passes, without an approval.
   It also publishes the checked tarball to npm with provenance, and marks the GitHub release as
   the latest. A pre-release version (`1.0.0-beta01`, `1.0.0-rc1`) is
   published on Central too, but goes under npm's `next` tag and remains a GitHub pre-release;
   the package's very first npm publish also becomes `latest`, since npm gives every package
   one. If a check fails, it drops the Central deployment and deletes the pre-release and its
   tag instead. npm has not seen the version, so the same version can run again once fixed.

When only a check, a workflow or a guide had to change, start the next run with `candidate_run` set to
the id of the run that built the files. It skips the build and takes those files. It refuses when
anything else in the repository has changed since that run. GitHub keeps the files for 14 days.

When Central already has the version but npm does not, turn on `central_released` as well. The run then
checks the npm module and the XCFrameworks, and publishes to npm alone.

It reads the four secrets above. The CI `versions` job runs the same Gradle, Kotlin
Multiplatform and Maven consumers on every push to `main`, against Maven Local.

### npm

The `Release candidate` workflow has no npm token. npm accepts it as a trusted publisher: npm checks
that the publish comes from this repository and this workflow file.

npm deletes a new trusted publisher that has published nothing after 2 days. Until the first
publish has passed, add it on the day of the release, before you start the workflow:

1. On npmjs.com, open the package `archivekodec`, then **Settings**, then **Trusted publishing**.
2. Select **GitHub Actions** and enter these values. They are case-sensitive.

    | Field | Value |
    | --- | --- |
    | Organization or user | `yuroyami` |
    | Repository | `ArchiveKodec` |
    | Workflow filename | `release-candidate.yml` |
    | Environment name | leave it empty |
    | Allowed actions | turn on `npm publish` |

3. After the first publish passes, open **Publishing access** in the same settings and select
   **Require two-factor authentication and disallow tokens**.

npm does not check these values when you save them. When one is wrong, the publish fails with
`ENEEDAUTH`, after Central has released the version. Delete the trusted publisher, add it again, and start
the workflow with `candidate_run` and `central_released`. When the workflow file gets a new name, add a
new trusted publisher.

## CI

Every pull request and every push to `main` runs the `CI` workflow. Its `Verification` check
needs all three platform lanes and the benchmark check to pass, so select `Verification` in
branch protection. Each lane runs `integration-tests/ci/run.py`:

- **Linux:** builds every platform except the Apple ones and `mingwX64`, which the macOS and
  Windows lanes build. Runs the JVM, Android host and `linuxX64` tests, and the JS, wasmJs and
  wasmWasi tests in Node. Runs the JVM ABI check, the version checks and the class file checks,
  and runs the JavaScript and TypeScript consumers.
- **macOS:** builds every platform. Runs the iOS, macOS, tvOS and watchOS simulator tests and
  the klib ABI check. Runs the Swift consumers and the Swift package over the release
  XCFrameworks.
- **Windows:** runs the `mingwX64` tests.

The `versions` job publishes every module to Maven Local, and bundles them signed with a key it makes and throws
away, and runs `integration-tests/versions/run.py`: the BOM lists exactly what was published,
every POM and Gradle module file asks for its siblings at the release version, a Gradle consumer
that asks for an older `archivekodec-zstd` beside the umbrella gets the release, a Maven consumer
of the BOM gets every module at the release, and Maven's `requireUpperBoundDeps` rejects the
older module. It needs Gradle and Maven on `PATH`.

The docs site and the API reference deploy to GitHub Pages only after `Verification` passes on
the same commit of `main`.

Run the same lanes locally, with the Android SDK in `ANDROID_HOME`:

```bash
python3 integration-tests/ci/run.py portable
python3 integration-tests/ci/run.py apple        # macOS arm64 with Xcode and the simulator runtimes: Apple tests
python3 integration-tests/ci/run.py apple-swift  # macOS arm64: every platform built, klib ABI, frameworks, Swift
python integration-tests/ci/run.py windows   # Windows x64
```

To check that the gate fails, run `python3 integration-tests/ci/run.py portable --failure-canary`.
It inserts a failing JVM test, expects a nonzero exit with
`CiFailureCanaryTest.deliberateFailure` and removes the test afterwards. Run the normal portable
lane again to restore passing reports. The workflow's manual `failure_canary` input does the
same in CI and skips the Pages deployment.

## Documentation

The docs site builds from `docs/` with MkDocs Material:

```bash
pip install --require-hashes -r docs/requirements.txt
mkdocs build --strict
```

The documentation uses American spelling.
