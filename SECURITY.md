# Security policy

ArchiveKodec reads archives and compressed streams that often come from untrusted sources, so
a flaw in a decoder or a reader can be a security problem in every app that uses it.

## Supported versions

| Version | Supported |
| --- | --- |
| 1.0.0 pre-releases (`io.github.yuroyami:archivekodec`) | Yes |
| 0.2.x (`io.github.yuroyami:archivekodec`) | Yes |
| 0.1.0 (`io.github.yuroyami:kitearchive`) | No |

From 1.0, the latest minor release of the current major version is supported, and the last
minor release of the previous major version gets security fixes for six months after the next
major release.

Fixes land on `main` and ship in the next release.

## Report a vulnerability

Do not open a public issue for a vulnerability. Use **Report a vulnerability** on the
repository's Security tab, which opens a private advisory that only the maintainers can see.
Include:

- the version or commit,
- the input that triggers the problem, or a script that builds it,
- what happens (a crash, a hang, memory use, a file written outside the target folder) and on
  which platform.

You get a first answer within a week. A confirmed problem that breaks one of the
properties below is fixed and released within 30 days for a crash, hang or limit bypass, and
within 90 days for anything else; the advisory says if it needs longer. Once a fix is released,
the advisory is published with credit to the reporter, unless they ask otherwise.

## What counts

The library promises these properties, so any input that breaks one is in scope:

- **Limits hold.** No decoder or reader returns or allocates more than `ArchiveLimits` allows:
  `maxUncompressedBytes`, `maxCompressionRatio`, `maxEntries`, `maxSegments` and
  `maxDecoderMemory`. An allocation far larger than the input before a limit rejects it
  counts, as well as output past a limit.
- **Failures are exceptions.** Malformed input throws an `ArchiveException`, never another
  exception type, a crash, or an endless loop.
- **Names are checked.** `extract` refuses a name that `PathGuard` considers unsafe and never
  writes through a symbolic link. With `rejectUnsafeNames` on, a listing refuses such a name too.
- **Integrity checks run.** A stored CRC, checksum or authentication code that does not match
  fails the read, unless the caller chose a lenient policy.

Out of scope: slow but bounded decoding of inputs the limits allow, denial of service through
limits the caller raised or disabled (`ArchiveLimits.UNBOUNDED`), and the security of
algorithms the formats prescribe, such as ZipCrypto, which is weak by design.

## Verify a release

Each release's jars, AARs, klibs, module files, POMs, npm tarball and XCFramework zips carry a
build provenance attestation from the release workflow (`Release candidate`, or `Publish` before
1.0), the npm package is published with npm provenance, and its CycloneDX SBOM
(`archivekodec-<version>.cdx.json`) is attached to the GitHub release. The SBOM lists the Kotlin
standard library as the core's only dependency, kotlinx and cryptography-kotlin for the optional
modules, and every library those depend on in turn. To check a downloaded artifact:

```bash
gh attestation verify archivekodec-jvm-<version>.jar --repo yuroyami/ArchiveKodec
```

Both workflows also build the JVM jars twice from clean checkouts and stop if they differ
(`scripts/reproducible.py`), and release only a commit on `main` whose CI `Verification` passed.
