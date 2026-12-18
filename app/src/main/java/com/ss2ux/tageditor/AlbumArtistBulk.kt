@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.ss2ux.tageditor

import android.content.ContentUris
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 아티스트 탭 화면의 하위 모드 (앨범 아티스트 / 아티스트) */
private enum class ArtistBrowseMode { AlbumArtist, Artist }

data class AlbumArtistGroup(
    val name: String,
    /** trackId → 현재 앨범 아티스트 전체 문자열 */
    val trackFull: Map<Long, String>
) {
    val trackCount: Int get() = trackFull.size
}

/** "A · B" / "A / B" / 단일 → 조각 목록 */
fun splitAlbumArtistParts(full: String): List<String> {
    val t = full.trim()
    if (t.isEmpty()) return emptyList()
    return when {
        " · " in t -> t.split(" · ").map { it.trim() }.filter { it.isNotEmpty() }
        " / " in t -> t.split(" / ").map { it.trim() }.filter { it.isNotEmpty() }
        else -> listOf(t)
    }
}

/** full 안에서 from 이름을 to 로 바꿈. 구분자는 원본 유지. 변화 없으면 null */
fun replaceAlbumArtistPart(full: String, from: String, to: String): String? {
    val t = full.trim()
    if (t.isEmpty()) return null
    val sep = when {
        " · " in t -> " · "
        " / " in t -> " / "
        else -> null
    }
    if (sep == null) {
        return if (t == from) to else null
    }
    val parts = t.split(sep).map { it.trim() }.filter { it.isNotEmpty() }
    var changed = false
    val next = parts.map {
        if (it == from) {
            changed = true
            to
        } else it
    }
    return if (changed) next.joinToString(sep) else null
}

fun queryAlbumArtistGroups(context: Context, folders: Set<String>): List<AlbumArtistGroup> {
    if (Build.VERSION.SDK_INT < 30 || folders.isEmpty()) return emptyList()
    // partName → (id → full)
    val map = LinkedHashMap<String, LinkedHashMap<Long, String>>()
    val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
    val cols = arrayOf(
        MediaStore.Audio.Media._ID,
        MediaStore.Audio.Media.ALBUM_ARTIST,
        MediaStore.Audio.Media.RELATIVE_PATH
    )
    val where = folders.joinToString(" OR ") { "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?" }
    val args = folders.map { "$it/%" }.toTypedArray()
    context.contentResolver.query(collection, cols, where, args, null)?.use { c ->
        val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
        val iAa = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ARTIST)
        while (c.moveToNext()) {
            val full = (c.getString(iAa) ?: "").trim()
            if (full.isEmpty() || full == "<unknown>") continue
            val id = c.getLong(iId)
            for (part in splitAlbumArtistParts(full)) {
                map.getOrPut(part) { LinkedHashMap() }[id] = full
            }
        }
    }
    return map.map { (name, tracks) ->
        AlbumArtistGroup(name, tracks)
    }.sortedBy { it.name.lowercase() }
}

/**
 * 일회성: 선택 폴더 안 곡의 앨범 아티스트(TPE2) 값을 장르(TCON)로 옮기고
 * 앨범 아티스트는 비운다. 이미 장르가 있으면 덮어쓴다.
 * mp3만 처리.
 */
fun moveAlbumArtistToGenre(context: Context, folders: Set<String>): String {
    if (Build.VERSION.SDK_INT < 30 || folders.isEmpty()) {
        return "Android 11 이상 · 폴더가 선택된 경우에만 사용할 수 있어요"
    }
    val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
    val cols = arrayOf(
        MediaStore.Audio.Media._ID,
        MediaStore.Audio.Media.ALBUM_ARTIST,
        MediaStore.Audio.Media.RELATIVE_PATH,
        MediaStore.Audio.Media.DISPLAY_NAME
    )
    val where = folders.joinToString(" OR ") { "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?" }
    val args = folders.map { "$it/%" }.toTypedArray()
    data class Item(val id: Long, val aa: String, val rel: String)
    val items = ArrayList<Item>()
    context.contentResolver.query(collection, cols, where, args, null)?.use { c ->
        val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
        val iAa = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ARTIST)
        val iPath = c.getColumnIndexOrThrow(MediaStore.Audio.Media.RELATIVE_PATH)
        val iName = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
        while (c.moveToNext()) {
            val full = (c.getString(iAa) ?: "").trim()
            if (full.isEmpty() || full == "<unknown>") continue
            val path = c.getString(iPath) ?: continue
            val name = c.getString(iName) ?: continue
            items.add(Item(c.getLong(iId), full, path + name))
        }
    }
    if (items.isEmpty()) return "옮길 앨범 아티스트가 있는 곡이 없어요"

    val base = Environment.getExternalStorageDirectory()
    val done = ArrayList<String>()
    val failed = ArrayList<String>()
    for (it in items) {
        val f = File(base, it.rel)
        try {
            if (!f.name.endsWith(".mp3", ignoreCase = true)) {
                failed.add("${f.name} (mp3만)")
                continue
            }
            Id3Writer.write(
                f,
                EditRequest(
                    trackIds = listOf(it.id),
                    genre = it.aa,
                    albumArtist = ""
                )
            )
            done.add(f.absolutePath)
        } catch (e: Throwable) {
            failed.add("${f.name} (${e.message ?: e.javaClass.simpleName})")
        }
    }
    if (done.isNotEmpty()) {
        try {
            val latch = CountDownLatch(done.size)
            MediaScannerConnection.scanFile(context, done.toTypedArray(), null) { _, _ -> latch.countDown() }
            latch.await(60, TimeUnit.SECONDS)
        } catch (_: Throwable) { }
    }
    return when {
        done.size == items.size -> "${done.size}곡 · 앨범 아티스트 → 장르로 이동 (앨범 아티스트 비움)"
        done.isNotEmpty() -> "${done.size}/${items.size}곡 반영 · 실패 ${failed.size}"
        else -> failed.firstOrNull() ?: "저장에 실패했어요"
    }
}

/** 곡마다 앨범 아티스트 문자열이 다를 수 있으므로 파일별로 기록 */
fun renameAlbumArtistPart(
    context: Context,
    from: String,
    to: String,
    trackFull: Map<Long, String>
): String {
    if (trackFull.isEmpty()) return "대상 곡이 없어요"
    val base = Environment.getExternalStorageDirectory()
    val done = ArrayList<String>()
    val failed = ArrayList<String>()
    for ((id, full) in trackFull) {
        val newFull = replaceAlbumArtistPart(full, from, to) ?: continue
        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
        var rel: String? = null
        context.contentResolver.query(
            uri,
            arrayOf(MediaStore.Audio.Media.RELATIVE_PATH, MediaStore.Audio.Media.DISPLAY_NAME),
            null, null, null
        )?.use { c ->
            if (c.moveToFirst()) {
                val path = c.getString(0) ?: ""
                val name = c.getString(1) ?: ""
                rel = path + name
            }
        }
        if (rel.isNullOrEmpty()) {
            failed.add("id=$id (경로 없음)")
            continue
        }
        val f = File(base, rel)
        try {
            if (!f.name.endsWith(".mp3", ignoreCase = true)) {
                failed.add("${f.name} (mp3만)")
                continue
            }
            Id3Writer.write(f, EditRequest(trackIds = listOf(id), albumArtist = newFull))
            done.add(f.absolutePath)
        } catch (e: Throwable) {
            failed.add("${f.name} (${e.message ?: e.javaClass.simpleName})")
        }
    }
    if (done.isNotEmpty()) {
        try {
            val latch = CountDownLatch(done.size)
            MediaScannerConnection.scanFile(context, done.toTypedArray(), null) { _, _ -> latch.countDown() }
            latch.await(30, TimeUnit.SECONDS)
        } catch (_: Throwable) { }
    }
    return when {
        done.size == trackFull.size -> "${done.size}곡 반영 ($from → $to)"
        done.isNotEmpty() -> "${done.size}/${trackFull.size}곡 반영 · 실패 ${failed.size}"
        else -> failed.firstOrNull() ?: "저장에 실패했어요"
    }
}

/** ARTIST(TPE1) 기준 · 앨범 아티스트와 동일하게 " · "/" / " 조각을 나눈다 */
fun queryArtistGroups(context: Context, folders: Set<String>): List<AlbumArtistGroup> {
    if (Build.VERSION.SDK_INT < 30 || folders.isEmpty()) return emptyList()
    val map = LinkedHashMap<String, LinkedHashMap<Long, String>>()
    val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
    val cols = arrayOf(
        MediaStore.Audio.Media._ID,
        MediaStore.Audio.Media.ARTIST,
        MediaStore.Audio.Media.RELATIVE_PATH
    )
    val where = folders.joinToString(" OR ") { "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?" }
    val args = folders.map { "$it/%" }.toTypedArray()
    context.contentResolver.query(collection, cols, where, args, null)?.use { c ->
        val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
        val iAr = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
        while (c.moveToNext()) {
            val full = (c.getString(iAr) ?: "").trim()
            if (full.isEmpty() || full == "<unknown>") continue
            val id = c.getLong(iId)
            for (part in splitAlbumArtistParts(full)) {
                map.getOrPut(part) { LinkedHashMap() }[id] = full
            }
        }
    }
    return map.map { (name, tracks) ->
        AlbumArtistGroup(name, tracks)
    }.sortedBy { it.name.lowercase() }
}

/** 곡마다 아티스트 문자열이 다를 수 있으므로 파일별로 기록 (TPE1) */
fun renameArtistPart(
    context: Context,
    from: String,
    to: String,
    trackFull: Map<Long, String>
): String {
    if (trackFull.isEmpty()) return "대상 곡이 없어요"
    val base = Environment.getExternalStorageDirectory()
    val done = ArrayList<String>()
    val failed = ArrayList<String>()
    for ((id, full) in trackFull) {
        val newFull = replaceAlbumArtistPart(full, from, to) ?: continue
        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
        var rel: String? = null
        context.contentResolver.query(
            uri,
            arrayOf(MediaStore.Audio.Media.RELATIVE_PATH, MediaStore.Audio.Media.DISPLAY_NAME),
            null, null, null
        )?.use { c ->
            if (c.moveToFirst()) {
                val path = c.getString(0) ?: ""
                val name = c.getString(1) ?: ""
                rel = path + name
            }
        }
        if (rel.isNullOrEmpty()) {
            failed.add("id=$id (경로 없음)")
            continue
        }
        val f = File(base, rel)
        try {
            if (!f.name.endsWith(".mp3", ignoreCase = true)) {
                failed.add("${f.name} (mp3만)")
                continue
            }
            Id3Writer.write(f, EditRequest(trackIds = listOf(id), artist = newFull))
            done.add(f.absolutePath)
        } catch (e: Throwable) {
            failed.add("${f.name} (${e.message ?: e.javaClass.simpleName})")
        }
    }
    if (done.isNotEmpty()) {
        try {
            val latch = CountDownLatch(done.size)
            MediaScannerConnection.scanFile(context, done.toTypedArray(), null) { _, _ -> latch.countDown() }
            latch.await(30, TimeUnit.SECONDS)
        } catch (_: Throwable) { }
    }
    return when {
        done.size == trackFull.size -> "${done.size}곡 반영 ($from → $to)"
        done.isNotEmpty() -> "${done.size}/${trackFull.size}곡 반영 · 실패 ${failed.size}"
        else -> failed.firstOrNull() ?: "저장에 실패했어요"
    }
}

/** track id 집합이 포함된 앨범 목록 (홈 목록 기준) */
fun albumsForTrackIds(albums: List<Album>, trackIds: Set<Long>): List<Album> {
    if (trackIds.isEmpty()) return emptyList()
    return albums.filter { a -> a.tracks.any { it.id in trackIds } }
        .sortedBy { it.name.lowercase() }
}

data class GenreGroup(
    val name: String,
    val trackIds: Set<Long>
) {
    val trackCount: Int get() = trackIds.size
}

fun queryGenreGroups(context: Context, folders: Set<String>): List<GenreGroup> {
    if (Build.VERSION.SDK_INT < 30 || folders.isEmpty()) return emptyList()
    val map = LinkedHashMap<String, HashSet<Long>>()
    val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
    val cols = arrayOf(
        MediaStore.Audio.Media._ID,
        MediaStore.Audio.Media.GENRE,
        MediaStore.Audio.Media.RELATIVE_PATH
    )
    val where = folders.joinToString(" OR ") { "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?" }
    val args = folders.map { "$it/%" }.toTypedArray()
    context.contentResolver.query(collection, cols, where, args, null)?.use { c ->
        val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
        val iG = c.getColumnIndexOrThrow(MediaStore.Audio.Media.GENRE)
        while (c.moveToNext()) {
            val raw = (c.getString(iG) ?: "").trim()
            if (raw.isEmpty() || raw == "<unknown>") continue
            val id = c.getLong(iId)
            for (part in splitAlbumArtistParts(raw)) {
                map.getOrPut(part) { HashSet() }.add(id)
            }
        }
    }
    return map.map { (name, ids) -> GenreGroup(name, ids) }
        .sortedBy { it.name.lowercase() }
}

fun renameGenrePart(
    context: Context,
    from: String,
    to: String,
    trackIds: Set<Long>
): String {
    if (trackIds.isEmpty()) return "대상 곡이 없어요"
    val base = Environment.getExternalStorageDirectory()
    val done = ArrayList<String>()
    val failed = ArrayList<String>()
    for (id in trackIds) {
        val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
        var rel: String? = null
        var oldGenre = ""
        context.contentResolver.query(
            uri,
            arrayOf(
                MediaStore.Audio.Media.RELATIVE_PATH,
                MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.GENRE
            ),
            null, null, null
        )?.use { c ->
            if (c.moveToFirst()) {
                val path = c.getString(0) ?: ""
                val name = c.getString(1) ?: ""
                rel = path + name
                oldGenre = (c.getString(2) ?: "").trim()
            }
        }
        if (rel.isNullOrEmpty()) {
            failed.add("id=$id (경로 없음)")
            continue
        }
        val newGenre = replaceAlbumArtistPart(oldGenre, from, to) ?: continue
        val f = File(base, rel)
        try {
            if (!f.name.endsWith(".mp3", ignoreCase = true)) {
                failed.add("${f.name} (mp3만)")
                continue
            }
            Id3Writer.write(f, EditRequest(trackIds = listOf(id), genre = newGenre))
            done.add(f.absolutePath)
        } catch (e: Throwable) {
            failed.add("${f.name} (${e.message ?: e.javaClass.simpleName})")
        }
    }
    if (done.isNotEmpty()) {
        try {
            val latch = CountDownLatch(done.size)
            MediaScannerConnection.scanFile(context, done.toTypedArray(), null) { _, _ -> latch.countDown() }
            latch.await(30, TimeUnit.SECONDS)
        } catch (_: Throwable) { }
    }
    return when {
        done.size == trackIds.size -> "${done.size}곡 반영 ($from → $to)"
        done.isNotEmpty() -> "${done.size}/${trackIds.size}곡 반영 · 실패 ${failed.size}"
        else -> failed.firstOrNull() ?: "저장에 실패했어요"
    }
}

/** 오디오 파일명과 짝인 자막 파일이 있는지 (txt/lrc/srt/vtt, name.ext.vtt 포함) */
fun audioHasSubtitle(audio: File): Boolean {
    val parent = audio.parentFile ?: return false
    val name = audio.name
    val base = name.substringBeforeLast('.', name)
    val exts = listOf("txt", "lrc", "srt", "vtt")
    for (ext in exts) {
        if (File(parent, "$base.$ext").isFile) return true
        if (File(parent, "$name.$ext").isFile) return true
    }
    return false
}

/** 자막이 한 곡도 없는 앨범 */
fun albumsMissingSubtitles(context: Context, albums: List<Album>): List<Album> {
    val base = Environment.getExternalStorageDirectory()
    return albums.filter { album ->
        val tracks = album.tracks
        if (tracks.isEmpty()) true
        else tracks.none { t ->
            val rel = if (t.relPath.isNotEmpty()) t.relPath else album.path + t.displayName
            audioHasSubtitle(File(base, rel))
        }
    }
}

@Composable
fun AlbumArtistBrowseScreen(
    folders: Set<String>,
    albums: List<Album>,
    onOpenAlbum: (Album) -> Unit,
    onDone: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(ArtistBrowseMode.AlbumArtist) }
    var groups by remember { mutableStateOf<List<AlbumArtistGroup>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<AlbumArtistGroup?>(null) }
    var newName by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val gridState = rememberLazyGridState()

    val modeLabel = when (mode) {
        ArtistBrowseMode.AlbumArtist -> "앨범 아티스트"
        ArtistBrowseMode.Artist -> "아티스트"
    }

    fun reload() {
        scope.launch {
            loading = true
            groups = withContext(Dispatchers.IO) {
                when (mode) {
                    ArtistBrowseMode.AlbumArtist -> queryAlbumArtistGroups(ctx, folders)
                    ArtistBrowseMode.Artist -> queryArtistGroups(ctx, folders)
                }
            }
            loading = false
        }
    }

    LaunchedEffect(folders, mode) {
        expanded = null
        message = null
        reload()
    }

    // 펼친 그룹의 앨범 (헤더+카드가 한 그리드에 들어가 스크롤바가 같이 반응)
    val expandedAlbums = remember(expanded, albums, groups) {
        val name = expanded ?: return@remember emptyList()
        val g = groups.find { it.name == name } ?: return@remember emptyList()
        albumsForTrackIds(albums, g.trackFull.keys)
    }

    Column(Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = mode.ordinal) {
            Tab(
                selected = mode == ArtistBrowseMode.AlbumArtist,
                onClick = { mode = ArtistBrowseMode.AlbumArtist },
                text = { Text("앨범 아티스트") }
            )
            Tab(
                selected = mode == ArtistBrowseMode.Artist,
                onClick = { mode = ArtistBrowseMode.Artist },
                text = { Text("아티스트") }
            )
        }
        Text(
            "탭: 앨범(아트) 열기/닫기 · 길게 누르기: 이름 변경",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp)
        )
        if (Build.VERSION.SDK_INT < 30) {
            Text(
                "Android 11 이상에서만 사용할 수 있어요.",
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(16.dp)
            )
        }
        if (loading) {
            CircularProgressIndicator(Modifier.padding(24.dp).align(Alignment.CenterHorizontally))
        } else if (groups.isEmpty()) {
            Text("표시할 ${modeLabel}가 없어요.", modifier = Modifier.padding(16.dp))
        } else {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Adaptive(150.dp),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 12.dp, top = 4.dp, end = 32.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    groups.forEach { g ->
                        val open = expanded == g.name
                        item(
                            key = "aa-h-${mode.name}-${g.name}",
                            span = { GridItemSpan(maxLineSpan) }
                        ) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .combinedClickable(
                                        onClick = { expanded = if (open) null else g.name },
                                        onLongClick = {
                                            editing = g
                                            newName = g.name
                                        }
                                    )
                                    .padding(horizontal = 4.dp, vertical = 10.dp)
                            ) {
                                Text(
                                    g.name,
                                    fontSize = 16.sp,
                                    fontWeight = if (open) FontWeight.Bold else FontWeight.Normal
                                )
                                Text(
                                    buildString {
                                        append("곡 ${g.trackCount}개")
                                        if (open) append(" · 앨범 ${expandedAlbums.size}개")
                                    },
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                HorizontalDivider(Modifier.padding(top = 8.dp))
                            }
                        }
                        if (open) {
                            if (expandedAlbums.isEmpty()) {
                                item(
                                    key = "aa-empty-${mode.name}-${g.name}",
                                    span = { GridItemSpan(maxLineSpan) }
                                ) {
                                    Text(
                                        "연결 앨범 없음 (홈에서 새로고침 후 다시 시도)",
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)
                                    )
                                }
                            } else {
                                items(
                                    expandedAlbums,
                                    key = { "aa-${mode.name}-${g.name}-${it.key}" }
                                ) { al ->
                                    AlbumCard(al, isNew = false) { onOpenAlbum(al) }
                                }
                            }
                        }
                    }
                }
                FastScrollbar(gridState, Modifier.align(Alignment.CenterEnd))
            }
        }
        message?.let {
            Text(it, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(16.dp))
        }
    }

    editing?.let { g ->
        AlertDialog(
            onDismissRequest = { if (!busy) editing = null },
            title = { Text("$modeLabel 이름 변경") },
            text = {
                Column {
                    Text(
                        "「${g.name}」이(가) 들어 있는 곡 ${g.trackCount}개에 적용됩니다.",
                        fontSize = 13.sp
                    )
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it },
                        label = { Text("새 이름") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && newName.trim().isNotEmpty() && newName.trim() != g.name,
                    onClick = {
                        val nn = newName.trim()
                        val currentMode = mode
                        busy = true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                when (currentMode) {
                                    ArtistBrowseMode.AlbumArtist ->
                                        renameAlbumArtistPart(ctx, g.name, nn, g.trackFull)
                                    ArtistBrowseMode.Artist ->
                                        renameArtistPart(ctx, g.name, nn, g.trackFull)
                                }
                            }
                            busy = false
                            editing = null
                            message = result
                            reload()
                            onDone()
                        }
                    }
                ) { Text(if (busy) "적용 중…" else "적용") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { editing = null }) { Text("취소") }
            }
        )
    }
}

@Composable
fun GenreBrowseScreen(
    folders: Set<String>,
    albums: List<Album>,
    onOpenAlbum: (Album) -> Unit,
    onDone: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var groups by remember { mutableStateOf<List<GenreGroup>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<GenreGroup?>(null) }
    var newName by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val gridState = rememberLazyGridState()

    fun reload() {
        scope.launch {
            loading = true
            groups = withContext(Dispatchers.IO) { queryGenreGroups(ctx, folders) }
            loading = false
        }
    }

    LaunchedEffect(folders) { reload() }

    val expandedAlbums = remember(expanded, albums, groups) {
        val name = expanded ?: return@remember emptyList()
        val g = groups.find { it.name == name } ?: return@remember emptyList()
        albumsForTrackIds(albums, g.trackIds)
    }

    Column(Modifier.fillMaxSize()) {
        Text(
            "장르",
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
        )
        Text(
            "탭: 앨범(아트) 열기/닫기 · 길게 누르기: 이름 변경",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
        )
        if (loading) {
            CircularProgressIndicator(Modifier.padding(24.dp).align(Alignment.CenterHorizontally))
        } else if (groups.isEmpty()) {
            Text("표시할 장르가 없어요.", modifier = Modifier.padding(16.dp))
        } else {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Adaptive(150.dp),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 12.dp, top = 4.dp, end = 32.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    groups.forEach { g ->
                        val open = expanded == g.name
                        item(
                            key = "gn-h-${g.name}",
                            span = { GridItemSpan(maxLineSpan) }
                        ) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .combinedClickable(
                                        onClick = { expanded = if (open) null else g.name },
                                        onLongClick = {
                                            editing = g
                                            newName = g.name
                                        }
                                    )
                                    .padding(horizontal = 4.dp, vertical = 10.dp)
                            ) {
                                Text(
                                    g.name,
                                    fontSize = 16.sp,
                                    fontWeight = if (open) FontWeight.Bold else FontWeight.Normal
                                )
                                Text(
                                    buildString {
                                        append("곡 ${g.trackCount}개")
                                        if (open) append(" · 앨범 ${expandedAlbums.size}개")
                                    },
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                HorizontalDivider(Modifier.padding(top = 8.dp))
                            }
                        }
                        if (open) {
                            if (expandedAlbums.isEmpty()) {
                                item(
                                    key = "gn-empty-${g.name}",
                                    span = { GridItemSpan(maxLineSpan) }
                                ) {
                                    Text(
                                        "연결 앨범 없음 (홈에서 새로고침 후 다시 시도)",
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)
                                    )
                                }
                            } else {
                                items(
                                    expandedAlbums,
                                    key = { "gn-${g.name}-${it.key}" }
                                ) { al ->
                                    AlbumCard(al, isNew = false) { onOpenAlbum(al) }
                                }
                            }
                        }
                    }
                }
                FastScrollbar(gridState, Modifier.align(Alignment.CenterEnd))
            }
        }
        message?.let {
            Text(it, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(16.dp))
        }
    }

    editing?.let { g ->
        AlertDialog(
            onDismissRequest = { if (!busy) editing = null },
            title = { Text("장르 이름 변경") },
            text = {
                Column {
                    Text("「${g.name}」이(가) 들어 있는 곡 ${g.trackCount}개에 적용됩니다.", fontSize = 13.sp)
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it },
                        label = { Text("새 이름") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && newName.trim().isNotEmpty() && newName.trim() != g.name,
                    onClick = {
                        val nn = newName.trim()
                        busy = true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                renameGenrePart(ctx, g.name, nn, g.trackIds)
                            }
                            busy = false
                            editing = null
                            message = result
                            reload()
                            onDone()
                        }
                    }
                ) { Text(if (busy) "적용 중…" else "적용") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { editing = null }) { Text("취소") }
            }
        )
    }
}

@Composable
fun MissingSubtitlesScreen(
    albums: List<Album>,
    onOpenAlbum: (Album) -> Unit
) {
    val ctx = LocalContext.current
    var missing by remember { mutableStateOf<List<Album>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    val gridState = rememberLazyGridState()

    LaunchedEffect(albums) {
        loading = true
        missing = withContext(Dispatchers.IO) { albumsMissingSubtitles(ctx, albums) }
        loading = false
    }

    Column(Modifier.fillMaxSize()) {
        Text(
            "미번역 (자막 없음)",
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
        )
        Text(
            "txt / lrc / srt / vtt (곡명.mp3.vtt 포함)가 없는 앨범",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
        )
        if (loading) {
            CircularProgressIndicator(Modifier.padding(24.dp).align(Alignment.CenterHorizontally))
        } else if (missing.isEmpty()) {
            Text("자막 없는 앨범이 없어요.", modifier = Modifier.padding(16.dp))
        } else {
            Text(
                "${missing.size}개 앨범",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 4.dp)
            )
            Box(Modifier.weight(1f).fillMaxWidth()) {
                LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Adaptive(150.dp),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 12.dp, top = 8.dp, end = 32.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    items(missing, key = { it.key }) { album ->
                        AlbumCard(album, isNew = false) { onOpenAlbum(album) }
                    }
                }
                FastScrollbar(gridState, Modifier.align(Alignment.CenterEnd))
            }
        }
    }
}
