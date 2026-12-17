package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.ar.ArWriter
import io.github.yuroyami.archivekodec.archive.cpio.CpioWriter
import io.github.yuroyami.archivekodec.archive.tar.TarWriter
import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.archive.zip.ZipMethod
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.fail

/**
 * The live differential lane (design/stage-1-measurement.md, S1): ArchiveKodec against the reference
 * tools, both ways, over a matrix of each tool's options.
 *
 * - It reads what each compressor and archiver writes, and
 * - each tool reads back what each ArchiveKodec encoder and writer writes, to the same bytes.
 *
 * Set ARCHIVEKODEC_DIFFERENTIAL=1 to run it; CI's differential job installs the tools and does. A
 * missing tool then fails the test; without the variable the test does nothing, so a machine without
 * the tools still passes. Each table row is one tool invocation: adding an option is one line.
 * A row marked [Case.known] is a gap with its reason: it must still fail, and the test fails when it
 * passes, so the mark is removed with the fix.
 */
class DifferentialTest {
    private val enabled = System.getenv("ARCHIVEKODEC_DIFFERENTIAL") == "1"
    private val limits = ArchiveLimits { maxCompressionRatio = Int.MAX_VALUE }

    /** One invocation of [tool]. [args] may hold `{in}`, `{out}` and `{dir}`, replaced by paths. */
    private class Case(val name: String, val tool: String, val args: List<String>, val known: String? = null)

    private fun case(name: String, command: String, known: String? = null): Case =
        command.split(' ').filter { it.isNotEmpty() }.let { Case(name, it.first(), it, known) }

    /** A shell script, for pipelines and `cd`; [tool] is the one it needs. */
    private fun script(name: String, tool: String, script: String, known: String? = null) = Case(name, tool, listOf("sh", "-c", script), known)

    // Inputs: text, incompressible bytes, one long run, and the edge sizes.
    private val inputs: Map<String, ByteArray> by lazy {
        val text = javaClass.classLoader.getResource("canterbury/alice29.txt")!!.readBytes()
        var state = 42
        val random = ByteArray(100_000) { state = state xor (state shl 13); state = state xor (state ushr 17); state = state xor (state shl 5); state.toByte() }
        mapOf("text" to text, "random" to random, "runs" to ByteArray(200_000) { 65 }, "empty" to ByteArray(0), "one" to byteArrayOf(7))
    }

    // A tree with nested directories, an empty file and every input kind, for the archivers.
    private val tree: Map<String, ByteArray> by lazy {
        mapOf(
            "a.txt" to inputs.getValue("text").copyOf(50_000),
            "dir/b.bin" to inputs.getValue("random").copyOf(30_000),
            "dir/sub/c.txt" to inputs.getValue("runs").copyOf(70_000),
            "empty.txt" to ByteArray(0),
        )
    }

    // Compressors: the command that compresses stdin to stdout with each option set, and the one that decompresses.
    private class Stream(val codec: String, val decode: String, val cases: List<Case>)

    private val streams = listOf(
        Stream("gzip", "gzip -dc", listOf(case("-1", "gzip -c -1"), case("-6", "gzip -c -6"), case("-9", "gzip -c -9"), case("-n", "gzip -c -n"))),
        Stream("bzip2", "bzip2 -dc", listOf(case("-1", "bzip2 -c -1"), case("-9", "bzip2 -c -9"))),
        Stream("xz", "xz -dc", listOf(
            case("-0", "xz -c -0"), case("-6", "xz -c -6"), case("-9e", "xz -c -9e"),
            case("check none", "xz -c --check=none"), case("check crc32", "xz -c --check=crc32"), case("check sha256", "xz -c --check=sha256"),
            case("64 KiB blocks", "xz -c -T1 --block-size=65536"),
            case("x86 filter", "xz -c --x86 --lzma2"), case("arm64 filter", "xz -c --arm64 --lzma2"),
            case("delta filter", "xz -c --delta=dist=4 --lzma2"),
        )),
        Stream("lzma", "xz --format=lzma -dc", listOf(case("-1", "xz --format=lzma -c -1"), case("-9", "xz --format=lzma -c -9"))),
        Stream("lzip", "lzip -dc", listOf(case("-0", "lzip -c -0"), case("-9", "lzip -c -9"), case("100 kB members", "lzip -c -b 100000"))),
        Stream("zstd", "zstd -dc -q", listOf(
            case("-1", "zstd -c -q -1"), case("-19", "zstd -c -q -19"), case("--ultra -22", "zstd -c -q --ultra -22"),
            case("no check", "zstd -c -q --no-check"), case("no content size", "zstd -c -q --no-content-size"),
            case("long window", "zstd -c -q --long=27"),
        )),
        Stream("brotli", "brotli -dc", listOf(case("-q 0", "brotli -c -q 0"), case("-q 6", "brotli -c -q 6"),
            case("-q 11", "brotli -c -q 11"), case("window 10", "brotli -c -w 10"), case("window 24", "brotli -c -q 11 -w 24"))),
        Stream("lz4", "lz4 -dc -q", listOf(
            case("-1", "lz4 -c -q -1"), case("-9", "lz4 -c -q -9"), case("no frame checksum", "lz4 -c -q --no-frame-crc"),
            case("linked blocks", "lz4 -c -q -BD"), case("64 KiB blocks", "lz4 -c -q -B4"), case("4 MiB blocks", "lz4 -c -q -B7"),
            case("block checksums", "lz4 -c -q -BX"), case("content size", "lz4 -c -q --content-size"),
            case("legacy frame", "lz4 -c -q -l"),
        )),
        Stream("lzop", "lzop -dc", listOf(case("-1", "lzop -c -1"), case("-9", "lzop -c -9"))),
        Stream("compress", "compress -dc", listOf(
            // -f writes the stream even when it is larger than its input.
            case("9 bits", "compress -c -f -b 9", known = "the code-width change of a nine-bit stream is not pinned down; refused"),
            case("12 bits", "compress -c -f -b 12"), case("16 bits", "compress -c -f -b 16"),
        )),
    )

    // Archivers: each writes {out} from the tree in {dir}.
    private val archivers = listOf(
        script("zip -0", "zip", "cd {dir} && zip -q -r -0 {out} ."), script("zip -9", "zip", "cd {dir} && zip -q -r -9 {out} ."),
        script("zip bzip2", "zip", "cd {dir} && zip -q -r -Z bzip2 {out} ."), script("zip no extra fields", "zip", "cd {dir} && zip -q -r -X {out} ."),
        script("zip streamed", "zip", "cd {dir} && find . -type f | sort | zip -q - -@ > {out}"),
        case("7z lzma2", "7z a -bd -y -m0=LZMA2 {out} {dir}/."), case("7z lzma", "7z a -bd -y -m0=LZMA {out} {dir}/."),
        case("7z ppmd", "7z a -bd -y -m0=PPMd {out} {dir}/."), case("7z bzip2", "7z a -bd -y -m0=BZip2 {out} {dir}/."),
        case("7z deflate", "7z a -bd -y -m0=Deflate {out} {dir}/."), case("7z deflate64", "7z a -bd -y -m0=Deflate64 {out} {dir}/."),
        case("7z copy", "7z a -bd -y -m0=Copy {out} {dir}/."), case("7z not solid", "7z a -bd -y -ms=off {out} {dir}/."),
        case("7z bcj", "7z a -bd -y -m0=BCJ -m1=LZMA2 {out} {dir}/."), case("7z uncompressed header", "7z a -bd -y -mhc=off {out} {dir}/."),
        script("7z zip deflate64", "7z", "7z a -bd -y -tzip -mm=Deflate64 {out}.zip {dir}/. ; mv {out}.zip {out}"),
        script("7z zip bzip2", "7z", "7z a -bd -y -tzip -mm=BZip2 {out}.zip {dir}/. ; mv {out}.zip {out}"),
        script("7z zip lzma", "7z", "7z a -bd -y -tzip -mm=LZMA {out}.zip {dir}/. ; mv {out}.zip {out}"),
        script("7z zip ppmd", "7z", "7z a -bd -y -tzip -mm=PPMd {out}.zip {dir}/. ; mv {out}.zip {out}"),
        case("bsdtar ustar", "bsdtar -c -f {out} --format ustar -C {dir} ."), case("bsdtar pax", "bsdtar -c -f {out} --format pax -C {dir} ."),
        case("bsdtar gnutar", "bsdtar -c -f {out} --format gnutar -C {dir} ."), case("bsdtar v7", "bsdtar -c -f {out} --format v7tar -C {dir} ."),
        case("bsdtar cpio odc", "bsdtar -c -f {out} --format cpio -C {dir} ."), case("bsdtar cpio newc", "bsdtar -c -f {out} --format newc -C {dir} ."),
        case("bsdtar zip", "bsdtar -c -f {out} --format zip -C {dir} ."), case("bsdtar 7z", "bsdtar -c -f {out} --format 7zip -C {dir} ."),
        case("bsdtar iso9660", "bsdtar -c -f {out} --format iso9660 -C {dir} ."),
        case("bsdtar tar.gz", "bsdtar -c -z -f {out} --format pax -C {dir} ."), case("bsdtar tar.xz", "bsdtar -c -J -f {out} --format pax -C {dir} ."),
        case("tar gnu", "tar -c -f {out} --format=gnu -C {dir} ."), case("tar posix", "tar -c -f {out} --format=posix -C {dir} ."),
        case("tar oldgnu", "tar -c -f {out} --format=oldgnu -C {dir} ."),
        script("cpio newc", "cpio", "cd {dir} && find . | sort | cpio --quiet -o -H newc > {out}"),
        script("cpio crc", "cpio", "cd {dir} && find . | sort | cpio --quiet -o -H crc > {out}"),
        script("cpio odc", "cpio", "cd {dir} && find . | sort | cpio --quiet -o -H odc > {out}"),
        case("squashfs gzip", "mksquashfs {dir} {out} -noappend -quiet -comp gzip"), case("squashfs xz", "mksquashfs {dir} {out} -noappend -quiet -comp xz"),
        case("squashfs lzo", "mksquashfs {dir} {out} -noappend -quiet -comp lzo"), case("squashfs lz4", "mksquashfs {dir} {out} -noappend -quiet -comp lz4"),
        case("squashfs zstd", "mksquashfs {dir} {out} -noappend -quiet -comp zstd"), case("squashfs lzma", "mksquashfs {dir} {out} -noappend -quiet -comp lzma"),
        case("squashfs uncompressed", "mksquashfs {dir} {out} -noappend -quiet -noI -noD -noF"),
        case("wim none", "wimlib-imagex capture {dir} {out} --compress=none"), case("wim xpress", "wimlib-imagex capture {dir} {out} --compress=XPRESS"),
        case("wim lzx", "wimlib-imagex capture {dir} {out} --compress=LZX"), case("wim lzms", "wimlib-imagex capture {dir} {out} --compress=LZMS"),
        case("wim lzms 32k chunks", "wimlib-imagex capture {dir} {out} --compress=LZMS --chunk-size=32768"),
        case("wim solid", "wimlib-imagex capture {dir} {out} --solid"),
        case("wim solid 32k chunks", "wimlib-imagex capture {dir} {out} --solid --solid-chunk-size=32768"),
        case("wim solid lzx", "wimlib-imagex capture {dir} {out} --solid --solid-compress=LZX --solid-chunk-size=32768"),
        case("wim solid xpress", "wimlib-imagex capture {dir} {out} --solid --solid-compress=XPRESS --solid-chunk-size=32768"),
        case("iso rock ridge joliet", "xorriso -as mkisofs -quiet -R -J -o {out} {dir}"),
        case("iso level 3", "xorriso -as mkisofs -quiet -iso-level 3 -R -o {out} {dir}"),
        script("cab mszip", "gcab", "cd {dir} && gcab -c -z {out} a.txt dir/b.bin dir/sub/c.txt empty.txt"),
        script("cab stored", "gcab", "cd {dir} && gcab -c {out} a.txt dir/b.bin dir/sub/c.txt empty.txt"),
        case("bsdtar xar none", "bsdtar -c -f {out} --format xar --options xar:compression=none -C {dir} ."),
        case("bsdtar xar gzip", "bsdtar -c -f {out} --format xar --options xar:compression=gzip -C {dir} ."),
        case("bsdtar xar bzip2", "bsdtar -c -f {out} --format xar --options xar:compression=bzip2 -C {dir} ."),
        case("bsdtar xar lzma", "bsdtar -c -f {out} --format xar --options xar:compression=lzma,xar:checksum=md5 -C {dir} ."),
        case("bsdtar xar xz", "bsdtar -c -f {out} --format xar --options xar:compression=xz,xar:checksum=none -C {dir} ."),
    )

    @Test
    fun readsWhatEachCompressorWrites() = report { failures ->
        for (stream in streams) {
            val decoder = Codecs.REGISTRY.decoder(CodecId(stream.codec)) ?: fail("No ${stream.codec} decoder")
            for (case in stream.cases) for ((kind, input) in inputs) {
                check(failures, "${stream.codec} ${case.name} $kind", case.known) {
                    val compressed = run(case.tool, case.args, input)
                    decoder.decompress(compressed, limits).contentEquals(input)
                }
            }
        }
    }

    @Test
    fun compressorsReadWhatEachEncoderWrites() = report { failures ->
        for (stream in streams) {
            val encoder = Codecs.REGISTRY.encoder(CodecId(stream.codec)) ?: continue
            for ((kind, input) in inputs) {
                check(failures, "${stream.codec} encoder $kind", null) {
                    run(stream.decode.substringBefore(' '), stream.decode.split(' '), encoder.compress(input)).contentEquals(input)
                }
            }
        }
    }

    @Test
    fun readsWhatEachArchiverWrites() = report { failures ->
        for (case in archivers) withTree { dir ->
            val out = File(dir.parentFile, "archive.out").apply { delete() }
            check(failures, case.name, case.known) {
                run(case.tool, case.args.map { it.replace("{dir}", dir.path).replace("{out}", out.path) }, ByteArray(0))
                ArchiveKodec.open(out.readBytes(), limits).use { reader ->
                    val files = reader.entries().filter { it.type == EntryType.FILE }
                        .associate { it.name.removePrefix("./").removePrefix("/") to reader.read(it) }
                    sameFiles(files, tree)
                }
            }
        }
    }

    @Test
    fun archiversReadWhatEachWriterWrites() = report { failures ->
        val writers = mapOf(
            "tar" to { TarWriter.write(tree.map { (name, data) -> TarWriter.FileSpec(name, data) }) },
            "cpio" to { CpioWriter.write(tree.map { (name, data) -> CpioWriter.FileSpec(name, data) }) },
            "zip deflated" to { ZipWriter.write(tree.map { (name, data) -> ZipWriter.FileSpec(name, data) }) },
            "zip stored" to { ZipWriter.write(tree.map { (name, data) -> ZipWriter.FileSpec(name, data, ZipMethod.STORED) }) },
            "ar" to { ArWriter.write(tree.map { (name, data) -> ArWriter.FileSpec(name.substringAfterLast('/'), data) }) },
        )
        val bsdtar = case("bsdtar", "bsdtar -x -f {in} -C {dir}")
        val extractors = mapOf(
            "tar" to listOf(case("GNU tar", "tar -x -f {in} -C {dir}"), bsdtar),
            "cpio" to listOf(script("GNU cpio", "cpio", "cd {dir} && cpio --quiet -i -d < {in}"), bsdtar),
            "zip deflated" to listOf(case("unzip", "unzip -q {in} -d {dir}"), bsdtar, case("7z", "7z x -bd -y -o{dir} {in}")),
            "zip stored" to listOf(case("unzip", "unzip -q {in} -d {dir}"), bsdtar),
            "ar" to listOf(script("ar", "ar", "cd {dir} && ar x {in}"), bsdtar),
        )
        for ((format, write) in writers) for (extractor in extractors.getValue(format)) {
            val scratch = createTempDirectory("differential").toFile()
            try {
                val archive = File(scratch, "in.archive").apply { writeBytes(write()) }
                val dir = File(scratch, "out").apply { mkdirs() }
                check(failures, "$format by ${extractor.name}", null) {
                    run(extractor.tool, extractor.args.map { it.replace("{in}", archive.path).replace("{dir}", dir.path) }, ByteArray(0))
                    val expected = if (format == "ar") tree.mapKeys { it.key.substringAfterLast('/') } else tree
                    sameFiles(dir.walkTopDown().filter { it.isFile }.associate { it.relativeTo(dir).invariantSeparatorsPath to it.readBytes() }, expected)
                }
            } finally {
                scratch.deleteRecursively()
            }
        }
    }

    private fun sameFiles(actual: Map<String, ByteArray>, expected: Map<String, ByteArray>): Boolean =
        actual.keys == expected.keys && expected.all { (name, data) -> actual.getValue(name).contentEquals(data) }

    private fun withTree(block: (File) -> Unit) {
        val scratch = createTempDirectory("differential").toFile()
        try {
            val dir = File(scratch, "tree")
            for ((name, data) in tree) File(dir, name).apply { parentFile.mkdirs(); writeBytes(data) }
            block(dir)
        } finally {
            scratch.deleteRecursively()
        }
    }

    /** Run [command] with [input] on stdin and return stdout; a missing [tool] or a nonzero exit fails the case. */
    private fun run(tool: String, command: List<String>, input: ByteArray): ByteArray {
        if (!onPath(tool)) throw MissingTool(tool)
        val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        // A tool that never reads stdin closes it early; the broken pipe is not the tool's failure.
        val writer = Thread { try { process.outputStream.use { it.write(input) } } catch (_: java.io.IOException) {} }.apply { start() }
        val output = process.inputStream.readBytes()
        writer.join()
        check(process.waitFor(120, TimeUnit.SECONDS)) { "${command.joinToString(" ")} timed out" }
        check(process.exitValue() == 0) { "${command.joinToString(" ")} exited with ${process.exitValue()}" }
        return output
    }

    private class MissingTool(val tool: String) : Exception("$tool is not installed")

    private fun onPath(tool: String): Boolean =
        System.getenv("PATH").split(File.pathSeparator).any { File(it, tool).canExecute() }

    private fun check(failures: MutableList<String>, name: String, known: String?, block: () -> Boolean) {
        val passed = try {
            block()
        } catch (missing: MissingTool) {
            failures += "$name: ${missing.message}"
            return
        } catch (error: Throwable) {
            if (known == null) failures += "$name: ${error::class.simpleName}: ${error.message}"
            false
        }
        if (passed && known != null) failures += "$name: passes now; remove its known gap ($known)"
        if (!passed && known == null && failures.lastOrNull()?.startsWith("$name:") != true) failures += "$name: different bytes or files"
        if (!passed && known != null) println("Known gap, $name: $known")
    }

    private fun report(block: (MutableList<String>) -> Unit) {
        if (!enabled) return
        val failures = mutableListOf<String>()
        block(failures)
        if (failures.isNotEmpty()) fail("${failures.size} differential cases failed:\n" + failures.joinToString("\n"))
    }
}
