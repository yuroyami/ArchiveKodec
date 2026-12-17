/*
 * Ported from brotli 1.1.0 (c/enc: static_dict.c).
 *
 * Copyright 2013 Google Inc. All Rights Reserved.
 * Copyright (c) 2009, 2010, 2013-2016 by the Brotli Authors.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software
 * and associated documentation files (the "Software"), to deal in the Software without
 * restriction, including without limitation the rights to use, copy, modify, merge, publish,
 * distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the
 * Software is furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or
 * substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING
 * BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM,
 * DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package io.github.yuroyami.archivekodec.codec.brotli.encoder

import io.github.yuroyami.archivekodec.codec.brotli.BrotliDictionary

/**
 * Every static dictionary match at a position, word and transform, as qualities 10 and 11 look
 * them up through `static_dict_lut.h` ([BrotliEncoderDictionary.lutBuckets] and `lutWords`):
 * static_dict.c's `BrotliFindAllStaticDictionaryMatches` for the built-in dictionary alone.
 */
internal object BrotliStaticDictMatches {
    /** `kInvalidMatch`. */
    const val INVALID_MATCH = 0xFFFFFFF
    /** `BROTLI_MAX_STATIC_DICTIONARY_MATCH_LEN`. */
    const val MAX_MATCH_LEN = 37
    private const val CUTOFF_TRANSFORMS = 0x071B520ADA2D3200L
    private const val TRANSFORM_UPPERCASE_FIRST = 10

    /** Byte [i] of [d] as unsigned. */
    private fun u(d: ByteArray, i: Int): Int = d[i].toInt() and 0xFF

    /** Keep the smaller (distance shl 5) + [lenCode] for length [len]: `AddMatch`. */
    private fun addMatch(distance: Int, len: Int, lenCode: Int, matches: IntArray) {
        val match = (distance shl 5) + lenCode
        if (match < matches[len]) matches[len] = match
    }

    /** `FindMatchLengthWithLimit` between the dictionary at [dictAt] and [data] at [at]. */
    private fun matchLength(dict: ByteArray, dictAt: Int, data: ByteArray, at: Int, limit: Int): Int {
        var n = 0
        while (n < limit && dict[dictAt + n] == data[at + n]) ++n
        return n
    }

    /** Whether the word [len]/[idx] under [transform] (0, 10 or 11) starts [data] at [at]: `IsMatch`. */
    private fun isMatch(len: Int, idx: Int, transform: Int, data: ByteArray, at: Int, maxLength: Int): Boolean {
        if (len > maxLength) return false
        val dict = BrotliDictionary.data
        val offset = BrotliDictionary.OFFSETS[len] + len * idx
        return if (transform == 0) {
            matchLength(dict, offset, data, at, len) == len
        } else if (transform == 10) {
            val d0 = u(dict, offset)
            d0 >= 'a'.code && d0 <= 'z'.code && (d0 xor 32) == u(data, at) &&
                matchLength(dict, offset + 1, data, at + 1, len - 1) == len - 1
        } else {
            for (i in 0 until len) {
                val di = u(dict, offset + i)
                if (di >= 'a'.code && di <= 'z'.code) {
                    if ((di xor 32) != u(data, at + i)) return false
                } else if (di != u(data, at + i)) {
                    return false
                }
            }
            true
        }
    }

    /**
     * Fill [matches] (indexed by match length, [INVALID_MATCH] where none) with the best
     * dictionary reference of each length for the bytes at [at], and tell whether any was found:
     * `BrotliFindAllStaticDictionaryMatches`.
     */
    fun findAll(data: ByteArray, at: Int, minLength: Int, maxLength: Int, matches: IntArray): Boolean {
        val buckets = BrotliEncoderDictionary.lutBuckets
        val words = BrotliEncoderDictionary.lutWords
        val sizeBits = BrotliDictionary.SIZE_BITS
        var hasFoundMatch = false
        fun c(i: Int): Int = u(data, at + i)
        run {
            var offset = buckets[BrotliEncoderDictionary.hash(data, at, 15)]
            var end = offset < 0
            while (!end) {
                val w = words[offset++]
                val l = w and 0x1F
                val n = 1 shl sizeBits[l]
                val id = w ushr 16
                val transform = (w ushr 8) and 0xFF
                end = (w and 0x80) != 0
                if (transform == 0) {
                    val matchlen = matchLength(
                        BrotliDictionary.data, BrotliDictionary.OFFSETS[l] + l * id, data, at, minOf(l, maxLength),
                    )
                    if (matchlen == l) {
                        addMatch(id, l, l, matches)
                        hasFoundMatch = true
                    }
                    if (matchlen >= l - 1) {
                        addMatch(id + 12 * n, l - 1, l, matches)
                        if (l + 2 < maxLength && c(l - 1) == 'i'.code && c(l) == 'n'.code && c(l + 1) == 'g'.code &&
                            c(l + 2) == ' '.code
                        ) {
                            addMatch(id + 49 * n, l + 3, l, matches)
                        }
                        hasFoundMatch = true
                    }
                    var minlen = minLength
                    if (l > 9) minlen = maxOf(minlen, l - 9)
                    val maxlen = minOf(matchlen, l - 2)
                    for (len in minlen..maxlen) {
                        val cut = l - len
                        val transformId = (cut shl 2) + ((CUTOFF_TRANSFORMS ushr (cut * 6)) and 0x3F).toInt()
                        addMatch(id + transformId * n, len, l, matches)
                        hasFoundMatch = true
                    }
                    if (matchlen < l || l + 6 >= maxLength) continue
                    identitySuffixes(data, at + l, id, n, l, matches)
                } else {
                    val isAllCaps = transform != TRANSFORM_UPPERCASE_FIRST
                    if (!isMatch(l, id, transform, data, at, maxLength)) continue
                    addMatch(id + (if (isAllCaps) 44 else 9) * n, l, l, matches)
                    hasFoundMatch = true
                    if (l + 1 >= maxLength) continue
                    val s0 = c(l)
                    val s1 = c(l + 1)
                    when (s0) {
                        ' '.code -> addMatch(id + (if (isAllCaps) 68 else 4) * n, l + 1, l, matches)
                        '"'.code -> {
                            addMatch(id + (if (isAllCaps) 87 else 66) * n, l + 1, l, matches)
                            if (s1 == '>'.code) addMatch(id + (if (isAllCaps) 97 else 69) * n, l + 2, l, matches)
                        }
                        '.'.code -> {
                            addMatch(id + (if (isAllCaps) 101 else 79) * n, l + 1, l, matches)
                            if (s1 == ' '.code) addMatch(id + (if (isAllCaps) 114 else 88) * n, l + 2, l, matches)
                        }
                        ','.code -> {
                            addMatch(id + (if (isAllCaps) 112 else 99) * n, l + 1, l, matches)
                            if (s1 == ' '.code) addMatch(id + (if (isAllCaps) 107 else 58) * n, l + 2, l, matches)
                        }
                        '\''.code -> addMatch(id + (if (isAllCaps) 94 else 74) * n, l + 1, l, matches)
                        '('.code -> addMatch(id + (if (isAllCaps) 113 else 78) * n, l + 1, l, matches)
                        '='.code -> {
                            if (s1 == '"'.code) {
                                addMatch(id + (if (isAllCaps) 105 else 104) * n, l + 2, l, matches)
                            } else if (s1 == '\''.code) {
                                addMatch(id + (if (isAllCaps) 116 else 108) * n, l + 2, l, matches)
                            }
                        }
                    }
                }
            }
        }
        if (maxLength >= 5 && (c(0) == ' '.code || c(0) == '.'.code)) {
            val isSpace = c(0) == ' '.code
            var offset = buckets[BrotliEncoderDictionary.hash(data, at + 1, 15)]
            var end = offset < 0
            while (!end) {
                val w = words[offset++]
                val l = w and 0x1F
                val n = 1 shl sizeBits[l]
                val id = w ushr 16
                val transform = (w ushr 8) and 0xFF
                end = (w and 0x80) != 0
                if (transform == 0) {
                    if (!isMatch(l, id, transform, data, at + 1, maxLength - 1)) continue
                    addMatch(id + (if (isSpace) 6 else 32) * n, l + 1, l, matches)
                    hasFoundMatch = true
                    if (l + 2 >= maxLength) continue
                    val s0 = c(l + 1)
                    val s1 = c(l + 2)
                    if (s0 == ' '.code) {
                        addMatch(id + (if (isSpace) 2 else 77) * n, l + 2, l, matches)
                    } else if (s0 == '('.code) {
                        addMatch(id + (if (isSpace) 89 else 67) * n, l + 2, l, matches)
                    } else if (isSpace) {
                        if (s0 == ','.code) {
                            addMatch(id + 103 * n, l + 2, l, matches)
                            if (s1 == ' '.code) addMatch(id + 33 * n, l + 3, l, matches)
                        } else if (s0 == '.'.code) {
                            addMatch(id + 71 * n, l + 2, l, matches)
                            if (s1 == ' '.code) addMatch(id + 52 * n, l + 3, l, matches)
                        } else if (s0 == '='.code) {
                            if (s1 == '"'.code) {
                                addMatch(id + 81 * n, l + 3, l, matches)
                            } else if (s1 == '\''.code) {
                                addMatch(id + 98 * n, l + 3, l, matches)
                            }
                        }
                    }
                } else if (isSpace) {
                    val isAllCaps = transform != TRANSFORM_UPPERCASE_FIRST
                    if (!isMatch(l, id, transform, data, at + 1, maxLength - 1)) continue
                    addMatch(id + (if (isAllCaps) 85 else 30) * n, l + 1, l, matches)
                    hasFoundMatch = true
                    if (l + 2 >= maxLength) continue
                    val s0 = c(l + 1)
                    val s1 = c(l + 2)
                    if (s0 == ' '.code) {
                        addMatch(id + (if (isAllCaps) 83 else 15) * n, l + 2, l, matches)
                    } else if (s0 == ','.code) {
                        if (!isAllCaps) addMatch(id + 109 * n, l + 2, l, matches)
                        if (s1 == ' '.code) addMatch(id + (if (isAllCaps) 111 else 65) * n, l + 3, l, matches)
                    } else if (s0 == '.'.code) {
                        addMatch(id + (if (isAllCaps) 115 else 96) * n, l + 2, l, matches)
                        if (s1 == ' '.code) addMatch(id + (if (isAllCaps) 117 else 91) * n, l + 3, l, matches)
                    } else if (s0 == '='.code) {
                        if (s1 == '"'.code) {
                            addMatch(id + (if (isAllCaps) 110 else 118) * n, l + 3, l, matches)
                        } else if (s1 == '\''.code) {
                            addMatch(id + (if (isAllCaps) 119 else 120) * n, l + 3, l, matches)
                        }
                    }
                }
            }
        }
        if (maxLength >= 6) {
            if ((c(1) == ' '.code && (c(0) == 'e'.code || c(0) == 's'.code || c(0) == ','.code)) ||
                (c(0) == 0xC2 && c(1) == 0xA0)
            ) {
                var offset = buckets[BrotliEncoderDictionary.hash(data, at + 2, 15)]
                var end = offset < 0
                while (!end) {
                    val w = words[offset++]
                    val l = w and 0x1F
                    val n = 1 shl sizeBits[l]
                    val id = w ushr 16
                    val transform = (w ushr 8) and 0xFF
                    end = (w and 0x80) != 0
                    if (transform == 0 && isMatch(l, id, transform, data, at + 2, maxLength - 2)) {
                        if (c(0) == 0xC2) {
                            addMatch(id + 102 * n, l + 2, l, matches)
                            hasFoundMatch = true
                        } else if (l + 2 < maxLength && c(l + 2) == ' '.code) {
                            val t = if (c(0) == 'e'.code) 18 else if (c(0) == 's'.code) 7 else 13
                            addMatch(id + t * n, l + 3, l, matches)
                            hasFoundMatch = true
                        }
                    }
                }
            }
        }
        if (maxLength >= 9) {
            if ((c(0) == ' '.code && c(1) == 't'.code && c(2) == 'h'.code && c(3) == 'e'.code && c(4) == ' '.code) ||
                (c(0) == '.'.code && c(1) == 'c'.code && c(2) == 'o'.code && c(3) == 'm'.code && c(4) == '/'.code)
            ) {
                var offset = buckets[BrotliEncoderDictionary.hash(data, at + 5, 15)]
                var end = offset < 0
                while (!end) {
                    val w = words[offset++]
                    val l = w and 0x1F
                    val n = 1 shl sizeBits[l]
                    val id = w ushr 16
                    val transform = (w ushr 8) and 0xFF
                    end = (w and 0x80) != 0
                    if (transform == 0 && isMatch(l, id, transform, data, at + 5, maxLength - 5)) {
                        addMatch(id + (if (c(0) == ' '.code) 41 else 72) * n, l + 5, l, matches)
                        hasFoundMatch = true
                        if (l + 5 < maxLength) {
                            if (c(0) == ' '.code) {
                                if (l + 8 < maxLength && c(l + 5) == ' '.code && c(l + 6) == 'o'.code &&
                                    c(l + 7) == 'f'.code && c(l + 8) == ' '.code
                                ) {
                                    addMatch(id + 62 * n, l + 9, l, matches)
                                    if (l + 12 < maxLength && c(l + 9) == 't'.code && c(l + 10) == 'h'.code &&
                                        c(l + 11) == 'e'.code && c(l + 12) == ' '.code
                                    ) {
                                        addMatch(id + 73 * n, l + 13, l, matches)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return hasFoundMatch
    }

    /** The identity transforms with a suffix, for a whole word [id] of length [l] followed by [s]. */
    private fun identitySuffixes(data: ByteArray, s: Int, id: Int, n: Int, l: Int, matches: IntArray) {
        fun c(i: Int): Int = u(data, s + i)
        when (c(0)) {
            ' '.code -> {
                addMatch(id + n, l + 1, l, matches)
                when (c(1)) {
                    'a'.code -> when (c(2)) {
                        ' '.code -> addMatch(id + 28 * n, l + 3, l, matches)
                        's'.code -> if (c(3) == ' '.code) addMatch(id + 46 * n, l + 4, l, matches)
                        't'.code -> if (c(3) == ' '.code) addMatch(id + 60 * n, l + 4, l, matches)
                        'n'.code -> if (c(3) == 'd'.code && c(4) == ' '.code) addMatch(id + 10 * n, l + 5, l, matches)
                    }
                    'b'.code -> if (c(2) == 'y'.code && c(3) == ' '.code) addMatch(id + 38 * n, l + 4, l, matches)
                    'i'.code -> when (c(2)) {
                        'n'.code -> if (c(3) == ' '.code) addMatch(id + 16 * n, l + 4, l, matches)
                        's'.code -> if (c(3) == ' '.code) addMatch(id + 47 * n, l + 4, l, matches)
                    }
                    'f'.code -> when (c(2)) {
                        'o'.code -> if (c(3) == 'r'.code && c(4) == ' '.code) addMatch(id + 25 * n, l + 5, l, matches)
                        'r'.code -> if (c(3) == 'o'.code && c(4) == 'm'.code && c(5) == ' '.code) {
                            addMatch(id + 37 * n, l + 6, l, matches)
                        }
                    }
                    'o'.code -> when (c(2)) {
                        'f'.code -> if (c(3) == ' '.code) addMatch(id + 8 * n, l + 4, l, matches)
                        'n'.code -> if (c(3) == ' '.code) addMatch(id + 45 * n, l + 4, l, matches)
                    }
                    'n'.code -> if (c(2) == 'o'.code && c(3) == 't'.code && c(4) == ' '.code) addMatch(id + 80 * n, l + 5, l, matches)
                    't'.code -> when (c(2)) {
                        'h'.code -> when (c(3)) {
                            'e'.code -> if (c(4) == ' '.code) addMatch(id + 5 * n, l + 5, l, matches)
                            'a'.code -> if (c(4) == 't'.code && c(5) == ' '.code) addMatch(id + 29 * n, l + 6, l, matches)
                        }
                        'o'.code -> if (c(3) == ' '.code) addMatch(id + 17 * n, l + 4, l, matches)
                    }
                    'w'.code -> if (c(2) == 'i'.code && c(3) == 't'.code && c(4) == 'h'.code && c(5) == ' '.code) {
                        addMatch(id + 35 * n, l + 6, l, matches)
                    }
                }
            }
            '"'.code -> {
                addMatch(id + 19 * n, l + 1, l, matches)
                if (c(1) == '>'.code) addMatch(id + 21 * n, l + 2, l, matches)
            }
            '.'.code -> {
                addMatch(id + 20 * n, l + 1, l, matches)
                if (c(1) == ' '.code) {
                    addMatch(id + 31 * n, l + 2, l, matches)
                    if (c(2) == 'T'.code && c(3) == 'h'.code) {
                        if (c(4) == 'e'.code) {
                            if (c(5) == ' '.code) addMatch(id + 43 * n, l + 6, l, matches)
                        } else if (c(4) == 'i'.code) {
                            if (c(5) == 's'.code && c(6) == ' '.code) addMatch(id + 75 * n, l + 7, l, matches)
                        }
                    }
                }
            }
            ','.code -> {
                addMatch(id + 76 * n, l + 1, l, matches)
                if (c(1) == ' '.code) addMatch(id + 14 * n, l + 2, l, matches)
            }
            '\n'.code -> {
                addMatch(id + 22 * n, l + 1, l, matches)
                if (c(1) == '\t'.code) addMatch(id + 50 * n, l + 2, l, matches)
            }
            ']'.code -> addMatch(id + 24 * n, l + 1, l, matches)
            '\''.code -> addMatch(id + 36 * n, l + 1, l, matches)
            ':'.code -> addMatch(id + 51 * n, l + 1, l, matches)
            '('.code -> addMatch(id + 57 * n, l + 1, l, matches)
            '='.code -> {
                if (c(1) == '"'.code) {
                    addMatch(id + 70 * n, l + 2, l, matches)
                } else if (c(1) == '\''.code) {
                    addMatch(id + 86 * n, l + 2, l, matches)
                }
            }
            'a'.code -> if (c(1) == 'l'.code && c(2) == ' '.code) addMatch(id + 84 * n, l + 3, l, matches)
            'e'.code -> when (c(1)) {
                'd'.code -> if (c(2) == ' '.code) addMatch(id + 53 * n, l + 3, l, matches)
                'r'.code -> if (c(2) == ' '.code) addMatch(id + 82 * n, l + 3, l, matches)
                's'.code -> if (c(2) == 't'.code && c(3) == ' '.code) addMatch(id + 95 * n, l + 4, l, matches)
            }
            'f'.code -> if (c(1) == 'u'.code && c(2) == 'l'.code && c(3) == ' '.code) addMatch(id + 90 * n, l + 4, l, matches)
            'i'.code -> when (c(1)) {
                'v'.code -> if (c(2) == 'e'.code && c(3) == ' '.code) addMatch(id + 92 * n, l + 4, l, matches)
                'z'.code -> if (c(2) == 'e'.code && c(3) == ' '.code) addMatch(id + 100 * n, l + 4, l, matches)
            }
            'l'.code -> when (c(1)) {
                'e'.code -> if (c(2) == 's'.code && c(3) == 's'.code && c(4) == ' '.code) addMatch(id + 93 * n, l + 5, l, matches)
                'y'.code -> if (c(2) == ' '.code) addMatch(id + 61 * n, l + 3, l, matches)
            }
            'o'.code -> if (c(1) == 'u'.code && c(2) == 's'.code && c(3) == ' '.code) addMatch(id + 106 * n, l + 4, l, matches)
        }
    }
}
