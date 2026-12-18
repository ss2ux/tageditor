@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.ss2ux.tageditor

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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

/** 장르/아티스트 목록 정렬 */
private enum class BrowseSort { Recent, Name, Release }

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



/** 그룹에 속한 앨범 중 가장 최근에 추가된 앨범 (아트 기본 대표용) */
fun latestAlbumForTracks(albums: List<Album>, trackIds: Set<Long>): Album? =
    albumsForTrackIds(albums, trackIds).maxByOrNull { it.addedAt }

/** 앨범별 발매일 yyyyMMdd (ID3 TDRC 등, 캐시). 발매순 정렬용 */
fun loadAlbumReleaseDates(context: Context, albums: List<Album>): Map<String, Int> {
    val reader = ReleaseDateReader(context)
    val out = HashMap<String, Int>()
    for (a in albums) {
        var maxD = 0
        for (t in a.tracks.take(3)) {
            var modified = 0L
            try {
                val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, t.id)
                context.contentResolver.query(
                    uri, arrayOf(MediaStore.Audio.Media.DATE_MODIFIED), null, null, null
                )?.use { c ->
                    if (c.moveToFirst()) modified = c.getLong(0)
                }
                val d = reader.get(t.id, modified, t.uri)
                if (d > maxD) maxD = d
            } catch (_: Throwable) { }
        }
        out[a.key] = maxD
    }
    reader.save()
    return out
}

private fun groupAddedAt(albums: List<Album>): Long =
    albums.maxOfOrNull { it.addedAt } ?: 0L

private fun groupReleaseDate(albums: List<Album>, dates: Map<String, Int>): Int =
    albums.maxOfOrNull { dates[it.key] ?: 0 } ?: 0

@Composable
private fun BrowseSortButton(sort: BrowseSort, onSort: (BrowseSort) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val label = when (sort) {
        BrowseSort.Recent -> "최근 추가 순"
        BrowseSort.Name -> "이름 순"
        BrowseSort.Release -> "발매 순"
    }
    Box {
        TextButton(onClick = { open = true }) {
            Text("$label ▾", fontSize = 13.sp)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            listOf(
                BrowseSort.Recent to "최근 추가 순",
                BrowseSort.Name to "이름 순",
                BrowseSort.Release to "발매 순"
            ).forEach { (s, text) ->
                DropdownMenuItem(
                    text = { Text(text) },
                    onClick = {
                        open = false
                        onSort(s)
                    }
                )
            }
        }
    }
}

@Composable
private fun BrowseSearchSortBar(
    query: String,
    onQuery: (String) -> Unit,
    sort: BrowseSort,
    onSort: (BrowseSort) -> Unit,
    countText: String
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = onQuery,
            singleLine = true,
            label = { Text("검색") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onQuery("") }) {
                        Icon(Icons.Default.Clear, contentDescription = "지우기")
                    }
                }
            },
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(countText, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            BrowseSortButton(sort, onSort)
        }
        Text(
            "탭: 앨범 열기/닫기 · 길게: 대표아트/이름변경",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp, bottom = 4.dp)
        )
    }
}

/** 그룹 카드: 대표 아트 + 이름 (2열) */
@Composable
private fun GroupArtCard(
    name: String,
    subtitle: String,
    coverAlbum: Album?,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val ctx = LocalContext.current
    var bmp by remember(coverAlbum?.key, RefreshBus.tick.intValue) {
        mutableStateOf(coverAlbum?.let { ThumbCache.peek(it.key) })
    }
    LaunchedEffect(coverAlbum?.key, RefreshBus.tick.intValue) {
        if (coverAlbum != null) {
            bmp = ThumbCache.peek(coverAlbum.key) ?: ThumbCache.load(ctx, coverAlbum)
        } else bmp = null
    }
    Column(
        Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(4.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(8.dp))
                .background(
                    if (selected) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceVariant
                )
        ) {
            val b = bmp
            if (b != null) {
                Image(
                    bitmap = b.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Icon(
                    Icons.Default.MusicNote,
                    contentDescription = null,
                    modifier = Modifier.size(40.dp).align(Alignment.Center),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Text(
            name,
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp)
        )
        Text(
            subtitle,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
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
    val covers = rememberCoverStore()
    var mode by remember { mutableStateOf(ArtistBrowseMode.AlbumArtist) }
    var groups by remember { mutableStateOf<List<AlbumArtistGroup>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<AlbumArtistGroup?>(null) }
    var pickGroup by remember { mutableStateOf<AlbumArtistGroup?>(null) }
    var menuGroup by remember { mutableStateOf<AlbumArtistGroup?>(null) }
    var newName by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var sort by remember { mutableStateOf(BrowseSort.Recent) }
    var releaseDates by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    val gridState = rememberLazyGridState()
    val coverPrefix = when (mode) {
        ArtistBrowseMode.AlbumArtist -> "albumArtist"
        ArtistBrowseMode.Artist -> "artist"
    }
    // CoverStore.version 이 바뀌면 카드 다시 그림
    val coverVer = covers.version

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
        query = ""
        reload()
    }

    LaunchedEffect(albums) {
        releaseDates = withContext(Dispatchers.IO) { loadAlbumReleaseDates(ctx, albums) }
    }

    data class Row(
        val group: AlbumArtistGroup,
        val cover: Album?,
        val albums: List<Album>,
        val added: Long,
        val release: Int
    )

    val rows = remember(groups, albums, releaseDates, query, sort, coverVer, mode) {
        val q = query.trim().lowercase()
        val built = groups.map { g ->
            val als = albumsForTrackIds(albums, g.trackFull.keys)
            val sortedAls = when (sort) {
                BrowseSort.Recent -> als.sortedByDescending { it.addedAt }
                BrowseSort.Name -> als.sortedWith(nameComparator { it.name })
                BrowseSort.Release -> als.sortedWith(
                    compareByDescending<Album> { releaseDates[it.key] ?: 0 }.thenByDescending { it.addedAt }
                )
            }
            Row(
                group = g,
                cover = covers.pick("$coverPrefix:${g.name}", sortedAls),
                albums = sortedAls,
                added = groupAddedAt(als),
                release = groupReleaseDate(als, releaseDates)
            )
        }.filter { q.isEmpty() || it.group.name.lowercase().contains(q) }
        when (sort) {
            BrowseSort.Recent -> built.sortedByDescending { it.added }
            BrowseSort.Name -> built.sortedWith(nameComparator { it.group.name })
            BrowseSort.Release -> built.sortedWith(
                compareByDescending<Row> { it.release }.thenByDescending { it.added }
            )
        }
    }

    val expandedAlbums = remember(expanded, rows) {
        val name = expanded ?: return@remember emptyList()
        rows.find { it.group.name == name }?.albums ?: emptyList()
    }

    val showIndex = sort == BrowseSort.Name && query.isBlank()
    // 펼친 앨범 때문에 인덱스 위치가 어긋날 수 있어, 접힌 상태의 그룹만 기준으로 함
    val firstIdx = remember(rows, showIndex) {
        if (showIndex) firstIndexByLabel(rows.map { it.group.name }) else LinkedHashMap()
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
        BrowseSearchSortBar(
            query = query,
            onQuery = { query = it; expanded = null },
            sort = sort,
            onSort = { sort = it; expanded = null },
            countText = if (loading) "불러오는 중…" else "${rows.size}개"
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
        } else if (rows.isEmpty()) {
            Text(
                if (query.isNotBlank()) "검색 결과가 없어요." else "표시할 ${modeLabel}가 없어요.",
                modifier = Modifier.padding(16.dp)
            )
        } else {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                IndexScaffold(
                    labels = firstIdx.keys.toList(),
                    onSelect = { l ->
                        val i = firstIdx[l]
                        if (i != null) scope.launch { gridState.scrollToItem(i) }
                    },
                    modifier = Modifier.fillMaxSize(),
                    listState = gridState,
                    labelAt = { i ->
                        if (showIndex) rows.getOrNull(i)?.let { indexLabel(it.group.name) } ?: "" else ""
                    }
                ) {
                    LazyVerticalGrid(
                        state = gridState,
                        columns = GridCells.Fixed(2),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 12.dp, top = 4.dp, end = 28.dp, bottom = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        rows.forEach { row ->
                            val g = row.group
                            val open = expanded == g.name
                            item(key = "aa-c-${mode.name}-${g.name}") {
                                Box {
                                    GroupArtCard(
                                        name = g.name,
                                        subtitle = "곡 ${g.trackCount}개 · 앨범 ${row.albums.size}개",
                                        coverAlbum = row.cover,
                                        selected = open,
                                        onClick = { expanded = if (open) null else g.name },
                                        onLongClick = { menuGroup = g }
                                    )
                                    DropdownMenu(
                                        expanded = menuGroup?.name == g.name,
                                        onDismissRequest = { menuGroup = null }
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text("대표 앨범아트") },
                                            onClick = {
                                                menuGroup = null
                                                pickGroup = g
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("이름 변경") },
                                            onClick = {
                                                menuGroup = null
                                                editing = g
                                                newName = g.name
                                            }
                                        )
                                    }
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
                                            modifier = Modifier.padding(8.dp)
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
                }
            }
        }
        message?.let {
            Text(it, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(16.dp))
        }
    }

    pickGroup?.let { g ->
        val als = albumsForTrackIds(albums, g.trackFull.keys)
        val key = "$coverPrefix:${g.name}"
        CoverPickerDialog(
            title = "「${g.name}」 대표 앨범아트",
            albums = als.sortedByDescending { it.addedAt },
            currentKey = covers.pick(key, als)?.key,
            onPick = { a -> covers.set(key, a.key); pickGroup = null },
            onReset = { covers.clear(key); pickGroup = null },
            onDismiss = { pickGroup = null }
        )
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
    val covers = rememberCoverStore()
    var groups by remember { mutableStateOf<List<GenreGroup>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<GenreGroup?>(null) }
    var pickGroup by remember { mutableStateOf<GenreGroup?>(null) }
    var menuGroup by remember { mutableStateOf<GenreGroup?>(null) }
    var newName by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var sort by remember { mutableStateOf(BrowseSort.Recent) }
    var releaseDates by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    val gridState = rememberLazyGridState()
    val coverVer = covers.version

    fun reload() {
        scope.launch {
            loading = true
            groups = withContext(Dispatchers.IO) { queryGenreGroups(ctx, folders) }
            loading = false
        }
    }

    LaunchedEffect(folders) {
        expanded = null
        message = null
        query = ""
        reload()
    }

    LaunchedEffect(albums) {
        releaseDates = withContext(Dispatchers.IO) { loadAlbumReleaseDates(ctx, albums) }
    }

    data class Row(
        val group: GenreGroup,
        val cover: Album?,
        val albums: List<Album>,
        val added: Long,
        val release: Int
    )

    val rows = remember(groups, albums, releaseDates, query, sort, coverVer) {
        val q = query.trim().lowercase()
        val built = groups.map { g ->
            val als = albumsForTrackIds(albums, g.trackIds)
            val sortedAls = when (sort) {
                BrowseSort.Recent -> als.sortedByDescending { it.addedAt }
                BrowseSort.Name -> als.sortedWith(nameComparator { it.name })
                BrowseSort.Release -> als.sortedWith(
                    compareByDescending<Album> { releaseDates[it.key] ?: 0 }.thenByDescending { it.addedAt }
                )
            }
            Row(
                group = g,
                cover = covers.pick("genre:${g.name}", sortedAls),
                albums = sortedAls,
                added = groupAddedAt(als),
                release = groupReleaseDate(als, releaseDates)
            )
        }.filter { q.isEmpty() || it.group.name.lowercase().contains(q) }
        when (sort) {
            BrowseSort.Recent -> built.sortedByDescending { it.added }
            BrowseSort.Name -> built.sortedWith(nameComparator { it.group.name })
            BrowseSort.Release -> built.sortedWith(
                compareByDescending<Row> { it.release }.thenByDescending { it.added }
            )
        }
    }

    val expandedAlbums = remember(expanded, rows) {
        val name = expanded ?: return@remember emptyList()
        rows.find { it.group.name == name }?.albums ?: emptyList()
    }

    val showIndex = sort == BrowseSort.Name && query.isBlank()
    val firstIdx = remember(rows, showIndex) {
        if (showIndex) firstIndexByLabel(rows.map { it.group.name }) else LinkedHashMap()
    }

    Column(Modifier.fillMaxSize()) {
        Text(
            "장르",
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
        )
        BrowseSearchSortBar(
            query = query,
            onQuery = { query = it; expanded = null },
            sort = sort,
            onSort = { sort = it; expanded = null },
            countText = if (loading) "불러오는 중…" else "${rows.size}개"
        )
        if (loading) {
            CircularProgressIndicator(Modifier.padding(24.dp).align(Alignment.CenterHorizontally))
        } else if (rows.isEmpty()) {
            Text(
                if (query.isNotBlank()) "검색 결과가 없어요." else "표시할 장르가 없어요.",
                modifier = Modifier.padding(16.dp)
            )
        } else {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                IndexScaffold(
                    labels = firstIdx.keys.toList(),
                    onSelect = { l ->
                        val i = firstIdx[l]
                        if (i != null) scope.launch { gridState.scrollToItem(i) }
                    },
                    modifier = Modifier.fillMaxSize(),
                    listState = gridState,
                    labelAt = { i ->
                        if (showIndex) rows.getOrNull(i)?.let { indexLabel(it.group.name) } ?: "" else ""
                    }
                ) {
                    LazyVerticalGrid(
                        state = gridState,
                        columns = GridCells.Fixed(2),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 12.dp, top = 4.dp, end = 28.dp, bottom = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        rows.forEach { row ->
                            val g = row.group
                            val open = expanded == g.name
                            item(key = "gn-c-${g.name}") {
                                Box {
                                    GroupArtCard(
                                        name = g.name,
                                        subtitle = "곡 ${g.trackCount}개 · 앨범 ${row.albums.size}개",
                                        coverAlbum = row.cover,
                                        selected = open,
                                        onClick = { expanded = if (open) null else g.name },
                                        onLongClick = { menuGroup = g }
                                    )
                                    DropdownMenu(
                                        expanded = menuGroup?.name == g.name,
                                        onDismissRequest = { menuGroup = null }
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text("대표 앨범아트") },
                                            onClick = {
                                                menuGroup = null
                                                pickGroup = g
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("이름 변경") },
                                            onClick = {
                                                menuGroup = null
                                                editing = g
                                                newName = g.name
                                            }
                                        )
                                    }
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
                                            modifier = Modifier.padding(8.dp)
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
                }
            }
        }
        message?.let {
            Text(it, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(16.dp))
        }
    }

    pickGroup?.let { g ->
        val als = albumsForTrackIds(albums, g.trackIds)
        val key = "genre:${g.name}"
        CoverPickerDialog(
            title = "「${g.name}」 대표 앨범아트",
            albums = als.sortedByDescending { it.addedAt },
            currentKey = covers.pick(key, als)?.key,
            onPick = { a -> covers.set(key, a.key); pickGroup = null },
            onReset = { covers.clear(key); pickGroup = null },
            onDismiss = { pickGroup = null }
        )
    }

    editing?.let { g ->
        AlertDialog(
            onDismissRequest = { if (!busy) editing = null },
            title = { Text("장르 이름 변경") },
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




/** 자막이 한 곡도 없는 앨범 */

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
