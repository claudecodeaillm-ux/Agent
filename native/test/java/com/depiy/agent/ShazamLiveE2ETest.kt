package com.depiy.agent

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 실제 Shazam discovery 엔드포인트로 곡을 맞히는 살아있는 E2E 테스트.
 * 외부 네트워크·노래 클립에 의존하므로 기본(CI)에는 건너뛰고,
 * 환경변수 SHAZAM_LIVE_TEST_PCM 에 16kHz mono 16-bit PCM(약 12초) 파일 경로를
 * 주었을 때만 돈다.
 *
 *   SHAZAM_LIVE_TEST_PCM=/path/song_12s.pcm ./gradlew :app:testDebugUnitTest --tests '*ShazamLiveE2ETest*'
 */
class ShazamLiveE2ETest {
    @Test
    fun recognizesRealSongThroughLiveShazam() {
        val path = System.getenv("SHAZAM_LIVE_TEST_PCM")
        assumeTrue("SHAZAM_LIVE_TEST_PCM not set — skipping live Shazam test", !path.isNullOrBlank())
        val f = File(path!!)
        assumeTrue("PCM file exists", f.isFile)
        val bytes = f.readBytes()
        val n = bytes.size / 2
        val pcm = ShortArray(n) { i ->
            ((bytes[i * 2].toInt() and 0xFF) or (bytes[i * 2 + 1].toInt() shl 8)).toShort()
        }
        val sig = ShazamSignatureGenerator().generate(pcm)
        println("[shazam-live] samples=${sig.numberSamples} peaks=${sig.peakCount} bands=${sig.bandPeaks.mapValues { it.value.size }}")
        val res = ShazamClient().recognize(sig)
        println("[shazam-live] found=${res.found} title=${res.match?.title} artist=${res.match?.artist} album=${res.match?.album} release=${res.match?.releaseDate} genre=${res.match?.genre} status=${res.statusCode} msg=${res.message}")
        assertTrue("expected match from live Shazam: ${res.message}", res.found)
        assertTrue("title present", !res.match?.title.isNullOrBlank())
    }
}
