package com.depiy.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceVadTest {
    private fun frame(value: Int, size: Int = 320): ShortArray = ShortArray(size) { value.toShort() }

    @Test
    fun silenceProducesNoEventsAndKeepsFloorLow() {
        val vad = VoiceVad()
        val silent = frame(0)
        repeat(100) { assertEquals(VoiceVad.Event.NONE, vad.process(silent)) }
        assertFalse(vad.inSpeech)
        assertTrue("noise floor should stay low: ${vad.noiseFloor}", vad.noiseFloor < 100f)
        assertEquals(160f, vad.threshold(), 0.01f)
    }

    @Test
    fun speechStartContinueAndSilenceEnd() {
        val vad = VoiceVad(silenceMs = 700, minSpeechMs = 240, maxUtteranceMs = 12000)
        val silent = frame(0)
        val loud = frame(2500)
        repeat(30) { vad.process(silent) }

        var starts = 0
        var continues = 0
        // 2프레임(40ms) 연속 넘으면 SPEECH_START
        assertEquals(VoiceVad.Event.NONE, vad.process(loud))
        assertEquals(VoiceVad.Event.SPEECH_START, vad.process(loud))
        starts++
        repeat(28) { assertEquals(VoiceVad.Event.SPEECH_CONTINUE, vad.process(loud)); continues++ }
        assertEquals(1, starts)
        assertEquals(28, continues)
        assertTrue(vad.inSpeech)
        assertEquals(40 + 28 * 20, vad.speechMs)
        assertTrue(vad.longEnough())

        // 침묵 700ms = 35프레임 뒤 SPEECH_END (그 전에는 계속)
        var endAt = -1
        for (i in 1..40) {
            val ev = vad.process(silent)
            if (ev == VoiceVad.Event.SPEECH_END) { endAt = i; break }
            assertEquals(VoiceVad.Event.SPEECH_CONTINUE, ev)
        }
        assertEquals(35, endAt)
        assertFalse(vad.inSpeech)
        assertTrue("speech length recorded: ${vad.speechMs}", vad.speechMs >= 40 + 28 * 20)
    }

    @Test
    fun singleFrameBlipIsIgnored() {
        val vad = VoiceVad()
        val silent = frame(0)
        val loud = frame(4000)
        repeat(20) { vad.process(silent) }
        assertEquals(VoiceVad.Event.NONE, vad.process(loud))   // 1프레임만 튀는 소리
        repeat(20) { assertEquals(VoiceVad.Event.NONE, vad.process(silent)) }
        assertFalse(vad.inSpeech)
    }

    @Test
    fun maxUtteranceForcesEnd() {
        val vad = VoiceVad(maxUtteranceMs = 1000, silenceMs = 700)
        val loud = frame(2000)
        var events = 0
        var endedAt = 0
        for (i in 1..100) {
            val ev = vad.process(loud)
            if (ev == VoiceVad.Event.SPEECH_END) { endedAt = i; events++; break }
        }
        assertEquals(1, events)
        // 2프레임 뒤 시작해 speechMs가 1000에 닿을 때(약 49~50프레임) 끝난다
        assertTrue("endedAt=$endedAt", endedAt in 48..52)
    }

    @Test
    fun adaptsToBackgroundNoiseAndHearsQuieterVoice() {
        val vad = VoiceVad()
        val noise = frame(100)
        repeat(200) { vad.process(noise) }         // 배경 소음 RMS 100 → 문턱 ≈ 320
        val thr = vad.threshold()
        assertTrue("threshold=${thr}", thr in 250f..400f)
        val voice = frame(650)                      // 조용한 목소리도 문턱 위
        assertEquals(VoiceVad.Event.NONE, vad.process(voice))
        assertEquals(VoiceVad.Event.SPEECH_START, vad.process(voice))
        assertTrue(vad.inSpeech)
    }

    @Test
    fun loudContinuousNoiseDoesNotRaiseThresholdWhileSpeaking() {
        val vad = VoiceVad()
        val loud = frame(3000)
        vad.process(loud)
        assertEquals(VoiceVad.Event.SPEECH_START, vad.process(loud))
        repeat(50) { vad.process(loud) }
        assertTrue("noise floor should stay low while speaking: ${vad.noiseFloor}", vad.noiseFloor < 120f)
        assertTrue(vad.inSpeech)
    }

    @Test
    fun resetClearsUtteranceState() {
        val vad = VoiceVad()
        val loud = frame(2000)
        vad.process(loud); vad.process(loud)
        assertTrue(vad.inSpeech)
        vad.reset()
        assertFalse(vad.inSpeech)
        assertEquals(0, vad.speechMs)
        assertTrue("noise floor kept after reset", vad.noiseFloor < 200f)
    }
}
