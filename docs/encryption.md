# Encrypted archives

The core reads encrypted ZIP, 7z and RAR archives and writes encrypted ZIP and 7z archives on
every platform, with no extra artifact. Give the reader a password. AES comes from `BuiltInCryptoProvider`, the built-in provider.

## Read

```kotlin
val options = ArchiveOpenOptions {
    password = ArchivePasswordProvider.of(secret)   // or a callback for each entry name
}
ArchiveKodec.open(bytes, options).use { reader ->
    for (entry in reader.entries()) println("${entry.name} ${entry.encryption}")
    val data = reader.read(reader.entries().first())
}
```

`ArchivePasswordProvider.of` takes a `String` or a `CharArray`. A callback gets the entry
name, or `null` for the encrypted header of a 7z or RAR archive, which is needed to list it at all.
A missing, empty or wrong password throws `ArchivePasswordException`.

ZIP hashes the password as UTF-8 and 7z as UTF-16LE, as 7-Zip does. The 7z key derivation is
capped at 2^24 SHA-256 rounds, and 7-Zip writes 2^19. A 7z reader derives the key once for
each password and salt, and reuses it for the header and every folder. `close()` wipes the
stored key.

RAR 3.x and 4.x hash the password as UTF-16LE with SHA-1 (2^18 rounds), and RAR5 as UTF-8 with
PBKDF2-HMAC-SHA256, capped at 2^24 rounds (RAR writes 2^15). A RAR reader keeps the keys of the
last eight passwords and salts, and `close()` wipes them.

## Write

`ZipWriter` writes WinZip AES (AE-2) for every file:

```kotlin
val password = "correct horse".toCharArray()
val zip = ZipWriter.write(entries, ZipWriteOptions { encryption = ZipEncryption(password) })
```

`ZipEncryption` keeps its own copy of the password, so you can clear yours afterwards. Its
`keyBits` is 128, 192 or 256, and the default is 256. AE-2 stores no CRC, so the checksum of
the plain data does not leak.

A reader that understands only PKWARE's traditional encryption can be given ZipCrypto, which
every ZIP tool reads. It is broken: a few known bytes of one file give away the keys. Ask for
it by name:

```kotlin
val zip = ZipWriter.write(entries, ZipWriteOptions { encryption = ZipEncryption.insecureZipCrypto(password) })
```

Python's `zipfile`, Info-ZIP `unzip` and 7-Zip read the result.

`SevenZipWriter` writes 7z AES-256, as `7z a -p` does, for every folder and, with
`encryptHeaders`, for the header and so the names (`-mhe=on`):

```kotlin
val archive = SevenZipWriter.write(entries, SevenZipWriteOptions {
    password = "correct horse".toCharArray()
    encryptHeaders = true
})
```

The key is SHA-256 iterated 2^`keyDerivationPower` times (19 by default, as 7-Zip) over a
16-byte salt and the UTF-16LE password, and each folder gets its own 16-byte IV, all from the
provider's `randomBytes`. A provider with fixed random bytes makes the output reproducible for
tests; never ship one. 7z AES has no authentication code, so a wrong password shows only as
data that fails to decode or to match its CRC.

## Schemes

| Scheme | Read | Write | Notes |
| --- | --- | --- | --- |
| WinZip AES (AE-1 and AE-2; 128, 192 and 256 bits) | Yes | AE-2 | The HMAC-SHA1 tag is checked before decompression. A mismatch throws `ArchiveAuthenticationException` |
| ZipCrypto | Yes | With `ZipEncryption.insecureZipCrypto` | Broken. `entry.encryption` reports `ZIP_CRYPTO_INSECURE` |
| 7z AES-256 | Yes, with encrypted headers | Yes, with encrypted headers | No authentication, so a wrong password shows as data that fails to decode or to match its CRC |
| PKWARE strong encryption | No | No | Throws `ArchiveUnsupportedException` before any ciphertext is read |
| RAR 3.x and 4.x AES-128 | Yes, with encrypted headers | No | No password check, so a wrong password shows as data that fails to decode or to match its CRC: `ArchivePasswordException` |
| RAR5 AES-256 | Yes, with encrypted headers | No | The password check value tells a wrong password from damaged data. Members with RAR5's tweaked checksums have their CRC-32 checked through the HMAC as RAR stores it |
| RAR 1.5 and 2.0 encryption | No | No | Throws `ArchiveUnsupportedException` |

## The built-in provider

`BuiltInCryptoProvider` supplies AES, SHA-1, SHA-256, HMAC, PBKDF2 and secure random bytes:

- On the JVM and Android it runs `javax.crypto`, which uses the AES and SHA instructions of the
  processor. This adds no dependency.
- On every other platform it is `KotlinCryptoProvider`, the same operations in common Kotlin.
- Both give the same bytes.
- Salts come from the operating system's secure random generator, as the
  [platform table](#platforms) shows.
- The provider holds no state, so threads can share it.

The AES of `KotlinCryptoProvider` is a port of the constant-time AES of
[BearSSL](https://bearssl.org). It uses no lookup tables and no branch on the key or the data,
so its timing does not depend on secret values. This holds in practice on the JVM, Android,
Kotlin/Native and Wasm. On Kotlin/JS it is best effort, because a JavaScript engine can change
how it stores numbers while the code runs. The JDK's AES is constant-time only where it uses the
processor's instructions. Pass `KotlinCryptoProvider` if that matters more than speed.

### Speed

On the JVM and Android, the built-in provider uses the platform's `javax.crypto`. Everywhere else its
AES runs in software, which is much slower than the processor's AES instructions. One smoke run of
`python3 benchmarks/run.py --suite crypto` on a shared Linux x86_64 cloud worker, an Intel Xeon at
2.30 GHz with OpenJDK 25.0.5.1 and Node 26.15.1, gave these numbers. "Pure Kotlin" is the same provider on
the JVM without `javax.crypto`:

| Operation | JVM | Pure Kotlin on the JVM | Node |
| --- | ---: | ---: | ---: |
| AES-128 encryption | 1,156.3 MB/s | 67.9 MB/s | 34.0 MB/s |
| AES-256 encryption | 1,790.4 MB/s | 62.3 MB/s | 25.1 MB/s |
| AES-256 CBC decryption, as 7z uses it | 472.2 MB/s | 51.6 MB/s | 19.0 MB/s |
| HMAC-SHA1 | 1,690.8 MB/s | 377.4 MB/s | 147.5 MB/s |
| HMAC-SHA256 | 1,505.6 MB/s | 230.7 MB/s | 66.0 MB/s |
| Write one stored 64 KiB WinZip AES-256 entry | 50.0 MB/s | | 8.7 MB/s |
| Read one stored 64 KiB WinZip AES-256 entry | 45.8 MB/s | | 5.8 MB/s |
| PBKDF2 for one WinZip AES-256 entry | 1.16 ms | 2.13 ms | 5.41 ms |
| PBKDF2 for one RAR 5 archive, 32,800 rounds | 6.76 ms | 23.80 ms | 123.39 ms |
| Open a 7z AES archive with 2^19 key rounds | 7.07 ms | | 165.89 ms |

Each WinZip AES entry has its own salt, so each entry costs one PBKDF2 run, and that run takes most of
the time for small entries. The machine is shared, so treat the numbers as a rough guide.
[Benchmarks](benchmarks.md#encryption) describes the suite.

Every call blocks the calling thread until it ends. In a browser, read large encrypted
archives in a web worker, so that the page stays responsive.

## Faster AES on native targets

The optional `archivekodec-crypto` artifact supplies `CryptographyKotlinProvider`, in the
package `io.github.yuroyami.archivekodec.crypto.platform`. It runs the platform's own AES,
HMAC and PBKDF2 through [cryptography-kotlin](https://github.com/whyoleg/cryptography-kotlin),
which is faster on native targets, where the built-in provider is Kotlin code. On the JVM and
Android both use the platform. Both providers give the same bytes, so an archive that one
writes, the other reads.

```kotlin
dependencies {
    implementation("io.github.yuroyami:archivekodec-crypto:1.0.0-beta01")
}
```

```kotlin
val options = ArchiveOpenOptions {
    password = ArchivePasswordProvider.of(secret)
    crypto = CryptographyKotlinProvider()
}
val zip = ZipWriter.write(entries, ZipWriteOptions {
    encryption = ZipEncryption(password, crypto = CryptographyKotlinProvider())
})
```

`CryptoProvider` is a plain interface, so you can also pass your own implementation on any
target. `aes(key)` returns a key that works in place on ranges of an array, and `hasher` and
`hmac` take data in pieces. The library asks for one AES key per ZIP member, 7z folder or RAR
member. `pbkdf2` has a default that runs your `hmac`.

## Platforms

| Platform | Random source of the built-in provider | `CryptographyKotlinProvider` |
| --- | --- | --- |
| JVM, Android | `java.security.SecureRandom` | The JDK |
| iOS, macOS, tvOS, watchOS | `arc4random`, 32 bits a call | Apple's libraries |
| Linux | `getrandom`, or `/dev/urandom` on kernels before 3.17 | OpenSSL 3, bundled |
| Windows (`mingwX64`) | `BCryptGenRandom` | OpenSSL 3, bundled |
| Android Native | `arc4random`, 32 bits a call | OpenSSL 3, bundled |
| JS, wasmJs | `crypto.getRandomValues` | Not available: browsers offer only the asynchronous WebCrypto |
| wasmWasi | WASI `random_get` | Not available |

From Swift, pass `BuiltInCryptoProvider.shared` as the `crypto` argument of
`ZipEncryption`, because Objective-C has no default arguments. From JavaScript, `open` takes a
password and `zip` takes a password and a key size, as [JavaScript](javascript.md) lists.

### Apple apps and export rules

App Store Connect asks each app whether it uses encryption. The built-in provider is AES code
inside your app, not AES from Apple's operating system, and export rules can treat such an app
differently. If that matters for your app, pass `CryptographyKotlinProvider`, so that the AES
that runs comes from Apple's libraries. The built-in code still links into the app, because
`ArchiveOpenOptions` names it as the default. Check the rules that apply to your app. This
note is a pointer, not legal advice.
