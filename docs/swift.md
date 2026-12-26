# Swift

Swift apps link one of two XCFrameworks, built for every Apple target of the library:

- `ArchiveKodecKit` holds the library: `import ArchiveKodecKit`. It is not named
  `ArchiveKodec`, because Swift would then hide the module behind the `ArchiveKodec` type,
  and `ArchiveKodec.Crc32` would not resolve.
- `ArchiveKodecIo` holds the library plus `archivekodec-io` and the kotlinx-io types that its
  functions need: `import ArchiveKodecIo`.

Link one, not both, because each one carries its own Kotlin runtime.

## Use a release

Each GitHub release from 1.0.0-beta01 on carries `ArchiveKodecKit.xcframework.zip` and
`ArchiveKodecIo.xcframework.zip`, their SwiftPM checksums (`*.zip.sha256` and `checksums.txt`),
and a `Package.swift` whose binary targets point at those zips. Use that `Package.swift` as a
local package, or name one zip as a binary target of your own:

```swift
.binaryTarget(
    name: "ArchiveKodecKit",
    url: "https://github.com/yuroyami/ArchiveKodec/releases/download/v<version>/ArchiveKodecKit.xcframework.zip",
    checksum: "<the contents of ArchiveKodecKit.xcframework.zip.sha256>"
),
```

Each zip also holds the LICENSE and NOTICE texts, which go with any copy of the app.

### Command-line apps on macOS

With Swift 6.4, `swift run` can stop with `Library not loaded: @rpath/ArchiveKodecKit.framework`.
The new build system of SwiftPM copies the framework beside the executable, but does not tell the
executable to look there. Any binary framework has this problem. Add the path to the executable target:

```swift
.executableTarget(
    name: "MyTool",
    dependencies: ["ArchiveKodecKit"],
    linkerSettings: [.unsafeFlags(["-Xlinker", "-rpath", "-Xlinker", "@executable_path"])]
),
```

`swift test` does not need this.

## Build the package

To build both frameworks yourself, on macOS from a clone of the repository:

```bash
./kotlin build
python3 scripts/apple_frameworks.py
python3 integration-tests/swift-package/package.py
```

`./kotlin build` compiles the klibs, and `apple_frameworks.py` links the release frameworks and
XCFrameworks from them. `package.py` zips the XCFrameworks and writes a Swift package to
`build/swiftpm/ArchiveKodec/`. Add that folder to Xcode as a local package, or depend on it
from a `Package.swift`:

```swift
.package(path: "path/to/ArchiveKodec/build/swiftpm/ArchiveKodec"),
// and in the target:
.product(name: "ArchiveKodecKit", package: "ArchiveKodec"),
```

To host the package instead, run `package.py --url https://example.com/downloads/`. Each zip
then becomes a remote binary target pinned by its SHA-256, and `checksums.txt` lists the sums.
Upload both zips to that address.

## A smaller framework of your own

`ArchiveKodecKit` holds every format. An app that needs, say, gzip and zstd only can link a
framework of just those modules. Because one app links one Kotlin framework, it is a framework
of its own, not one added beside `ArchiveKodecKit`:

1. Make a library module in your clone that depends on the modules you need, for example
   `my-codecs/module.yaml` with `//archivekodec-flate` and `//archivekodec-zstd` under
   `dependencies`, and the Apple platforms of `library.module-template.yaml`.
2. Add it to `FRAMEWORKS` in `scripts/apple_frameworks.py`, with every module whose API Swift
   should see in `export` (`"*"` stands for every module of the repository it depends on, as
   `ArchiveKodecKit` uses):

    ```python
    "MyCodecs": {"module": "my-codecs", "export": ["archivekodec-base", "archivekodec-flate", "archivekodec-zstd"]},
    ```

3. Run `./kotlin build`, then `python3 scripts/apple_frameworks.py`. The XCFramework is in
   `my-codecs/build/XCFrameworks/release/MyCodecs.xcframework`.

Modules that are not exported are still linked when a dependency needs them, but Swift does not
see their types. [Choosing modules](modules.md) lists what each module holds.

## Use it

`ArchiveKodec.shared` takes and returns `Data`, so a payload needs no `KotlinByteArray`:

```swift
import Foundation
import ArchiveKodecKit

let kodec = ArchiveKodec.shared
let packed = try kodec.compress(codec: Codecs.shared.GZIP, data: Data("hello".utf8))
let unpacked = try kodec.decompress(codec: Codecs.shared.GZIP, data: packed)  // or decompress(data:) to detect the format

let reader = try kodec.open(data: zipData)                           // the reader keeps its own copy
defer { try? reader.close() }
for entry in try reader.entries() where !entry.isDirectory {
    let contents: Data = try kodec.read(reader: reader, entry: entry)  // under the reader's limits
    print(entry.name, contents.count)
}
```

For other calls, `kodec.bytes(data:)` turns `Data` into a `KotlinByteArray` and
`kodec.data(bytes:)` turns one back, with one copy each. Kotlin default arguments do not reach
Swift, so the library has explicit overloads without them, such as `reader.read(entry:)` and
`codec.decompress(data:)`. Those use `ArchiveLimits.DEFAULT` or the reader's limits.

A writer has no overload without options, so pass its defaults:

```swift
let hello = try EntrySpec.companion.file(name: "hello.txt", data: kodec.bytes(data: Data("hello".utf8))) { _ in }
let zip = try ZipWriter.shared.write(entries: [hello], options: ZipWriteOptions.companion.DEFAULT)
```

A builder's `build()`, the `EntrySpec` factories, and the calls on a checksum, a `Hasher` or an
`AesKey` that take a range throw, so call them with `try`.

## Errors

Every Kotlin function that throws is a Swift `throws` function. The Kotlin exception rides on
the `NSError`:

```swift
do {
    let output = try Gzip.shared.decompress(input: payload)
    print(output.size)
} catch {
    let failure = (error as NSError).kotlinException as? ArchiveException
    print(failure?.message ?? String(describing: error))
    print(failure?.entryName as Any, failure?.offset as Any)
    if failure?.kind == ArchiveErrorKind.limit { print("over the limit") }
}
```

`kind` is the same in every facade; [Facades](facades.md#failures) lists the kinds.

[Reading archives](reading.md#errors) lists the exception classes.

## Test the package

`swift test --package-path integration-tests/swift-package` runs a Swift package with XCTest
cases for the calls above. It depends on the generated package, so run the three build
commands first.
