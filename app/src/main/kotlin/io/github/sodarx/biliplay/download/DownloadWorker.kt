package io.github.sodarx.biliplay.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Environment
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import androidx.work.*
import io.github.sodarx.biliplay.BiliPlayApplication
import io.github.sodarx.biliplay.R
import io.github.sodarx.biliplay.core.*
import io.github.sodarx.biliplay.data.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The single download "pump" of a profile. Each run downloads at most one song, then schedules the
 * next run after a random 30–90 s gap, so the queue moves at a human-like pace. Rate-limit answers
 * open a per-network breaker (see [DownloadPolicy]); the queue itself lives in the download table.
 */
class DownloadWorker(context: Context, parameters: WorkerParameters) :
    CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result =
        withContext(Dispatchers.IO) {
            val app = applicationContext as BiliPlayApplication
            val profileId = inputData.getString("profile") ?: return@withContext Result.success()
            val profile =
                runCatching { app.repository.open(profileId) }.getOrNull()
                    ?: return@withContext Result.success()
            if (inputData.getString("track") != null) {
                // A request queued by an older version: keep its options and hand it to the pump.
                val lib = profile.library
                val entryId = id.toString()
                if (lib.downloadStatus(entryId) == "queued" && lib.get("dlreq:$entryId").isBlank())
                    DownloadQueue.saveRequest(
                        lib,
                        entryId,
                        DownloadRequest(
                            inputData.getString("quality") ?: "标准",
                            inputData.getInt("bitrate", 192000),
                            System.currentTimeMillis(),
                        ),
                    )
                Downloads.kick(applicationContext, profileId)
                return@withContext Result.success()
            }
            pumpLock.withLock { pump(profile) }
            // Never fail: a failed link would fail every later link of the unique chain.
            Result.success()
        }

    private class Attempt(
        val kind: AttemptKind,
        val bytes: Long,
        val detail: String,
        val cancelled: Boolean = false,
    )

    private suspend fun pump(profile: Profile) {
        val lib = profile.library
        val now = System.currentTimeMillis()
        val (day, month) = DownloadQueue.today(now)
        var state = DownloadQueue.state(lib).rolled(day, month)
        // Rows still marked as running were cut off (process killed, worker stopped): queue them again.
        lib.downloads()
            .filter { it.status == "downloading" || it.status == "encoding" }
            .forEach { lib.download(it.copy(status = "queued", progress = 0)) }
        val queue = DownloadQueue.pending(lib)
        val network = NetworkState.current(applicationContext)
        when (
            val decision =
                DownloadPolicy.decide(
                    queue.map { it.item },
                    network.kind,
                    network.roaming,
                    state,
                    now,
                    DownloadQueue.limits(lib),
                )
        ) {
            Decision.Idle -> {
                DownloadQueue.saveState(lib, state.copy(current = "", pause = "", wakeAt = 0))
                // A song added while we were deciding must not be left waiting for the next kick.
                if (DownloadQueue.pending(lib).isNotEmpty())
                    Downloads.schedule(applicationContext, profile.id, 0, id, force = false)
            }
            is Decision.Wait -> {
                // Without a timer the pump re-checks every 15 min, e.g. to notice WiFi again.
                val delay = if (decision.wifiOnly) DownloadPolicy.RECHECK_MS else decision.delayMs
                DownloadQueue.saveState(
                    lib,
                    state.copy(
                        current = "",
                        pause = decision.reason,
                        wakeAt = if (decision.wifiOnly) 0 else now + delay,
                    ),
                )
                Downloads.schedule(applicationContext, profile.id, delay, id, force = false)
            }
            is Decision.Run -> {
                val job = queue.first { it.entry.id == decision.id }
                state = state.copy(current = job.entry.id, pause = "", wakeAt = 0)
                DownloadQueue.saveState(lib, state)
                val started = System.currentTimeMillis()
                val attempt =
                    try {
                        fetch(profile, job)
                    } catch (e: CancellationException) {
                        // Stopped by the system (constraints, quota): WorkManager runs us again later.
                        if (lib.downloadStatus(job.entry.id) != "cancelled")
                            lib.download(job.entry.copy(status = "queued", progress = 0))
                        DownloadQueue.saveState(lib, state.copy(current = ""))
                        throw e
                    }
                val end = System.currentTimeMillis()
                state =
                    DownloadPolicy.afterAttempt(
                        state,
                        network.kind,
                        attempt.kind,
                        end,
                        attempt.bytes,
                        end - started,
                        kotlin.random.Random.Default,
                    )
                DownloadQueue.saveState(lib, state)
                DownloadQueue.addLog(
                    lib,
                    DownloadLogLine(
                        end,
                        job.entry.track.title,
                        if (network.kind == NetKind.Wifi) "WiFi" else "4G",
                        when {
                            attempt.cancelled -> "已取消"
                            attempt.kind == AttemptKind.Ok -> "成功"
                            attempt.kind == AttemptKind.Throttled -> "限流"
                            attempt.kind == AttemptKind.Gone -> "已失效"
                            else -> "出错"
                        },
                        attempt.detail,
                        attempt.bytes,
                        end - started,
                    ),
                )
                if (DownloadQueue.pending(lib).isNotEmpty())
                    Downloads.schedule(applicationContext, profile.id, state.nextGapMs, id, force = true)
            }
        }
    }

    /** Downloads one song; never throws except for cancellation by the system. */
    private suspend fun fetch(profile: Profile, job: QueuedJob): Attempt {
        val lib = profile.library
        var request = job.request
        var userCancelled = false
        var transferred = 0L
        // Bytes already on disk from an earlier, interrupted attempt are not new traffic.
        var lastCount = sourceFile(profile, job.entry.id).length()
        // supervisorScope: a failing download must reach us as a value, not cancel the pump.
        val outcome: kotlin.Result<Unit> = supervisorScope {
            val work = async {
                song(profile, job, request) { count, total ->
                    // Count only bytes that crossed the network (a resume starts above zero).
                    transferred += if (count >= lastCount) count - lastCount else count
                    lastCount = count
                    if (total > 0 && request.total != total) {
                        request = request.copy(total = total)
                        DownloadQueue.saveRequest(lib, job.entry.id, request)
                    }
                }
            }
            val watch = launch {
                while (isActive) {
                    delay(700)
                    if (lib.downloadStatus(job.entry.id) == "cancelled") {
                        userCancelled = true
                        work.cancel()
                    }
                }
            }
            try {
                work.await()
                kotlin.Result.success(Unit)
            } catch (e: CancellationException) {
                if (!userCancelled && lib.downloadStatus(job.entry.id) != "cancelled") throw e
                userCancelled = true
                kotlin.Result.failure(e)
            } catch (e: Exception) {
                kotlin.Result.failure(e)
            } finally {
                watch.cancel()
            }
        }
        val temp = sourceFile(profile, job.entry.id)
        val error = outcome.exceptionOrNull()
        if (error == null) {
            temp.delete()
            DownloadQueue.forgetRequest(lib, job.entry.id)
            return Attempt(AttemptKind.Ok, transferred, "")
        }
        if (userCancelled || lib.downloadStatus(job.entry.id) == "cancelled") {
            temp.delete()
            DownloadQueue.forgetRequest(lib, job.entry.id)
            return Attempt(AttemptKind.Transient, transferred, "", cancelled = true)
        }
        val chain = generateSequence(error) { it.cause }.toList()
        val http = chain.filterIsInstance<MediaHttpException>().firstOrNull()?.code
        val api = chain.filterIsInstance<ApiFailure>().firstOrNull()
        val kind = DownloadPolicy.classify(http, api?.code)
        val code = http ?: api?.code
        val detail = buildString {
            append(api?.message?.takeIf { http == null && !it.isNullOrBlank() } ?: error.message ?: "下载出错")
            if (code != null && "$code" !in this) append("（$code）")
        }
        fun mark(status: String, message: String) {
            if (lib.downloadStatus(job.entry.id) != "cancelled")
                lib.download(job.entry.copy(status = status, progress = 0, error = message))
        }
        when (kind) {
            // Keep the partial file: the next attempt resumes it.
            AttemptKind.Throttled -> mark("queued", "B站限流，冷却后自动继续")
            AttemptKind.Gone -> {
                temp.delete()
                DownloadQueue.forgetRequest(lib, job.entry.id)
                mark("failed", "视频已失效或不可用")
            }
            AttemptKind.Ok -> Unit
            AttemptKind.Transient -> {
                val attempts = request.attempts + 1
                if (attempts >= DownloadPolicy.MAX_ATTEMPTS || api?.requiresLogin == true) {
                    temp.delete()
                    DownloadQueue.forgetRequest(lib, job.entry.id)
                    mark("failed", if (api != null) api.message.orEmpty() else "下载失败，请重试")
                } else {
                    DownloadQueue.saveRequest(lib, job.entry.id, request.copy(attempts = attempts))
                    mark("queued", "下载出错，稍后自动重试（第 $attempts 次）")
                }
            }
        }
        return Attempt(kind, transferred, detail)
    }

    private fun sourceFile(profile: Profile, entryId: String) =
        File(applicationContext.cacheDir, "downloads/${profile.id}/$entryId.source")

    /** The old single-song worker body: resolve, fetch, transcode, publish, commit. */
    private suspend fun song(
        profile: Profile,
        job: QueuedJob,
        request: DownloadRequest,
        onBytes: (Long, Long) -> Unit,
    ) {
        val track = job.entry.track
        val lib = profile.library
        val bitrate = request.bitrate
        // 0 means "keep the original audio, no MP3 transcoding".
        require(bitrate in listOf(0, 192000, 320000)) { "下载格式无效" }
        val original = bitrate == 0
        val downloadSpan = if (original) 95 else 65
        val temp = sourceFile(profile, job.entry.id)
        temp.parentFile!!.mkdirs()
        val root =
            File(
                    applicationContext.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
                        ?: applicationContext.filesDir,
                    "downloads/${profile.id}",
                )
                .apply { mkdirs() }
        val staging = File(root, "${job.entry.id}.part.mp3")
        var exported: DocumentFile? = null
        var published: Uri? = null
        var privateOutput: File? = null
        var completed = false
        var entry = job.entry.copy(error = "")
        fun update(status: String, value: Int, error: String = "") {
            // Never overwrite a cancel the user made meanwhile.
            if (lib.downloadStatus(entry.id) == "cancelled") return
            entry = entry.copy(status = status, progress = value, error = error)
            lib.download(entry)
        }
        try {
            // Only long mixes may outlast the 10-minute background limit; they get a quiet notice.
            if (track.duration > DownloadPolicy.LONG_MIX_SECONDS)
                runCatching { setForeground(foreground(track.title)) }
            update("downloading", 0)
            val resolved =
                if (track.cid > 0) track
                else
                    profile.api.video(VideoInput(track.bvid, track.page)).parts.firstOrNull {
                        it.page == track.page
                    } ?: throw ApiFailure(-404, "所选分 P 不存在")
            entry = entry.copy(track = resolved)
            val sources = profile.api.audio(resolved, profile.account?.vip == true)
            val source = sources.firstOrNull { it.quality == request.quality } ?: sources.first()
            if (source.quality.startsWith("Hi-Res") && profile.account?.vip != true)
                throw ApiFailure(-1, "Hi-Res 需要大会员权益")
            var last = 0L
            AudioDownloader().download(
                listOf(source.url) + source.backups,
                temp,
                resume = true,
                expectedTotal = request.total,
            ) { count, total ->
                onBytes(count, total)
                if (System.currentTimeMillis() - last > 700) {
                    val percent =
                        if (total > 0) (count * downloadSpan / total).toInt().coerceIn(0, downloadSpan)
                        else 0
                    update("downloading", percent)
                    last = System.currentTimeMillis()
                }
            }
            currentCoroutineContext().ensureActive()
            check(temp.length() > 0) { "未能下载音源" }
            if (!original) {
                update("encoding", 65)
                Mp3Transcoder.transcode(temp, staging, bitrate) { p ->
                    if (System.currentTimeMillis() - last > 700) {
                        update("encoding", 65 + p * 30 / 100)
                        last = System.currentTimeMillis()
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            val extension = if (original) DownloadNames.originalExtension(source.mime) else "mp3"
            val target =
                File(root, DownloadNames.privateFile(resolved, java.util.UUID.fromString(job.entry.id), extension))
            if (original)
                // The cache and the music folder may be on different volumes, so no atomic move.
                java.nio.file.Files.move(
                    temp.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            else
                java.nio.file.Files.move(
                    staging.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
            privateOutput = target
            if (extension == "mp3") runCatching { tagMp3(target, resolved) }
            val publicName = DownloadNames.publicFile(resolved, extension)
            var uri = Uri.fromFile(target).toString()
            var exportError = ""
            val tree = lib.get("download_tree")
            if (tree.isEmpty()) {
                // Default: a public Music/北飞音乐 folder, so the songs outlive the app and any
                // other player can open them.
                try {
                    published = publishToMusic(target, publicName, resolved)
                    uri = published.toString()
                    target.delete()
                    privateOutput = null
                } catch (e: Exception) {
                    published?.let { runCatching { applicationContext.contentResolver.delete(it, null, null) } }
                    published = null
                    exportError = "已保存到应用目录，公共音乐文件夹写入失败"
                }
            }
            if (tree.isNotEmpty()) {
                try {
                    val folder =
                        DocumentFile.fromTreeUri(applicationContext, Uri.parse(tree))
                            ?: error("文件夹不可用")
                    exported = folder.createFile(DownloadNames.mimeOf(publicName), publicName) ?: error("无法创建文件")
                    applicationContext.contentResolver
                        .openOutputStream(exported!!.uri, "w")!!
                        .use { output -> target.inputStream().use { it.copyTo(output) } }
                    uri = exported!!.uri.toString()
                    target.delete()
                    privateOutput = null
                } catch (e: Exception) {
                    exported?.delete()
                    exported = null
                    exportError = "已保存到应用目录，所选文件夹导出失败"
                }
            }
            entry =
                entry.copy(
                    track = resolved.copy(localUri = uri),
                    status = "complete",
                    progress = 100,
                    uri = uri,
                    exportUri = (exported?.uri ?: published)?.toString().orEmpty(),
                    error = exportError,
                )
            currentCoroutineContext().ensureActive()
            if (lib.downloadStatus(entry.id) == "cancelled") throw java.io.IOException("已取消")
            lib.commitDownload(entry)
            completed = true
            extras(profile, resolved)
        } finally {
            staging.delete()
            if (!completed) {
                exported?.delete()
                published?.let { runCatching { applicationContext.contentResolver.delete(it, null, null) } }
                privateOutput?.delete()
            }
        }
    }

    /** Lyrics, chapters and cover for offline use; failures here never fail the download. */
    private suspend fun extras(profile: Profile, resolved: Track) {
        runCatching {
            val subs = profile.api.subtitleTracks(resolved)
            val selected = SubtitlePolicy.choose(subs, resolved.title)
            if (selected != null) {
                val lines = profile.api.subtitle(selected)
                profile.library.put(
                    "lyrics:${resolved.key}",
                    org.json
                        .JSONArray()
                        .apply {
                            lines.forEach {
                                put(
                                    org.json
                                        .JSONObject()
                                        .put("from", it.from)
                                        .put("to", it.to)
                                        .put("content", it.content)
                                )
                            }
                        }
                        .toString(),
                )
            }
        }
        runCatching {
            if (profile.library.get("chapters:${resolved.key}").isBlank()) {
                val list = profile.api.chapters(resolved)
                profile.library.put(
                    "chapters:${resolved.key}",
                    org.json.JSONArray()
                        .apply {
                            list.forEach {
                                put(org.json.JSONObject().put("s", it.start).put("t", it.title))
                            }
                        }
                        .toString(),
                )
            }
        }
        runCatching {
            if (resolved.cover.isNotBlank())
                coil3.SingletonImageLoader.get(applicationContext)
                    .execute(
                        coil3.request.ImageRequest.Builder(applicationContext)
                            .data(resolved.cover)
                            .build()
                    )
        }
    }

    /** Copies [file] into Music/北飞音乐 through MediaStore (no storage permission needed). */
    private fun publishToMusic(file: File, name: String, track: Track): Uri {
        val resolver = applicationContext.contentResolver
        val values =
            android.content.ContentValues().apply {
                put(android.provider.MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Audio.Media.MIME_TYPE, DownloadNames.mimeOf(name))
                put(
                    android.provider.MediaStore.Audio.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MUSIC + "/北飞音乐",
                )
                put(android.provider.MediaStore.Audio.Media.TITLE, track.title)
                put(android.provider.MediaStore.Audio.Media.ARTIST, track.uploader)
                put(android.provider.MediaStore.Audio.Media.IS_PENDING, 1)
            }
        val item =
            resolver.insert(
                android.provider.MediaStore.Audio.Media.getContentUri(
                    android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY
                ),
                values,
            ) ?: error("无法创建文件")
        try {
            resolver.openOutputStream(item, "w")!!.use { out -> file.inputStream().use { it.copyTo(out) } }
            resolver.update(
                item,
                android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Audio.Media.IS_PENDING, 0)
                },
                null,
                null,
            )
        } catch (e: Exception) {
            runCatching { resolver.delete(item, null, null) }
            throw e
        }
        return item
    }

    /** Puts title, artist, source key and cover into an MP3 so other players show the song properly. */
    private fun tagMp3(file: File, track: Track) {
        val cover =
            runCatching {
                    var url = track.cover.replace("http://", "https://")
                    if (url.startsWith("//")) url = "https:$url"
                    if ("hdslb.com" in url && "@" !in url) url += "@300w_300h_1c.jpg"
                    val c = java.net.URL(url).openConnection()
                    c.connectTimeout = 8000
                    c.readTimeout = 8000
                    c.getInputStream().use { it.readBytes() }.takeIf { it.size <= 2_000_000 }
                }
                .getOrNull()
        val key = "${track.bvid}_p${track.page}"
        val tagged = File(file.parentFile, file.name + ".tag")
        try {
            tagged.outputStream().use { out ->
                out.write(Id3Tag.build(track.title, track.uploader, key, cover))
                file.inputStream().use { it.copyTo(out) }
            }
            java.nio.file.Files.move(
                tagged.toPath(),
                file.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            tagged.delete()
        }
    }

    private fun foreground(title: String): ForegroundInfo {
        val manager =
            applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel("downloads", "音乐下载", NotificationManager.IMPORTANCE_LOW)
        )
        val notification =
            NotificationCompat.Builder(applicationContext, "downloads")
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(title)
                .setContentText("正在下载长合集，可在应用的下载任务里查看或取消")
                .setOngoing(true)
                .setSilent(true)
                .setProgress(0, 0, true)
                .build()
        return ForegroundInfo(
            id.hashCode(),
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }
}

/** One pump per process at a time, even if WorkManager ever starts two links together. */
private val pumpLock = Mutex()

object Downloads {
    private fun name(profileId: String) = "download-pump:$profileId"

    private fun pumpRequest(profileId: String, delayMs: Long) =
        OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(workDataOf("profile" to profileId))
            .setInitialDelay(delayMs.coerceAtLeast(0), java.util.concurrent.TimeUnit.MILLISECONDS)
            .setConstraints(
                // Any connection except roaming; WiFi/4G rules are decided inside the pump.
                Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_ROAMING).build()
            )
            .addTag("profile:$profileId")
            .addTag("download-pump")
            .build()

    /** Adds a song to the queue; the pump decides when it actually downloads. */
    fun enqueue(context: Context, profile: Profile, track: Track, quality: String, bitrate: Int) =
        enqueueAll(context, profile, listOf(track), quality, bitrate)

    /** Adds many songs (e.g. a whole folder) in order, then wakes the pump once. */
    fun enqueueAll(
        context: Context,
        profile: Profile,
        tracks: List<Track>,
        quality: String,
        bitrate: Int,
    ) {
        if (tracks.isEmpty()) return
        val base = System.currentTimeMillis()
        tracks.forEachIndexed { index, track ->
            val id = java.util.UUID.randomUUID().toString()
            // Distinct timestamps keep the folder order in the queue.
            DownloadQueue.saveRequest(profile.library, id, DownloadRequest(quality, bitrate, base + index))
            profile.library.download(DownloadEntry(id, track, "queued"))
        }
        kick(context, profile.id)
    }

    /** Makes sure a pump will look at the queue soon (it still honours gaps and cool-downs). */
    fun kick(context: Context, profileId: String) {
        // Off the caller's thread: reading WorkManager's state blocks briefly.
        kotlin.concurrent.thread(name = "download-kick") { kickNow(context.applicationContext, profileId) }
    }

    private fun kickNow(context: Context, profileId: String) {
        val manager = WorkManager.getInstance(context)
        val running =
            runCatching { manager.getWorkInfosForUniqueWork(name(profileId)).get() }
                .getOrDefault(emptyList())
                .any { it.state == WorkInfo.State.RUNNING }
        // A running pump schedules its own successor; otherwise replace any sleeping one so a
        // newly added song is looked at now rather than after a long re-check timer.
        manager.enqueueUniqueWork(
            name(profileId),
            if (running) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE,
            pumpRequest(profileId, 0),
        )
    }

    /**
     * Called by a running pump for its successor. Without [force], nothing is added when another
     * link is already waiting, so the chain never grows extra wake-ups.
     */
    internal fun schedule(
        context: Context,
        profileId: String,
        delayMs: Long,
        self: java.util.UUID,
        force: Boolean,
    ) {
        val manager = WorkManager.getInstance(context)
        if (!force) {
            val waiting =
                runCatching { manager.getWorkInfosForUniqueWork(name(profileId)).get() }
                    .getOrDefault(emptyList())
                    .any { it.id != self && !it.state.isFinished }
            if (waiting) return
        }
        manager.enqueueUniqueWork(
            name(profileId),
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            pumpRequest(profileId, delayMs),
        )
    }
}
