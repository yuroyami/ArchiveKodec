package io.github.yuroyami.archivekodec.archive.rpm

import io.github.yuroyami.archivekodec.archive.ArchiveWriteOptions
import io.github.yuroyami.archivekodec.archive.EntrySpec
import io.github.yuroyami.archivekodec.archive.EntryType
import io.github.yuroyami.archivekodec.archive.FailStop
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.base.ArchiveSizeException
import io.github.yuroyami.archivekodec.base.ArchiveUnsupportedException
import io.github.yuroyami.archivekodec.checksum.Sha1
import io.github.yuroyami.archivekodec.checksum.Sha256
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.codec.LevelOptions
import io.github.yuroyami.archivekodec.codec.bzip2.Bzip2Codecs
import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import io.github.yuroyami.archivekodec.codec.lzma.LzmaCodecs
import io.github.yuroyami.archivekodec.codec.zstd.ZstdCodecs
import io.github.yuroyami.archivekodec.util.ByteArrayBuilder
import io.github.yuroyami.archivekodec.util.describeName
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * RPM writer, for binary `.rpm` packages laid out as rpm 4.18's `rpmbuild` writes them: the lead,
 * the signature header (the main header's SHA-1 and SHA-256, the MD5 of the header and payload,
 * their size and the payload's), the main header with the [Package]'s fields and the file list,
 * then the payload, a cpio `newc` archive of `./`-prefixed paths compressed with
 * [Options.compression]. [RpmReader], `rpm -qlvp`, `rpm -K` and `rpm2cpio` read it.
 *
 * Entry names are paths under `/`, sorted as rpm sorts them. Kept: files with their SHA-256
 * digests, directories, symbolic links, hard links (sharing their target's inode, the data with
 * the last of the set, as rpm writes them), character and block devices (numbers up to 255),
 * FIFOs and sockets; the mode (0644, or 0755 for a directory and 0777 for a link, when none is
 * given), the owner and group names (`root` when none), and the modification time to the second
 * (0 when none). Dropped, and refused when [ArchiveWriteOptions.strict]: the numeric uid and gid
 * (RPM keeps names), the access, change and creation times, a time outside 1970 to 2106, Windows
 * and extended attributes, comments and the archive comment. Nothing is signed, and no
 * scriptlets or triggers are written. The package's requirements gain the `rpmlib()` features
 * its layout needs, and it provides itself, as `rpmbuild` adds them; no clock is read, so the
 * build time and host are written only when given.
 *
 * The headers before the payload give its digest and size, so the payload is built and
 * compressed in memory before anything is written.
 */
public object RpmWriter {
    /** How a dependency's version is compared, as RPM's sense flags. */
    public enum class Relation(internal val flags: Int, internal val symbol: String) {
        /** Any version: the name alone. */
        ANY(0, ""),
        /** `<` */
        LESS(2, "<"),
        /** `<=` */
        LESS_OR_EQUAL(10, "<="),
        /** `=` */
        EQUAL(8, "="),
        /** `>=` */
        GREATER_OR_EQUAL(12, ">="),
        /** `>` */
        GREATER(4, ">"),
    }

    /**
     * A requirement, provided capability or conflict: a [name], and unless [relation] is
     * [Relation.ANY] a [version] (`[epoch:]version[-release]`) it is compared with.
     */
    public class Dependency @JvmOverloads public constructor(
        /** The capability or package name. */
        public val name: String,
        /** How [version] is compared; [Relation.ANY] for none. */
        public val relation: Relation = Relation.ANY,
        /** The version compared with, or null for [Relation.ANY]. */
        public val version: String? = null,
    ) {
        init {
            require(name.isNotEmpty() && name.none { it.isWhitespace() || it.code == 0 }) { "RPM: a dependency name is empty or holds whitespace or NUL" }
            require((relation == Relation.ANY) == (version == null)) { "RPM: a dependency has a version exactly when it has a relation" }
            require(version == null || version.isNotEmpty() && version.none { it.isWhitespace() || it.code == 0 }) { "RPM: a dependency version is empty or holds whitespace or NUL" }
        }

        override fun equals(other: Any?): Boolean = other is Dependency && name == other.name && relation == other.relation && version == other.version
        override fun hashCode(): Int = (name.hashCode() * 31 + relation.hashCode()) * 31 + version.hashCode()
        override fun toString(): String = if (version == null) name else "$name ${relation.symbol} $version"
    }

    /** The package's own fields: who it is, what it needs, provides and conflicts with. */
    public class Package private constructor(builder: Builder) {
        /** The name. */
        public val name: String = builder.name
        /** The epoch, or null for none. */
        public val epoch: Int? = builder.epoch
        /** The version. */
        public val version: String = builder.version
        /** The release. */
        public val release: String = builder.release
        /** The architecture: `noarch` (the default), `x86_64`, `aarch64` and so on. */
        public val architecture: String = builder.architecture
        /** The operating system: `linux` (the default). */
        public val os: String = builder.os
        /** The one-line summary. */
        public val summary: String = builder.summary
        /** The description. */
        public val description: String = builder.description
        /** The license, as an SPDX expression or rpm's own names. */
        public val license: String = builder.license
        /** The group: `Unspecified` (the default), as current rpmbuild writes when none is set. */
        public val group: String = builder.group
        /** The project's URL, or null. */
        public val url: String? = builder.url
        /** The build time, in seconds since the Unix epoch, or null to write none. */
        public val buildTime: Long? = builder.buildTime
        /** The build host, or null to write none. */
        public val buildHost: String? = builder.buildHost
        /** What the package requires. */
        public val requires: List<Dependency> = builder.requires.toList()
        /** What the package provides, beyond itself. */
        public val provides: List<Dependency> = builder.provides.toList()
        /** What the package conflicts with. */
        public val conflicts: List<Dependency> = builder.conflicts.toList()

        init {
            for ((field, value) in listOf("name" to name, "version" to version, "release" to release, "architecture" to architecture, "os" to os)) {
                require(value.isNotEmpty() && value.none { it.isWhitespace() || it.code == 0 }) { "RPM: the $field is empty or holds whitespace or NUL" }
            }
            require('-' !in version && '-' !in release) { "RPM: the version and release hold no -" }
            require(epoch == null || epoch >= 0) { "RPM: the epoch is negative" }
            require(buildTime == null || buildTime in 0..0xFFFFFFFFL) { "RPM: the build time is outside 1970 to 2106" }
            for (text in listOfNotNull(summary, description, license, group, url, buildHost)) require(text.none { it.code == 0 }) { "RPM: a field holds NUL" }
        }

        /** `[epoch:]version-release`. */
        internal val evr: String get() = (epoch?.let { "$it:" } ?: "") + "$version-$release"

        /** Mutable settings for [Package]. */
        public class Builder public constructor(
            /** See [Package.name]. */
            public var name: String,
            /** See [Package.version]. */
            public var version: String,
            /** See [Package.release]. */
            public var release: String,
        ) {
            /** See [Package.epoch]. */
            public var epoch: Int? = null
            /** See [Package.architecture]. */
            public var architecture: String = "noarch"
            /** See [Package.os]. */
            public var os: String = "linux"
            /** See [Package.summary]. */
            public var summary: String = ""
            /** See [Package.description]. */
            public var description: String = ""
            /** See [Package.license]. */
            public var license: String = ""
            /** See [Package.group]. */
            public var group: String = "Unspecified"
            /** See [Package.url]. */
            public var url: String? = null
            /** See [Package.buildTime]. */
            public var buildTime: Long? = null
            /** See [Package.buildHost]. */
            public var buildHost: String? = null
            /** See [Package.requires]. */
            public var requires: List<Dependency> = emptyList()
            /** See [Package.provides]. */
            public var provides: List<Dependency> = emptyList()
            /** See [Package.conflicts]. */
            public var conflicts: List<Dependency> = emptyList()

            internal constructor(source: Package) : this(source.name, source.version, source.release) {
                epoch = source.epoch; architecture = source.architecture; os = source.os; summary = source.summary
                description = source.description; license = source.license; group = source.group; url = source.url
                buildTime = source.buildTime; buildHost = source.buildHost
                requires = source.requires; provides = source.provides; conflicts = source.conflicts
            }

            /**
             * The fields as a [Package].
             * @throws IllegalArgumentException for an empty name, version, release, architecture or OS, or one with whitespace.
             */
            @Throws(IllegalArgumentException::class)
            public fun build(): Package = Package(this)
        }

        /**
         * A copy with [configure] applied.
         * @throws IllegalArgumentException as [Builder.build] throws it.
         */
        @Throws(IllegalArgumentException::class)
        @JvmOverloads
        public fun copy(configure: Builder.() -> Unit = {}): Package = Builder(this).apply(configure).build()

        override fun toString(): String = "RpmWriter.Package($name-$evr.$architecture)"

        /** A factory with a builder action. */
        public companion object {
            /**
             * Configure a package, for example `RpmWriter.Package("tool", "1.0", "1") { license = "MIT" }`.
             * @throws IllegalArgumentException as [Builder.build] throws it.
             */
            @Throws(IllegalArgumentException::class)
            @JvmStatic
            public operator fun invoke(name: String, version: String, release: String, configure: Builder.() -> Unit = {}): Package =
                Builder(name, version, release).apply(configure).build()
        }
    }

    /** The writer's settings: the payload's compression and its level. */
    public class Options private constructor(builder: Builder) {
        /** The payload compression: [CodecId.GZIP] (the default), [CodecId.BZIP2], [CodecId.XZ], [CodecId.ZSTD] or [CodecId.STORE]. */
        public val compression: CodecId = builder.compression

        /** The level, or null for rpmbuild's: 9 for gzip and bzip2, 6 for xz, 19 for zstd. */
        public val level: Int? = builder.level

        init {
            require(compression in COMPRESSORS) { "RPM compresses the payload with ${COMPRESSORS.keys.joinToString { it.name }}, not ${compression.name}" }
            require(level == null || compression != CodecId.STORE) { "RPM: a stored payload has no level" }
        }

        /** Mutable settings for [Options]. */
        public class Builder public constructor() {
            /** See [Options.compression]. */
            public var compression: CodecId = CodecId.GZIP

            /** See [Options.level]. */
            public var level: Int? = null

            internal constructor(options: Options) : this() {
                compression = options.compression
                level = options.level
            }

            /**
             * The settings as [Options].
             * @throws IllegalArgumentException for a compression RPM does not take.
             */
            @Throws(IllegalArgumentException::class)
            public fun build(): Options = Options(this)
        }

        /**
         * A copy with [configure] applied.
         * @throws IllegalArgumentException for a compression RPM does not take.
         */
        @Throws(IllegalArgumentException::class)
        @JvmOverloads
        public fun copy(configure: Builder.() -> Unit = {}): Options = Builder(this).apply(configure).build()

        override fun toString(): String = "RpmWriter.Options(compression=$compression, level=$level)"

        /** The defaults, and a factory with a builder action. */
        public companion object {
            /** A gzip payload at level 9. */
            @JvmField public val DEFAULT: Options = Builder().build()

            /**
             * Configure settings, for example `RpmWriter.Options { compression = CodecId.XZ }`.
             * @throws IllegalArgumentException for a compression RPM does not take.
             */
            @Throws(IllegalArgumentException::class)
            @JvmStatic
            public operator fun invoke(configure: Builder.() -> Unit): Options = Builder().apply(configure).build()
        }
    }

    /**
     * Write [entries] as the files of [pkg] and return the package's bytes.
     *
     * @throws ArchiveFormatException for an invalid or repeated path, a hard link whose target is
     *   not a file, device numbers above 255, data that ends before or runs past its size, or,
     *   when strict, metadata RPM drops.
     * @throws ArchiveUnsupportedException for an entry method other than the payload's.
     * @throws ArchiveSizeException for a payload above 2 GiB, which the writer builds in memory.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(
        pkg: Package, entries: List<EntrySpec>, rpmOptions: Options = Options.DEFAULT,
        options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT,
    ): ByteArray {
        val out = ByteArrayBuilder(4096)
        writeEntries(pkg, entries, { b, o, n -> out.append(b, o, n) }, rpmOptions, options)
        return out.takeByteArray()
    }

    /**
     * Write [entries] as the files of [pkg] to [sink] and return the package's size.
     * @throws ArchiveFormatException as [writeEntries] throws it.
     * @throws ArchiveUnsupportedException as [writeEntries] throws it.
     * @throws ArchiveSizeException as [writeEntries] throws it.
     */
    @Throws(ArchiveException::class)
    @JvmStatic
    @JvmOverloads
    public fun writeEntries(
        pkg: Package, entries: List<EntrySpec>, sink: ByteSink, rpmOptions: Options = Options.DEFAULT,
        options: ArchiveWriteOptions = ArchiveWriteOptions.DEFAULT,
    ): Long {
        if (options.strict && options.comment != null) throw ArchiveFormatException("RPM has no archive comment; strict writing refuses to drop it")
        val files = plan(entries, rpmOptions, options.strict)
        val payload = payload(files)
        val compressed = compress(payload, rpmOptions, options)
        val main = header(mainTags(pkg, files, rpmOptions, payload, compressed), REGION_MAIN)
        val md5 = Md5().apply { update(main, 0, main.size); update(compressed, 0, compressed.size) }.digest()
        val signature = header(
            listOf(
                SIG_SHA1 to string(hex(Sha1().apply { update(main) }.digest())),
                SIG_SHA256 to string(hex(Sha256().apply { update(main) }.digest())),
                SIG_SIZE to int32(listOf(size32(main.size.toLong() + compressed.size))),
                SIG_MD5 to Value(BIN, md5, md5.size),
                SIG_PAYLOADSIZE to int32(listOf(size32(payload.size.toLong()))),
            ),
            REGION_SIGNATURE,
        )
        val lead = lead(pkg)
        val padding = ByteArray((8 - signature.size % 8) % 8)
        for (part in listOf(lead, signature, padding, main, compressed)) sink.write(part, 0, part.size)
        return lead.size.toLong() + signature.size + padding.size + main.size + compressed.size
    }

    // ---- Files ----

    private class File(val spec: EntrySpec, val path: String) {
        var type = spec.type
        var data = ByteArray(0)
        var digest = ""
        var inode = 0
        var mode = 0
        var size = 0L
        var mtime = 0L
        var rdev = 0
        var user = "root"
        var group = "root"
        var link = ""
        /** For a hard link: the file it shares an inode with. */
        var target: File? = null
        /** The members of this file's hard-link set, itself included, when it has links. */
        var set: MutableList<File>? = null
        /** The place in the sorted file list. */
        var position = 0
    }

    private fun plan(entries: List<EntrySpec>, rpmOptions: Options, strict: Boolean): List<File> {
        val byPath = HashMap<String, File>()
        val files = ArrayList<File>()
        for (spec in entries) {
            spec.method?.let { if (it != rpmOptions.compression) throw ArchiveUnsupportedException("RPM: the payload is ${rpmOptions.compression.name}, so an entry cannot choose ${it.name}", entryName = spec.name) }
            if (strict) checkDropped(spec)
            val path = path(spec)
            val file = File(spec, path)
            if (byPath.put(path, file) != null) fail("\"${describeName(spec.name)}\" is written twice", spec.name)
            files += file
        }
        for (file in files) {
            val spec = file.spec
            file.mode = (spec.mode ?: when (spec.type) {
                EntryType.DIRECTORY -> 0x1ED
                EntryType.SYMBOLIC_LINK -> 0x1FF
                else -> 0x1A4
            }) or TYPE_BITS.getValue(if (spec.type == EntryType.HARD_LINK) EntryType.FILE else spec.type)
            file.mtime = spec.lastModified?.epochSeconds?.takeIf { it in 0..0xFFFFFFFFL } ?: 0L
            file.user = spec.ownerName ?: "root"
            file.group = spec.groupName ?: "root"
            for (name in listOf(file.user, file.group)) if (name.isEmpty() || name.any { it.code == 0 }) fail("an owner or group name is empty or holds NUL", spec.name)
            when (spec.type) {
                EntryType.FILE -> {
                    file.data = read(spec)
                    file.size = file.data.size.toLong()
                    file.digest = hex(Sha256().apply { update(file.data) }.digest())
                }
                EntryType.SYMBOLIC_LINK -> {
                    file.link = spec.linkTarget!!
                    if (file.link.any { it.code == 0 }) fail("the link target holds NUL", spec.name)
                    file.size = file.link.encodeToByteArray().size.toLong()
                }
                EntryType.HARD_LINK -> {
                    val target = byPath["/" + spec.linkTarget!!.trimStart('/')]
                    if (target == null || target.spec.type != EntryType.FILE) fail("a hard link points at a file, not at \"${describeName(spec.linkTarget!!)}\"", spec.name)
                    file.target = target
                }
                EntryType.CHARACTER_DEVICE, EntryType.BLOCK_DEVICE -> {
                    val major = spec.deviceMajor ?: 0
                    val minor = spec.deviceMinor ?: 0
                    if (major > 255 || minor > 255) fail("RPM's device numbers are 8 bits each, not $major,$minor", spec.name)
                    file.rdev = (major.toInt() shl 8) or minor.toInt()
                }
                else -> Unit
            }
        }
        // A hard link is its target's file under another name: one inode, one digest.
        for (file in files) {
            val target = file.target ?: continue
            file.type = EntryType.FILE
            file.mode = target.mode
            file.mtime = target.mtime
            file.user = target.user
            file.group = target.group
            file.size = target.size
            file.digest = target.digest
            val set = target.set ?: mutableListOf(target).also { target.set = it }
            set += file
            file.set = set
        }
        // Sorted as rpm sorts its file list: by path, byte by byte.
        files.sortWith { a, b -> compareBytes(a.path.encodeToByteArray(), b.path.encodeToByteArray()) }
        files.forEachIndexed { i, f -> f.position = i; f.inode = i + 1 }
        for (file in files) file.target?.let { file.inode = it.inode }
        return files
    }

    private fun path(spec: EntrySpec): String {
        val name = if (spec.type == EntryType.DIRECTORY) spec.name.removeSuffix("/") else spec.name
        val parts = name.split('/')
        if (name.startsWith('/') || parts.any { it.isEmpty() || it == "." || it == ".." } || name.any { it.code == 0 }) {
            fail("expected a relative path without empty, . or .. components or NUL", spec.name)
        }
        return "/$name"
    }

    private fun checkDropped(spec: EntrySpec) {
        val time = spec.lastModified?.epochSeconds
        val dropped = listOfNotNull(
            "uid".takeIf { spec.uid != null }, "gid".takeIf { spec.gid != null },
            "lastAccessed".takeIf { spec.lastAccessed != null }, "statusChanged".takeIf { spec.statusChanged != null },
            "created".takeIf { spec.created != null }, "windowsAttributes".takeIf { spec.windowsAttributes != null },
            "xattrs".takeIf { spec.xattrs.isNotEmpty() }, "comment".takeIf { spec.comment != null },
            "lastModified".takeIf { time != null && time !in 0..0xFFFFFFFFL },
        )
        if (dropped.isNotEmpty()) throw ArchiveFormatException("RPM cannot store ${dropped.joinToString()}; strict writing refuses to drop them", entryName = spec.name)
    }

    private fun read(spec: EntrySpec): ByteArray {
        if (spec.size > Int.MAX_VALUE - 8) throw ArchiveSizeException("RPM: '${spec.name}' is larger than 2 GiB, which the writer holds in memory", entryName = spec.name)
        val bytes = ByteArray(spec.size.toInt())
        val source = spec.openData()
        var filled = 0
        while (filled < bytes.size) {
            val n = source.read(bytes, filled, bytes.size - filled)
            if (n < 0) fail("'${spec.name}' ended after $filled of ${spec.size} bytes", spec.name)
            FailStop.checkRead(n, bytes.size - filled, "RPM", spec.name)
            filled += n
        }
        if (source.read(ByteArray(1), 0, 1) >= 0) fail("'${spec.name}' has more data than its size ${spec.size}", spec.name)
        return bytes
    }

    // ---- Payload ----

    /** The cpio `newc` payload, as rpm writes it: `./` paths, owners 0, a hard-link set's data with its last member. */
    private fun payload(files: List<File>): ByteArray {
        val out = ByteArrayBuilder(64 * 1024)
        fun check() {
            if (out.size > Int.MAX_VALUE - 64 * 1024) throw ArchiveSizeException("RPM: the payload is larger than 2 GiB, which the writer holds in memory")
        }
        for (file in files) {
            val set = file.set
            val owner = file.target ?: file
            val body = when {
                file.type == EntryType.SYMBOLIC_LINK -> file.link.encodeToByteArray()
                file.type != EntryType.FILE -> ByteArray(0)
                set != null && set.maxBy { it.position } !== file -> ByteArray(0)
                else -> owner.data
            }
            newc(out, file.inode, file.mode, set?.size ?: 1, file.mtime, body.size, file.rdev, ".${file.path}")
            out.append(body)
            pad(out)
            check()
        }
        newc(out, 0, 0, 1, 0, 0, 0, "TRAILER!!!")
        return out.takeByteArray()
    }

    private fun newc(out: ByteArrayBuilder, inode: Int, mode: Int, links: Int, mtime: Long, size: Int, rdev: Int, name: String) {
        val nameBytes = name.encodeToByteArray()
        val fields = longArrayOf(inode.toLong(), mode.toLong(), 0, 0, links.toLong(), mtime, size.toLong(), 0, 0, (rdev ushr 8).toLong(), (rdev and 0xFF).toLong(), nameBytes.size + 1L, 0)
        out.append("070701".encodeToByteArray())
        for (v in fields) out.append(v.toString(16).padStart(8, '0').encodeToByteArray())
        out.append(nameBytes)
        out.append(0)
        pad(out)
    }

    private fun pad(out: ByteArrayBuilder) {
        while (out.size % 4 != 0) out.append(0)
    }

    private fun compress(payload: ByteArray, rpmOptions: Options, options: ArchiveWriteOptions): ByteArray {
        val id = rpmOptions.compression
        if (id == CodecId.STORE) return payload
        val encoder: Encoder = options.codecs?.encoder(id) ?: COMPRESSORS.getValue(id)!!
        val out = ByteArrayBuilder(payload.size / 3 + 64)
        val session = encoder.encoder({ b, o, n -> out.append(b, o, n) }, LevelOptions(level(rpmOptions)))
        session.write(payload, 0, payload.size)
        session.finish()
        return out.takeByteArray()
    }

    private fun level(options: Options): Int = options.level ?: when (options.compression) {
        CodecId.XZ -> 6
        CodecId.ZSTD -> 19
        else -> 9
    }

    // ---- Headers ----

    private class Value(val type: Int, val bytes: ByteArray, val count: Int)

    private fun string(s: String) = Value(STRING, (s + "\u0000").encodeToByteArray(), 1)
    private fun i18n(s: String) = Value(I18NSTRING, (s + "\u0000").encodeToByteArray(), 1)
    private fun strings(values: List<String>) = Value(STRING_ARRAY, values.joinToString("") { it + "\u0000" }.encodeToByteArray(), values.size)
    private fun int32(values: List<Long>) = Value(INT32, ByteArray(4 * values.size).also { b ->
        values.forEachIndexed { i, v -> for (k in 0..3) b[4 * i + k] = (v ushr (24 - 8 * k)).toByte() }
    }, values.size)
    private fun int16(values: List<Int>) = Value(INT16, ByteArray(2 * values.size).also { b ->
        values.forEachIndexed { i, v -> b[2 * i] = (v ushr 8).toByte(); b[2 * i + 1] = v.toByte() }
    }, values.size)

    private fun size32(size: Long): Long {
        if (size > 0xFFFFFFFFL) throw ArchiveSizeException("RPM: a size of $size B needs the 64-bit tags, which the writer does not write")
        return size
    }

    private fun mainTags(pkg: Package, files: List<File>, rpmOptions: Options, payload: ByteArray, compressed: ByteArray): List<Pair<Int, Value>> {
        val tags = ArrayList<Pair<Int, Value>>()
        tags += 100 to strings(listOf("C"))
        tags += 1000 to string(pkg.name)
        tags += 1001 to string(pkg.version)
        tags += 1002 to string(pkg.release)
        pkg.epoch?.let { tags += 1003 to int32(listOf(it.toLong())) }
        tags += 1004 to i18n(pkg.summary)
        tags += 1005 to i18n(pkg.description)
        pkg.buildTime?.let { tags += 1006 to int32(listOf(it)) }
        pkg.buildHost?.let { tags += 1007 to string(it) }
        // Each inode's bytes once: files, and links' targets.
        tags += 1009 to int32(listOf(size32(files.filter { it.target == null && (it.type == EntryType.FILE || it.type == EntryType.SYMBOLIC_LINK) }.sumOf { it.size })))
        tags += 1014 to string(pkg.license)
        tags += 1016 to i18n(pkg.group)
        pkg.url?.let { tags += 1020 to string(it) }
        tags += 1021 to string(pkg.os)
        tags += 1022 to string(pkg.architecture)
        val n = files.size
        if (n > 0) {
            tags += 1028 to int32(files.map { size32(it.size) })
            tags += 1030 to int16(files.map { it.mode })
            tags += 1033 to int16(files.map { it.rdev })
            tags += 1034 to int32(files.map { it.mtime })
            tags += 1035 to strings(files.map { if (it.type == EntryType.FILE) it.digest else "" })
            tags += 1036 to strings(files.map { it.link })
            tags += 1037 to int32(files.map { 0L })
            tags += 1039 to strings(files.map { it.user })
            tags += 1040 to strings(files.map { it.group })
        }
        tags += 1044 to string("${pkg.name}-${pkg.version}-${pkg.release}.src.rpm")
        if (n > 0) tags += 1045 to int32(files.map { 0xFFFFFFFFL })

        val provides = (pkg.provides + Dependency(pkg.name, Relation.EQUAL, pkg.evr)).distinct().sortedWith(DEPENDENCY_ORDER)
        val requires = (pkg.requires + rpmlib(n > 0, rpmOptions.compression)).distinct().sortedWith(DEPENDENCY_ORDER)
        val conflicts = pkg.conflicts.distinct().sortedWith(DEPENDENCY_ORDER)
        tags += 1047 to strings(provides.map { it.name })
        tags += 1048 to int32(requires.map { it.flags() })
        tags += 1049 to strings(requires.map { it.name })
        tags += 1050 to strings(requires.map { it.version ?: "" })
        if (conflicts.isNotEmpty()) {
            tags += 1053 to int32(conflicts.map { it.flags() })
            tags += 1054 to strings(conflicts.map { it.name })
            tags += 1055 to strings(conflicts.map { it.version ?: "" })
        }
        if (n > 0) {
            tags += 1095 to int32(files.map { 1L })
            tags += 1096 to int32(files.map { it.inode.toLong() })
            tags += 1097 to strings(files.map { "" })
        }
        tags += 1112 to int32(provides.map { it.flags() })
        tags += 1113 to strings(provides.map { it.version ?: "" })
        if (n > 0) {
            val dirs = ArrayList<String>()
            val dirIndex = HashMap<String, Int>()
            val indexes = files.map { f ->
                val dir = f.path.substring(0, f.path.lastIndexOf('/') + 1)
                dirIndex.getOrPut(dir) { dirs.add(dir); dirs.size - 1 }.toLong()
            }
            tags += 1116 to int32(indexes)
            tags += 1117 to strings(files.map { it.path.substringAfterLast('/') })
            tags += 1118 to strings(dirs)
        }
        tags += 1124 to string("cpio")
        COMPRESSOR_NAMES[rpmOptions.compression]?.let { tags += 1125 to string(it) }
        tags += 1126 to string(if (rpmOptions.compression == CodecId.STORE) "" else level(rpmOptions).toString())
        if (n > 0) tags += 5011 to int32(listOf(8L))
        tags += 5062 to string("utf-8")
        tags += 5092 to strings(listOf(hex(Sha256().apply { update(compressed) }.digest())))
        tags += 5093 to int32(listOf(8L))
        tags += 5097 to strings(listOf(hex(Sha256().apply { update(payload) }.digest())))
        return tags
    }

    private fun Dependency.flags(): Long = relation.flags.toLong() or (if (name.startsWith("rpmlib(")) RPMLIB else 0L)

    /** The `rpmlib()` features a package of this layout needs, as rpmbuild adds them. */
    private fun rpmlib(hasFiles: Boolean, compression: CodecId): List<Dependency> = listOfNotNull(
        Dependency("rpmlib(CompressedFileNames)", Relation.LESS_OR_EQUAL, "3.0.4-1").takeIf { hasFiles },
        Dependency("rpmlib(FileDigests)", Relation.LESS_OR_EQUAL, "4.6.0-1").takeIf { hasFiles },
        Dependency("rpmlib(PayloadFilesHavePrefix)", Relation.LESS_OR_EQUAL, "4.0-1"),
        when (compression) {
            CodecId.BZIP2 -> Dependency("rpmlib(PayloadIsBzip2)", Relation.LESS_OR_EQUAL, "3.0.5-1")
            CodecId.XZ -> Dependency("rpmlib(PayloadIsXz)", Relation.LESS_OR_EQUAL, "5.2-1")
            CodecId.ZSTD -> Dependency("rpmlib(PayloadIsZstd)", Relation.LESS_OR_EQUAL, "5.4.18-1")
            else -> null
        },
    )

    /**
     * A header: the magic, the index (the region tag first, then by tag) and the data store,
     * each value aligned to its type, the region's trailer last.
     */
    private fun header(tags: List<Pair<Int, Value>>, region: Int): ByteArray {
        val sorted = tags.sortedBy { it.first }
        val count = sorted.size + 1
        val store = ByteArrayBuilder(1024)
        val index = ByteArrayBuilder(16 * count)
        fun entry(into: ByteArrayBuilder, tag: Int, type: Int, offset: Int, n: Int) {
            for (v in intArrayOf(tag, type, offset, n)) for (k in 0..3) into.append((v ushr (24 - 8 * k)).toByte())
        }
        val entries = ByteArrayBuilder(16 * sorted.size)
        for ((tag, value) in sorted) {
            val align = when (value.type) { INT16 -> 2; INT32 -> 4; INT64 -> 8; else -> 1 }
            while (store.size % align != 0) store.append(0)
            entry(entries, tag, value.type, store.size, value.count)
            store.append(value.bytes)
        }
        // The region: its entry points at a trailer, a copy of the entry whose offset is minus the index size.
        entry(index, region, BIN, store.size, 16)
        index.append(entries.takeByteArray())
        entry(store, region, BIN, -16 * count, 16)
        val out = ByteArrayBuilder(16 + index.size + store.size)
        out.append(byteArrayOf(0x8E.toByte(), 0xAD.toByte(), 0xE8.toByte(), 1, 0, 0, 0, 0))
        for (v in intArrayOf(count, store.size)) for (k in 0..3) out.append((v ushr (24 - 8 * k)).toByte())
        out.append(index.takeByteArray())
        out.append(store.takeByteArray())
        return out.takeByteArray()
    }

    /** The 96-byte lead: magic, version 3.0, a binary package, its name, Linux, and a header-style signature. */
    private fun lead(pkg: Package): ByteArray {
        val lead = ByteArray(96)
        byteArrayOf(0xED.toByte(), 0xAB.toByte(), 0xEE.toByte(), 0xDB.toByte(), 3, 0).copyInto(lead)
        lead[9] = if (pkg.architecture == "noarch" || pkg.architecture == "x86_64" || pkg.architecture.matches(Regex("i[3-6]86"))) 1 else 0
        val name = "${pkg.name}-${pkg.version}-${pkg.release}".encodeToByteArray()
        name.copyInto(lead, 10, 0, minOf(name.size, 65))
        lead[77] = 1
        lead[79] = 5
        return lead
    }

    private fun compareBytes(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (d != 0) return d
        }
        return a.size - b.size
    }

    private val DEPENDENCY_ORDER = Comparator<Dependency> { a, b ->
        compareBytes(a.name.encodeToByteArray(), b.name.encodeToByteArray()).takeIf { it != 0 }
            ?: compareBytes((a.version ?: "").encodeToByteArray(), (b.version ?: "").encodeToByteArray()).takeIf { it != 0 }
            ?: a.relation.flags - b.relation.flags
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { ((it.toInt() and 0xFF) + 0x100).toString(16).substring(1) }

    private fun fail(message: String, name: String): Nothing = throw ArchiveFormatException("RPM: $message", entryName = name)

    private val COMPRESSORS: Map<CodecId, Encoder?> by lazy {
        mapOf(
            CodecId.GZIP to FlateCodecs.GZIP, CodecId.BZIP2 to Bzip2Codecs.BZIP2, CodecId.XZ to LzmaCodecs.XZ,
            CodecId.ZSTD to ZstdCodecs.ZSTD, CodecId.STORE to null,
        )
    }
    private val COMPRESSOR_NAMES = mapOf(CodecId.GZIP to "gzip", CodecId.BZIP2 to "bzip2", CodecId.XZ to "xz", CodecId.ZSTD to "zstd")
    private val TYPE_BITS = mapOf(
        EntryType.FILE to 0x8000, EntryType.DIRECTORY to 0x4000, EntryType.SYMBOLIC_LINK to 0xA000,
        EntryType.CHARACTER_DEVICE to 0x2000, EntryType.BLOCK_DEVICE to 0x6000, EntryType.FIFO to 0x1000, EntryType.SOCKET to 0xC000,
    )

    private const val INT16 = 3
    private const val INT32 = 4
    private const val INT64 = 5
    private const val STRING = 6
    private const val BIN = 7
    private const val STRING_ARRAY = 8
    private const val I18NSTRING = 9
    private const val REGION_SIGNATURE = 62
    private const val REGION_MAIN = 63
    private const val SIG_SHA1 = 269
    private const val SIG_SHA256 = 273
    private const val SIG_SIZE = 1000
    private const val SIG_MD5 = 1004
    private const val SIG_PAYLOADSIZE = 1007
    private const val RPMLIB = 1L shl 24
}
