// SA-IS after `sa_is` in the AtCoder Library (https://github.com/atcoder/ac-library,
// atcoder/string.hpp), released under CC0 1.0, from Nong, Zhang and Chan, "Two Efficient
// Algorithms for Linear Time Suffix Array Construction" (2009).
package io.github.yuroyami.archivekodec.codec.bzip2

/**
 * The suffix array of [s], whose values are 0 to [upper]: the start of each suffix, in sorted
 * order, a suffix that is a prefix of another first. Linear time, by induced sorting.
 */
internal fun suffixArray(s: IntArray, upper: Int): IntArray {
    val n = s.size
    when {
        n == 0 -> return IntArray(0)
        n == 1 -> return intArrayOf(0)
        n == 2 -> return if (s[0] < s[1]) intArrayOf(0, 1) else intArrayOf(1, 0)
        n < NAIVE -> return naive(s)
    }
    val sa = IntArray(n)
    // ls[i]: suffix i is S-type (smaller than suffix i + 1); the last is L-type.
    val ls = BooleanArray(n)
    for (i in n - 2 downTo 0) ls[i] = if (s[i] == s[i + 1]) ls[i + 1] else s[i] < s[i + 1]
    // Bucket starts: sumL[c] where the L-type suffixes of c begin, sumS[c] the S-type ones.
    val sumL = IntArray(upper + 2)
    val sumS = IntArray(upper + 2)
    for (i in 0 until n) {
        if (!ls[i]) sumS[s[i]]++ else sumL[s[i] + 1]++
    }
    for (i in 0..upper) {
        sumS[i] += sumL[i]
        if (i < upper) sumL[i + 1] += sumS[i]
    }
    val bucket = IntArray(upper + 2)

    // LMS positions: an S-type suffix after an L-type one.
    val lmsMap = IntArray(n + 1) { -1 }
    var m = 0
    for (i in 1 until n) if (!ls[i - 1] && ls[i]) lmsMap[i] = m++
    val lms = IntArray(m)
    run {
        var k = 0
        for (i in 1 until n) if (!ls[i - 1] && ls[i]) lms[k++] = i
    }
    induce(s, sa, ls, sumS, sumL, bucket, lms, m)
    if (m > 0) {
        val sortedLms = IntArray(m)
        run {
            var k = 0
            for (v in sa) if (v >= 0 && lmsMap[v] != -1) sortedLms[k++] = v
        }
        // Name each LMS substring by its rank; equal substrings share a name.
        val rec = IntArray(m)
        var recUpper = 0
        rec[lmsMap[sortedLms[0]]] = 0
        for (i in 1 until m) {
            var l = sortedLms[i - 1]
            var r = sortedLms[i]
            val endL = if (lmsMap[l] + 1 < m) lms[lmsMap[l] + 1] else n
            val endR = if (lmsMap[r] + 1 < m) lms[lmsMap[r] + 1] else n
            var same = true
            if (endL - l != endR - r) {
                same = false
            } else {
                while (l < endL) {
                    if (s[l] != s[r]) break
                    l++
                    r++
                }
                if (l == n || s[l] != s[r]) same = false
            }
            if (!same) recUpper++
            rec[lmsMap[sortedLms[i]]] = recUpper
        }
        val recSa = suffixArray(rec, recUpper)
        for (i in 0 until m) sortedLms[i] = lms[recSa[i]]
        induce(s, sa, ls, sumS, sumL, bucket, sortedLms, m)
    }
    return sa
}


/** Induced sorting: [lms] in place, then the L-type suffixes forward, then the S-type backward. */
private fun induce(
    s: IntArray, sa: IntArray, ls: BooleanArray, sumS: IntArray, sumL: IntArray, bucket: IntArray,
    lms: IntArray, count: Int,
) {
    val n = s.size
    sa.fill(-1)
    sumS.copyInto(bucket)
    for (k in 0 until count) {
        val d = lms[k]
        if (d == n) continue
        sa[bucket[s[d]]++] = d
    }
    sumL.copyInto(bucket)
    sa[bucket[s[n - 1]]++] = n - 1
    for (i in 0 until n) {
        val v = sa[i]
        if (v >= 1 && !ls[v - 1]) sa[bucket[s[v - 1]]++] = v - 1
    }
    sumL.copyInto(bucket)
    for (i in n - 1 downTo 0) {
        val v = sa[i]
        if (v >= 1 && ls[v - 1]) sa[--bucket[s[v - 1] + 1]] = v - 1
    }
}

private const val NAIVE = 10

private fun naive(s: IntArray): IntArray {
    val n = s.size
    val order = Array(n) { it }
    order.sortWith { a, b ->
        var i = a
        var j = b
        while (i < n && j < n && s[i] == s[j]) { i++; j++ }
        when {
            i == n -> if (j == n) 0 else -1
            j == n -> 1
            else -> s[i].compareTo(s[j])
        }
    }
    return IntArray(n) { order[it] }
}
