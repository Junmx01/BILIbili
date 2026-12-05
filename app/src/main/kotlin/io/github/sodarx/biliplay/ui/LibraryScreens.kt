@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package io.github.sodarx.biliplay.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import io.github.sodarx.biliplay.core.*
import io.github.sodarx.biliplay.core.Track

@Composable
internal fun FavoritesScreen(s: AppState, m: BiliPlayViewModel) {
    if (s.account == null) {
        Column(
            Modifier.fillMaxWidth().padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("尚未登录")
            TextButton(onClick = m::startLogin) { Text("登录") }
        }
        return
    }
    val folders = m.sortedFolders()
    if (folders.isEmpty() && !s.loading) {
        EmptyContent(s.pageError ?: "暂无收藏夹", m::refreshFolders)
        return
    }
    ReorderableFavorites(s, m, folders)
}

@Composable
internal fun LargeFolderPreview(covers: List<String>, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        if (covers.isEmpty())
            Box(
                Modifier.fillMaxSize()
                    .clip(MaterialTheme.shapes.large)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.LibraryMusic, "暂无封面", Modifier.size(40.dp))
            }
        else
            covers.take(3).reversed().forEachIndexed { index, url ->
                val depth = minOf(covers.size, 3) - 1 - index
                AsyncImage(
                    artworkRequest(url),
                    null,
                    Modifier.fillMaxSize()
                        .padding(end = 6.dp, bottom = 6.dp)
                        .graphicsLayer {
                            rotationZ = -depth * 3f
                            scaleX = 1f - depth * .035f
                            scaleY = scaleX
                            translationX = depth * 3.dp.toPx()
                            translationY = -depth * 2.dp.toPx()
                        }
                        .clip(MaterialTheme.shapes.large)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                    contentScale = ContentScale.Crop,
                )
            }
    }
}

@Composable
internal fun FolderScreen(s: AppState, m: BiliPlayViewModel) {
    var confirmDownload by remember { mutableStateOf(false) }
    var shortOnly by remember { mutableStateOf(true) }
    val folder = s.selectedFolder
    val shown = s.folderTracks.filter { LengthFilter.keep(it, s.lengthFilter) }
    if (confirmDownload && folder != null) {
        AlertDialog(
            onDismissRequest = { confirmDownload = false },
            title = { Text("下载整个收藏夹") },
            text = {
                Column {
                    Text(
                        "将把“${folder.title}”（共 ${folder.count} 首）里还没下载的歌曲加入下载任务，" +
                            "格式：" +
                            (if (s.downloadBitrate == 0) "原始音频（不转码）"
                            else "MP3 ${s.downloadBitrate / 1000} kbps") +
                            "。可在“下载任务”里取消。"
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(shortOnly, { shortOnly = it })
                        Text("只下载短歌（${LengthFilter.SHORT_MAX / 60} 分钟以内）")
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDownload = false
                        m.downloadFolder(folder, shortOnly)
                    }
                ) {
                    Text("下载")
                }
            },
            dismissButton = { TextButton(onClick = { confirmDownload = false }) { Text("取消") } },
        )
    }
    LazyColumn(contentPadding = PaddingValues(bottom = secondaryListBottom())) {
        item {
            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    Text(
                        "${s.selectedFolder?.count ?: 0} 首",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FilterChip(
                        selected = s.lengthFilter != 0,
                        onClick = m::cycleLengthFilter,
                        label = { Text(LengthFilter.labels[s.lengthFilter]) },
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { confirmDownload = true },
                        enabled = s.folderTracks.isNotEmpty(),
                    ) {
                        Icon(Icons.Default.Download, null)
                        Text("下载全部")
                    }
                    FilledTonalButton(
                        onClick = { m.playAll(shown) },
                        enabled = shown.isNotEmpty(),
                    ) {
                        Icon(Icons.Default.PlayArrow, null)
                        Text("播放全部")
                    }
                }
            }
        }
        items(shown, key = { it.bvid + ":" + it.page }) { track ->
            FeatureTrackRow(track, m, onPlay = { m.play(track, shown) })
        }
        item { LoadMore(s.folderHasMore, s, m) }
        if (s.folderTracks.isEmpty() && !s.loading)
            item { EmptyContent(s.pageError ?: "暂无歌曲", { m.loadFolder() }) }
    }
}

@Composable
internal fun SearchResults(s: AppState, m: BiliPlayViewModel) {
    Column {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = s.searchKind == "songs",
                onClick = { m.search("songs") },
                label = { Text("歌曲") },
            )
            FilterChip(
                selected = s.searchKind == "uploaders",
                onClick = { m.search("uploaders") },
                label = { Text("UP 主") },
            )
            if (s.searchKind == "songs")
                FilterChip(
                    selected = s.lengthFilter != 0,
                    onClick = m::cycleLengthFilter,
                    label = { Text(LengthFilter.labels[s.lengthFilter]) },
                )
        }
        LazyColumn(contentPadding = PaddingValues(bottom = LocalPlayerContentBottom.current)) {
            if (s.searchKind == "songs")
                items(
                    s.results.filter { LengthFilter.keep(it, s.lengthFilter) },
                    key = { it.bvid + ":" + it.page },
                ) {
                    FeatureTrackRow(it, m)
                }
            else items(s.uploaders, key = { it.id }) { UserRow(it, m) }
            item { LoadMore(s.searchHasMore, s, m) }
            if (
                (if (s.searchKind == "songs") s.results.isEmpty() else s.uploaders.isEmpty()) &&
                    !s.loading
            )
                item { EmptyContent(s.pageError ?: "暂无结果") }
        }
    }
}

@Composable
internal fun FeatureHistory(s: AppState, m: BiliPlayViewModel) {
    if (s.history.isEmpty()) EmptyContent("暂无播放记录")
    else
        LazyColumn(contentPadding = PaddingValues(bottom = secondaryListBottom())) {
            items(s.history, key = { it.key }) { FeatureTrackRow(it, m) }
        }
}

@Composable
internal fun SearchSuggestions(
    state: AppState,
    model: BiliPlayViewModel,
    onQuery: (String) -> Unit,
    onPlay: (Track) -> Unit,
) {

    LazyColumn {
        if (state.query.isBlank())
            items(state.searchHistory) { query ->
                ListItem(
                    onClick = {
                        onQuery(query)
                    },
                    content = { Text(query) },
                    leadingContent = { Icon(Icons.Default.History, null) },
                    trailingContent = {
                        IconButton(onClick = { model.deleteSearch(query) }) {
                            Icon(Icons.Default.Close, "删除此搜索记录")
                        }
                    },
                )
            }
        else {
            if (state.suggestions.isNotEmpty())
                item {
                    Text(
                        "搜索联想",
                        Modifier.padding(16.dp),
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
            items(state.suggestions) { query ->
                ListItem(
                    onClick = {
                        onQuery(query)
                    },
                    content = { Text(query) },
                    leadingContent = { Icon(Icons.Default.Search, null) },
                )
            }
            items(state.suggestionTracks, key = { it.bvid }) { track ->
                FeatureTrackRow(track, model) {
                    onPlay(track)
                }
            }
        }
    }
}
