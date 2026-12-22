package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.fail

/**
 * Third-party conformance files (conformance/README.md): what ArchiveKodec makes of each, against what
 * the reference tools make of it (conformance/expected.tsv). Set ARCHIVEKODEC_CONFORMANCE to the
 * conformance directory after running conformance/fetch.py; without it the test does nothing.
 *
 * Each file gets a status: `match` (same bytes, or both refuse it), `differs` (different bytes or
 * files), `rejects-valid:<exception>` (the tools read it, ArchiveKodec throws), `accepts-invalid`
 * (the tools refuse it, ArchiveKodec reads it) or `crash:<throwable>` (anything but an
 * ArchiveException escaped). conformance/status.tsv records every status that is not `match`,
 * with the reason. The test fails on any crash and on any status that differs from the record,
 * better or worse, so the record stays true. ARCHIVEKODEC_CONFORMANCE_RECORD=1 rewrites it.
 */
class ConformanceTest {
    private class Expected(val kind: String, val codec: String, val outcome: String, val sha256: String?) {
        val ok: Boolean get() = outcome == "ok"
        val files = sortedMapOf<String, String>()
    }

    private val limits = ArchiveLimits { maxCompressionRatio = Int.MAX_VALUE; maxEntries = 1_000_000 }

    @Test
    fun conformanceFilesMatchTheReferenceTools() {
        val root = System.getenv("ARCHIVEKODEC_CONFORMANCE")?.let(::File) ?: return
        val expected = linkedMapOf<String, Expected>()
        for (line in File(root, "expected.tsv").readLines().filter { it.isNotBlank() }) {
            val fields = line.split('\t')
            if (fields[1] == "file") expected.getValue(fields[0]).files[fields[2]] = fields[3]
            else expected[fields[0]] = Expected(fields[1], fields[2], fields[3], fields[5].takeIf { it != "-" })
        }
        val statusFile = File(root, "status.tsv")
        val recorded = if (statusFile.exists()) statusFile.readLines().filter { it.isNotBlank() && !it.startsWith("#") }
            .associate { line -> line.split('\t').let { it[0] to (it[1] to it.getOrElse(2) { "" }) } } else emptyMap()
        val actual = linkedMapOf<String, String>()
        for ((key, reference) in expected) {
            // The reference tool timed out or wrote too much: nothing to compare with.
            if (reference.outcome == "skip") continue
            actual[key] = status(File(root, "build/$key").readBytes(), reference)
            if (actual[key] == "differs" && System.getenv("ARCHIVEKODEC_CONFORMANCE_VERBOSE") == "1") println("^ $key")
        }
        if (System.getenv("ARCHIVEKODEC_CONFORMANCE_RECORD") == "1") {
            statusFile.writeText(buildString {
                append("# file\tstatus\treason. Written by ConformanceTest with ARCHIVEKODEC_CONFORMANCE_RECORD=1; files with status match are not listed.\n")
                for ((key, status) in actual) if (status != "match") {
                    append(key).append('\t').append(status).append('\t').append(recorded[key]?.second.orEmpty()).append('\n')
                }
            })
        }
        val crashes = actual.filterValues { it.startsWith("crash:") }
        val changed = actual.filter { (key, status) -> status != (recorded[key]?.first ?: "match") }
        val summary = actual.values.groupingBy { it.substringBefore(':') }.eachCount()
        println("Conformance: ${actual.size} files, $summary")
        if (crashes.isNotEmpty() || (changed.isNotEmpty() && System.getenv("ARCHIVEKODEC_CONFORMANCE_RECORD") != "1")) {
            fail("Crashes: $crashes\nStatus changed from conformance/status.tsv (rerun with ARCHIVEKODEC_CONFORMANCE_RECORD=1 " +
                "once the change is understood): " + changed.map { (key, status) -> "$key: ${recorded[key]?.first ?: "match"} -> $status" })
        }
    }

    private fun status(bytes: ByteArray, reference: Expected): String {
        val result: Any = try {
            if (reference.kind == "stream") {
                val decoder = Codecs.REGISTRY.decoder(CodecId(reference.codec)) ?: return "rejects-valid:no-decoder"
                sha256(decoder.decompress(bytes, limits))
            } else {
                ArchiveKodec.open(bytes, limits).use { reader ->
                    reader.entries().filter { it.type == EntryType.FILE || it.type == EntryType.HARD_LINK }
                        .associate { normalize(it.name) to sha256(reader.read(it)) }.toSortedMap()
                }
            }
        } catch (error: ArchiveException) {
            return if (reference.ok) "rejects-valid:${error::class.simpleName}" else "match"
        } catch (error: Throwable) {
            return "crash:${error::class.java.name}"
        }
        if (!reference.ok) return "accepts-invalid"
        val same = if (reference.kind == "stream") result == reference.sha256 else result == reference.files
        if (!same && System.getenv("ARCHIVEKODEC_CONFORMANCE_VERBOSE") == "1" && result is Map<*, *>) {
            // ARCHIVEKODEC_CONFORMANCE_VERBOSE=1 shows what differs, to write the reason down.
            val ours = result.keys.map { it.toString() }.toSet()
            println("  only in the reference: ${reference.files.keys - ours}; only in ArchiveKodec: ${ours - reference.files.keys}; " +
                "different bytes: ${ours.intersect(reference.files.keys).filter { result[it] != reference.files[it] }}")
        }
        return if (same) "match" else "differs"
    }

    private fun normalize(name: String): String = name.trimStart('/').removePrefix("./")

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
