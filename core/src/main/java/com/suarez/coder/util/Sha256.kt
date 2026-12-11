package com.suarez.coder.util

import java.security.MessageDigest

/** One SHA-256 helper for the whole codebase: lowercase hex, UTF-8 for text, no per-byte String.format. */
object Sha256 {
    private val HEX = "0123456789abcdef".toCharArray()
    private val digests = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }

    fun bytes(data: ByteArray): ByteArray = digests.get().run { reset(); digest(data) }

    fun hex(data: ByteArray): String = toHex(bytes(data))

    fun hex(text: String): String = hex(text.toByteArray(Charsets.UTF_8))

    fun toHex(raw: ByteArray): String {
        val out = CharArray(raw.size * 2)
        for (i in raw.indices) {
            val v = raw[i].toInt() and 0xff
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0f]
        }
        return String(out)
    }
}
