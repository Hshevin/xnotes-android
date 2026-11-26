package com.xnotes.kio

import kotlin.test.Test
import kotlin.test.assertEquals

class Md5Test {
    @Test fun standardVectors() {
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", Md5.hex(byteArrayOf()))
        assertEquals("900150983cd24fb0d6963f7d28e17f72", Md5.hex("abc".encodeToByteArray()))
        val digest = Md5()
        val chunk = ByteArray(1002) { 'a'.code.toByte() }
        repeat(1000) { digest.update(chunk, 1, 1000) }
        assertEquals("7707d6ae4e027c70eea2a935c2296f21", digest.hex())
    }
}
