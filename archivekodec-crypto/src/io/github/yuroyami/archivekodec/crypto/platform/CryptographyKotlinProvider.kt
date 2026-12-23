// SHA-1 and ECB are marked delicate. WinZip AES fixes both: its keys come from
// PBKDF2-HMAC-SHA1, its tag is HMAC-SHA1, and its little-endian counter mode is built on
// single-block ECB encryption. Neither is used as a hash or a mode on its own.
@file:OptIn(DelicateCryptographyApi::class)

package io.github.yuroyami.archivekodec.crypto.platform

import dev.whyoleg.cryptography.BinarySize.Companion.bytes
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.CryptographySystem
import dev.whyoleg.cryptography.DelicateCryptographyApi
import dev.whyoleg.cryptography.algorithms.AES
import dev.whyoleg.cryptography.algorithms.HMAC
import dev.whyoleg.cryptography.algorithms.PBKDF2
import dev.whyoleg.cryptography.algorithms.SHA1
import dev.whyoleg.cryptography.algorithms.SHA256
import dev.whyoleg.cryptography.operations.HashFunction
import dev.whyoleg.cryptography.operations.SignFunction
import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi
import io.github.yuroyami.archivekodec.crypto.AesKey
import io.github.yuroyami.archivekodec.crypto.CryptoHash
import io.github.yuroyami.archivekodec.crypto.CryptoProvider
import io.github.yuroyami.archivekodec.crypto.Hasher

/**
 * A [CryptoProvider] backed by cryptography-kotlin, so AES runs in the platform's
 * implementation: hardware-accelerated and constant-time where the platform offers it.
 * The core's `BuiltInCryptoProvider` gives the same bytes and already uses the platform's AES on
 * the JVM and Android. Use this provider for fast AES on native targets.
 *
 * [provider] defaults to cryptography-kotlin's default, which this artifact supplies: the
 * JDK on the JVM and Android, OpenSSL 3 on Linux, Windows and Android Native, and Apple's
 * libraries on Apple targets. Random salts come from the platform's secure generator.
 *
 * ```kotlin
 * val options = ArchiveOpenOptions {
 *     password = ArchivePasswordProvider.of(secret)
 *     crypto = CryptographyKotlinProvider()
 * }
 * ArchiveKodec.open(bytes, options).use { reader -> ... }
 * ```
 *
 * Instances hold no mutable state and may be shared between threads.
 */
public class CryptographyKotlinProvider public constructor(
    private val provider: CryptographyProvider,
) : CryptoProvider {
    /** Use cryptography-kotlin's default provider. */
    public constructor() : this(CryptographyProvider.Default)

    override fun aes(key: ByteArray): AesKey {
        require(key.size == 16 || key.size == 24 || key.size == 32) { "an AES key is 16, 24 or 32 bytes, not ${key.size}" }
        return PlatformAes(provider, key.copyOf())
    }

    override fun hasher(hash: CryptoHash): Hasher = PlatformHasher(hash.size, provider.get(hash.id()).hasher().createHashFunction())

    // Providers refuse an empty key. HMAC fills a short key with zeros, so one zero byte is the same key.
    override fun hmac(hash: CryptoHash, key: ByteArray): Hasher = PlatformHmac(
        hash.size,
        provider.get(HMAC).keyDecoder(hash.id()).decodeFromByteArrayBlocking(HMAC.Key.Format.RAW, if (key.isEmpty()) ByteArray(1) else key)
            .signatureGenerator().createSignFunction(),
    )

    override fun pbkdf2(hash: CryptoHash, password: ByteArray, salt: ByteArray, iterations: Int, length: Int): ByteArray =
        provider.get(PBKDF2).secretDerivation(hash.id(), iterations, length.bytes, salt).deriveSecretToByteArrayBlocking(password)

    override fun randomBytes(count: Int): ByteArray = CryptographySystem.getDefaultRandom().nextBytes(count)

    /** Name the underlying provider. */
    override fun toString(): String = "CryptographyKotlinProvider(${provider.name})"
}

private fun CryptoHash.id() = when (this) {
    CryptoHash.SHA1 -> SHA1
    CryptoHash.SHA256 -> SHA256
}

/** Each mode's key and cipher are made on first use. */
@OptIn(ArchiveKodecImplementationApi::class)
private class PlatformAes(private val provider: CryptographyProvider, private val key: ByteArray) : AesKey {
    // WinZip AES counts blocks little-endian, which no standard CTR mode does, so xorCounter
    // builds the counter blocks and encrypts them here in ECB.
    private val ecb by lazy(LazyThreadSafetyMode.NONE) {
        provider.get(AES.ECB).keyDecoder().decodeFromByteArrayBlocking(AES.Key.Format.RAW, key).cipher(padding = false)
    }
    private val cbc by lazy(LazyThreadSafetyMode.NONE) {
        provider.get(AES.CBC).keyDecoder().decodeFromByteArrayBlocking(AES.Key.Format.RAW, key).cipher(padding = false)
    }

    override fun encryptBlocks(data: ByteArray, offset: Int, length: Int) {
        requireBlocks(null, data, offset, length)
        ecb.encryptBlocking(data.copyOfRange(offset, offset + length)).copyInto(data, offset)
    }

    override fun decryptCbc(iv: ByteArray, data: ByteArray, offset: Int, length: Int) {
        requireBlocks(iv, data, offset, length)
        if (length == 0) return
        val cipher = data.copyOfRange(offset, offset + length)
        cbc.decryptWithIvBlocking(iv, cipher).copyInto(data, offset)
        cipher.copyInto(iv, 0, length - 16, length)
    }

    override fun encryptCbc(iv: ByteArray, data: ByteArray, offset: Int, length: Int) {
        requireBlocks(iv, data, offset, length)
        if (length == 0) return
        cbc.encryptWithIvBlocking(iv, data.copyOfRange(offset, offset + length)).copyInto(data, offset)
        data.copyInto(iv, 0, offset + length - 16, offset + length)
    }

    override fun close() = key.fill(0)
}

private fun requireBlocks(iv: ByteArray?, data: ByteArray, offset: Int, length: Int) {
    require(iv == null || iv.size == 16) { "an AES-CBC IV is 16 bytes, not ${iv?.size}" }
    require(length % 16 == 0) { "AES input must be a multiple of 16 bytes, not $length" }
    requireRange(data, offset, length)
}

private fun requireRange(data: ByteArray, offset: Int, length: Int) =
    require(offset >= 0 && length >= 0 && length <= data.size - offset) { "invalid range: offset $offset, length $length, size ${data.size}" }

@OptIn(ArchiveKodecImplementationApi::class)
private class PlatformHasher(override val size: Int, private val function: HashFunction) : Hasher {
    override fun update(data: ByteArray, offset: Int, length: Int) {
        requireRange(data, offset, length)
        function.update(data, offset, offset + length)
    }
    override fun finishInto(out: ByteArray, offset: Int) {
        requireRange(out, offset, size)
        function.hashIntoByteArray(out, offset)
        function.reset()
    }
    override fun close() = function.close()
}

@OptIn(ArchiveKodecImplementationApi::class)
private class PlatformHmac(override val size: Int, private val function: SignFunction) : Hasher {
    override fun update(data: ByteArray, offset: Int, length: Int) {
        requireRange(data, offset, length)
        function.update(data, offset, offset + length)
    }
    override fun finishInto(out: ByteArray, offset: Int) {
        requireRange(out, offset, size)
        function.signIntoByteArray(out, offset)
        function.reset()
    }
    override fun close() = function.close()
}
