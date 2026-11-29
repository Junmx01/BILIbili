package io.github.sodarx.biliplay.core

import java.util.UUID

object DownloadNames {
    /** File extension for an untouched (not transcoded) copy of a Bilibili audio stream. */
    fun originalExtension(mime: String): String =
        when (mime.substringBefore(';').trim().lowercase()) {
            "audio/flac",
            "audio/x-flac" -> "flac"
            "audio/mpeg" -> "mp3"
            else -> "m4a"
        }

    /** MIME type to use for a saved download, judged from its file name or URI. */
    fun mimeOf(nameOrUri: String): String {
        val name = nameOrUri.substringBefore('?').lowercase()
        return when {
            name.endsWith(".m4a") || name.endsWith(".mp4") -> "audio/mp4"
            name.endsWith(".flac") -> "audio/flac"
            else -> "audio/mpeg"
        }
    }

    private val illegal = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")

    private fun clean(value: String, max: Int): String =
        value.replace(illegal, " ").replace(Regex("\\s+"), " ").trim().trimEnd('.').take(max).trim()

    /**
     * Readable name for a file saved to a public folder, e.g. `歌名 - UP主 [BV1xx411c7mD_p1].mp3`.
     * The bracketed key lets "导入本地歌曲" find the song again after a reinstall.
     */
    fun publicFile(track: Track, extension: String): String {
        val title = clean(track.title, 80).ifEmpty { "未命名" }
        val artist = clean(track.uploader, 40)
        val video =
            track.bvid.takeIf { Regex("BV[0-9A-Za-z]{10}").matches(it) }
                ?: "av${track.aid.coerceAtLeast(0)}"
        val head = if (artist.isEmpty()) title else "$title - $artist"
        return "$head [${video}_p${track.page.coerceAtLeast(1)}].$extension"
    }

    /** Finds the `BV…_pN` key in a saved file name (old and new naming), or null. */
    fun keyOf(fileName: String): Pair<String, Int>? {
        val m = Regex("(BV[0-9A-Za-z]{10})_p(\\d{1,4})").find(fileName) ?: return null
        return m.groupValues[1] to m.groupValues[2].toInt().coerceAtLeast(1)
    }

    fun isAudio(fileName: String): Boolean =
        fileName.substringAfterLast('.', "").lowercase() in setOf("mp3", "m4a", "mp4", "flac")

    fun privateFile(track: Track, job: UUID, extension: String = "mp3"): String {
        val video =
            track.bvid.takeIf { Regex("BV[0-9A-Za-z]{10}").matches(it) }
                ?: "av${track.aid.coerceAtLeast(0)}"
        return "${video}_p${track.page.coerceAtLeast(1)}_$job.$extension"
    }
}

/** "全部 / 短歌 / 长歌" filter. Short means up to [SHORT_MAX] seconds; unknown length counts as short. */
object LengthFilter {
    const val SHORT_MAX = 6 * 60L
    val labels = listOf("全部时长", "短歌", "长歌")

    fun keep(track: Track, mode: Int): Boolean =
        when (mode) {
            1 -> track.duration <= SHORT_MAX
            2 -> track.duration > SHORT_MAX
            else -> true
        }
}
