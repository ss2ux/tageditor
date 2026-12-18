package com.ss2ux.tageditor

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class Track(
    val id: Long,
    val uri: Uri,
    val title: String,
    val trackNo: Int,
    val displayName: String,  // 파일 이름 (예: 곡.mp3)
    val durationMs: Long,
    /** MediaStore RELATIVE_PATH + 파일명 (스캔 known 키용). 예: Download/앨범/disc1/곡.mp3 */
    val relPath: String = ""
)

data class Album(
    val key: String,        // 목록에서 앨범을 구분하는 값
    val path: String,       // MediaStore RELATIVE_PATH (예: Download/앨범폴더/) — 하위폴더 묶기 시 상위 폴더
    val name: String,       // 앨범명 (폴더 이름 기준. Download/Music 바로 아래 낱개 곡만 앨범 태그 기준)
    val artist: String,     // 가장 많은 곡의 아티스트
    val addedAt: Long,      // 가장 최근 추가된 곡의 추가 시각(초)
    val tracks: List<Track>
)

private class Entry(val track: Track, val artist: String, val album: String, val added: Long)

private fun mostCommon(list: List<String>): String? =
    list.filter { it.isNotBlank() }
        .groupingBy { it }.eachCount()
        .maxByOrNull { it.value }?.key

/**
 * 하위 폴더 묶기 ON일 때: Download/Album/disc1/ → 그룹 경로 Download/Album/
 * (루트 바로 아래 1단계 폴더만 앨범 단위로 쓴다)
 */
private fun groupPathFor(path: String, folders: Set<String>, groupSubfolders: Boolean): Pair<String, Boolean> {
    val p = path.trimEnd('/')
    val isRoot = p in folders
    if (isRoot) return path to true
    if (!groupSubfolders) return path to false
    for (root in folders) {
        if (p == root) return path to true
        val prefix = "$root/"
        if (p.startsWith(prefix)) {
            val rest = p.removePrefix(prefix)
            val first = rest.substringBefore('/')
            if (first.isEmpty()) return path to true
            return "$root/$first/" to false
        }
    }
    return path to false
}

/**
 * 핵심: 파일을 하나도 열지 않고 MediaStore(안드로이드가 만들어 둔 미디어 DB)만 조회한다.
 * 그래서 곡이 수만 개여도 수십~수백 ms에 끝난다.
 *
 * folders: "Download", "Music" 처럼 최상위 폴더 이름들
 * groupSubfolders: true면 하위 폴더(disc1 등)를 상위 앨범 폴더 하나로 묶는다
 */
fun queryAlbums(context: Context, folders: Set<String>, groupSubfolders: Boolean = false): List<Album> {
    if (folders.isEmpty()) return emptyList()
    val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
    val cols = arrayOf(
        MediaStore.Audio.Media._ID,
        MediaStore.Audio.Media.TITLE,
        MediaStore.Audio.Media.ARTIST,
        MediaStore.Audio.Media.ALBUM,
        MediaStore.Audio.Media.TRACK,
        MediaStore.Audio.Media.RELATIVE_PATH,
        MediaStore.Audio.Media.DISPLAY_NAME,
        MediaStore.Audio.Media.DATE_ADDED,
        MediaStore.Audio.Media.DURATION
    )
    val selection = folders.joinToString(" OR ") { "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?" }
    val args = folders.map { "$it/%" }.toTypedArray()

    val groups = LinkedHashMap<String, MutableList<Entry>>()
    val groupPath = HashMap<String, String>()
    context.contentResolver.query(collection, cols, selection, args, null)?.use { c ->
        val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
        val iTitle = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
        val iArtist = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
        val iAlbum = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
        val iTrack = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
        val iPath = c.getColumnIndexOrThrow(MediaStore.Audio.Media.RELATIVE_PATH)
        val iName = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
        val iAdded = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
        val iDur = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
        while (c.moveToNext()) {
            val path = c.getString(iPath) ?: continue
            val id = c.getLong(iId)
            val artist = c.getString(iArtist)?.takeIf { it != "<unknown>" } ?: ""
            val album = c.getString(iAlbum)?.takeIf { it != "<unknown>" } ?: ""
            val displayName = c.getString(iName) ?: ""
            // 트랙번호가 1001처럼 (디스크*1000+트랙) 으로 저장된 경우 대비
            val trackNo = c.getInt(iTrack).let { if (it > 1000) it % 1000 else it }
            val track = Track(
                id = id,
                uri = ContentUris.withAppendedId(collection, id),
                title = NameCleaner.clean(c.getString(iTitle) ?: "").ifBlank { "(제목 없음)" },
                trackNo = trackNo,
                displayName = displayName,
                durationMs = c.getLong(iDur),
                relPath = path.trimEnd('/') + "/" + displayName
            )
            // 폴더 단위 = 앨범. 단, Download 바로 아래에 낱개로 있는 파일들은
            // 한 앨범으로 뭉치지 않도록 앨범 태그로 다시 나눈다.
            // 하위 폴더 묶기 ON이면 Download/Album/disc1/ 도 Download/Album/ 로 묶는다.
            val (gPath, isRoot) = groupPathFor(path, folders, groupSubfolders)
            val key = if (isRoot) "$gPath#$album" else gPath
            groups.getOrPut(key) { mutableListOf() }.add(Entry(track, artist, album, c.getLong(iAdded)))
            // 그룹 대표 경로는 상위(묶인) 경로로 고정
            groupPath[key] = gPath
        }
    }

    return groups.map { (key, rows) ->
        val path = groupPath[key] ?: ""
        val folderName = path.trimEnd('/').substringAfterLast('/')
        val tracks = rows.map { it.track }
            .sortedWith(compareBy<Track>({ it.trackNo }, { it.displayName.lowercase() }))
        // 목록의 앨범명 = 폴더명. 단, Download/Music 바로 아래 낱개 곡들은 폴더명이
        // "Download" 같은 이름이라 의미가 없으므로 앨범 태그(없으면 폴더명)를 쓴다.
        val isRootGroup = path.trimEnd('/') in folders
        val tagAlbum = mostCommon(rows.map { it.album }.filter { it !in folders })
        val albumName = if (isRootGroup) (tagAlbum ?: folderName) else folderName
        Album(
            key = key,
            path = path,
            name = NameCleaner.clean(albumName).ifBlank { albumName },
            artist = mostCommon(rows.map { it.artist }) ?: "알 수 없는 아티스트",
            addedAt = rows.maxOf { it.added },
            tracks = tracks
        )
    }.sortedByDescending { it.addedAt }   // 새로 받은 앨범이 맨 위
}

/** 화면에 보이는 앨범만 작은 썸네일을 읽어서 캐시한다 */
object ThumbCache {
    private val cache = LruCache<String, Bitmap>(250)
    private val missing = HashSet<String>()

    fun peek(key: String): Bitmap? = cache.get(key)

    /** 태그/앨범아트를 저장한 뒤 옛 썸네일을 버린다 */
    fun clear() {
        cache.evictAll()
        missing.clear()
    }

    suspend fun load(context: Context, album: Album): Bitmap? = withContext(Dispatchers.IO) {
        cache.get(album.key)?.let { return@withContext it }
        if (album.key in missing) return@withContext null
        for (t in album.tracks.take(3)) {
            try {
                val bmp = context.contentResolver.loadThumbnail(t.uri, Size(300, 300), null)
                cache.put(album.key, bmp)
                return@withContext bmp
            } catch (e: Exception) {
                // 이 곡에는 내장 앨범아트가 없음 -> 다음 곡 시도
            }
        }
        missing.add(album.key)
        null
    }
}

/** 상세 화면용 큰 앨범아트 (한 번에 몇 장만 캐시) */
object LargeArt {
    private val cache = LruCache<String, Bitmap>(3)

    fun peek(key: String): Bitmap? = cache.get(key)

    fun clear() = cache.evictAll()

    suspend fun load(context: Context, album: Album): Bitmap? = withContext(Dispatchers.IO) {
        cache.get(album.key)?.let { return@withContext it }
        for (t in album.tracks.take(5)) {
            try {
                val bmp = context.contentResolver.loadThumbnail(t.uri, Size(1000, 1000), null)
                cache.put(album.key, bmp)
                return@withContext bmp
            } catch (e: Exception) {
                // 이 곡에는 내장 앨범아트가 없음 -> 다음 곡 시도
            }
        }
        null
    }
}

fun formatTime(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}

/**
 * 삭제문구: 여기 적힌 문구는 트랙명·파일명 기반 제목에 남기지 않는다 (대소문자 구분 없음).
 * 문구를 더 지우고 싶으면 deletePhrases 에 추가하면 된다.
 */
object NameCleaner {
    val deletePhrases = listOf(
        ".mp3",
        "_有SE",     // 효과음 있음 표기 — 제목에서 자동 제거
        "有SE",
        "_SE있음",
        "SE있음"
    )

    fun clean(s: String): String {
        var r = s
        for (p in deletePhrases) r = r.replace(p, "", ignoreCase = true)
        // 제거 후 남은 중복 구분자·공백 정리
        r = r.replace(Regex("_{2,}"), "_")
        r = r.replace(Regex("\\s{2,}"), " ")
        r = r.replace(Regex("[_\\s]+$"), "")
        r = r.replace(Regex("^[_\\s]+"), "")
        return r.trim()
    }
}

/**
 * 아티스트 칸용 정리 (기존 동작).
 * "성우" 는 역할 표시라서 이름에 넣지 않는다.
 * 여러 명은 공백·/ 로 나눠 " / " 로 다시 잇는다.
 */
object ArtistCleaner {
    /** 이름 조각에서 빼 버릴 역할 단어 (필요하면 여기 추가) */
    val dropWords = listOf("성우")

    /** 한 이름 조각에서 역할 단어를 지운다. 빈 문자열이 되면 그 조각은 버린다. */
    fun cleanToken(token: String): String {
        var r = token.trim()
        for (w in dropWords) {
            if (w.isEmpty()) continue
            r = r.replace(w, "")
        }
        return r.trim()
    }

    /**
     * "A / B / 성우 / C" 또는 "성우A / B" 형태를 정리한다.
     * 구분자(공백·/)는 " / " 로 다시 맞춘다. 끝에 남은 구분자는 뺀다.
     */
    fun clean(s: String): String {
        if (s.isEmpty()) return s
        val tokens = ArrayList<String>()
        val sb = StringBuilder()
        fun flush() {
            if (sb.isEmpty()) return
            val t = cleanToken(sb.toString())
            if (t.isNotEmpty()) tokens.add(t)
            sb.setLength(0)
        }
        for (ch in s) {
            if (ch.isWhitespace() || ch == '/') flush() else sb.append(ch)
        }
        flush()
        return tokens.joinToString(" / ")
    }

    /**
     * 앨범 아티스트 전용: 중점 " · " 로만 여러 명을 나눈다.
     * 이름 안의 '/' 나 공백은 한 이름의 일부로 둔다.
     */
    fun cleanAlbumArtist(s: String): String {
        if (s.isEmpty()) return s
        return s.split(Regex("\\s*·\\s*"))
            .map { cleanToken(it) }
            .filter { it.isNotEmpty() }
            .joinToString(" · ")
    }
}
