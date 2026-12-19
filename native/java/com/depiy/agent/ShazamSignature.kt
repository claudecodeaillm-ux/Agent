package com.depiy.agent

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin

/**
 * SongRec / ShazamIO 와 같은 오픈소스 Shazam 오디오 지문(알고리즘).
 *
 * 16kHz mono 16-bit PCM → 2048 샘플(128ms) 창 · 128 샘플(8ms) 홉 스펙트로그램(1024 유효 빈)
 * → 주파수/시간 방향 피크 확산 → 국소 최대 피크 검출 → 4개 주파수 대역(250~520,
 * 520~1450, 1450~3500, 3500~5500Hz)의 피크 목록 → Shazam v1 signature 바이너리.
 *
 * 이 파일은 안드로이드에 의존하지 않는 순수 Kotlin 이라 JVM 단위 테스트에서도 돈다.
 * 참고 구현: marin-m/SongRec (songrec-python/fingerprinting/{algorithm,signature_format}.py)
 */
data class ShazamPeak(
    val fftPassNumber: Int,
    val peakMagnitude: Int,
    val correctedPeakFrequencyBin: Int
)

class ShazamSignature(
    val sampleRateHz: Int,
    val numberSamples: Int,
    /** 주파수 대역 id(0..3) → 피크 목록 (fftPassNumber 오름차순) */
    val bandPeaks: Map<Int, List<ShazamPeak>>
) {
    val durationMs: Int get() = if (sampleRateHz > 0) numberSamples * 1000 / sampleRateHz else 0
    val peakCount: Int get() = bandPeaks.values.sumOf { it.size }

    fun encodeToBinary(): ByteArray {
        val contents = ByteArrayOutputStream()
        for ((band, peaks) in bandPeaks.toSortedMap()) {
            val peaksBuf = ByteArrayOutputStream()
            var fftPassNumber = 0
            for (p in peaks) {
                if (p.fftPassNumber < fftPassNumber) continue
                if (p.fftPassNumber - fftPassNumber >= 255) {
                    peaksBuf.write(0xFF)
                    writeIntLE(peaksBuf, p.fftPassNumber)
                    fftPassNumber = p.fftPassNumber
                }
                peaksBuf.write(p.fftPassNumber - fftPassNumber)
                writeShortLE(peaksBuf, p.peakMagnitude)
                writeShortLE(peaksBuf, p.correctedPeakFrequencyBin)
                fftPassNumber = p.fftPassNumber
            }
            val peaks = peaksBuf.toByteArray()
            val padding = (4 - peaks.size % 4) % 4
            writeIntLE(contents, 0x60030040 + band)
            writeIntLE(contents, peaks.size)
            contents.write(peaks)
            for (i in 0 until padding) contents.write(0)
        }
        val contentBytes = contents.toByteArray()
        val sizeMinusHeader = contentBytes.size + 8

        val body = ByteArrayOutputStream()
        writeIntLE(body, 0x40000000)
        writeIntLE(body, sizeMinusHeader)
        body.write(contentBytes)
        val bodyBytes = body.toByteArray()

        val out = ByteArrayOutputStream(48 + bodyBytes.size)
        writeIntLE(out, 0xCAFE2580.toInt())                 // magic1
        writeIntLE(out, 0)                                   // crc32 (나중에 헤더 8바이트 뒤 전체로 계산)
        writeIntLE(out, sizeMinusHeader)                     // size_minus_header
        writeIntLE(out, 0x94119C00.toInt())                  // magic2
        writeIntLE(out, 0)                                   // void1[0]
        writeIntLE(out, 0)
        writeIntLE(out, 0)
        writeIntLE(out, sampleRateId(sampleRateHz) shl 27)   // shifted_sample_rate_id (offset 28)
        writeIntLE(out, 0)                                   // void2[0]
        writeIntLE(out, 0)
        writeIntLE(out, (numberSamples + sampleRateHz * 0.24).toInt()) // number_samples_plus_divided_sample_rate (offset 40)
        writeIntLE(out, (15 shl 19) + 0x40000)               // fixed_value (offset 44, 0x7C0000)
        out.write(bodyBytes)
        val bytes = out.toByteArray()
        // CRC-32 는 헤더 첫 8바이트(magic1·crc32)를 제외한 나머지 전체(헤더 40바이트 + 본문)에 대해 계산
        val fullCrc = CRC32()
        fullCrc.update(bytes, 8, bytes.size - 8)
        val c = fullCrc.value.toInt()
        bytes[4] = (c and 0xFF).toByte()
        bytes[5] = ((c ushr 8) and 0xFF).toByte()
        bytes[6] = ((c ushr 16) and 0xFF).toByte()
        bytes[7] = ((c ushr 24) and 0xFF).toByte()
        return bytes
    }

    fun encodeToUri(): String = DATA_URI_PREFIX + MonoBase64.encode(encodeToBinary())

    override fun toString(): String =
        "ShazamSignature(sr=$sampleRateHz, samples=$numberSamples, peaks=$peakCount, bands=${bandPeaks.keys.sorted()})"

    companion object {
        const val DATA_URI_PREFIX = "data:audio/vnd.shazam.sig;base64,"
        const val MAGIC1 = 0xCAFE2580.toInt()
        const val MAGIC2 = 0x94119C00.toInt()
        const val HEADER_SIZE = 48
        const val MAX_TIME_SECONDS = 12.0
        const val MAX_PEAKS = 255

        fun sampleRateId(sr: Int): Int = when (sr) {
            8000 -> 1
            11025 -> 2
            16000 -> 3
            32000 -> 4
            44100 -> 5
            48000 -> 6
            else -> 3
        }

        fun sampleRateFromId(id: Int): Int = when (id) {
            1 -> 8000
            2 -> 11025
            3 -> 16000
            4 -> 32000
            5 -> 44100
            6 -> 48000
            else -> 16000
        }

        private fun writeIntLE(out: ByteArrayOutputStream, v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }

        private fun writeShortLE(out: ByteArrayOutputStream, v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }

        private fun readIntLE(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or
                ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or
                ((b[off + 3].toInt() and 0xFF) shl 24)

        private fun readShortLE(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

        /** encodeToBinary 의 역방향 파서(무결성 검증·테스트용). 형식이 틀리면 IllegalArgumentException */
        fun decodeFromBinary(data: ByteArray): ShazamSignature {
            require(data.size >= HEADER_SIZE + 8) { "signature too short" }
            require(readIntLE(data, 0) == MAGIC1) { "bad magic1" }
            val storedCrc = readIntLE(data, 4).toLong() and 0xFFFFFFFFL
            val sizeMinusHeader = readIntLE(data, 8)
            require(readIntLE(data, 12) == MAGIC2) { "bad magic2" }
            require(sizeMinusHeader == data.size - HEADER_SIZE) { "size mismatch: $sizeMinusHeader vs ${data.size - HEADER_SIZE}" }
            val crc = CRC32()
            crc.update(data, 8, data.size - 8)
            require(crc.value == storedCrc) { "crc mismatch" }
            val rate = sampleRateFromId((readIntLE(data, 28) ushr 27) and 0x1F)
            val samplesPlus = readIntLE(data, 40)
            val numberSamples = (samplesPlus - rate * 0.24).toInt()
            require(readIntLE(data, 48) == 0x40000000) { "bad tlv marker" }
            require(readIntLE(data, 52) == sizeMinusHeader) { "bad tlv length" }
            val map = LinkedHashMap<Int, MutableList<ShazamPeak>>()
            var off = 56
            while (off + 8 <= data.size) {
                val bandId = readIntLE(data, off)
                val band = bandId - 0x60030040
                val size = readIntLE(data, off + 4)
                off += 8
                require(size >= 0 && off + size <= data.size) { "bad band size" }
                val peaks = ArrayList<ShazamPeak>()
                var p = off
                val end = off + size
                var pass = 0
                while (p + 5 <= end) {
                    val delta = data[p].toInt() and 0xFF
                    p += 1
                    if (delta == 0xFF) {
                        pass = readIntLE(data, p)
                        p += 4
                        continue
                    }
                    pass += delta
                    val mag = readShortLE(data, p)
                    val bin = readShortLE(data, p + 2)
                    p += 4
                    peaks.add(ShazamPeak(pass, mag, bin))
                }
                map[band] = peaks
                off += size
                val padding = (4 - size % 4) % 4
                off += padding
            }
            return ShazamSignature(rate, numberSamples, map)
        }
    }
}

/**
 * SongRec SignatureGenerator 의 Kotlin 이식.
 * generate(samples) 로 16kHz mono PCM(Short)을 받아 ShazamSignature 하나를 만든다.
 * (기본 12초 창까지, 최대 피크 255개 — ShazamIO 가 보내는 창과 같다)
 */
class ShazamSignatureGenerator(
    private val sampleRateHz: Int = 16000,
    private val maxTimeSeconds: Double = ShazamSignature.MAX_TIME_SECONDS,
    private val maxPeaks: Int = ShazamSignature.MAX_PEAKS
) {
    private val hann = DoubleArray(2048) { i -> 0.5 - 0.5 * cos(2.0 * PI * (i + 1) / 2049.0) }

    private val fftRe = DoubleArray(2048)
    private val fftIm = DoubleArray(2048)

    /** 2048 샘플 링 버퍼 (직전 입력) */
    private val sampleRing = DoubleArray(2048)
    private var samplePos = 0

    /** 최근 256개 프레임의 전력 스펙트럼(1025빈) */
    private val fftRing = Array(256) { DoubleArray(1025) }
    private var fftPos = 0
    private var fftWritten = 0L

    /** 피크 확산용 스펙트럼(1025빈) 링 버퍼 */
    private val spreadRing = Array(256) { DoubleArray(1025) }
    private var spreadPos = 0
    private var spreadWritten = 0L

    private val nextBandPeaks = LinkedHashMap<Int, MutableList<ShazamPeak>>()
    private var nextNumberSamples = 0
    private var totalPeaks = 0

    companion object {
        // SongRec 의 FFT 를 2048-point 복소 FFT(실수 입력)로 그대로 구현한다.
        private const val N = 2048
        private val bitRev = IntArray(N).also { r ->
            val bits = 11
            for (i in 0 until N) {
                var x = i
                var y = 0
                for (b in 0 until bits) {
                    y = (y shl 1) or (x and 1)
                    x = x shr 1
                }
                r[i] = y
            }
        }
        private val twCos = DoubleArray(N / 2) { k -> cos(2.0 * PI * k / N) }
        private val twSin = DoubleArray(N / 2) { k -> -sin(2.0 * PI * k / N) }
    }

    /** 입력 전체를 처음부터 처리해 하나의 signature 를 돌려준다. */
    fun generate(samples: ShortArray): ShazamSignature {
        reset()
        var processed = 0
        while (processed + 128 <= samples.size) {
            val dur = nextNumberSamples.toDouble() / sampleRateHz
            if (!(dur < maxTimeSeconds || totalPeaks < maxPeaks)) break
            processChunk(samples, processed)
            processed += 128
        }
        val sig = ShazamSignature(sampleRateHz, nextNumberSamples, nextBandPeaks.mapValues { it.value.toList() })
        reset()
        return sig
    }

    private fun reset() {
        hann.size // no-op
        for (i in 0 until 2048) sampleRing[i] = 0.0
        samplePos = 0
        for (i in 0 until 256) {
            java.util.Arrays.fill(fftRing[i], 0.0)
            java.util.Arrays.fill(spreadRing[i], 0.0)
        }
        fftPos = 0
        fftWritten = 0
        spreadPos = 0
        spreadWritten = 0
        nextBandPeaks.clear()
        nextNumberSamples = 0
        totalPeaks = 0
    }

    private fun processChunk(samples: ShortArray, offset: Int) {
        nextNumberSamples += 128
        // 1) 128 샘플을 2048 링 버퍼에 넣는다
        for (i in 0 until 128) {
            sampleRing[samplePos] = samples[offset + i].toDouble()
            samplePos = (samplePos + 1) and 2047
        }
        // 2) 가장 오래된 샘플부터 2048개를 꺼내 Hann 창을 곱한다
        val windowed = DoubleArray(2048)
        var idx = samplePos
        for (i in 0 until 2048) {
            windowed[i] = sampleRing[idx] * hann[i]
            idx = (idx + 1) and 2047
        }
        // 3) 실수 FFT → 전력 스펙트럼(1025빈)
        realFft(windowed, fftRe, fftIm)
        val power = DoubleArray(1025)
        for (i in 0..1024) {
            val p = (fftRe[i] * fftRe[i] + fftIm[i] * fftIm[i]) / 131072.0 // /(1<<17)
            power[i] = if (p > 1e-10) p else 1e-10
        }
        fftRing[fftPos] = power
        fftPos = (fftPos + 1) and 255
        fftWritten += 128 // Python 의 num_written 은 append 횟수(프레임 수)와 같다

        // 4) 피크 확산: 주파수 방향(±1빈 → +0~+2 최댓값) → 시간 방향(-1,-3,-6 프레임에 전파)
        doPeakSpreading()
        // 5) 확산 결과가 46프레임 이상 쌓이면 피크 검출
        if (spreadWritten >= 46) doPeakRecognition()
    }

    private fun realFft(input: DoubleArray, re: DoubleArray, im: DoubleArray) {
        for (i in 0 until N) {
            val j = bitRev[i]
            re[j] = input[i]
            im[j] = 0.0
        }
        var len = 2
        while (len <= N) {
            val half = len shr 1
            val step = N / len
            var start = 0
            while (start < N) {
                for (j in 0 until half) {
                    val k = j * step
                    val wr = twCos[k]
                    val wi = twSin[k]
                    val even = start + j
                    val odd = even + half
                    val tr = re[odd] * wr - im[odd] * wi
                    val ti = re[odd] * wi + im[odd] * wr
                    re[odd] = re[even] - tr
                    im[odd] = im[even] - ti
                    re[even] += tr
                    im[even] += ti
                }
                start += len
            }
            len = len shl 1
        }
    }

    private fun getFftRing(offsetFromPos: Int): DoubleArray =
        fftRing[((fftPos + offsetFromPos) % 256 + 256) % 256]

    private fun getSpreadRing(offsetFromPos: Int): DoubleArray =
        spreadRing[((spreadPos + offsetFromPos) % 256 + 256) % 256]

    private fun doPeakSpreading() {
        val origin = getFftRing(-1)
        val spread = DoubleArray(1025)
        for (p in 0..1024) {
            spread[p] = if (p < 1023) max(origin[p], max(origin[p + 1], origin[p + 2])) else origin[p]
        }
        // 시간 방향 확산: 지난 -1, -3, -6 프레임의 같은 빈을 지금 값과의 최댓값으로 끌어올린다
        for (p in 0..1024) {
            var v = spread[p]
            for (former in intArrayOf(-1, -3, -6)) {
                val arr = getSpreadRing(former)
                if (arr[p] < v) arr[p] = v else v = arr[p]
            }
        }
        spreadRing[spreadPos] = spread
        spreadPos = (spreadPos + 1) and 255
        spreadWritten += 1
    }

    private fun doPeakRecognition() {
        val fftMinus46 = getFftRing(-46)
        val fftMinus49 = getSpreadRing(-49)
        val fftMinus53 = getSpreadRing(-53)
        val fftMinus45 = getSpreadRing(-45)
        val textras = intArrayOf(165, 172, 179, 186, 193, 200, 214, 221, 228, 235, 242, 249)
        val extraArrs = Array(textras.size) { getSpreadRing(textras[it]) }
        val neighborOffsets = intArrayOf(-10, -7, -4, -3, 1, 2, 5, 8)
        val minPower = 1.0 / 64.0

        for (bin in 10..1014) {
            val base = fftMinus46[bin]
            if (base < minPower || base < fftMinus49[bin - 1]) continue
            var maxNeighbor49 = 0.0
            for (off in neighborOffsets) {
                val v = fftMinus49[bin + off]
                if (v > maxNeighbor49) maxNeighbor49 = v
            }
            if (base <= maxNeighbor49) continue

            var maxOther = maxNeighbor49
            var v = fftMinus53[bin - 1]; if (v > maxOther) maxOther = v
            v = fftMinus45[bin - 1]; if (v > maxOther) maxOther = v
            for (arr in extraArrs) {
                v = arr[bin - 1]
                if (v > maxOther) maxOther = v
            }
            if (base <= maxOther) continue

            val peakMagnitude = ln(max(minPower, base)) * 1477.3 + 6144
            val peakMagnitudeBefore = ln(max(minPower, fftMinus46[bin - 1])) * 1477.3 + 6144
            val peakMagnitudeAfter = ln(max(minPower, fftMinus46[bin + 1])) * 1477.3 + 6144
            val variation1 = peakMagnitude * 2 - peakMagnitudeBefore - peakMagnitudeAfter
            if (variation1 <= 0.0) continue
            val variation2 = (peakMagnitudeAfter - peakMagnitudeBefore) * 32 / variation1
            val corrected = bin * 64 + variation2
            val frequencyHz = corrected * (sampleRateHz / 2.0 / 1024.0 / 64.0)
            val band = when {
                frequencyHz < 250.0 -> continue
                frequencyHz < 520.0 -> 0
                frequencyHz < 1450.0 -> 1
                frequencyHz < 3500.0 -> 2
                frequencyHz <= 5500.0 -> 3
                else -> continue
            }
            val fftNumber = (spreadWritten - 46).toInt()
            nextBandPeaks.getOrPut(band) { ArrayList() }.add(
                ShazamPeak(fftNumber, peakMagnitude.toInt(), corrected.toInt())
            )
            totalPeaks += 1
        }
    }
}
