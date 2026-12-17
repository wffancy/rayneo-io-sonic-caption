package com.rayneo.sonicbridge

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class LyricLine(
    val timeMs: Long,
    val text: String,
)

data class ActiveLyricPair(
    val current: String,
    val next: String,
)

/**
 * Fetches time-synced LRC lyrics from LRCLIB (free, no API key) with in-memory caching,
 * parses LRC timestamps, and resolves the active lyric line for any playback position.
 */
object LyricEngine {
    private const val TAG = "LyricEngine"
    private const val TIMEOUT_MS = 6000
    private val TIMESTAMP_REGEX = Regex("""\[(\d{1,2}):(\d{2})(?:[.:](\d{1,3}))?]""")

    private val cache = ConcurrentHashMap<String, List<LyricLine>>()

    fun cacheKey(title: String, artist: String): String =
        "${title.trim().lowercase()}|${artist.trim().lowercase()}"

    fun getCached(title: String, artist: String): List<LyricLine>? =
        cache[cacheKey(title, artist)]

    fun fetchSyncedLyrics(title: String, artist: String, durationMs: Long): List<LyricLine> {
        val cleanTitle = cleanTrackName(title)
        val cleanArtist = cleanArtistName(artist)
        if (cleanTitle.isBlank()) return emptyList()

        val key = cacheKey(title, artist)
        cache[key]?.let { return it }

        val durationSec = if (durationMs > 0) (durationMs / 1000L).toDouble() else null

        // 1. Try exact LRCLIB /api/get first when artist & duration exist
        if (cleanArtist.isNotBlank() && durationSec != null && durationSec > 10) {
            val exactLrc = queryGetEndpoint(cleanTitle, cleanArtist, durationSec.toInt())
            if (!exactLrc.isNullOrBlank()) {
                val parsed = parseLrc(exactLrc)
                if (parsed.isNotEmpty()) {
                    cache[key] = parsed
                    Log.i(TAG, "Loaded ${parsed.size} synced lines via /api/get for $cleanTitle")
                    return parsed
                }
            }
        }

        // 2. Try /api/search with track_name + artist_name
        val searchByFields = querySearchEndpoint(
            trackName = cleanTitle,
            artistName = cleanArtist,
            fallbackQuery = null,
            targetDurationSec = durationSec,
        )
        if (searchByFields.isNotEmpty()) {
            cache[key] = searchByFields
            Log.i(TAG, "Loaded ${searchByFields.size} synced lines via /api/search(fields) for $cleanTitle")
            return searchByFields
        }

        // 3. Fallback: free-text /api/search?q=<title> <artist>
        val query = listOf(cleanTitle, cleanArtist).filter { it.isNotBlank() }.joinToString(" ")
        val searchByQuery = querySearchEndpoint(
            trackName = null,
            artistName = null,
            fallbackQuery = query,
            targetDurationSec = durationSec,
        )
        cache[key] = searchByQuery
        Log.i(TAG, "Loaded ${searchByQuery.size} synced lines via /api/search(q) for $cleanTitle")
        return searchByQuery
    }

    fun parseLrc(rawLrc: String): List<LyricLine> {
        val result = mutableListOf<LyricLine>()
        for (rawLine in rawLrc.lineSequence()) {
            val matches = TIMESTAMP_REGEX.findAll(rawLine).toList()
            if (matches.isEmpty()) continue

            val text = rawLine.replace(TIMESTAMP_REGEX, "").trim()
            if (text.isEmpty()) continue
            // Skip common credit metadata lines
            if (text.startsWith("作词") || text.startsWith("作曲") || text.startsWith("编曲") || text.startsWith("制作人")) {
                continue
            }

            for (m in matches) {
                val min = m.groupValues[1].toLongOrNull() ?: continue
                val sec = m.groupValues[2].toLongOrNull() ?: continue
                val fracRaw = m.groupValues[3]
                val fracMs = when (fracRaw.length) {
                    0 -> 0L
                    1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
                    2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
                    else -> fracRaw.take(3).toLongOrNull() ?: 0L
                }
                val timeMs = min * 60_000L + sec * 1000L + fracMs
                result.add(LyricLine(timeMs = timeMs, text = text))
            }
        }
        result.sortBy { it.timeMs }
        return result
    }

    fun findActivePair(lines: List<LyricLine>, positionMs: Long): ActiveLyricPair {
        if (lines.isEmpty()) return ActiveLyricPair("", "")
        // Slight 250ms lookahead so glasses feel crisp in sync with vocals
        val target = positionMs + 250L
        var lo = 0
        var hi = lines.lastIndex
        var idx = -1

        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].timeMs <= target) {
                idx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }

        if (idx < 0) {
            return ActiveLyricPair("", lines.first().text)
        }
        val current = lines[idx].text
        val next = if (idx + 1 < lines.size) lines[idx + 1].text else ""
        return ActiveLyricPair(current, next)
    }

    private fun queryGetEndpoint(trackName: String, artistName: String, durationSec: Int): String? {
        val url = "https://lrclib.net/api/get?track_name=${enc(trackName)}&artist_name=${enc(artistName)}&duration=$durationSec"
        val body = httpGet(url) ?: return null
        return runCatching {
            val obj = JSONObject(body)
            obj.optString("syncedLyrics").takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun querySearchEndpoint(
        trackName: String?,
        artistName: String?,
        fallbackQuery: String?,
        targetDurationSec: Double?,
    ): List<LyricLine> {
        val url = if (!fallbackQuery.isNullOrBlank()) {
            "https://lrclib.net/api/search?q=${enc(fallbackQuery)}"
        } else {
            val params = mutableListOf<String>()
            if (!trackName.isNullOrBlank()) params.add("track_name=${enc(trackName)}")
            if (!artistName.isNullOrBlank()) params.add("artist_name=${enc(artistName)}")
            "https://lrclib.net/api/search?${params.joinToString("&")}"
        }

        val body = httpGet(url) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(body)
            var bestLrc: String? = null
            var bestScore = Double.MAX_VALUE

            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val synced = item.optString("syncedLyrics")
                if (synced.isBlank()) continue

                val dur = item.optDouble("duration", -1.0)
                val diff = if (targetDurationSec != null && targetDurationSec > 0 && dur > 0) {
                    abs(dur - targetDurationSec)
                } else {
                    0.0
                }
                if (diff < bestScore) {
                    bestScore = diff
                    bestLrc = synced
                }
            }
            if (bestLrc != null) parseLrc(bestLrc) else emptyList()
        }.getOrDefault(emptyList())
    }

    private fun httpGet(urlStr: String): String? {
        return runCatching {
            val conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("User-Agent", "SonicBridge/0.1 (RayNeo iO)")
            conn.setRequestProperty("Accept", "application/json")
            try {
                if (conn.responseCode !in 200..299) return null
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }.onFailure {
            Log.w(TAG, "LRCLIB request failed: ${it.message}")
        }.getOrNull()
    }

    private fun cleanTrackName(raw: String): String {
        return raw
            .replace(Regex("""\s*[\[(（【].*?(live|伴奏|纯音乐|remix|remaster|ver\.|版|feat).*?[\])）】]""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun cleanArtistName(raw: String): String {
        // Keep primary artist if formatted like "周杰伦 / 袁咏琳" or "Jay Chou, ..."
        return raw.split("/", "、", ",", "&").firstOrNull()?.trim() ?: raw.trim()
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
}
