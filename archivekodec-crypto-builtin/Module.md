# Module archivekodec-crypto-builtin

`BuiltInCryptoProvider`, the default `CryptoProvider` on every target. On the JVM and Android it
runs `javax.crypto`. Elsewhere it is `KotlinCryptoProvider`: a constant-time port of BearSSL's AES,
with SHA-1, SHA-256, HMAC and PBKDF2. Random bytes come from the operating system. The module needs
only `archivekodec-base`. `archivekodec-crypto` offers the platform's AES on native targets.
