package io.github.yuroyami.archivekodec.codec.lzma

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi
import io.github.yuroyami.archivekodec.codec.lzma.Lzma2
import io.github.yuroyami.archivekodec.codec.lzma.LzmaAlone
import io.github.yuroyami.archivekodec.codec.lzma.Xz
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.codec.BuiltinCodec
import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.ChunkedEncoderSession
import io.github.yuroyami.archivekodec.codec.Codec
import io.github.yuroyami.archivekodec.codec.CodecId
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.Encoder
import io.github.yuroyami.archivekodec.codec.EncoderSession

// One object per codec: referencing one does not initialize, or keep, the others.

/** The implementation of `Codecs.LZMA`. */
internal object LzmaDecoding : Decoder, io.github.yuroyami.archivekodec.codec.MemberDecoder {
    override val id: CodecId = CodecId.LZMA
    override fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = LzmaAlone.decodeMember(source, sink, limits)
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = LzmaAlone.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = io.github.yuroyami.archivekodec.codec.lzma.LzmaAlone.decompress(source, sink, limits)
}

internal object LzmaEncoding : Encoder {
    override val id: CodecId = CodecId.LZMA
    override fun compress(data: ByteArray): ByteArray = LzmaAlone.compress(data)
    override fun encoder(sink: ByteSink): EncoderSession = LzmaAlone.EncoderSession(sink)
}

@InternalArchiveKodecApi public object LzmaCodec : Codec, BuiltinCodec, Decoder by LzmaDecoding, Encoder by LzmaEncoding {
    override val id: CodecId = CodecId.LZMA
    override val decoding: Decoder get() = LzmaDecoding
    override val encoding: Encoder get() = LzmaEncoding
}

/** The implementation of `Codecs.LZMA2`. */
internal object Lzma2Decoding : Decoder {
    override val id: CodecId = CodecId.LZMA2
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = Lzma2.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Lzma2.decompress(source, sink, limits)
}

internal object Lzma2Encoding : Encoder {
    override val id: CodecId = CodecId.LZMA2
    override fun compress(data: ByteArray): ByteArray = Lzma2.compress(data)
    override fun encoder(sink: ByteSink): EncoderSession = Lzma2.EncoderSession(sink)
}

@InternalArchiveKodecApi public object Lzma2Codec : Codec, BuiltinCodec, Decoder by Lzma2Decoding, Encoder by Lzma2Encoding {
    override val id: CodecId = CodecId.LZMA2
    override val decoding: Decoder get() = Lzma2Decoding
    override val encoding: Encoder get() = Lzma2Encoding
}

/** The implementation of `Codecs.XZ`. */
internal object XzDecoding : Decoder, io.github.yuroyami.archivekodec.codec.MemberDecoder {
    override val id: CodecId = CodecId.XZ
    override fun decodeMember(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Xz.decodeMember(source, sink, limits)
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = Xz.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = Xz.decompress(source, sink, limits)
}

internal object XzEncoding : Encoder {
    override val id: CodecId = CodecId.XZ
    override fun compress(data: ByteArray): ByteArray = Xz.compress(data)
    override fun encoder(sink: ByteSink): EncoderSession = Xz.EncoderSession(sink)
}

@InternalArchiveKodecApi public object XzCodec : Codec, BuiltinCodec, Decoder by XzDecoding, Encoder by XzEncoding {
    override val id: CodecId = CodecId.XZ
    override val decoding: Decoder get() = XzDecoding
    override val encoding: Encoder get() = XzEncoding
}

/** The implementation of `Codecs.LZIP`. */
internal object LzipDecoding : Decoder {
    override val id: CodecId = CodecId.LZIP
    override fun decompress(data: ByteArray, limits: ArchiveLimits): ByteArray = io.github.yuroyami.archivekodec.codec.lzma.Lzip.decompress(data, limits)
    override fun decompress(source: ByteSource, sink: ByteSink, limits: ArchiveLimits): Long = io.github.yuroyami.archivekodec.codec.lzma.Lzip.decompress(source, sink, limits)
}

internal object LzipEncoding : Encoder {
    override val id: CodecId = CodecId.LZIP
    override fun compress(data: ByteArray): ByteArray = io.github.yuroyami.archivekodec.codec.lzma.Lzip.compress(data)
    override fun encoder(sink: ByteSink): EncoderSession = ChunkedEncoderSession(2 shl 20, { compress(it) }, sink)
}

@InternalArchiveKodecApi public object LzipCodec : Codec, BuiltinCodec, Decoder by LzipDecoding, Encoder by LzipEncoding {
    override val id: CodecId = CodecId.LZIP
    override val decoding: Decoder get() = LzipDecoding
    override val encoding: Encoder get() = LzipEncoding
}
