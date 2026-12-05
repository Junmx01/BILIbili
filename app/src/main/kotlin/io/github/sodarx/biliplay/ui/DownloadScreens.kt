@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package io.github.sodarx.biliplay.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.sodarx.biliplay.core.*
import io.github.sodarx.biliplay.data.DownloadEntry

@Composable
internal fun DownloadsScreen(s: AppState, m: BiliPlayViewModel) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var sort by remember { mutableIntStateOf(0) } // 0 = download order, 1 = title, 2 = uploader
    var showLog by remember { mutableStateOf(false) }
    var editLimits by remember { mutableStateOf(false) }
    val overview by
        produceState<io.github.sodarx.biliplay.download.DownloadOverview?>(null, s.downloadTasks) {
            // Only while the task tab is open; a cheap local read once a second.
            while (s.downloadTasks) {
                value = runCatching { m.downloadOverview() }.getOrNull()
                kotlinx.coroutines.delay(1000)
            }
        }
    fun open(entry: DownloadEntry, share: Boolean) {
        menu = null
        runCatching {
            io.github.sodarx.biliplay.download.DownloadInterop.open(
                context,
                entry,
                s.profileId,
                share,
            )
        }
            .onFailure { m.message("无法打开文件，请检查文件是否存在或其他应用是否可用") }
    }
    Column {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(!s.downloadTasks, { m.downloadTasks(false) }, label = { Text("已下载") })
            FilterChip(s.downloadTasks, { m.downloadTasks(true) }, label = { Text("下载任务") })
        }
        val listed =
            s.downloads
                .filter {
                    if (s.downloadTasks) it.status != "complete" else it.status == "complete"
                }
                .distinctBy {
                    if (it.status == "complete") it.track.bvid + ":" + it.track.page else it.id
                }
        if (!s.downloadTasks && listed.isNotEmpty()) {
            // Search box on its own full-width line; filters underneath, so large font sizes
            // never squeeze the text field into a narrow column.
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                singleLine = true,
                placeholder = { Text("搜索已下载的歌曲", maxLines = 1) },
                leadingIcon = { Icon(Icons.Filled.Search, null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Filled.Close, "清除搜索")
                        }
                    }
                },
            )
            Row(
                Modifier.fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = s.lengthFilter != 0,
                    onClick = m::cycleLengthFilter,
                    label = { Text(LengthFilter.labels[s.lengthFilter], maxLines = 1) },
                )
                FilterChip(
                    selected = sort != 0,
                    onClick = { sort = (sort + 1) % 3 },
                    label = { Text(listOf("默认排序", "按标题", "按 UP 主")[sort], maxLines = 1) },
                )
            }
        }
        val rows =
            if (s.downloadTasks) listed
            else
                listed
                    .filter { LengthFilter.keep(it.track, s.lengthFilter) }
                    .filter {
                        query.isBlank() ||
                            it.track.title.contains(query.trim(), ignoreCase = true) ||
                            it.track.uploader.contains(query.trim(), ignoreCase = true)
                    }
                    .let { list ->
                        when (sort) {
                            1 -> list.sortedBy { it.track.title.lowercase() }
                            2 -> list.sortedBy { it.track.uploader.lowercase() }
                            else -> list
                        }
                    }
        if (!s.downloadTasks && rows.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = {
                        val all = rows.map { it.track }
                        m.playFrom(all.first(), all)
                    }
                ) {
                    Icon(Icons.Filled.PlayArrow, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("播放全部")
                }
                OutlinedButton(
                    onClick = {
                        val all = rows.map { it.track }.shuffled()
                        m.playFrom(all.first(), all)
                    }
                ) {
                    Icon(Icons.Filled.Shuffle, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("随机播放")
                }
            }
        }
        val log = overview?.log.orEmpty()
        LazyColumn(contentPadding = PaddingValues(bottom = secondaryListBottom())) {
            if (s.downloadTasks)
                item(key = "schedule") {
                    overview?.let {
                        DownloadSchedulePanel(
                            it,
                            s.downloads,
                            showLog,
                            onLog = { showLog = !showLog },
                            onLimits = { editLimits = true },
                        )
                    }
                }
            if (s.downloadTasks && showLog) {
                items(log.size) { DownloadLogRow(log[it]) }
                if (log.isEmpty()) item { EmptyContent("还没有下载记录") }
            } else
            items(rows, key = { it.id }) { entry ->
                val selecting = s.selectedDownloads.isNotEmpty()
                Column {
                    ListItem(
                        onClick = {
                            if (selecting) m.selectDownload(entry.id)
                            else if (entry.status == "complete")
                                m.playFrom(entry.track, rows.map { it.track })
                            else m.retryDownload(entry)
                        },
                        onLongClick = { m.selectDownload(entry.id) },
                        onLongClickLabel = "选择下载",
                        content = {
                            Text(
                                songTitle(entry.track.title),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        supportingContent = {
                            Column {
                                Text(
                                    if (entry.status == "complete") entry.track.uploader
                                    else downloadStatus(entry)
                                )
                                if (entry.error.isNotBlank())
                                    Text(entry.error, color = MaterialTheme.colorScheme.error)
                            }
                        },
                        leadingContent = {
                            if (selecting)
                                Checkbox(
                                    entry.id in s.selectedDownloads,
                                    { m.selectDownload(entry.id) },
                                )
                            else Artwork(entry.track, 48)
                        },
                        trailingContent = {
                            if (entry.status in listOf("queued", "downloading", "encoding"))
                                IconButton(onClick = { m.cancelDownload(entry) }) {
                                    Icon(Icons.Default.Close, "取消下载")
                                }
                            else if (entry.status in listOf("failed", "cancelled"))
                                IconButton(onClick = { m.retryDownload(entry) }) {
                                    Icon(Icons.Default.Refresh, "重试下载")
                                }
                            else
                                Box {
                                    IconButton(onClick = { menu = entry.id }) {
                                        Icon(Icons.Default.MoreVert, "下载操作")
                                    }
                                    DropdownMenu(
                                        expanded = menu == entry.id,
                                        onDismissRequest = { menu = null },
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text("用其他应用打开") },
                                            onClick = { open(entry, false) },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("分享文件") },
                                            onClick = { open(entry, true) },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("删除") },
                                            onClick = {
                                                menu = null
                                                m.selectDownload(entry.id)
                                                m.dialog("deleteDownloads")
                                            },
                                        )
                                    }
                                }
                        },
                    )
                    val progress by
                        animateFloatAsState(
                            entry.progress / 100f,
                            MaterialTheme.motionScheme.fastEffectsSpec(),
                            label = "download progress",
                        )
                    androidx.compose.animation.AnimatedVisibility(
                        entry.status in listOf("downloading", "encoding"),
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically(),
                    ) {
                        LinearWavyProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        )
                    }
                }
            }
            if (rows.isEmpty() && !(s.downloadTasks && showLog)) item { EmptyContent(if (s.downloadTasks) "暂无下载任务" else if (query.isNotBlank()) "没有匹配的歌曲" else "暂无下载") }
        }
    }
    val limitsNow = overview?.limits
    if (editLimits && limitsNow != null)
        CellularLimitsDialog(
            limitsNow,
            onDismiss = { editLimits = false },
            onSave = { day, month ->
                m.cellularLimits(day, month)
                editLimits = false
            },
        )
}

private const val MB = 1024L * 1024

private fun spoken(ms: Long): String {
    val minutes = (ms + 59_999) / 60_000
    return when {
        ms < 60_000 -> "${(ms / 1000).coerceAtLeast(1)} 秒"
        minutes < 60 -> "$minutes 分钟"
        else -> "${minutes / 60} 小时" + if (minutes % 60 > 0) " ${minutes % 60} 分钟" else ""
    }
}

private fun megabytes(bytes: Long) =
    if (bytes < 10 * MB) "%.1f MB".format(bytes / MB.toDouble()) else "${bytes / MB} MB"

@Composable
private fun DownloadSchedulePanel(
    o: io.github.sodarx.biliplay.download.DownloadOverview,
    downloads: List<DownloadEntry>,
    showLog: Boolean,
    onLog: () -> Unit,
    onLimits: () -> Unit,
) {
    val now = System.currentTimeMillis()
    val st = o.state
    val current = downloads.firstOrNull { it.id == st.current && it.status in listOf("downloading", "encoding") }
    val status =
        when {
            current != null ->
                "正在下载：" + songTitle(current.track.title) +
                    (if (current.status == "encoding") "（转码中 " else "（") + "${current.progress}%）"
            o.pending == 0 -> "没有等待中的任务"
            st.pause.isNotEmpty() -> {
                val until =
                    when {
                        "WiFi" in st.pause -> st.wifi.openUntil
                        "4G" in st.pause && "冷却" in st.pause -> st.cellular.openUntil
                        else -> st.wakeAt
                    }
                st.pause + if (until > now) "，约 ${spoken(until - now)}后重试" else ""
            }
            else -> {
                val next = st.lastFinishedAt + st.nextGapMs
                if (next > now) "下一首约 ${spoken(next - now)}后开始" else "即将开始下一首"
            }
        }
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(status, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (o.pending > 0)
                Text(
                    "队列剩余 ${o.pending} 首 · 预计约 ${spoken(DownloadPolicy.estimateMs(o.pending, st, now))}",
                    style = MaterialTheme.typography.bodyMedium,
                )
            Text(
                "4G 今日 ${megabytes(st.dayBytes)} / ${o.limits.dailyBytes / MB} MB · " +
                    "本月 ${megabytes(st.monthBytes)} / ${o.limits.monthlyBytes / MB} MB",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onLog) { Text(if (showLog) "返回任务列表" else "下载记录") }
                TextButton(onClick = onLimits) { Text("4G 额度") }
            }
        }
    }
}

@Composable
private fun DownloadLogRow(line: io.github.sodarx.biliplay.download.DownloadLogLine) {
    val time =
        java.time.Instant.ofEpochMilli(line.time)
            .atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm"))
    ListItem(
        content = { Text(songTitle(line.title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Column {
                Text(
                    listOf(time, line.network, line.result, megabytes(line.bytes), spoken(line.tookMs))
                        .joinToString(" · ")
                )
                if (line.detail.isNotBlank() && line.result != "成功")
                    Text(line.detail, color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

@Composable
private fun CellularLimitsDialog(
    limits: io.github.sodarx.biliplay.core.CellularLimits,
    onDismiss: () -> Unit,
    onSave: (Long, Long) -> Unit,
) {
    var day by remember { mutableStateOf((limits.dailyBytes / MB).toString()) }
    var month by remember { mutableStateOf((limits.monthlyBytes / MB).toString()) }
    val dayValue = day.toLongOrNull()
    val monthValue = month.toLongOrNull()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("4G 下载额度") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("只限制用 4G 下载歌曲的流量，WiFi 不受影响。填 0 表示不用 4G 下载。")
                OutlinedTextField(
                    day,
                    { day = it.filter(Char::isDigit).take(6) },
                    label = { Text("每天上限（MB）") },
                    singleLine = true,
                )
                OutlinedTextField(
                    month,
                    { month = it.filter(Char::isDigit).take(6) },
                    label = { Text("每月上限（MB）") },
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = dayValue != null && monthValue != null,
                onClick = { onSave(dayValue!!, monthValue!!) },
            ) {
                Text("保存")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private fun downloadStatus(e: DownloadEntry) =
    when (e.status) {
        "queued" -> "等待下载"
        "downloading" -> "下载中 ${e.progress}%"
        "encoding" -> "转码中 ${e.progress}%"
        "cancelled" -> "已取消"
        "failed" -> "下载失败"
        else -> "已下载"
    }
