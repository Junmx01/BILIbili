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

class DownloadWorker(context: Context, parameters: WorkerParameters) :
    CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result =
        withContext(Dispatchers.IO) {
            val app = applicationContext as BiliPlayApplication
            val profile =
                app.repository.open(
                    inputData.getString("profile") ?: return@withContext Result.failure()
                )
            val track =
                runCatching {
                    TrackJson.decode(org.json.JSONObject(inputData.getString("track") ?: ""))
                }
                    .getOrNull() ?: return@withContext Result.failure()
            val bitrate = inputData.getInt("bitrate", 192000)
            // 0 means "keep the original audio, no MP3 transcoding".
            if (bitrate !in listOf(0, 192000, 320000)) return@withContext Result.failure()
            val original = bitrate == 0
            val downloadSpan = if (original) 95 else 65
            val temp = File(applicationContext.cacheDir, "downloads/${profile.id}/$id.source")
            temp.parentFile!!.mkdirs()
            val root =
                File(
                        applicationContext.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
                            ?: applicationContext.filesDir,
                        "downloads/${profile.id}",
                    )
                    .apply { mkdirs() }
            val staging = File(root, "$id.part.mp3")
            var exported: DocumentFile? = null
            var published: Uri? = null
            var privateOutput: File? = null
            var completed = false
            var entry = DownloadEntry(id.toString(), track, "queued")
            fun update(status: String, value: Int, error: String = "") {
                if (isStopped && status != "cancelled") return
                entry = entry.copy(status = status, progress = value, error = error)
                profile.library.download(entry)
            }
            try {
                setForeground(foreground(track.title, 0))
                update("downloading", 0)
                val resolved =
                    if (track.cid > 0) track
                    else
                        profile.api.video(VideoInput(track.bvid, track.page)).parts.firstOrNull {
                            it.page == track.page
                        } ?: error("所选分 P 不存在")
                entry = entry.copy(track = resolved)
                val sources = profile.api.audio(resolved, profile.account?.vip == true)
                val quality = inputData.getString("quality") ?: "标准"
                val source = sources.firstOrNull { it.quality == quality } ?: sources.first()
                if (source.quality.startsWith("Hi-Res") && profile.account?.vip != true)
                    throw ApiFailure(-1, "Hi-Res 需要大会员权益")
                var last = 0L
                AudioDownloader().download(listOf(source.url) + source.backups, temp) { count, total
                    ->
                    if (!isStopped && System.currentTimeMillis() - last > 700) {
                        val percent =
                            if (total > 0) (count * downloadSpan / total).toInt().coerceIn(0, downloadSpan)
                            else 0
                        update("downloading", percent)
                        setProgressAsync(workDataOf("progress" to percent))
                        last = System.currentTimeMillis()
                    }
                }
                ensureActive()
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
                ensureActive()
                val extension = if (original) DownloadNames.originalExtension(source.mime) else "mp3"
                val target = File(root, DownloadNames.privateFile(resolved, id, extension))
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
                val tree = profile.library.get("download_tree")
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
                ensureActive()
                profile.library.commitDownload(entry)
                completed = true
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
                // Keep chapters and the cover available offline too.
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
                Result.success()
            } catch (e: CancellationException) {
                update("cancelled", entry.progress)
                throw e
            } catch (e: Exception) {
                update(
                    "failed",
                    entry.progress,
                    if (e is ApiFailure) e.message.orEmpty() else "下载失败，请重试",
                )
                Result.failure()
            } finally {
                temp.delete()
                staging.delete()
                if (!completed) {
                    exported?.delete()
                    published?.let { runCatching { applicationContext.contentResolver.delete(it, null, null) } }
                    privateOutput?.delete()
                }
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

    private fun foreground(title: String, progress: Int): ForegroundInfo {
        val manager =
            applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel("downloads", "音乐下载", NotificationManager.IMPORTANCE_LOW)
        )
        val notification =
            NotificationCompat.Builder(applicationContext, "downloads")
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(title)
                .setContentText("正在下载音乐")
                .setOngoing(true)
                .setProgress(100, progress, progress == 0)
                .addAction(
                    0,
                    "取消",
                    WorkManager.getInstance(applicationContext).createCancelPendingIntent(id),
                )
                .build()
        return ForegroundInfo(
            id.hashCode(),
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }
}

object Downloads {
    fun enqueue(context: Context, profile: Profile, track: Track, quality: String, bitrate: Int) {
        val request =
            OneTimeWorkRequestBuilder<DownloadWorker>()
                .setInputData(
                    workDataOf(
                        "profile" to profile.id,
                        "track" to TrackJson.encode(track).toString(),
                        "quality" to quality,
                        "bitrate" to bitrate,
                    )
                )
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .addTag("profile:${profile.id}")
                .build()
        profile.library.download(DownloadEntry(request.id.toString(), track, "queued"))
        WorkManager.getInstance(context)
            .enqueueUniqueWork(
                "download:${profile.id}:${track.bvid}:${track.page}",
                ExistingWorkPolicy.KEEP,
                request,
            )
    }
}
