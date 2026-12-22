package io.github.yuroyami.archivekodec

import io.github.yuroyami.archivekodec.archive.ar.ArWriteOptions
import io.github.yuroyami.archivekodec.archive.zip.ZipWriteOptions
import io.github.yuroyami.archivekodec.archive.dmg.HfsWriteOptions
import io.github.yuroyami.archivekodec.archive.dmg.DmgWriteOptions
import io.github.yuroyami.archivekodec.archive.xar.XarWriteOptions
import io.github.yuroyami.archivekodec.archive.rpm.RpmWriteOptions
import io.github.yuroyami.archivekodec.archive.lha.LhaWriteOptions
import io.github.yuroyami.archivekodec.archive.cab.CabWriteOptions
import io.github.yuroyami.archivekodec.archive.wim.WimWriteOptions
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsWriteOptions
import io.github.yuroyami.archivekodec.archive.iso.IsoWriteOptions
import io.github.yuroyami.archivekodec.archive.write
import io.github.yuroyami.archivekodec.archive.putFile
import io.github.yuroyami.archivekodec.archive.plainFile
import io.github.yuroyami.archivekodec.archive.zipFile
import io.github.yuroyami.archivekodec.archive.ArchiveTime
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.tar.TarStreamWriter
import io.github.yuroyami.archivekodec.archive.ar.ArWriter
import io.github.yuroyami.archivekodec.archive.cab.CabWriter
import io.github.yuroyami.archivekodec.archive.wim.WimWriter
import io.github.yuroyami.archivekodec.archive.dmg.DmgWriter
import io.github.yuroyami.archivekodec.codec.lzfse.Lzfse
import io.github.yuroyami.archivekodec.archive.dmg.HfsWriter
import io.github.yuroyami.archivekodec.archive.lha.LhaWriter
import io.github.yuroyami.archivekodec.archive.rpm.RpmWriter
import io.github.yuroyami.archivekodec.archive.xar.XarWriter
import io.github.yuroyami.archivekodec.archive.cpio.CpioWriter
import io.github.yuroyami.archivekodec.archive.iso.IsoWriter
import io.github.yuroyami.archivekodec.archive.squashfs.SquashfsWriter
import io.github.yuroyami.archivekodec.archive.tar.TarWriter
import io.github.yuroyami.archivekodec.archive.use
import io.github.yuroyami.archivekodec.archive.zip.ZipMethod
import io.github.yuroyami.archivekodec.archive.zip.ZipStreamWriter
import io.github.yuroyami.archivekodec.archive.zip.ZipWriter
import io.github.yuroyami.archivekodec.archive.ByteArrayRandomAccessSink
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipCoder
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipStreamWriter
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriteOptions
import io.github.yuroyami.archivekodec.archive.sevenzip.SevenZipWriter
import io.github.yuroyami.archivekodec.codec.lzma.BranchArchitecture
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.fail

/**
 * The live differential lane: ArchiveKodec against the reference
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

    /** A 7z writer setting for the archivers' matrix, with the gaps of 7-Zip and of libarchive. */
    private class SevenZipCase(val options: () -> SevenZipWriteOptions, val known7z: String? = null, val knownBsdtar: String? = null)

    private val sevenZipWriters: Map<String, SevenZipCase> by lazy {
        val noAes = "libarchive reads no 7z AES"
        fun case(known7z: String? = null, knownBsdtar: String? = null, configure: SevenZipWriteOptions.Builder.() -> Unit) =
            SevenZipCase({ SevenZipWriteOptions(configure) }, known7z, knownBsdtar)
        mapOf(
            "7z lzma2" to case { },
            "7z copy" to case { methods = listOf(SevenZipCoder.COPY); solid = false; compressHeaders = false },
            "7z lzma" to case { methods = listOf(SevenZipCoder.lzma()) },
            "7z ppmd" to case { methods = listOf(SevenZipCoder.ppmd()) },
            "7z bzip2" to case { methods = listOf(SevenZipCoder.bzip2()) },
            "7z deflate" to case { methods = listOf(SevenZipCoder.deflate()) },
            "7z deflate64" to case(knownBsdtar = "libarchive has no Deflate64") { methods = listOf(SevenZipCoder.deflate64()) },
            "7z delta" to case { methods = listOf(SevenZipCoder.delta(4), SevenZipCoder.lzma2()) },
            "7z x86" to case { methods = listOf(SevenZipCoder.branch(BranchArchitecture.X86), SevenZipCoder.lzma2()) },
            "7z arm64" to case { methods = listOf(SevenZipCoder.branch(BranchArchitecture.ARM64), SevenZipCoder.lzma2()) },
            "7z risc-v" to case(known7z = "7-Zip before 24 has no RISC-V filter", knownBsdtar = "libarchive has no RISC-V filter in 7z") {
                methods = listOf(SevenZipCoder.branch(BranchArchitecture.RISC_V), SevenZipCoder.lzma2())
            },
            "7z x86 delta" to case(knownBsdtar = "libarchive takes at most one filter before the compressor") {
                methods = listOf(SevenZipCoder.branch(BranchArchitecture.X86), SevenZipCoder.delta(2), SevenZipCoder.lzma2())
            },
            "7z bcj2" to case { methods = listOf(SevenZipCoder.BCJ2, SevenZipCoder.lzma2()) },
            "7z solid by count" to case { solidBlockFiles = 2 },
            "7z solid by size" to case { solidBlockSize = 60_000 },
            "7z aes" to case(knownBsdtar = noAes) { password = SEVEN_ZIP_PASSWORD.toCharArray(); keyDerivationPower = 10 },
            "7z aes headers" to case(knownBsdtar = noAes) { password = SEVEN_ZIP_PASSWORD.toCharArray(); encryptHeaders = true; keyDerivationPower = 10 },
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
                // lzop's levels: LZO1X-1(15), LZO1X-1 and the LZO1X-999 search.
                if (stream.codec == "lzop") for (level in listOf(1, 3, 7, 9)) check(failures, "lzop encoder -$level $kind", null) {
                    run(stream.decode.substringBefore(' '), stream.decode.split(' '), encoder.compress(input, LevelOptions(level))).contentEquals(input)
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
            "tar" to { TarWriter.write(tree.map { (name, data) -> plainFile(name, data) }) },
            "cpio" to { CpioWriter.write(tree.map { (name, data) -> plainFile(name, data) }) },
            "zip deflated" to { ZipWriter.write(tree.map { (name, data) -> zipFile(name, data) }) },
            "zip stored" to { ZipWriter.write(tree.map { (name, data) -> zipFile(name, data, ZipMethod.STORED) }) },
            "ar" to { ArWriter.write(tree.map { (name, data) -> plainFile(name.substringAfterLast('/'), data) }) },
            "ar bsd" to { ArWriter.write(tree.map { (name, data) -> plainFile(name.substringAfterLast('/'), data) }, ArWriteOptions { nameStyle = ArWriter.NameStyle.BSD }) },
            "ar with index" to { ArWriter.write(tree.map { (name, data) -> plainFile(name.substringAfterLast('/'), data) },
                ArWriteOptions { symbols = tree.entries.associate { (name, _) -> name.substringAfterLast('/') to listOf("s_$name") } }) },
            "tar pax" to { TarWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }) },
            "cpio entries" to { CpioWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }) },
            "iso" to { IsoWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }) },
            "iso joliet level 1" to { IsoWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }, IsoWriteOptions { level = 1; rockRidge = false }) },
            "iso zisofs" to { IsoWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }, IsoWriteOptions { zisofs = true }) },
            "cab mszip" to { CabWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }) },
            "cab stored" to { CabWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }, CabWriteOptions { method = CodecId.STORE }) },
            "cab lzx" to { CabWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }, CabWriteOptions { method = CodecId.LZX }) },
            "cab folders" to {
                CabWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) { method = if ('/' in name) CodecId.LZX else CodecId.DEFLATE } },
                    CabWriteOptions { folderSize = 40_000 })
            },
            "wim lzx" to { WimWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }) },
            "wim xpress" to { WimWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }, WimWriteOptions { compression = CodecId.XPRESS_HUFFMAN }) },
            "wim stored" to { WimWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }, WimWriteOptions { compression = CodecId.STORE }) },
            "xar zlib" to { XarWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }) },
            "xar bzip2" to { XarWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }, XarWriteOptions { compression = CodecId.BZIP2 }) },
            "xar xz" to { XarWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }, XarWriteOptions { compression = CodecId.XZ }) },
            "lha lh5" to { LhaWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }) },
            "lha lh7 level 1" to { LhaWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }, LhaWriteOptions { method = LhaWriter.LH7; headerLevel = 1 }) },
            "lha lh6 level 0" to { LhaWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }, LhaWriteOptions { method = LhaWriter.LH6; headerLevel = 0 }) },
            "rpm gzip" to { RpmWriter.write(RpmWriter.Package("tree", "1", "1"), tree.map { (name, data) -> EntrySpec.file(name, data) }) },
            "rpm xz" to { RpmWriter.write(RpmWriter.Package("tree", "1", "1"), tree.map { (name, data) -> EntrySpec.file(name, data) }, RpmWriteOptions { compression = CodecId.XZ }) },
            "rpm zstd" to { RpmWriter.write(RpmWriter.Package("tree", "1", "1"), tree.map { (name, data) -> EntrySpec.file(name, data) }, RpmWriteOptions { compression = CodecId.ZSTD; level = 3 }) },
            "hfs+" to { HfsWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }) },
            "hfsx" to { HfsWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }, HfsWriteOptions { caseSensitive = true; blockSize = 512 }) },
            "dmg zlib" to { DmgWriter.writeVolume(tree.map { (name, data) -> EntrySpec.file(name, data) }) },
            "dmg bzip2" to { DmgWriter.writeVolume(tree.map { (name, data) -> EntrySpec.file(name, data) }, options = DmgWriteOptions { compression = CodecId.BZIP2 }) },
            "dmg lzfse" to { DmgWriter.writeVolume(tree.map { (name, data) -> EntrySpec.file(name, data) }, options = DmgWriteOptions { compression = Lzfse.ID; layout = DmgWriter.Layout.NONE }) },
        ) + SquashfsWriter.Compression.entries.associate { compression ->
            "squashfs ${compression.name.lowercase()}" to {
                SquashfsWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }, SquashfsWriteOptions { this.compression = compression })
            }
        } + zipMethods.associate { method ->
            "zip ${method.name.lowercase()}" to { ZipWriter.write(tree.map { (name, data) -> zipFile(name, data, method) }, Codecs.REGISTRY) }
        } + zipMethods.associate { method ->
            "zip stream ${method.name.lowercase()}" to {
                val out = java.io.ByteArrayOutputStream()
                ZipStreamWriter(ByteSink { b, o, l -> out.write(b, o, l) }, ZipWriteOptions { codecs = Codecs.REGISTRY }).apply {
                    for ((name, data) in tree) putFile(name, ByteSource.of(data), method)
                    finish()
                }
                out.toByteArray()
            }
        } + sevenZipWriters.mapValues { (_, writer) ->
            { SevenZipWriter.write(tree.map { (name, data) -> EntrySpec.file(name, data) }, writer.options().copy { codecs = Codecs.REGISTRY }) }
        } + mapOf(
            "7z stream" to {
                val sink = ByteArrayRandomAccessSink()
                SevenZipStreamWriter(sink, SevenZipWriteOptions { codecs = Codecs.REGISTRY; solidBlockFiles = 2 }).apply {
                    for ((name, data) in tree) put(EntrySpec(name) { data(ByteSource.of(data), data.size.toLong()) })
                    finish()
                }
                sink.toByteArray()
            },
        )
        val bsdtar = case("bsdtar", "bsdtar -x -f {in} -C {dir}")
        val xorriso = case("xorriso", "xorriso -osirrox on -indev {in} -extract / {dir}")
        val extractors = mapOf(
            "tar" to listOf(case("GNU tar", "tar -x -f {in} -C {dir}"), bsdtar),
            "cpio" to listOf(script("GNU cpio", "cpio", "cd {dir} && cpio --quiet -i -d < {in}"), bsdtar),
            "zip deflated" to listOf(case("unzip", "unzip -q {in} -d {dir}"), bsdtar, case("7z", "7z x -bd -y -o{dir} {in}")),
            "zip stored" to listOf(case("unzip", "unzip -q {in} -d {dir}"), bsdtar),
            "ar" to listOf(script("ar", "ar", "cd {dir} && ar x {in}"), bsdtar),
            "ar bsd" to listOf(script("ar", "ar", "cd {dir} && ar x {in}"), bsdtar),
            "ar with index" to listOf(
                script("ar", "ar", "cd {dir} && ar x {in}"),
                case("bsdtar", "bsdtar -x -f {in} -C {dir}", known = "libarchive extracts GNU ar's symbol index as a member named /, as for GNU ar's own"),
            ),
            "tar pax" to listOf(case("GNU tar", "tar -x -f {in} -C {dir}"), bsdtar),
            "cpio entries" to listOf(script("GNU cpio", "cpio", "cd {dir} && cpio --quiet -i -d < {in}"), bsdtar),
            "iso" to listOf(xorriso, bsdtar, case("7z", "7z x -bd -y -o{dir} {in}")),
            "iso joliet level 1" to listOf(xorriso, bsdtar, case("7z", "7z x -bd -y -o{dir} {in}")),
            "iso zisofs" to listOf(xorriso, bsdtar, case("7z", "7z x -bd -y -o{dir} {in}", known = "7-Zip lists zisofs files and extracts them compressed")),
        ) + listOf("cab mszip", "cab stored", "cab lzx", "cab folders").associateWith {
            listOf(case("cabextract", "cabextract -q -d {dir} {in}"), case("gcab", "gcab -x -C {dir} {in}"), bsdtar)
        } + listOf("wim lzx", "wim xpress", "wim stored").associateWith {
            listOf(case("wimlib", "wimlib-imagex apply {in} 1 {dir}"), case("7z", "7z x -bd -y -o{dir} {in}"))
        } + listOf("xar zlib", "xar bzip2", "xar xz").associateWith {
            // 7-Zip lists the table of contents as a file, [TOC].xml.
            listOf(bsdtar, case("7z", "7z x -bd -y -o{dir} {in} -x![TOC].xml", known = if (it == "xar xz") "7-Zip 23.01 has no xz in XAR" else null))
        } + listOf("lha lh5", "lha lh7 level 1", "lha lh6 level 0").associateWith {
            listOf(script("lhasa", "lha", "cd {dir} && lha xq {in}"), bsdtar, case("7z", "7z x -bd -y -o{dir} {in}"))
        } + listOf("rpm gzip", "rpm xz", "rpm zstd").associateWith {
            listOf(script("rpm2cpio", "rpm2cpio", "cd {dir} && rpm2cpio {in} | cpio -idm --quiet"), bsdtar)
        } + listOf("hfs+", "hfsx", "dmg zlib", "dmg bzip2", "dmg lzfse").associateWith {
            // 7-Zip extracts into a folder named after the volume.
            listOf(script("7z", "7z", "cd {dir} && 7z x -bd -y -o.volume {in} > /dev/null && mv .volume/Untitled/* . && rm -r .volume"))
        } + SquashfsWriter.Compression.entries.associate { compression ->
            "squashfs ${compression.name.lowercase()}" to listOf(
                case("unsquashfs", "unsquashfs -f -no-xattrs -d {dir} {in}"),
                case("7z", "7z x -bd -y -o{dir} {in}", known = when (compression) {
                    SquashfsWriter.Compression.LZ4, SquashfsWriter.Compression.ZSTD -> "7-Zip 23.01 has no LZ4 or zstd in SquashFS"
                    else -> null
                }),
            )
        } + zipMethods.flatMap { method -> listOf("zip ${method.name.lowercase()}", "zip stream ${method.name.lowercase()}").map { format ->
            format to listOf(
                case("7z", "7z x -bd -y -o{dir} {in}", known = if (method == ZipMethod.ZSTD) "7-Zip before 24.05 has no zstd in ZIP" else null),
                if (method == ZipMethod.DEFLATE64) case("bsdtar", "bsdtar -x -f {in} -C {dir}", known = "libarchive has no Deflate64") else bsdtar,
            )
        } } + sevenZipWriters.mapValues { (_, writer) ->
            listOf(
                case("7z", "7z x -bd -y -p$SEVEN_ZIP_PASSWORD -o{dir} {in}", known = writer.known7z),
                case("bsdtar", "bsdtar -x -f {in} -C {dir}", known = writer.knownBsdtar),
            )
        } + mapOf("7z stream" to listOf(case("7z", "7z x -bd -y -o{dir} {in}"), bsdtar))
        for ((format, write) in writers) for (extractor in extractors.getValue(format)) {
            val scratch = createTempDirectory("differential").toFile()
            try {
                val archive = File(scratch, "in.archive").apply { writeBytes(write()) }
                val dir = File(scratch, "out").apply { mkdirs() }
                check(failures, "$format by ${extractor.name}", extractor.known) {
                    run(extractor.tool, extractor.args.map { it.replace("{in}", archive.path).replace("{dir}", dir.path) }, ByteArray(0))
                    val expected = if (format.startsWith("ar")) tree.mapKeys { it.key.substringAfterLast('/') } else tree
                    sameFiles(dir.walkTopDown().filter { it.isFile }.associate { it.relativeTo(dir).invariantSeparatorsPath to it.readBytes() }, expected)
                }
            } finally {
                scratch.deleteTreeNoFollow()
            }
        }
    }

    /**
     * GNU tar and bsdtar extract every pax feature of the [EntrySpec] writers (D2, D5): long names
     * and link targets, nanosecond times, extended attributes, symbolic and hard links, FIFOs and
     * a sparse file; and list devices, large ids and long owner names, which extraction needs
     * root to restore.
     */
    @Test
    fun tarToolsReadEveryPaxFeature() = report { failures ->
        val text = inputs.getValue("text").copyOf(20_000)
        val sparse = ByteArray(1 shl 20).also { it.fill(7, 0, 1000); it.fill(9, 700_000, 700_100) }
        val long = "deep/" + "d".repeat(120) + "/" + "f".repeat(120) + ".txt"
        val time = ArchiveTime(1_700_000_000, 123_456_700)
        val xattr = byteArrayOf(0, 1, 2, 10, 61, -1)
        val extracted = listOf(
            EntrySpec.directory("t"),
            EntrySpec.file("t/a.txt", text) { lastModified = time; xattrs = mapOf("user.archivekodec" to xattr) },
            EntrySpec.file("t/$long", text),
            EntrySpec.symbolicLink("t/link", "a.txt"),
            EntrySpec.symbolicLink("t/longlink", long),
            EntrySpec.hardLink("t/hard", "t/a.txt"),
            EntrySpec("t/fifo") { type = EntryType.FIFO },
            EntrySpec("t/sparse.bin") { data(sparse); holes = listOf(EntrySpec.Hole(1000, 699_000), EntrySpec.Hole(700_100, sparse.size - 700_100L)) },
        )
        val listed = listOf(
            EntrySpec("t/chr") { type = EntryType.CHARACTER_DEVICE; deviceMajor = 1; deviceMinor = 3 },
            EntrySpec("t/blk") { type = EntryType.BLOCK_DEVICE; deviceMajor = 8; deviceMinor = 1 },
            EntrySpec.file("t/owned", text) { uid = 3_000_000; gid = 4_000_000; ownerName = "o".repeat(40); groupName = "staff" },
        )
        val writers = mapOf<String, (List<EntrySpec>) -> ByteArray>(
            "TarWriter" to { TarWriter.write(it) },
            "TarStreamWriter" to { entries ->
                val out = java.io.ByteArrayOutputStream()
                TarStreamWriter(ByteSink { b, o, l -> out.write(b, o, l) }).apply { entries.forEach { put(it) }; finish() }
                out.toByteArray()
            },
        )
        val tools = listOf(
            Triple("GNU tar", "tar --xattrs -x -f {in} -C {dir}", "tar -tv --numeric-owner -f {in}"),
            Triple("bsdtar", "bsdtar --xattrs -x -f {in} -C {dir}", "bsdtar -tv --numeric-owner -f {in}"),
        )
        for ((writerName, write) in writers) for ((tool, extract, list) in tools) {
            val scratch = createTempDirectory("differential").toFile()
            try {
                val archive = File(scratch, "in.tar").apply { writeBytes(write(extracted)) }
                val dir = File(scratch, "out").apply { mkdirs() }
                check(failures, "pax by $writerName, extracted by $tool", null) {
                    run(if (tool == "GNU tar") "tar" else "bsdtar",
                        extract.split(' ').map { it.replace("{in}", archive.path).replace("{dir}", dir.path) }, ByteArray(0))
                    val t = dir.toPath().resolve("t")
                    val a = t.resolve("a.txt")
                    val nofollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
                    val view = java.nio.file.Files.getFileAttributeView(a, java.nio.file.attribute.UserDefinedFileAttributeView::class.java)
                    val stored = java.nio.ByteBuffer.allocate(view.size("archivekodec")).also { view.read("archivekodec", it) }.array()
                    java.nio.file.Files.readAllBytes(a).contentEquals(text) &&
                        java.nio.file.Files.readAllBytes(t.resolve(long)).contentEquals(text) &&
                        java.nio.file.Files.readAllBytes(t.resolve("sparse.bin")).contentEquals(sparse) &&
                        java.nio.file.Files.getLastModifiedTime(a).to(TimeUnit.NANOSECONDS) == 1_700_000_000_123_456_700L &&
                        stored.contentEquals(xattr) &&
                        java.nio.file.Files.readSymbolicLink(t.resolve("link")).toString() == "a.txt" &&
                        java.nio.file.Files.readSymbolicLink(t.resolve("longlink")).toString() == long &&
                        java.nio.file.Files.getAttribute(t.resolve("hard"), "unix:ino") == java.nio.file.Files.getAttribute(a, "unix:ino") &&
                        (java.nio.file.Files.getAttribute(t.resolve("fifo"), "unix:mode", nofollow) as Int) and 0xF000 == 0x1000
                }
                File(scratch, "listed.tar").writeBytes(write(listed))
                check(failures, "pax by $writerName, listed by $tool", null) {
                    val listing = run(if (tool == "GNU tar") "tar" else "bsdtar",
                        list.split(' ').map { it.replace("{in}", File(scratch, "listed.tar").path) }, ByteArray(0)).decodeToString()
                    val lines = listing.lines()
                    lines.any { it.startsWith("c") && "1,3" in it.replace(" ", "") && it.endsWith("t/chr") } &&
                        lines.any { it.startsWith("b") && "8,1" in it.replace(" ", "") && it.endsWith("t/blk") } &&
                        lines.any { "3000000" in it && "4000000" in it && it.endsWith("t/owned") }
                }
            } finally {
                scratch.deleteTreeNoFollow()
            }
        }
    }

    /** `ar t` lists, and `nm --print-armap` reads the symbol index of, the GNU, BSD and thin archives ArWriter writes. */
    @Test
    fun arToolsReadTheSymbolIndex() = report { failures ->
        val members = listOf(
            plainFile("one.o", ByteArray(11) { 1 }),
            plainFile("a_member_name_past_sixteen_bytes.o", ByteArray(20) { 2 }),
        )
        val index = mapOf("one.o" to listOf("alpha", "beta"), "a_member_name_past_sixteen_bytes.o" to listOf("gamma"))
        val cases = mapOf(
            "GNU" to ArWriter.write(members, ArWriteOptions { symbols = index }),
            "BSD" to ArWriter.write(members, ArWriteOptions { symbols = index; nameStyle = ArWriter.NameStyle.BSD }),
            "thin" to ArWriter.write(
                members.map { it.copy { name = "sub/" + name } },
                ArWriteOptions { thin = true; symbols = index.mapKeys { "sub/" + it.key } },
            ),
        )
        for ((style, archive) in cases) {
            val scratch = createTempDirectory("differential").toFile()
            try {
                val file = File(scratch, "lib.a").apply { writeBytes(archive) }
                val prefix = if (style == "thin") "sub/" else ""
                // A thin archive's members are the files it names, next to it.
                if (style == "thin") for (m in members) File(scratch, "sub/${m.name}").apply { parentFile.mkdirs(); writeBytes(m.data!!) }
                check(failures, "ar $style by ar t", null) {
                    // From the archive's directory, since ar names a thin member by its path joined to the archive's.
                    run("ar", listOf("sh", "-c", "cd '${scratch.path}' && ar t lib.a"), ByteArray(0)).decodeToString().lines().filter { it.isNotEmpty() } ==
                        members.map { prefix + it.name }
                }
                check(failures, "ar $style by nm --print-armap", null) {
                    val listed = run("nm", listOf("sh", "-c", "cd '${scratch.path}' && nm --print-armap lib.a"), ByteArray(0)).decodeToString().lines()
                        .filter { " in " in it }.toSet()
                    listed == members.flatMap { m -> index.getValue(m.name).map { "$it in $prefix${m.name}" } }.toSet()
                }
            } finally {
                scratch.deleteTreeNoFollow()
            }
        }
    }

    /** The ZIP methods beyond STORED and DEFLATED, which the writers find in `Codecs.REGISTRY`. */
    private val zipMethods = ZipMethod.entries.filter { it != ZipMethod.STORED && it != ZipMethod.DEFLATED }

    private fun sameFiles(actual: Map<String, ByteArray>, expected: Map<String, ByteArray>): Boolean =
        actual.keys == expected.keys && expected.all { (name, data) -> actual.getValue(name).contentEquals(data) }

    private fun withTree(block: (File) -> Unit) {
        val scratch = createTempDirectory("differential").toFile()
        try {
            val dir = File(scratch, "tree")
            for ((name, data) in tree) File(dir, name).apply { parentFile.mkdirs(); writeBytes(data) }
            block(dir)
        } finally {
            scratch.deleteTreeNoFollow()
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

/** The password of the 7z writer's encrypted cases in DifferentialTest. */
private const val SEVEN_ZIP_PASSWORD = "secret"
