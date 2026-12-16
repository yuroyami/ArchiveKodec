package io.github.yuroyami.archivekodec.archive.zip

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

/** ZIP signatures. Codec method bindings belong to CodecRegistry. */
@InternalArchiveKodecApi public object ZipFormat {
    public const val LOC: Long = 0x04034b50L          // local file header
    public const val CEN: Long = 0x02014b50L          // central directory header
    public const val CEN_SIGNATURE: Long = 0x05054b50L // optional central directory digital signature
    public const val EOCD: Long = 0x06054b50L         // end of central directory
    public const val Z64_EOCD: Long = 0x06064b50L     // zip64 end of central directory
    public const val Z64_LOC: Long = 0x07064b50L      // zip64 EOCD locator
    public const val DATA_DESCRIPTOR: Long = 0x08074b50L // optional signature of a data descriptor

}
