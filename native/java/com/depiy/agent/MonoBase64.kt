package com.depiy.agent

/**
 * 플랫폼에 의존하지 않는 Base64(표준 알파벳, 패딩 포함).
 * android.util.Base64 는 단위 테스트(JVM)에서 쓸 수 없고, java.util.Base64 는
 * minSdk 23(Android 6) 기기에서 빠질 수 있어 직접 구현해 둔다.
 */
object MonoBase64 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val DECODE = IntArray(256) { -1 }.also { t ->
        for (i in ALPHABET.indices) t[ALPHABET[i].code] = i
        t['-'.code] = 62
        t['_'.code] = 63
    }

    fun encode(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val out = StringBuilder((data.size + 2) / 3 * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val has1 = i + 1 < data.size
            val has2 = i + 2 < data.size
            val b1 = if (has1) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (has2) data[i + 2].toInt() and 0xFF else 0
            out.append(ALPHABET[b0 ushr 2])
            out.append(ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            if (has1) out.append(ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)]) else out.append('=')
            if (has2) out.append(ALPHABET[b2 and 0x3F]) else out.append('=')
            i += 3
        }
        return out.toString()
    }

    fun decode(text: String): ByteArray {
        val s = text.trim()
        if (s.isEmpty()) return ByteArray(0)
        val out = java.io.ByteArrayOutputStream(s.length * 3 / 4)
        var buffer = 0
        var bits = 0
        for (c in s) {
            if (c == '=' || c == '\n' || c == '\r' || c == ' ') continue
            val v = if (c.code < 256) DECODE[c.code] else -1
            if (v < 0) continue
            buffer = (buffer shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer ushr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}
