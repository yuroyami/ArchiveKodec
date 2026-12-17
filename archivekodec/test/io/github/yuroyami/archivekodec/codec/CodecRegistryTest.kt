package io.github.yuroyami.archivekodec.codec

import io.github.yuroyami.archivekodec.ArchiveKodec
import io.github.yuroyami.archivekodec.archive.ArchiveFormat
import io.github.yuroyami.archivekodec.archive.FormatRegistry
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.codec.deflate.DeflateEncoding
import io.github.yuroyami.archivekodec.Formats

internal val knownCodecIds = listOf(CodecId.STORE, CodecId.DEFLATE, CodecId.ZLIB, CodecId.GZIP,
    CodecId.LZ4, CodecId.SNAPPY, CodecId.SNAPPY_FRAMED, CodecId.BZIP2, CodecId.LZMA,
    CodecId.LZMA2, CodecId.XZ, CodecId.LZIP, CodecId.ZSTD, CodecId.BROTLI, CodecId.PPMD, CodecId.LZW, CodecId.PACKBITS, CodecId.PALMDOC, CodecId.COMPRESS, CodecId.LZOP,
    CodecId.LZO1X, CodecId.LZX, CodecId.XPRESS_HUFFMAN, CodecId.LZNT1)

class CodecRegistryTest {
    private val defaults = Codecs.REGISTRY
    private fun codec(name: String): Codec = object : Codec {
        override val id = CodecId(name)
        override fun compress(data: ByteArray) = data.copyOf()
        override fun decompress(data: ByteArray, limits: ArchiveLimits) = Codecs.STORE.decompress(data, limits)
    }

    @Test fun identifiersAreOpenCanonicalValues() {
        val custom = CodecId("My.Codec_v2+fast-1")
        val same = CodecId("my.codec_v2+fast-1")
        assertEquals(same, custom)
        assertEquals(same.hashCode(), custom.hashCode())
        assertEquals("my.codec_v2+fast-1", custom.name)
        assertEquals(custom.name, custom.displayName)
        assertEquals(custom.name, custom.toString())
        assertNotEquals(custom, CodecId("another"))
        assertEquals(CodecId.ZSTD, CodecId("ZSTD"))
        assertEquals(24, knownCodecIds.toSet().size)
    }

    @Test fun invalidIdentifiersAreRejectedAndInvalidLookupReturnsNull() {
        for (name in listOf("", " ", " gzip", "gzip ", "x/y", "x:y", "a,b", "a\n", "é", "K", "-bad")) {
            assertFailsWith<IllegalArgumentException>(name) { CodecId(name) }
            assertNull(defaults.byName(name), name)
        }
        assertNull(defaults.byName("missing"))
        assertNull(defaults.byName("x-gzip"))
    }

    @Test fun supportComesFromTheRegistryAndFacadeUsesDefault() {
        // STORE, then each module's codecs in the order the umbrella registers the modules.
        val expected = listOf(Codecs.STORE, Codecs.DEFLATE, Codecs.DEFLATE64, Codecs.GZIP, Codecs.ZLIB, Codecs.BZIP2,
            Codecs.LZMA, Codecs.LZMA2, Codecs.XZ, Codecs.LZIP, Codecs.ZSTD, Codecs.BROTLI, Codecs.PPMD,
            Codecs.LZ4, Codecs.SNAPPY, Codecs.SNAPPY_FRAMED, Codecs.LZOP, Codecs.LZO1X, Codecs.LZW, Codecs.COMPRESS, Codecs.PACKBITS, Codecs.PALMDOC,
            Codecs.LZX, Codecs.XPRESS_HUFFMAN, Codecs.LZNT1)
        assertEquals(expected.map { it.id }, defaults.implemented)
        assertEquals(defaults.implemented, Codecs.implemented)
        assertEquals(defaults.implemented, ArchiveKodec.codecs)
        for (id in knownCodecIds + CodecId("external")) {
            val value = expected.find { it.id == id }
            assertSame(value, defaults.byId(CodecId(id.name)))
            assertSame(value, defaults.byName(id.name.uppercase()))
            assertSame(value, Codecs.byId(id))
            assertSame(value, ArchiveKodec.codec(id))
            assertSame(value, ArchiveKodec.codec(id.name))
        }
        for (format in Formats.REGISTRY.formats.map { it.id } + ArchiveFormat.UNKNOWN) assertSame(Codecs.byFormat(format), ArchiveKodec.codec(format))
        assertSame(Codecs.STORE, defaults.byZipMethod(0))
        assertSame(Codecs.DEFLATE, defaults.byZipMethod(8))
        assertSame(Codecs.DEFLATE64, defaults.byZipMethod(9))
        assertSame(Codecs.BZIP2, defaults.byZipMethod(12))
        assertSame(Codecs.LZMA, defaults.byZipMethod(14))
        assertSame(Codecs.ZSTD, defaults.byZipMethod(93))
        assertSame(Codecs.PPMD, defaults.byZipMethod(98))
        for (method in listOf(-1, 11, 97, 65535, 65536)) assertNull(defaults.byZipMethod(method))
    }

    @Test fun derivedRegistriesAndReturnedIdListsCannotChangeEarlierBindings() {
        val first = codec("private")
        val second = codec("PRIVATE")
        val a = defaults.with(first, 65535)
        val b = a.with(second)
        val sibling = defaults.with(codec("sibling"), 65535)
        assertNotSame(defaults, a)
        assertNull(defaults.byId(first.id))
        assertNull(defaults.byZipMethod(65535))
        assertSame(first, a.byZipMethod(65535))
        assertSame(second, b.byZipMethod(65535))
        assertSame(second, b.byName("PRIVATE"))
        assertEquals(CodecId("sibling"), sibling.byZipMethod(65535)!!.id)
        assertEquals(a.implemented, b.implemented)
        val ids = a.implemented
        (ids as MutableList<CodecId>).clear()
        assertEquals(defaults.implemented + first.id, a.implemented)
        assertSame(first, a.byId(first.id))
    }

    @Test fun replacementUpdatesEveryExistingMethodBindingForTheId() {
        val original = codec("deflate")
        val registered = defaults.with(original, 100)
        val replacement = codec("DEFLATE")
        val replaced = registered.with(replacement)
        for (method in listOf(8, 100)) assertSame(replacement, replaced.byZipMethod(method))
        assertSame(original, registered.byZipMethod(8))
        assertSame(Codecs.DEFLATE, defaults.byZipMethod(8))
        assertSame(replacement, replaced.byId(CodecId.DEFLATE))
        assertEquals(defaults.implemented, replaced.implemented)
    }

    @Test fun explicitMethodBindingCanOverrideAKnownMethodWithoutChangingItsOldId() {
        val engine = codec("fast-deflate")
        val registered = defaults.with(engine, 8)
        assertSame(engine, registered.byZipMethod(8))
        assertSame(engine, registered.byName("FAST-DEFLATE"))
        assertSame(Codecs.DEFLATE, registered.byId(CodecId.DEFLATE))
        assertSame(Codecs.STORE, registered.byZipMethod(0))
    }

    @Test fun sameIdReplacementsTakeOverKnownMethods() {
        for ((method, id) in listOf(98 to CodecId.PPMD, 93 to CodecId.ZSTD)) {
            val engine = codec(id.name)
            assertSame(engine, defaults.with(engine).byZipMethod(method))
            assertSame(Codecs.byId(id), defaults.byZipMethod(method))
        }
        // A same-id replacement takes over the id lookup without changing the defaults.
        val zstd = codec("zstd")
        assertSame(zstd, defaults.with(zstd).byId(CodecId.ZSTD))
        assertSame(Codecs.ZSTD, defaults.byId(CodecId.ZSTD))
    }

    @Test fun onlyUnsignedSixteenBitMethodsCanBeRegistered() {
        val engine = codec("external")
        for (method in listOf(Int.MIN_VALUE, -1, 65536, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { defaults.with(engine, method) }
        }
        for (method in listOf(0, 65535)) assertSame(engine, defaults.with(engine, method).byZipMethod(method))
    }

    @Test fun emptyRegistryHoldsNothing() {
        val empty = CodecRegistry.EMPTY
        assertEquals(emptyList(), empty.implemented)
        for (id in knownCodecIds) {
            assertNull(empty.byId(id))
            assertNull(empty.decoder(id))
            assertNull(empty.encoder(id))
        }
        for (method in listOf(0, 8, 93)) assertNull(empty.byZipMethod(method))
    }

    @Test fun decodersAndEncodersRegisterSeparately() {
        val decoder = object : Decoder {
            override val id = CodecId("half")
            override fun decompress(data: ByteArray, limits: ArchiveLimits) = data.copyOf()
        }
        val readOnly = CodecRegistry.EMPTY.withDecoder(decoder, zipMethod = 200)
        assertSame(decoder, readOnly.decoder(CodecId("half")))
        assertNull(readOnly.encoder(CodecId("half")))
        assertNull(readOnly.byId(CodecId("half")))
        assertNull(readOnly.byZipMethod(200), "only a whole codec is returned by byZipMethod")
        assertSame(decoder, readOnly.decoderForZipMethod(200))
        assertEquals(listOf(CodecId("half")), readOnly.implemented)

        // Replacing one half of a built-in codec hides the whole codec but keeps the other half.
        val split = defaults.withDecoder(object : Decoder {
            override val id = CodecId.DEFLATE
            override fun decompress(data: ByteArray, limits: ArchiveLimits) = data.copyOf()
        })
        assertNull(split.byId(CodecId.DEFLATE))
        assertSame(DeflateEncoding, split.encoder(CodecId.DEFLATE))
        assertSame(Codecs.DEFLATE, defaults.byId(CodecId.DEFLATE))
        // Restoring the same codec in both halves makes it whole again.
        assertSame(Codecs.DEFLATE, split.with(Codecs.DEFLATE).byId(CodecId.DEFLATE))
    }

    @Test fun plusMergesAndTheRightSideWins() {
        val left = codec("left")
        val replacement = codec("deflate")
        val merged = CodecRegistry.EMPTY.with(left, 300) + defaults.with(replacement, 300)
        assertSame(replacement, merged.byZipMethod(300))
        assertSame(left, merged.byId(CodecId("left")))
        assertSame(replacement, merged.byZipMethod(8))
        assertSame(defaults, defaults + CodecRegistry.EMPTY)
        assertSame(defaults, CodecRegistry.EMPTY + defaults)
        assertEquals(defaults.implemented, (CodecRegistry.EMPTY + defaults).implemented)
    }

    @Test fun methodBindingsResolveByFormatAndWireId() {
        val binding = object : MethodDecoder {
            override val id = CodecId("custom-lzma")
            override fun decode(input: MethodInput, sink: ByteSink): Long = 0
        }
        val bound = CodecRegistry.EMPTY.withMethod("7z", "030101", binding)
        assertSame(binding, bound.method("7z", "030101"))
        assertNull(bound.method("zip", "030101"))
        assertNull(bound.method("7z", "21"))
        // The defaults bind ZIP's LZMA and PPMd framing and every 7z and SquashFS method.
        for ((format, method) in listOf("zip" to "14", "zip" to "98", "7z" to "030101", "7z" to "21", "7z" to "040108",
            "7z" to "040202", "7z" to "030401", "7z" to "03030103", "7z" to "0a", "squashfs" to "1", "squashfs" to "6")) {
            assertTrue(defaults.method(format, method) != null, "$format:$method")
        }
        assertSame(binding, (defaults + bound).method("7z", "030101"))
    }

    @Test fun aCodecThatReplacesABuiltInTakesOverItsZipMethodBindings() {
        val lzma = codec("lzma")
        val replaced = defaults.with(lzma)
        assertNull(replaced.method("zip", "14"), "ZIP's LZMA framing gives way to the replacement")
        assertSame(lzma, replaced.byZipMethod(14))
        assertTrue(replaced.method("7z", "030101") != null, "7z's raw LZMA coder is not a ZIP method")
        // An explicit method number takes over that number's binding.
        assertNull(defaults.with(codec("other"), 98).method("zip", "98"))
        assertTrue(defaults.with(codec("other"), 97).method("zip", "98") != null)
    }
}
