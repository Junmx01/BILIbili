package io.github.sodarx.biliplay.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import io.github.sodarx.biliplay.core.CellularLimits
import io.github.sodarx.biliplay.core.DownloadPolicy
import io.github.sodarx.biliplay.core.NetKind
import io.github.sodarx.biliplay.core.QueuedItem
import io.github.sodarx.biliplay.core.SchedulerState
import io.github.sodarx.biliplay.data.DownloadEntry
import io.github.sodarx.biliplay.data.LocalLibrary
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

/** How one queued song should be fetched; stored next to its download row. */
internal data class DownloadRequest(
    val quality: String = "标准",
    val bitrate: Int = 192000,
    val enqueuedAt: Long = 0,
    val attempts: Int = 0,
    /** Full size of the source once known, so a resumed transfer can be checked. */
    val total: Long = -1,
)

internal data class QueuedJob(val entry: DownloadEntry, val request: DownloadRequest) {
    val item: QueuedItem
        get() =
            QueuedItem(
                entry.id,
                entry.track.duration,
                if (request.quality.startsWith("Hi-Res")) DownloadPolicy.HI_RES_BYTES_PER_SECOND
                else DownloadPolicy.STANDARD_BYTES_PER_SECOND,
            )
}

/** One line of the download record shown in the app. */
data class DownloadLogLine(
    val time: Long,
    val title: String,
    val network: String,
    val result: String,
    val detail: String,
    val bytes: Long,
    val tookMs: Long,
)

/** A snapshot for the download task page. */
data class DownloadOverview(
    val state: SchedulerState,
    val pending: Int,
    val limits: CellularLimits,
    val log: List<DownloadLogLine>,
)

internal data class NetworkState(val kind: NetKind, val roaming: Boolean) {
    companion object {
        fun current(context: Context): NetworkState {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val caps = manager?.getNetworkCapabilities(manager.activeNetwork)
            val wifi =
                caps != null &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            val cellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
            val kind =
                when {
                    wifi -> NetKind.Wifi
                    cellular -> NetKind.Cellular
                    // A VPN on top of mobile data is still mobile data.
                    manager?.isActiveNetworkMetered == true -> NetKind.Cellular
                    else -> NetKind.Wifi
                }
            val roaming =
                caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
            return NetworkState(kind, roaming)
        }
    }
}

internal object DownloadQueue {
    private const val STATE = "download_scheduler"
    private const val LOG = "download_log"
    private const val DAILY = "download_cell_daily_mb"
    private const val MONTHLY = "download_cell_monthly_mb"
    private const val LOG_LIMIT = 300

    private fun key(id: String) = "dlreq:$id"

    fun request(library: LocalLibrary, id: String): DownloadRequest {
        val text = library.get(key(id))
        if (text.isBlank()) return DownloadRequest()
        return runCatching {
                val o = JSONObject(text)
                DownloadRequest(
                    o.optString("quality", "标准"),
                    o.optInt("bitrate", 192000),
                    o.optLong("enqueuedAt"),
                    o.optInt("attempts"),
                    o.optLong("total", -1),
                )
            }
            .getOrDefault(DownloadRequest())
    }

    fun saveRequest(library: LocalLibrary, id: String, r: DownloadRequest) =
        library.put(
            key(id),
            JSONObject()
                .put("quality", r.quality)
                .put("bitrate", r.bitrate)
                .put("enqueuedAt", r.enqueuedAt)
                .put("attempts", r.attempts)
                .put("total", r.total)
                .toString(),
        )

    fun forgetRequest(library: LocalLibrary, id: String) = library.put(key(id), "")

    /** Queued songs, oldest request first. */
    fun pending(library: LocalLibrary): List<QueuedJob> =
        library
            .downloads()
            .filter { it.status == "queued" }
            .map { QueuedJob(it, request(library, it.id)) }
            .sortedBy { it.request.enqueuedAt }

    fun state(library: LocalLibrary): SchedulerState = DownloadPolicy.decode(library.get(STATE))

    fun saveState(library: LocalLibrary, s: SchedulerState) = library.put(STATE, DownloadPolicy.encode(s))

    fun limits(library: LocalLibrary): CellularLimits {
        val mb = 1024L * 1024
        val daily = library.get(DAILY).toLongOrNull()?.takeIf { it >= 0 }
        val monthly = library.get(MONTHLY).toLongOrNull()?.takeIf { it >= 0 }
        return CellularLimits(
            daily?.times(mb) ?: DownloadPolicy.DEFAULT_DAILY_CELL_BYTES,
            monthly?.times(mb) ?: DownloadPolicy.DEFAULT_MONTHLY_CELL_BYTES,
        )
    }

    fun saveLimits(library: LocalLibrary, dailyMb: Long, monthlyMb: Long) {
        library.put(DAILY, dailyMb.coerceAtLeast(0).toString())
        library.put(MONTHLY, monthlyMb.coerceAtLeast(0).toString())
    }

    /** Local calendar day and month, so the 4G budget resets at local midnight. */
    fun today(now: Long): Pair<String, String> {
        val date = java.time.Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate()
        return date.toString() to date.toString().take(7)
    }

    fun log(library: LocalLibrary): List<DownloadLogLine> =
        runCatching {
                val a = JSONArray(library.get(LOG, "[]"))
                (0 until a.length()).map {
                    val o = a.getJSONObject(it)
                    DownloadLogLine(
                        o.optLong("t"),
                        o.optString("title"),
                        o.optString("net"),
                        o.optString("result"),
                        o.optString("detail"),
                        o.optLong("bytes"),
                        o.optLong("ms"),
                    )
                }
            }
            .getOrDefault(emptyList())

    fun addLog(library: LocalLibrary, line: DownloadLogLine) {
        val lines = (listOf(line) + log(library)).take(LOG_LIMIT)
        library.put(
            LOG,
            JSONArray(
                    lines.map {
                        JSONObject()
                            .put("t", it.time)
                            .put("title", it.title)
                            .put("net", it.network)
                            .put("result", it.result)
                            .put("detail", it.detail)
                            .put("bytes", it.bytes)
                            .put("ms", it.tookMs)
                    }
                )
                .toString(),
        )
    }

    fun overview(library: LocalLibrary, now: Long): DownloadOverview {
        val (day, month) = today(now)
        return DownloadOverview(
            state(library).rolled(day, month),
            library.downloads().count { it.status in listOf("queued", "downloading", "encoding") },
            limits(library),
            log(library),
        )
    }
}
