package com.depiy.agent

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** 음악 인식 결과 (Shazam 응답에서 뽑은 곡 정보) */
data class MusicMatch(
    val title: String,
    val artist: String,
    val album: String = "",
    val releaseDate: String = "",
    val genre: String = "",
    val coverArt: String = "",
    val shazamUrl: String = "",
    val trackKey: String = "",
    val offsetSeconds: Double = 0.0
) {
    /** 사람이 읽기 좋은 한 줄 요약 */
    fun summary(): String {
        val sb = StringBuilder()
        sb.append("\"").append(title).append("\"")
        if (artist.isNotBlank()) sb.append(" — ").append(artist)
        val extra = ArrayList<String>()
        if (album.isNotBlank()) extra.add("앨범: $album")
        if (releaseDate.isNotBlank()) extra.add("발매: $releaseDate")
        if (genre.isNotBlank()) extra.add("장르: $genre")
        if (extra.isNotEmpty()) sb.append(" (").append(extra.joinToString(", ")).append(")")
        return sb.toString()
    }
}

data class MusicRecognizeResult(
    val found: Boolean,
    val match: MusicMatch? = null,
    val message: String = "",
    val statusCode: Int = 0
) {
    fun toJsonString(): String {
        val m = match
        return StringBuilder().apply {
            append("{")
            append("\"found\":").append(found).append(",")
            append("\"title\":").append(SimpleJson.escape(m?.title ?: "")).append(",")
            append("\"artist\":").append(SimpleJson.escape(m?.artist ?: "")).append(",")
            append("\"album\":").append(SimpleJson.escape(m?.album ?: "")).append(",")
            append("\"releaseDate\":").append(SimpleJson.escape(m?.releaseDate ?: "")).append(",")
            append("\"genre\":").append(SimpleJson.escape(m?.genre ?: "")).append(",")
            append("\"coverArt\":").append(SimpleJson.escape(m?.coverArt ?: "")).append(",")
            append("\"shazamUrl\":").append(SimpleJson.escape(m?.shazamUrl ?: "")).append(",")
            append("\"message\":").append(SimpleJson.escape(message))
            append("}")
        }.toString()
    }
}

/** HTTP 전송 계층 — 단위 테스트에서 가짜 전송으로 바꿔 끼운다. */
interface ShazamTransport {
    data class Response(val code: Int, val body: String)
    fun post(url: String, headers: Map<String, String>, body: String): Response
}

/** 안드로이드·JVM 모두에서 도는 HttpURLConnection 기반 기본 전송 */
object HttpUrlConnectionTransport : ShazamTransport {
    override fun post(url: String, headers: Map<String, String>, body: String): ShazamTransport.Response {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 12000
            readTimeout = 15000
            doOutput = true
            useCaches = false
            for ((k, v) in headers) setRequestProperty(k, v)
        }
        try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = if (stream == null) "" else BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            return ShazamTransport.Response(code, text)
        } finally {
            try { conn.disconnect() } catch (_: Throwable) {}
        }
    }
}

/**
 * Shazam discovery 비공식 엔드포인트 클라이언트 (SongRec / ShazamIO 와 같은 요청 형식).
 * Apple Developer 유료 토큰 없이 오픈소스 지문(signature)만으로 곡을 찾는다.
 */
class ShazamClient(
    private val transport: ShazamTransport = HttpUrlConnectionTransport,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val uuid1: String = UUID.randomUUID().toString().uppercase(),
    private val uuid2: String = UUID.randomUUID().toString(),
    private val timezone: String = "Asia/Seoul",
    private val language: String = "ko_KR"
) {
    data class RequestSpec(val url: String, val headers: Map<String, String>, val body: String)

    companion object {
        const val DEFAULT_ENDPOINT = "https://amp.shazam.com/discovery/v5/ko/KR/android/-/tag"
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        const val NO_MATCH_MESSAGE = "노래를 찾지 못했어요. 음악을 10초 정도 크게 들려주고 다시 시도해 주세요."
        const val NETWORK_FAIL_MESSAGE = "Shazam 서버에 연결하지 못했어요. 인터넷 연결을 확인해 주세요."
    }

    fun buildRequest(signature: ShazamSignature): RequestSpec {
        val now = clock()
        val url = "$DEFAULT_ENDPOINT/$uuid1/$uuid2" +
            "?sync=true&webv3=true&sampling=true&connected=&shazamapiversion=v3&sharehub=true&video=v3"
        val sampleMs = signature.numberSamples * 1000 / signature.sampleRateHz
        val uri = signature.encodeToUri()
        val body = StringBuilder().apply {
            append("{")
            append("\"geolocation\":{\"altitude\":200.0,\"latitude\":36.3324,\"longitude\":127.4024},")
            append("\"signature\":{")
            append("\"samplems\":").append(sampleMs).append(",")
            append("\"timestamp\":").append(now).append(",")
            append("\"uri\":").append(SimpleJson.escape(uri))
            append("},")
            append("\"timestamp\":").append(now).append(",")
            append("\"timezone\":").append(SimpleJson.escape(timezone))
            append("}")
        }.toString()
        val headers = linkedMapOf(
            "Content-Type" to "application/json",
            "User-Agent" to USER_AGENT,
            "Content-Language" to language,
            "Accept" to "application/json"
        )
        return RequestSpec(url, headers, body)
    }

    fun recognize(signature: ShazamSignature): MusicRecognizeResult {
        if (signature.peakCount == 0) {
            return MusicRecognizeResult(found = false, message = "소리를 듣지 못했어요. 음악을 더 크게 들려주고 다시 시도해 주세요.")
        }
        val req = buildRequest(signature)
        val resp = try {
            transport.post(req.url, req.headers, req.body)
        } catch (t: Throwable) {
            return MusicRecognizeResult(found = false, message = "$NETWORK_FAIL_MESSAGE (${t.javaClass.simpleName})")
        }
        return parseResponse(resp.code, resp.body)
    }

    @Suppress("UNCHECKED_CAST")
    fun parseResponse(code: Int, body: String): MusicRecognizeResult {
        if (code !in 200..299) {
            return MusicRecognizeResult(found = false, message = "Shazam 응답 오류 (HTTP $code). 잠시 뒤 다시 시도해 주세요.", statusCode = code)
        }
        val root = try { SimpleJson.obj(SimpleJson.parse(body)) } catch (_: Throwable) { null }
            ?: return MusicRecognizeResult(found = false, message = "Shazam 응답을 읽지 못했어요.", statusCode = code)
        val matches = SimpleJson.arr(root["matches"]) ?: emptyList()
        if (matches.isEmpty()) return MusicRecognizeResult(found = false, message = NO_MATCH_MESSAGE, statusCode = code)
        val track = SimpleJson.obj(root["track"])
            ?: return MusicRecognizeResult(found = false, message = NO_MATCH_MESSAGE, statusCode = code)
        val title = SimpleJson.str(track["title"]).trim()
        if (title.isEmpty()) return MusicRecognizeResult(found = false, message = NO_MATCH_MESSAGE, statusCode = code)
        val artist = SimpleJson.str(track["subtitle"]).trim()
        val images = SimpleJson.obj(track["images"])
        val cover = SimpleJson.str(images?.get("coverart")).ifBlank { SimpleJson.str(images?.get("coverarthq")) }
        val share = SimpleJson.obj(track["share"])
        val shazamUrl = SimpleJson.str(track["url"]).ifBlank { SimpleJson.str(share?.get("href")) }

        var album = ""
        var released = ""
        var genreFromSection = ""
        for (secAny in SimpleJson.arr(track["sections"]) ?: emptyList()) {
            val sec = SimpleJson.obj(secAny) ?: continue
            if (SimpleJson.str(sec["type"]) != "SONG") continue
            for (metaAny in SimpleJson.arr(sec["metadata"]) ?: emptyList()) {
                val meta = SimpleJson.obj(metaAny) ?: continue
                val mt = SimpleJson.str(meta["title"]).lowercase()
                val mv = SimpleJson.str(meta["text"]).ifBlank { SimpleJson.str(meta["value"]) }
                if (mt.contains("앨범") || mt.contains("album")) album = mv
                else if (mt.contains("발표") || mt.contains("발매") || mt.contains("released")) released = mv
                else if (mt.contains("장르") || mt.contains("genre")) genreFromSection = mv
            }
        }
        var genre = genreFromSection
        val genres = SimpleJson.obj(track["genres"])
        if (genre.isEmpty() && genres != null) {
            genre = SimpleJson.str(genres["primary"])
            if (genre.isEmpty()) {
                val list = SimpleJson.arr(genres["primary"]) ?: emptyList()
                genre = SimpleJson.str(list.firstOrNull())
            }
        }
        val firstMatch = SimpleJson.obj(matches.firstOrNull())
        val offset = SimpleJson.num(firstMatch?.get("offset"))
        val match = MusicMatch(
            title = title, artist = artist, album = album, releaseDate = released,
            genre = genre, coverArt = cover, shazamUrl = shazamUrl,
            trackKey = SimpleJson.str(track["key"]), offsetSeconds = offset
        )
        return MusicRecognizeResult(found = true, match = match, message = "찾았어요! ${match.summary()}", statusCode = code)
    }
}
