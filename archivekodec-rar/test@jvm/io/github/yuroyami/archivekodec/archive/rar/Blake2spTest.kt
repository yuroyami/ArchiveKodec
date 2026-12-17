package io.github.yuroyami.archivekodec.archive.rar

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * BLAKE2sp against the reference's unkeyed test vectors (inputs 0, 1, 2, ... mod 251), as
 * Python's `hashlib.blake2s` gives them with BLAKE2sp's tree parameters, and the same digest for
 * any split of the input.
 */
class Blake2spTest {
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun input(n: Int) = ByteArray(n) { (it % 251).toByte() }

    private fun digest(data: ByteArray) = Blake2sp().apply { update(data, 0, data.size) }.digest()

    @Test
    fun referenceVectors() {
        val vectors = mapOf(
            0 to "dd0e891776933f43c7d032b08a917e25741f8aa9a12c12e1cac8801500f2ca4f",
            1 to "a6b9eecc25227ad788c99d3f236debc8da408849e9a5178978727a81457f7239",
            64 to "52603b6cbfad4966cb044cb267568385cf35f21e6c45cf30aed19832cb51e9f5",
            65 to "fff24d3cc729d395daf978b0157306cb495797e6c8dca1731d2f6f81b849baae",
            511 to "8e1e8ee1ffa0a01028fff3bff0ae9df2565a82e55a04e9541bb78b9c4778336f",
            512 to "8d9e357863298dd8364b7caf4234317f8a49f180d788b7abffb521925f1e1ff1",
            513 to "8a4bc3330497e681f15daf24fc496044a1c32bf0a837a210399e1ae4af7e92be",
            1000 to "611f1af6610cdaf674ec2c9178f6376ebe234ef50998a3be3f1fa698fb779274",
            100000 to "eb7050ea034453a75de798404d87f5568c4c0c6a7cccba79bd5863a40a33d10b",
        )
        for ((n, expected) in vectors) assertEquals(expected, hex(digest(input(n))), "$n bytes")
    }

    @Test
    fun anySplitGivesTheSameDigest() {
        val random = Random(7)
        repeat(40) {
            val data = random.nextBytes(random.nextInt(0, 3000))
            val blake = Blake2sp()
            var at = 0
            while (at < data.size) {
                val n = random.nextInt(0, minOf(700, data.size - at) + 1)
                blake.update(data, at, n)
                at += n
            }
            assertEquals(hex(digest(data)), hex(blake.digest()), "${data.size} bytes")
        }
    }
}
