package io.github.yuroyami.archivekodec.checksum

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals

/** SHA-1, SHA-224, SHA-256, SHA-384 and SHA-512 against FIPS 180 vectors, and the same hash for any split of the input. */
class ShaTest {
    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    @Test
    fun publishedVectors() {
        val abc = "abc".encodeToByteArray()
        val twoBlocks = "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray()
        val million = ByteArray(1_000_000) { 'a'.code.toByte() }
        assertContentEquals(hex("a9993e364706816aba3e25717850c26c9cd0d89d"), Sha1.of(abc))
        assertContentEquals(hex("84983e441c3bd26ebaae4aa1f95129e5e54670f1"), Sha1.of(twoBlocks))
        assertContentEquals(hex("34aa973cd4c4daa4f61eeb2bdbad27316534016f"), Sha1.of(million))
        assertContentEquals(hex("da39a3ee5e6b4b0d3255bfef95601890afd80709"), Sha1.of(ByteArray(0)))
        assertContentEquals(hex("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"), Sha256().apply { update(abc) }.digest())
        assertContentEquals(
            hex("248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"),
            Sha256().apply { update(twoBlocks) }.digest(),
        )
        assertContentEquals(
            hex("cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0"),
            Sha256().apply { update(million) }.digest(),
        )
    }

    @Test
    fun sha224Sha384AndSha512Vectors() {
        val inputs = listOf(
            "abc".encodeToByteArray(),
            "abcdefghbcdefghicdefghijdefghijkefghijklfghijklmghijklmnhijklmnoijklmnopjklmnopqklmnopqrlmnopqrsmnopqrstnopqrstu".encodeToByteArray(),
            ByteArray(1_000_000) { 'a'.code.toByte() },
            ByteArray(0),
        )
        val sha224 = listOf(
            "23097d223405d8228642a477bda255b32aadbce4bda0b3f7e36c9da7",
            "c97ca9a559850ce97a04a96def6d99a9e0e0e2ab14e6b8df265fc0b3",
            "20794655980c91d8bbb4c1ea97618a4bf03f42581948b2ee4ee7ad67",
            "d14a028c2a3a2bc9476102bb288234c415a2b01f828ea62ac5b3e42f",
        )
        val sha384 = listOf(
            "cb00753f45a35e8bb5a03d699ac65007272c32ab0eded1631a8b605a43ff5bed8086072ba1e7cc2358baeca134c825a7",
            "09330c33f71147e83d192fc782cd1b4753111b173b3b05d22fa08086e3b0f712fcc7c71a557e2db966c3e9fa91746039",
            "9d0e1809716474cb086e834e310a4a1ced149e9c00f248527972cec5704c2a5b07b8b3dc38ecc4ebae97ddd87f3d8985",
            "38b060a751ac96384cd9327eb1b1e36a21fdb71114be07434c0cc7bf63f6e1da274edebfe76f65fbd51ad2f14898b95b",
        )
        val sha512 = listOf(
            "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f",
            "8e959b75dae313da8cf4f72814fc143f8f7779c6eb9f7fa17299aeadb6889018501d289e4900f7e4331b99dec4b5433ac7d329eeb6dd26545e96e55b874be909",
            "e718483d0ce769644e2e42c7bc15b4638e1f98b13b2044285632a803afa973ebde0ff244877ea60a4cb0432ce577c31beb009c5c2c49aa2e4eadb217ad8cc09b",
            "cf83e1357eefb8bdf1542850d66d8007d620e4050b5715dc83f4a921d36ce9ce47d0d13c5d85f2b0ff8318d2877eec2f63b931bd47417a81a538327af927da3e",
        )
        for ((i, input) in inputs.withIndex()) {
            assertContentEquals(hex(sha224[i]), Sha256(224).apply { update(input) }.digest(), "SHA-224 of input $i")
            assertContentEquals(hex(sha384[i]), Sha512(384).apply { update(input) }.digest(), "SHA-384 of input $i")
            assertContentEquals(hex(sha512[i]), Sha512().apply { update(input) }.digest(), "SHA-512 of input $i")
        }
    }

    @Test
    fun anySplitGivesTheSameHash() {
        val random = Random(5)
        repeat(60) {
            val data = random.nextBytes(random.nextInt(0, 400))
            val sha1 = Sha1()
            val sha256 = Sha256()
            val sha512 = Sha512()
            var at = 0
            while (at < data.size) {
                val n = random.nextInt(0, minOf(130, data.size - at) + 1)
                sha1.update(data, at, n)
                sha256.update(data, at, n)
                sha512.update(data, at, n)
                at += n
            }
            assertContentEquals(Sha1.of(data), sha1.digest(), "SHA-1, ${data.size} bytes")
            assertContentEquals(Sha256().apply { update(data) }.digest(), sha256.digest(), "SHA-256, ${data.size} bytes")
            assertContentEquals(Sha512().apply { update(data) }.digest(), sha512.digest(), "SHA-512, ${data.size} bytes")
        }
    }
}
