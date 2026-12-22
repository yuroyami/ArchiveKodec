package io.github.yuroyami.archivekodec.crypto.platform

import io.github.yuroyami.archivekodec.crypto.CryptoHash
import io.github.yuroyami.archivekodec.crypto.CryptoProvider

/** One-shot forms of the provider's operations, for tests that compare whole results. */
internal fun CryptoProvider.aesEcbEncrypt(key: ByteArray, blocks: ByteArray): ByteArray =
    blocks.copyOf().also { out -> aes(key).use { it.encryptBlocks(out, 0, out.size) } }

internal fun CryptoProvider.aesCbcEncrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray =
    data.copyOf().also { out -> aes(key).use { it.encryptCbc(iv.copyOf(), out, 0, out.size) } }

internal fun CryptoProvider.aesCbcDecrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray =
    data.copyOf().also { out -> aes(key).use { it.decryptCbc(iv.copyOf(), out, 0, out.size) } }

internal fun CryptoProvider.hmacSha1(key: ByteArray, data: ByteArray): ByteArray =
    hmac(CryptoHash.SHA1, key).use { it.update(data); it.finish() }

internal fun CryptoProvider.pbkdf2HmacSha1(password: ByteArray, salt: ByteArray, iterations: Int, length: Int): ByteArray =
    pbkdf2(CryptoHash.SHA1, password, salt, iterations, length)
