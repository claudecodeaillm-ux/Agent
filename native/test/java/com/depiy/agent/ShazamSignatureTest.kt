package com.depiy.agent

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.zip.CRC32

/**
 * Shazam 지문 생성기 테스트.
 * 기대값(크기 2108 · 피크 403 · 밴드별 7/55/168/173 · CRC32 aa1d6724 ·
 * sha256 bc247562…)은 SongRec 공식 Python 구현(songrec-python/fingerprinting)으로
 * 같은 PCM(resources/wavs/shazam_synth_3s.pcm)을 돌려 얻은 값이다.
 */
class ShazamSignatureTest {
    private fun resourceBytes(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream(name)?.use { it.readBytes() }
            ?: error("missing test resource: $name")

    private fun pcmToShorts(b: ByteArray): ShortArray =
        ShortArray(b.size / 2) { i -> ((b[i * 2].toInt() and 0xFF) or (b[i * 2 + 1].toInt() shl 8)).toShort() }

    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    @Test
    fun syntheticPcmMatchesSongRecReference() {
        val pcm = pcmToShorts(resourceBytes("wavs/shazam_synth_3s.pcm"))
        assertEquals(48000, pcm.size)

        val sig = ShazamSignatureGenerator().generate(pcm)
        assertEquals(16000, sig.sampleRateHz)
        assertEquals(48000, sig.numberSamples)
        assertEquals(3000, sig.durationMs)
        assertEquals(403, sig.peakCount)
        assertEquals(mapOf(0 to 7, 1 to 55, 2 to 168, 3 to 173), sig.bandPeaks.mapValues { it.value.size })

        val bin = sig.encodeToBinary()
        assertEquals(2108, bin.size)
        // 헤더 규격
        assertEquals(0xCAFE2580.toInt(), le32(bin, 0))                    // magic1
        assertEquals(0x94119C00.toInt(), le32(bin, 12))                   // magic2
        assertEquals(48, 8 + 4 + 36)                                      // 헤더는 48바이트
        assertEquals(3 shl 27, le32(bin, 28))                             // 16000Hz → id 3 << 27
        assertEquals((15 shl 19) + 0x40000, le32(bin, 44))               // fixed 0x7C0000
        assertEquals(48000 + (16000 * 0.24).toInt(), le32(bin, 40))       // samples + sr*0.24
        assertEquals(bin.size - 48, le32(bin, 8))                         // size_minus_header
        assertEquals(0x40000000, le32(bin, 48))                          // TLV 고정 청크
        assertEquals(bin.size - 48, le32(bin, 52))

        // CRC-32 는 헤더 8바이트 뒤(offset 8..끝)에 대한 것
        val crc = CRC32().apply { update(bin, 8, bin.size - 8) }.value.toInt()
        assertEquals(crc, le32(bin, 4))
        assertEquals("aa1d6724", "%08x".format(le32(bin, 4)))

        // SongRec Python 레퍼런스와 바이트까지 동일
        assertEquals("bc247562d4cf0459921de926848a8cb0fe3ead294acd416ceaaf57a21f86db0c",
            hex(MessageDigest.getInstance("SHA-256").digest(bin)))

        // 데이터 URI + 디코더 왕복
        val uri = sig.encodeToUri()
        assertTrue(uri.startsWith("data:audio/vnd.shazam.sig;base64,"))
        val decodedBytes = MonoBase64.decode(uri.removePrefix(ShazamSignature.DATA_URI_PREFIX))
        assertArrayEquals(bin, decodedBytes)
        val dec = ShazamSignature.decodeFromBinary(decodedBytes)
        assertEquals(16000, dec.sampleRateHz)
        assertEquals(48000, dec.numberSamples)
        assertEquals(sig.bandPeaks, dec.bandPeaks)
    }

    @Test
    fun longPassGapUsesEscapeMarkerAndRoundTrips() {
        val peaks = listOf(
            ShazamPeak(0, 1000, 300),
            ShazamPeak(300, 2000, 400),
            ShazamPeak(301, 1500, 500)
        )
        val sig = ShazamSignature(16000, 160000, mapOf(1 to peaks))
        val bin = sig.encodeToBinary()
        val body = bin.copyOfRange(56, bin.size)
        // 0xFF + 4바이트 절대 pass(300 = 2C 01 00 00) 마커가 들어가야 한다
        var foundMarker = false
        for (i in 0..body.size - 5) {
            if ((body[i].toInt() and 0xFF) == 0xFF && body[i + 1].toInt() == 0x2C && body[i + 2].toInt() == 0x01 &&
                body[i + 3].toInt() == 0 && body[i + 4].toInt() == 0) {
                foundMarker = true; break
            }
        }
        assertTrue("escape marker for gap >= 255 must be present", foundMarker)
        val dec = ShazamSignature.decodeFromBinary(bin)
        assertEquals(peaks, dec.bandPeaks[1])
        assertEquals(160000, dec.numberSamples)
    }

    @Test
    fun shortOrEmptyInputDoesNotCrash() {
        assertEquals(0, ShazamSignatureGenerator().generate(ShortArray(0)).numberSamples)
        assertEquals(0, ShazamSignatureGenerator().generate(ShortArray(100)).peakCount)
        val silent = ShazamSignatureGenerator().generate(ShortArray(16000))
        assertEquals(16000 - 16000 % 128, silent.numberSamples)
        assertEquals(0, silent.peakCount)
        // 피크가 없으면 URI 도 헤더만 있고 encode/decode 가 성립한다
        val round = ShazamSignature.decodeFromBinary(silent.encodeToBinary())
        assertEquals(0, round.peakCount)
    }

    @Test
    fun base64MatchesJdkImplementation() {
        val data = ByteArray(257) { (it * 37 + 11).toByte() }
        val expected = java.util.Base64.getEncoder().encodeToString(data)
        assertEquals(expected, MonoBase64.encode(data))
        assertArrayEquals(data, MonoBase64.decode(expected))
    }
}
