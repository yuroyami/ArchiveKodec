package io.github.yuroyami.archivekodec.codec.lzma

import io.github.yuroyami.archivekodec.base.InternalArchiveKodecApi

/**
 * The x86 branch-call-jump filter, as the LZMA SDK's `Bra86.c` defines it for 7z and xz:
 * E8/E9 call and jump targets are made absolute when encoding and relative again when
 * decoding. The last four bytes of a stream are never converted.
 */
@InternalArchiveKodecApi public object Bcj {
    private val ALLOWED = booleanArrayOf(true, true, true, false, true, false, false, false)
    private val BIT_NUMBER = intArrayOf(0, 1, 2, 2, 3, 3, 3, 3)

    private fun isMsByte(b: Int): Boolean = ((b + 1) and 0xFE) == 0

    /** Decode [data] in place, as one stream whose first byte sits at [start]. */
    public fun x86Decode(data: ByteArray, start: Int = 0): Unit = x86(data, start, false)

    /** Encode [data] in place (relative targets made absolute), as one stream whose first byte sits at [start]. */
    public fun x86Encode(data: ByteArray, start: Int = 0): Unit = x86(data, start, true)

    private fun x86(data: ByteArray, start: Int, encoding: Boolean) {
        val size = data.size
        if (size < 5) return
        val ip = 5 + start
        var position = 0
        var previousPosition = -1
        var previousMask = 0
        val limit = size - 4
        while (true) {
            while (position < limit && (data[position].toInt() and 0xFE) != 0xE8) position++
            if (position >= limit) break
            val gap = position - previousPosition
            if (gap > 3) {
                previousMask = 0
            } else {
                previousMask = (previousMask shl (gap - 1)) and 0x7
                if (previousMask != 0) {
                    val b = data[position + 4 - BIT_NUMBER[previousMask]].toInt() and 0xFF
                    if (!ALLOWED[previousMask] || isMsByte(b)) {
                        previousPosition = position
                        previousMask = ((previousMask shl 1) and 0x7) or 1
                        position++
                        continue
                    }
                }
            }
            previousPosition = position
            if (isMsByte(data[position + 4].toInt() and 0xFF)) {
                var source = (data[position + 4].toInt() and 0xFF shl 24) or (data[position + 3].toInt() and 0xFF shl 16) or
                    (data[position + 2].toInt() and 0xFF shl 8) or (data[position + 1].toInt() and 0xFF)
                var destination: Int
                while (true) {
                    destination = if (encoding) source + (ip + position) else source - (ip + position)
                    if (previousMask == 0) break
                    val index = BIT_NUMBER[previousMask] * 8
                    val b = (destination ushr (24 - index)) and 0xFF
                    if (!isMsByte(b)) break
                    source = destination xor ((1 shl (32 - index)) - 1)
                }
                data[position + 4] = ((((destination ushr 24) and 1) - 1).inv()).toByte()
                data[position + 3] = (destination ushr 16).toByte()
                data[position + 2] = (destination ushr 8).toByte()
                data[position + 1] = destination.toByte()
                position += 5
            } else {
                previousMask = ((previousMask shl 1) and 0x7) or 1
                position++
            }
        }
    }

    // The other branch filters, as xz and 7z define them (liblzma's simple/*.c). Each decoder
    // converts absolute branch targets back to relative ones and each encoder the reverse,
    // with [start] the stream position of data[0]; bytes after the last
    // whole instruction are left alone.

    private fun le32(d: ByteArray, i: Int) = (d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8) or
        ((d[i + 2].toInt() and 0xFF) shl 16) or ((d[i + 3].toInt() and 0xFF) shl 24)
    private fun be32(d: ByteArray, i: Int) = (d[i + 3].toInt() and 0xFF) or ((d[i + 2].toInt() and 0xFF) shl 8) or
        ((d[i + 1].toInt() and 0xFF) shl 16) or ((d[i].toInt() and 0xFF) shl 24)
    private fun putLe32(d: ByteArray, i: Int, v: Int) { for (k in 0 until 4) d[i + k] = (v ushr (8 * k)).toByte() }
    private fun putBe32(d: ByteArray, i: Int, v: Int) { for (k in 0 until 4) d[i + 3 - k] = (v ushr (8 * k)).toByte() }

    // Each branch filter returns where it stopped: the first position it did not examine, so a
    // streaming caller keeps the bytes from there for the next piece.

    /** ARM: BL instructions, little-endian, condition "always". */
    public fun armDecode(d: ByteArray, start: Int = 0): Int = arm(d, start, false)

    /** The encoder of [armDecode]. */
    public fun armEncode(d: ByteArray, start: Int = 0): Int = arm(d, start, true)

    private fun arm(d: ByteArray, start: Int, encoding: Boolean): Int {
        var i = 0
        while (i + 4 <= d.size) {
            if (d[i + 3].toInt() and 0xFF == 0xEB) {
                val src = (((d[i + 2].toInt() and 0xFF) shl 16) or ((d[i + 1].toInt() and 0xFF) shl 8) or (d[i].toInt() and 0xFF)) shl 2
                val dest = (if (encoding) src + (start + i + 8) else src - (start + i + 8)) ushr 2
                d[i + 2] = (dest ushr 16).toByte(); d[i + 1] = (dest ushr 8).toByte(); d[i] = dest.toByte()
            }
            i += 4
        }
        return i
    }

    /** ARM-Thumb: the two halves of a BL pair. */
    public fun armThumbDecode(d: ByteArray, start: Int = 0): Int = armThumb(d, start, false)

    /** The encoder of [armThumbDecode]. */
    public fun armThumbEncode(d: ByteArray, start: Int = 0): Int = armThumb(d, start, true)

    private fun armThumb(d: ByteArray, start: Int, encoding: Boolean): Int {
        var i = 0
        while (i + 4 <= d.size) {
            if (d[i + 1].toInt() and 0xF8 == 0xF0 && d[i + 3].toInt() and 0xF8 == 0xF8) {
                val src = ((((d[i + 1].toInt() and 7) shl 19) or ((d[i].toInt() and 0xFF) shl 11) or
                    ((d[i + 3].toInt() and 7) shl 8) or (d[i + 2].toInt() and 0xFF)) shl 1)
                val dest = (if (encoding) src + (start + i + 4) else src - (start + i + 4)) ushr 1
                d[i + 1] = (0xF0 or ((dest ushr 19) and 7)).toByte()
                d[i] = (dest ushr 11).toByte()
                d[i + 3] = (0xF8 or ((dest ushr 8) and 7)).toByte()
                d[i + 2] = dest.toByte()
                i += 2
            }
            i += 2
        }
        return i
    }

    /** ARM64: BL and ADRP instructions. */
    public fun arm64Decode(d: ByteArray, start: Int = 0): Int = arm64(d, start, false)

    /** The encoder of [arm64Decode]. */
    public fun arm64Encode(d: ByteArray, start: Int = 0): Int = arm64(d, start, true)

    private fun arm64(d: ByteArray, start: Int, encoding: Boolean): Int {
        var i = 0
        while (i + 4 <= d.size) {
            val pc = start + i
            var instr = le32(d, i)
            if (instr ushr 26 == 0x25) {
                instr = 0x94000000.toInt() or ((if (encoding) instr + (pc ushr 2) else instr - (pc ushr 2)) and 0x03FFFFFF)
                putLe32(d, i, instr)
            } else if (instr and 0x9F000000.toInt() == 0x90000000.toInt()) {
                val src = ((instr ushr 29) and 3) or ((instr ushr 3) and 0x001FFFFC)
                if ((src + 0x00020000) and 0x001C0000 == 0) {
                    val dest = if (encoding) src + (pc ushr 12) else src - (pc ushr 12)
                    instr = instr and 0x9000001F.toInt()
                    instr = instr or ((dest and 3) shl 29)
                    instr = instr or ((dest and 0x0003FFFC) shl 3)
                    instr = instr or ((0 - (dest and 0x00020000)) and 0x00E00000)
                    putLe32(d, i, instr)
                }
            }
            i += 4
        }
        return i
    }

    /** PowerPC: big-endian `bl` instructions. */
    public fun powerPcDecode(d: ByteArray, start: Int = 0): Int = powerPc(d, start, false)

    /** The encoder of [powerPcDecode]. */
    public fun powerPcEncode(d: ByteArray, start: Int = 0): Int = powerPc(d, start, true)

    private fun powerPc(d: ByteArray, start: Int, encoding: Boolean): Int {
        var i = 0
        while (i + 4 <= d.size) {
            if ((d[i].toInt() and 0xFF) ushr 2 == 0x12 && d[i + 3].toInt() and 3 == 1) {
                val src = (((d[i].toInt() and 3) shl 24) or ((d[i + 1].toInt() and 0xFF) shl 16) or
                    ((d[i + 2].toInt() and 0xFF) shl 8) or (d[i + 3].toInt() and 0xFC))
                val dest = if (encoding) src + (start + i) else src - (start + i)
                d[i] = (0x48 or ((dest ushr 24) and 3)).toByte()
                d[i + 1] = (dest ushr 16).toByte()
                d[i + 2] = (dest ushr 8).toByte()
                d[i + 3] = ((d[i + 3].toInt() and 3) or (dest and 0xFC)).toByte()
            }
            i += 4
        }
        return i
    }

    /** SPARC: `call` instructions. */
    public fun sparcDecode(d: ByteArray, start: Int = 0): Int = sparc(d, start, false)

    /** The encoder of [sparcDecode]. */
    public fun sparcEncode(d: ByteArray, start: Int = 0): Int = sparc(d, start, true)

    private fun sparc(d: ByteArray, start: Int, encoding: Boolean): Int {
        var i = 0
        while (i + 4 <= d.size) {
            val b0 = d[i].toInt() and 0xFF
            val b1 = d[i + 1].toInt() and 0xFF
            if ((b0 == 0x40 && b1 and 0xC0 == 0) || (b0 == 0x7F && b1 and 0xC0 == 0xC0)) {
                var dest = (if (encoding) (be32(d, i) shl 2) + (start + i) else (be32(d, i) shl 2) - (start + i)) ushr 2
                dest = (((0 - ((dest ushr 22) and 1)) shl 22) and 0x3FFFFFFF) or (dest and 0x3FFFFF) or 0x40000000
                putBe32(d, i, dest)
            }
            i += 4
        }
        return i
    }

    private val IA64_BRANCH = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 4, 4, 6, 6, 0, 0, 7, 7, 4, 4, 0, 0, 4, 4, 0, 0)

    /** IA-64: IP-relative branches in the slots of 16-byte bundles. */
    public fun ia64Decode(d: ByteArray, start: Int = 0): Int = ia64(d, start, false)

    /** The encoder of [ia64Decode]. */
    public fun ia64Encode(d: ByteArray, start: Int = 0): Int = ia64(d, start, true)

    private fun ia64(d: ByteArray, start: Int, encoding: Boolean): Int {
        var i = 0
        while (i + 16 <= d.size) {
            val mask = IA64_BRANCH[d[i].toInt() and 0x1F]
            var bitPos = 5
            for (slot in 0 until 3) {
                if ((mask ushr slot) and 1 != 0) {
                    val bytePos = bitPos ushr 3
                    val bitRes = bitPos and 7
                    var instruction = 0L
                    for (j in 0 until 6) instruction = instruction or ((d[i + j + bytePos].toLong() and 0xFF) shl (8 * j))
                    var norm = instruction ushr bitRes
                    if (((norm ushr 37) and 0xF) == 0x5L && ((norm ushr 9) and 0x7) == 0L) {
                        var src = ((norm ushr 13) and 0xFFFFF).toInt()
                        src = src or (((norm ushr 36) and 1).toInt() shl 20)
                        src = src shl 4
                        val dest = (if (encoding) src + (start + i) else src - (start + i)) ushr 4
                        norm = norm and (0x8FFFFFL shl 13).inv()
                        norm = norm or ((dest.toLong() and 0xFFFFF) shl 13)
                        norm = norm or ((dest.toLong() and 0x100000) shl (36 - 20))
                        instruction = instruction and ((1L shl bitRes) - 1)
                        instruction = instruction or (norm shl bitRes)
                        for (j in 0 until 6) d[i + j + bytePos] = (instruction ushr (8 * j)).toByte()
                    }
                }
                bitPos += 41
            }
            i += 16
        }
        return i
    }

    /**
     * RISC-V: JAL with rd x1 or x5, and AUIPC paired with the next 32-bit instruction, after
     * xz 5.6's `riscv.c` (0BSD). The last seven bytes are never changed.
     */
    public fun riscVDecode(d: ByteArray, start: Int = 0): Int = riscV(d, start, false)

    /** The encoder of [riscVDecode]. */
    public fun riscVEncode(d: ByteArray, start: Int = 0): Int = riscV(d, start, true)

    private fun riscV(d: ByteArray, start: Int, encoding: Boolean): Int {
        if (d.size < 8) return 0
        val last = d.size - 8
        var i = 0
        while (i <= last) {
            var inst = d[i].toInt() and 0xFF
            if (inst == 0xEF) {
                val b1 = d[i + 1].toInt() and 0xFF
                if (b1 and 0x0D != 0) { i += 2; continue }
                val b2 = d[i + 2].toInt() and 0xFF
                val b3 = d[i + 3].toInt() and 0xFF
                val pc = start + i
                if (encoding) {
                    var addr = ((b1 and 0xF0) shl 8) or ((b2 and 0x0F) shl 16) or ((b2 and 0x10) shl 7) or
                        ((b2 and 0xE0) ushr 4) or ((b3 and 0x7F) shl 4) or ((b3 and 0x80) shl 13)
                    addr += pc
                    d[i + 1] = ((b1 and 0x0F) or ((addr ushr 13) and 0xF0)).toByte()
                    d[i + 2] = (addr ushr 9).toByte()
                    d[i + 3] = (addr ushr 1).toByte()
                } else {
                    var addr = ((b1 and 0xF0) shl 13) or (b2 shl 9) or (b3 shl 1)
                    addr -= pc
                    d[i + 1] = ((b1 and 0x0F) or ((addr ushr 8) and 0xF0)).toByte()
                    d[i + 2] = (((addr ushr 16) and 0x0F) or ((addr ushr 7) and 0x10) or ((addr shl 4) and 0xE0)).toByte()
                    d[i + 3] = (((addr ushr 4) and 0x7F) or ((addr ushr 13) and 0x80)).toByte()
                }
                i += 4
            } else if (inst and 0x7F == 0x17) {
                inst = le32(d, i)
                if (inst and 0xE80 != 0) {
                    var inst2 = le32(d, i + 4)
                    if (notAuipcPair(inst, inst2)) { i += 6; continue }
                    if (encoding) {
                        var addr = inst and 0xFFFFF000.toInt()
                        addr += (inst2 ushr 20) - ((inst2 ushr 19) and 0x1000)
                        addr += start + i
                        putLe32(d, i, 0x17 or (2 shl 7) or (inst2 shl 12))
                        putBe32(d, i + 4, addr)
                    } else {
                        val addr = (inst and 0xFFFFF000.toInt()) + (inst2 ushr 20)
                        inst = 0x17 or (2 shl 7) or (inst2 shl 12)
                        inst2 = addr
                        putLe32(d, i, inst)
                        putLe32(d, i + 4, inst2)
                    }
                } else {
                    val rs1 = inst ushr 27
                    if (notSpecialAuipc(inst, rs1)) { i += 4; continue }
                    if (encoding) {
                        val fakeAddr = le32(d, i + 4)
                        val fakeInst2 = (inst ushr 12) or (fakeAddr shl 20)
                        putLe32(d, i, 0x17 or (rs1 shl 7) or (fakeAddr and 0xFFFFF000.toInt()))
                        putLe32(d, i + 4, fakeInst2)
                    } else {
                        val addr = be32(d, i + 4) - (start + i)
                        val inst2 = (inst ushr 12) or (addr shl 20)
                        putLe32(d, i, 0x17 or (rs1 shl 7) or ((addr + 0x800) and 0xFFFFF000.toInt()))
                        putLe32(d, i + 4, inst2)
                    }
                }
                i += 8
            } else {
                i += 2
            }
        }
        return i
    }

    private fun notAuipcPair(auipc: Int, inst2: Int): Boolean = ((auipc shl 8) xor (inst2 - 3)) and 0xF8003 != 0

    // Unsigned compare, as xz's NOT_SPECIAL_AUIPC.
    private fun notSpecialAuipc(auipc: Int, rs1: Int): Boolean =
        ((auipc - 0x3117) shl 18).toUInt() >= (rs1 and 0x1D).toUInt()
}
