package io.github.yuroyami.archivekodec.crypto.builtin

import io.github.yuroyami.archivekodec.base.ArchiveKodecImplementationApi
import io.github.yuroyami.archivekodec.checksum.checkedChecksumEnd
import io.github.yuroyami.archivekodec.crypto.AesKey
import io.github.yuroyami.archivekodec.crypto.CryptoHash
import io.github.yuroyami.archivekodec.crypto.Hasher
import java.security.GeneralSecurityException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** AES from `javax.crypto`. Each mode's cipher is made on first use. */
@OptIn(ArchiveKodecImplementationApi::class)
private class JdkAes(private val key: SecretKeySpec) : AesKey {
    private var ecb: Cipher? = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
    private var cbc: Cipher? = null

    private fun run(cipher: Cipher, data: ByteArray, offset: Int, length: Int) {
        val n = cipher.doFinal(data, offset, length, data, offset)
        check(n == length) { "the platform's AES returned $n bytes for $length" }
    }

    override fun encryptBlocks(data: ByteArray, offset: Int, length: Int) {
        checkBlocks(null, data, offset, length)
        run(checkNotNull(ecb) { "the AES key is closed" }, data, offset, length)
    }

    private fun cbc(mode: Int, iv: ByteArray): Cipher {
        checkNotNull(ecb) { "the AES key is closed" }
        val cipher = cbc ?: Cipher.getInstance("AES/CBC/NoPadding").also { cbc = it }
        cipher.init(mode, key, IvParameterSpec(iv))
        return cipher
    }

    override fun decryptCbc(iv: ByteArray, data: ByteArray, offset: Int, length: Int) {
        checkBlocks(iv, data, offset, length)
        if (length == 0) return
        val cipher = cbc(Cipher.DECRYPT_MODE, iv)
        data.copyInto(iv, 0, offset + length - 16, offset + length)
        run(cipher, data, offset, length)
    }

    override fun encryptCbc(iv: ByteArray, data: ByteArray, offset: Int, length: Int) {
        checkBlocks(iv, data, offset, length)
        if (length == 0) return
        run(cbc(Cipher.ENCRYPT_MODE, iv), data, offset, length)
        data.copyInto(iv, 0, offset + length - 16, offset + length)
    }

    override fun close() {
        // The JDK keeps its own copy of the key; dropping the ciphers is all a caller can do.
        ecb = null
        cbc = null
    }
}

@OptIn(ArchiveKodecImplementationApi::class)
private class JdkHasher(private val digest: MessageDigest) : Hasher {
    override val size: Int get() = digest.digestLength
    override fun update(data: ByteArray, offset: Int, length: Int) {
        checkedChecksumEnd(data.size, offset, length)
        digest.update(data, offset, length)
    }
    override fun finishInto(out: ByteArray, offset: Int) {
        checkedChecksumEnd(out.size, offset, size)
        digest.digest(out, offset, out.size - offset)
    }
    override fun close() = digest.reset()
}

@OptIn(ArchiveKodecImplementationApi::class)
private class JdkHmac(private val mac: Mac) : Hasher {
    override val size: Int get() = mac.macLength
    override fun update(data: ByteArray, offset: Int, length: Int) {
        checkedChecksumEnd(data.size, offset, length)
        mac.update(data, offset, length)
    }
    override fun finishInto(out: ByteArray, offset: Int) {
        checkedChecksumEnd(out.size, offset, size)
        mac.doFinal(out, offset)
    }
    override fun close() = mac.reset()
}

private inline fun <T> orNull(block: () -> T): T? = try { block() } catch (_: GeneralSecurityException) { null }

internal actual fun platformAes(key: ByteArray): AesKey? = orNull { JdkAes(SecretKeySpec(key, "AES")) }

internal actual fun platformHasher(hash: CryptoHash): Hasher? = orNull {
    JdkHasher(MessageDigest.getInstance(if (hash == CryptoHash.SHA1) "SHA-1" else "SHA-256"))
}

internal actual fun platformHmac(hash: CryptoHash, key: ByteArray): Hasher? = orNull {
    val name = if (hash == CryptoHash.SHA1) "HmacSHA1" else "HmacSHA256"
    // The JDK refuses an empty key. HMAC fills a short key with zeros, so one zero byte is the same key.
    JdkHmac(Mac.getInstance(name).apply { init(SecretKeySpec(if (key.isEmpty()) ByteArray(1) else key, name)) })
}
