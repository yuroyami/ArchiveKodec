package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.archive.ArchiveOpenOptions
import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.crypto.ArchivePasswordProvider
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import kotlin.test.Test
import kotlin.test.fail

/**
 * Runs every input in testResources@jvm/fuzz-regressions, embedded in [FUZZ_REGRESSIONS], the
 * way the fuzz harness of its target does, on every platform: it must return within the limits
 * or throw an [ArchiveException].
 */
class FuzzRegressionTest {
    // The limits of fuzz/src/FuzzLimits.java, and the password ArchiveFuzzer supplies.
    private val limits = ArchiveLimits {
        maxUncompressedBytes = 16L shl 20
        maxDecoderMemory = 64L shl 20
        maxEntries = 10_000
    }
    private val options = ArchiveOpenOptions {
        limits = this@FuzzRegressionTest.limits
        password = ArchivePasswordProvider.of("password")
    }

    @Test
    fun everyRegressionReturnsOrThrowsAnArchiveException() {
        val failures = mutableListOf<String>()
        for (case in FUZZ_REGRESSIONS) {
            val input = hex(case.hex)
            try {
                when (case.target) {
                    "codec" -> {
                        val decoder = Codecs.REGISTRY.decoder(CodecId(case.id)) ?: fail("${case.name}: no decoder ${case.id}")
                        val out = decoder.decompress(input, limits)
                        if (out.size > limits.maxUncompressedBytes) failures += "${case.name}: ${out.size} bytes, past the limit"
                    }
                    "archive" -> ArchiveKodec.open(input, Formats.REGISTRY, case.id.takeIf { it != "any" }, options).use { reader ->
                        repeat(2) {
                            for (entry in reader.entries()) {
                                try {
                                    reader.read(entry)
                                } catch (_: ArchiveException) {
                                }
                            }
                        }
                    }
                    else -> fail("${case.name}: unknown target ${case.target}")
                }
            } catch (_: ArchiveException) {
            } catch (error: Throwable) {
                failures += "${case.name}: ${error::class.simpleName}: ${error.message}"
            }
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }
}
