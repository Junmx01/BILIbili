package io.github.sodarx.biliplay.core

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** One song inside a long medley/compilation video. [start] is in seconds. */
data class Chapter(val start: Double, val title: String)

object ChapterParser {
    /** Uploader-defined "视频看点" from x/player/wbi/v2. */
    fun fromViewPoints(d: JSONObject): List<Chapter> =
        items(d.optJSONArray("view_points"))
            .mapNotNull {
                val from = it.optDouble("from", -1.0)
                val title = it.optString("content").trim()
                if (from < 0 || title.isEmpty()) null else Chapter(from, title)
            }
            .distinctBy { it.start }
            .sortedBy { it.start }

    private val line =
        Regex("""^\s*[\[(（【]?\s*(?:(\d{1,2}):)?(\d{1,2}):(\d{2})\s*[\])）】]?\s*[-–—.、:：|]*\s*(.*)$""")

    /** Timestamps written in the video description, e.g. `03:25 晴天`. */
    fun fromDescription(description: String, duration: Long): List<Chapter> {
        val found =
            description
                .lines()
                .mapNotNull { text ->
                    val m = line.find(text) ?: return@mapNotNull null
                    val h = m.groupValues[1].toIntOrNull() ?: 0
                    val min = m.groupValues[2].toInt()
                    val sec = m.groupValues[3].toInt()
                    val title = m.groupValues[4].trim()
                    if (sec > 59 || title.isEmpty()) null
                    else Chapter(h * 3600.0 + min * 60 + sec, title)
                }
                .filter { duration <= 0 || it.start < duration }
                .distinctBy { it.start }
                .sortedBy { it.start }
        // Only treat it as a track list when it really looks like one.
        return if (found.size >= 3 && found.first().start <= 60) found else emptyList()
    }

    /** Index of the chapter playing at [seconds], or -1 before the first one. */
    fun indexAt(chapters: List<Chapter>, seconds: Double): Int =
        chapters.indexOfLast { it.start <= seconds + 0.5 }
}

/** Chapters for long videos: uploader view points first, then description timestamps. */
suspend fun BilibiliApi.chapters(track: Track): List<Chapter> {
    if (track.duration in 1..600) return emptyList()
    val points =
        try {
            if (track.cid > 0)
                ChapterParser.fromViewPoints(
                    get("x/player/wbi/v2", mapOf("aid" to "${track.aid}", "cid" to "${track.cid}"), true)
                )
            else emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    if (points.size >= 2) return points
    if (track.page > 1) return emptyList()
    val description =
        try {
            get("x/web-interface/view", mapOf("bvid" to track.bvid)).optString("desc")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ""
        }
    return ChapterParser.fromDescription(description, track.duration)
}
