package com.xnotes.kio

/** RFC 1321 MD5 for comparing Zotero attachment checksums. */
class Md5 {
    private val words = IntArray(16)
    private val block = ByteArray(64)
    private val state = intArrayOf(0x67452301, 0xefcdab89.toInt(), 0x98badcfe.toInt(), 0x10325476)
    private var size = 0L

    fun update(bytes: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
        var at = offset
        while (at < offset + length) {
            val start = (size and 63).toInt()
            val count = minOf(64 - start, offset + length - at)
            bytes.copyInto(block, start, at, at + count)
            size += count
            at += count
            if (start + count == 64) compress()
        }
    }

    private fun compress() {
        for (i in words.indices) {
            var word = 0
            for (j in 0..3) word = word or ((block[4 * i + j].toInt() and 255) shl (8 * j))
            words[i] = word
        }
        var (a, b, c, d) = state
        for (i in 0..63) {
            val round = i / 16
            val mix = when (round) {
                0 -> (b and c) or (b.inv() and d)
                1 -> (b and d) or (c and d.inv())
                2 -> b xor c xor d
                else -> c xor (b or d.inv())
            }
            val index = when (round) {
                0 -> i
                1 -> (5 * i + 1) and 15
                2 -> (3 * i + 5) and 15
                else -> (7 * i) and 15
            }
            val next = b + (a + mix + constants[i] + words[index]).rotateLeft(shifts[4 * round + (i and 3)])
            a = d
            d = c
            c = b
            b = next
        }
        state[0] += a
        state[1] += b
        state[2] += c
        state[3] += d
    }

    fun hex(): String {
        val copy = Md5()
        state.copyInto(copy.state)
        block.copyInto(copy.block)
        copy.size = size
        val pad = ByteArray(1 + ((55 - size) and 63).toInt() + 8)
        pad[0] = 0x80.toByte()
        for (i in 0..7) pad[pad.size - 8 + i] = ((size shl 3) ushr (8 * i)).toByte()
        copy.update(pad, 0, pad.size)
        return ByteArray(16) { (copy.state[it / 4] ushr (8 * (it % 4))).toByte() }.toHexString()
    }

    companion object {
        private val shifts = intArrayOf(7, 12, 17, 22, 5, 9, 14, 20, 4, 11, 16, 23, 6, 10, 15, 21)
        private val constants = IntArray(64) {
            (kotlin.math.abs(kotlin.math.sin((it + 1).toDouble())) * 4294967296.0).toLong().toInt()
        }

        fun hex(bytes: ByteArray) = Md5().apply { update(bytes, 0, bytes.size) }.hex()
    }
}
