# Module archivekodec-crypto-builtin

`BuiltInCryptoProvider`, the default `CryptoProvider` on every target: a constant-time port of
BearSSL's AES, with HMAC-SHA1, PBKDF2 and the operating system's secure random generator. It needs
only `archivekodec-base`. `archivekodec-crypto` offers the platform's AES instead.
