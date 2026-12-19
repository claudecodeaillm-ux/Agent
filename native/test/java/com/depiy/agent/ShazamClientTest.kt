package com.depiy.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShazamClientTest {

    private class FakeTransport(var response: ShazamTransport.Response? = null, var error: Throwable? = null) : ShazamTransport {
        var lastUrl: String? = null
        var lastHeaders: Map<String, String>? = null
        var lastBody: String? = null
        var calls = 0
        override fun post(url: String, headers: Map<String, String>, body: String): ShazamTransport.Response {
            calls++
            lastUrl = url; lastHeaders = headers; lastBody = body
            error?.let { throw it }
            return response ?: ShazamTransport.Response(200, "{}")
        }
    }

    private val sampleResponse = """
        {
         "matches":[{"id":"275638706","offset":51.64,"timeskew":-0.0003,"frequencyskew":-0.00004}],
         "timestamp":1797691743447,
         "track":{
           "layout":"5","type":"MUSIC","key":"53085878",
           "title":"Super Shy","subtitle":"NewJeans",
           "images":{"background":"https://example.com/bg.jpg","coverart":"https://example.com/cover.jpg","coverarthq":"https://example.com/cover_hq.jpg"},
           "url":"https://www.shazam.com/track/53085878/super-shy",
           "share":{"href":"https://www.shazam.com/track/53085878/super-shy"},
           "genres":{"primary":"K-Pop"},
           "sections":[
             {"type":"SONG","metadata":[
               {"title":"앨범","text":"NewJeans 2nd EP 'Get Up'"},
               {"title":"라벨","text":"ADOR"},
               {"title":"발표됨","text":"2023"}
             ]},
             {"type":"RELATED","metadata":[]}
           ]
         }
        }
    """.trimIndent()

    private fun signature(peaks: Int = 5): ShazamSignature {
        val p = List(peaks) { ShazamPeak(it, 1000 + it, 300 + it) }
        return ShazamSignature(16000, 192000, mapOf(1 to p))
    }

    @Test
    fun parsesRealShapedResponse() {
        val client = ShazamClient(transport = FakeTransport(ShazamTransport.Response(200, sampleResponse)))
        val res = client.recognize(signature())
        assertTrue(res.found)
        val m = res.match
        assertNotNull(m)
        m!!
        assertEquals("Super Shy", m.title)
        assertEquals("NewJeans", m.artist)
        assertEquals("NewJeans 2nd EP 'Get Up'", m.album)
        assertEquals("2023", m.releaseDate)
        assertEquals("K-Pop", m.genre)
        assertEquals("https://example.com/cover.jpg", m.coverArt)
        assertEquals("https://www.shazam.com/track/53085878/super-shy", m.shazamUrl)
        assertEquals("53085878", m.trackKey)
        assertEquals(51.64, m.offsetSeconds, 0.001)
        assertTrue(res.message.contains("Super Shy"))
        assertEquals(200, res.statusCode)
    }

    @Test
    fun buildsSongRecCompatibleRequest() {
        val fake = FakeTransport(ShazamTransport.Response(200, sampleResponse))
        val client = ShazamClient(
            transport = fake, clock = { 1700000000000L },
            uuid1 = "AAAA-UUID-1", uuid2 = "bbbb-uuid-2"
        )
        val sig = signature()
        val res = client.recognize(sig)
        assertTrue(res.found)
        assertEquals(1, fake.calls)

        val url = fake.lastUrl!!
        assertTrue(url.startsWith("https://amp.shazam.com/discovery/v5/ko/KR/android/-/tag/AAAA-UUID-1/bbbb-uuid-2?"))
        for (q in listOf("sync=true", "webv3=true", "sampling=true", "shazamapiversion=v3", "sharehub=true", "video=v3")) {
            assertTrue("query $q missing in $url", url.contains(q))
        }
        val h = fake.lastHeaders!!
        assertEquals("application/json", h["Content-Type"])
        assertTrue(h["User-Agent"]!!.contains("Android"))
        assertEquals("ko_KR", h["Content-Language"])

        val body = fake.lastBody!!
        val parsed = SimpleJson.obj(SimpleJson.parse(body))!!
        val sigObj = SimpleJson.obj(parsed["signature"])!!
        assertEquals(12000L, sigObj["samplems"])
        assertEquals(1700000000000L, sigObj["timestamp"])
        assertEquals(1700000000000L, parsed["timestamp"])
        assertEquals("Asia/Seoul", parsed["timezone"])
        val uri = SimpleJson.str(sigObj["uri"])
        assertTrue(uri.startsWith("data:audio/vnd.shazam.sig;base64,"))
        val decoded = ShazamSignature.decodeFromBinary(MonoBase64.decode(uri.removePrefix(ShazamSignature.DATA_URI_PREFIX)))
        assertEquals(sig.numberSamples, decoded.numberSamples)
        assertEquals(sig.bandPeaks, decoded.bandPeaks)
        val geo = SimpleJson.obj(parsed["geolocation"])!!
        assertTrue(SimpleJson.num(geo["latitude"]) in -90.0..90.0)
        assertTrue(SimpleJson.num(geo["longitude"]) in -180.0..180.0)
    }

    @Test
    fun noMatchGivesClearKoreanMessage() {
        val fake = FakeTransport(ShazamTransport.Response(200, """{"matches":[],"timestamp":1}"""))
        val res = ShazamClient(transport = fake).recognize(signature())
        assertFalse(res.found)
        assertEquals(ShazamClient.NO_MATCH_MESSAGE, res.message)
        assertFalse(res.message.contains("null"))
    }

    @Test
    fun httpErrorAndNetworkFailureAreHandled() {
        val err = ShazamClient(transport = FakeTransport(ShazamTransport.Response(503, "oops"))).recognize(signature())
        assertFalse(err.found)
        assertEquals(503, err.statusCode)
        assertTrue(err.message.contains("503"))

        val net = ShazamClient(transport = FakeTransport(error = java.io.IOException("no route"))).recognize(signature())
        assertFalse(net.found)
        assertTrue(net.message.startsWith(ShazamClient.NETWORK_FAIL_MESSAGE))

        val badJson = ShazamClient(transport = FakeTransport(ShazamTransport.Response(200, "not json"))).recognize(signature())
        assertFalse(badJson.found)
        assertTrue(badJson.message.isNotEmpty())
    }

    @Test
    fun emptyPeaksSkipsNetwork() {
        val fake = FakeTransport(ShazamTransport.Response(200, sampleResponse))
        val sig = ShazamSignature(16000, 16000, emptyMap())
        val res = ShazamClient(transport = fake).recognize(sig)
        assertFalse(res.found)
        assertEquals(0, fake.calls)
        assertTrue(res.message.contains("소리를"))
    }

    @Test
    fun resultJsonIsValidAndParsable() {
        val client = ShazamClient(transport = FakeTransport(ShazamTransport.Response(200, sampleResponse)))
        val json = client.recognize(signature()).toJsonString()
        val m = SimpleJson.obj(SimpleJson.parse(json))!!
        assertEquals(true, m["found"])
        assertEquals("Super Shy", m["title"])
        assertEquals("NewJeans", m["artist"])
        assertEquals("NewJeans 2nd EP 'Get Up'", m["album"])
        assertEquals("https://example.com/cover.jpg", m["coverArt"])
    }

    @Test
    fun simpleJsonHandlesEscapesUnicodeAndNumbers() {
        val v = SimpleJson.obj(SimpleJson.parse("""{"s":"a\"b\\c\n\uD55C글","n":-12.5e1,"i":42,"b":true,"z":null,"arr":[1,2,3]}"""))!!
        assertEquals("a\"b\\c\n한글", v["s"])
        assertEquals(-125.0, (v["n"] as Number).toDouble(), 0.001)
        assertEquals(42L, v["i"])
        assertEquals(true, v["b"])
        assertEquals(null, v["z"])
        assertEquals(listOf(1L, 2L, 3L), v["arr"])
    }
}
