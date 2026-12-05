package io.github.sodarx.biliplay.core

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.*

class AudioDownloader(
    private val client: OkHttpClient =
        OkHttpClient.Builder()
            .followRedirects(false)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build(),
    private val allowed: (String) -> Boolean = MediaUrls::allowed,
) {
    /**
     * Downloads the first working URL into [target]. With [resume], bytes already in [target] are
     * kept and only the rest is requested (HTTP Range); [expectedTotal] (> 0) guards against
     * resuming onto a different file. Progress reports (bytes in target, full size or -1).
     */
    suspend fun download(
        urls: List<String>,
        target: File,
        resume: Boolean = false,
        expectedTotal: Long = -1,
        progress: (Long, Long) -> Unit,
    ) {
        require(urls.isNotEmpty())
        var last: Exception? = null
        var refused: MediaHttpException? = null
        for (candidate in urls) {
            require(allowed(candidate))
            try {
                var current = candidate
                var complete = false
                var fresh = !resume
                repeat(6) {
                    if (!complete) {
                        val from = if (fresh) 0L else target.length()
                        val redirect =
                            try {
                                receive(current, target, from, expectedTotal, progress)
                            } catch (e: ResumeMismatch) {
                                // Partial bytes belong to something else: start this file over once.
                                if (fresh) throw e
                                fresh = true
                                target.writeBytes(ByteArray(0))
                                current
                            }
                        if (redirect == null) complete = true
                        else {
                            require(allowed(redirect)) { "音源跳转来源无效" }
                            current = redirect
                        }
                    }
                }
                check(complete) { "音源跳转次数过多" }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is MediaHttpException && (refused == null || e.code in RISK_CODES)) refused = e
                last = e
            }
        }
        // A rate-limit answer from any mirror matters more to the caller than the last error.
        throw IOException("音源下载失败", refused?.takeIf { it.code in RISK_CODES } ?: last)
    }

    private suspend fun receive(
        url: String,
        target: File,
        from: Long,
        expectedTotal: Long,
        progress: (Long, Long) -> Unit,
    ): String? {
        val finished = CompletableDeferred<Unit>()
        try {
            return suspendCancellableCoroutine { continuation ->
                val call =
                    client.newCall(
                        Request.Builder()
                            .url(url)
                            .header("User-Agent", BilibiliApi.USER_AGENT)
                            .header("Referer", "https://www.bilibili.com/")
                            // Always ranged: some CDN mirrors answer a plain GET with HTTP 567.
                            .header("Range", "bytes=$from-")
                            .build()
                    )
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(
                    object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            try {
                                if (continuation.isActive)
                                    continuation.resumeWithException(IOException("音源连接失败"))
                            } finally {
                                finished.complete(Unit)
                            }
                        }

                        override fun onResponse(call: Call, response: Response) {
                            try {
                                response.use {
                                    if (!continuation.isActive) return
                                    try {
                                        if (response.code in 300..399) {
                                            val redirect =
                                                response.header("Location")?.let {
                                                    response.request.url.resolve(it)?.toString()
                                                } ?: throw IOException("音源跳转无效")
                                            require(allowed(redirect)) { "音源跳转来源无效" }
                                            continuation.resume(redirect)
                                            return
                                        }
                                        if (response.code == 416 && from > 0)
                                            throw ResumeMismatch()
                                        if (!response.isSuccessful)
                                            throw MediaHttpException(response.code)
                                        val body = response.body ?: throw IOException("音源为空")
                                        val append = from > 0 && response.code == 206
                                        if (append) {
                                            val range =
                                                ContentRange.parse(response.header("Content-Range"))
                                            if (
                                                range == null ||
                                                    range.first != from ||
                                                    (expectedTotal > 0 &&
                                                        range.second > 0 &&
                                                        range.second != expectedTotal)
                                            )
                                                throw ResumeMismatch()
                                        }
                                        val total =
                                            if (append)
                                                ContentRange.parse(response.header("Content-Range"))
                                                    ?.second
                                                    ?.takeIf { it > 0 }
                                                    ?: body.contentLength().let {
                                                        if (it >= 0) it + from else -1
                                                    }
                                            else body.contentLength()
                                        // A 200 to a Range request means the server sent the whole file.
                                        var count = if (append) from else 0L
                                        body.byteStream().use { input ->
                                            java.io.FileOutputStream(target, append).use { output ->
                                                val buffer = ByteArray(65536)
                                                while (continuation.isActive) {
                                                    val read = input.read(buffer)
                                                    if (read < 0) break
                                                    output.write(buffer, 0, read)
                                                    count += read
                                                    if (continuation.isActive)
                                                        progress(count, total)
                                                }
                                            }
                                        }
                                        if (continuation.isActive) {
                                            check(count > 0) { "音源为空" }
                                            continuation.resume(null)
                                        }
                                    } catch (error: Exception) {
                                        if (continuation.isActive)
                                            continuation.resumeWithException(error)
                                    }
                                }
                            } finally {
                                finished.complete(Unit)
                            }
                        }
                    }
                )
            }
        } finally {
            // Cancellation returns only after the callback has closed its output stream.
            withContext(NonCancellable) { finished.await() }
        }
    }
}

/** The media server answered with an HTTP error status. */
class MediaHttpException(val code: Int) : IOException("音源连接失败（HTTP $code）")

private class ResumeMismatch : IOException("续传位置不匹配")

private val RISK_CODES = setOf(403, 412, 429)

object MediaRange {
    /**
     * Bilibili's upos-sz-mirrorcosov mirror refuses requests without a Range header (HTTP 567,
     * an ~8 KB HTML page) and serves the whole file as 206 for this one.
     */
    const val FROM_START = "bytes=0-"
}

internal object ContentRange {
    /** "bytes 100-199/1000" → (100, 1000); total is -1 when unknown ("*"). */
    fun parse(value: String?): Pair<Long, Long>? {
        val m = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""").find(value ?: return null) ?: return null
        val start = m.groupValues[1].toLongOrNull() ?: return null
        val total = m.groupValues[3].toLongOrNull() ?: -1L
        return start to total
    }
}
