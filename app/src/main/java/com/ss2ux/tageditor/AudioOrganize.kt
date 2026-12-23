package com.ss2ux.tageditor

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 앨범 폴더 안의 하위 폴더에 흩어진 음원(+짝 자막)을 가장 바깥 앨범 폴더로 모은다.
 *
 * 규칙:
 *  - 음원: 하위 폴더 → 앨범 폴더로 **이동**
 *  - 짝 자막은 **이름이 엄격히 일치**할 때만 (부분 일치·비슷함만으로는 안 됨)
 *      · `track.mp3` + `track.vtt` / `track.srt` / `track.lrc`
 *      · `track.mp3` + `track.mp3.vtt` (이중 확장자)
 *      · `@@1.mp3` 에 `@@1_No SE.mp3.vtt` 는 **짝 아님**
 *      · `.txt` 는 대상에서 제외 (다른 폴더 메모/대본 오인 방지)
 *  - 같은 폴더 짝 자막: **이동**
 *  - 자막만 있는 폴더: 위에서 옮긴(또는 앨범에 이미 있는) 음원과 짝이 되고,
 *    앨범에 같은 이름 파일이 없을 때만 **복사**
 */
object AudioOrganize {

    private val AUDIO_EXT = setOf(
        "mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "wma", "m4b", "mka"
    )
    // .txt 제외 — 메모/대본이 자막으로 딸려 오는 경우 방지
    private val SUB_EXT = setOf("srt", "vtt", "lrc")

    /**
     * 음원 파일명과 자막 파일명이 짝인지.
     * 줄기를 **정확히** 같게 요구한다 (접두/부분 일치 불가).
     */
    fun isPairedSub(audioFileName: String, subFileName: String): Boolean {
        val a = audioFileName.lowercase()
        val s = subFileName.lowercase()
        if ('.' !in a || '.' !in s) return false
        val aExt = a.substringAfterLast('.')
        val sExt = s.substringAfterLast('.')
        if (aExt !in AUDIO_EXT || sExt !in SUB_EXT) return false
        val aStem = a.substringBeforeLast('.')          // track
        val sBase = s.substringBeforeLast('.')          // track  또는  track.mp3
        // track.vtt / track.srt …
        if (sBase == aStem) return true
        // track.mp3.vtt
        if (sBase == a) return true
        return false
    }

    /** 여러 음원 중 하나라도 짝이면 true */
    fun isPairedWithAny(audioNames: Collection<String>, subFileName: String): Boolean =
        audioNames.any { isPairedSub(it, subFileName) }

    /** 같은 폴더에 이 음원과 짝인 자막(srt/vtt/lrc)이 있는지 */
    fun hasPairedSubtitle(audioFile: File): Boolean {
        if (!audioFile.isFile) return false
        val parent = audioFile.parentFile ?: return false
        val name = audioFile.name
        val siblings = parent.listFiles() ?: return false
        return siblings.any { it.isFile && isPairedSub(name, it.name) }
    }

    class Result(
        val movedAudio: Int,
        /** 음원과 함께 이동한 자막 */
        val movedSub: Int,
        /** 자막 전용 폴더에서 복사한 자막 */
        val copiedSub: Int = 0,
        val failed: List<String>,
        val error: String? = null
    ) {
        val ok: Boolean get() = error == null && failed.isEmpty()
    }

    /** 이 앨범에 하위 폴더에 있는 음원이 하나라도 있으면 true */
    fun needsOrganize(album: Album): Boolean {
        val root = album.path.trimEnd('/').lowercase() + "/"
        for (t in album.tracks) {
            val rel = t.relPath.ifEmpty { album.path + t.displayName }
            val norm = rel.replace('\\', '/').lowercase()
            if (!norm.startsWith(root)) continue
            val rest = norm.removePrefix(root)
            if ('/' in rest) return true
        }
        return false
    }

    /**
     * album.path (= Download/앨범명/) 기준으로 하위 폴더 파일들을 바깥으로 옮긴다.
     * 모든 파일 접근 권한이 필요하다.
     */
    fun flatten(context: Context, album: Album): Result {
        val base = Environment.getExternalStorageDirectory()
        val relAlbum = album.path.trimEnd('/')
        if (relAlbum.isEmpty() || '/' !in relAlbum) {
            return Result(0, 0, 0, emptyList(), "Download/Music 바로 아래 낱개 곡은 정리할 폴더가 없어요")
        }
        val albumDir = File(base, relAlbum)
        if (!albumDir.isDirectory) {
            return Result(0, 0, 0, emptyList(), "앨범 폴더를 찾을 수 없어요")
        }

        // true = 이동(음원), false = 복사만(자막 · 원본 유지)
        val jobs = ArrayList<Triple<File, File, Boolean>>()
        val scheduled = HashSet<String>() // 이미 처리하기로 한 원본 경로
        val reservedDest = HashSet<String>() // 이번에 쓸 대상 파일명 (아직 디스크에 없을 수 있음)
        val failed = ArrayList<String>()

        fun schedule(src: File, dest: File, move: Boolean) {
            val key = src.absolutePath
            if (key in scheduled) return
            if (src.absolutePath == dest.absolutePath) return
            scheduled.add(key)
            reservedDest.add(dest.name.lowercase())
            jobs.add(Triple(src, dest, move))
        }

        fun uniqueDest(dir: File, fileName: String): File {
            val dot = fileName.lastIndexOf('.')
            val stem = if (dot > 0) fileName.substring(0, dot) else fileName
            val ext = if (dot > 0) fileName.substring(dot) else ""
            var n = 1
            while (true) {
                val name = if (n == 1) fileName else "${stem}_$n$ext"
                val dest = File(dir, name)
                if (!dest.exists() && name.lowercase() !in reservedDest) return dest
                n++
            }
        }

        // 앨범 루트에 이미 있는 음원 + 이번 정리로 옮길 음원 이름 (자막 짝 판정용)
        val knownAudioNames = linkedSetOf<String>()
        albumDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.substringAfterLast('.', "").lowercase() in AUDIO_EXT) {
                knownAudioNames.add(f.name)
            }
        }

        // 1) 음원 폴더: 음원 이동 + 엄격히 짝인 자막만 이동
        // 2) 자막 전용 폴더: knownAudioNames 와 짝인 것만, 이름 충돌 없을 때 복사
        fun walkAudioFolders(dir: File) {
            val list = dir.listFiles() ?: return
            val files = list.filter { it.isFile }
            val dirs = list.filter { it.isDirectory && !it.name.startsWith(".") }

            if (dir != albumDir) {
                val audios = files.filter {
                    it.name.substringAfterLast('.', "").lowercase() in AUDIO_EXT
                }
                val subs = files.filter {
                    it.name.substringAfterLast('.', "").lowercase() in SUB_EXT
                }
                if (audios.isNotEmpty()) {
                    val audioNames = audios.map { it.name }
                    for (audio in audios) {
                        schedule(audio, uniqueDest(albumDir, audio.name), move = true)
                        knownAudioNames.add(audio.name)
                    }
                    for (sub in subs) {
                        if (isPairedWithAny(audioNames, sub.name)) {
                            schedule(sub, uniqueDest(albumDir, sub.name), move = true)
                        }
                    }
                }
            }
            for (d in dirs) walkAudioFolders(d)
        }

        fun walkSubOnlyFolders(dir: File) {
            val list = dir.listFiles() ?: return
            val files = list.filter { it.isFile }
            val dirs = list.filter { it.isDirectory && !it.name.startsWith(".") }

            if (dir != albumDir) {
                val audios = files.filter {
                    it.name.substringAfterLast('.', "").lowercase() in AUDIO_EXT
                }
                val subs = files.filter {
                    it.name.substringAfterLast('.', "").lowercase() in SUB_EXT
                }
                // 음원이 없는 폴더만
                if (audios.isEmpty() && subs.isNotEmpty()) {
                    for (sub in subs) {
                        if (!isPairedWithAny(knownAudioNames, sub.name)) continue
                        val lower = sub.name.lowercase()
                        if (lower in reservedDest) continue
                        val dest = File(albumDir, sub.name)
                        if (dest.exists()) continue
                        schedule(sub, dest, move = false)
                    }
                }
            }
            for (d in dirs) walkSubOnlyFolders(d)
        }

        walkAudioFolders(albumDir)
        walkSubOnlyFolders(albumDir)

        if (jobs.isEmpty()) {
            return Result(0, 0, 0, emptyList(), null)
        }

        var movedAudio = 0
        var movedSub = 0
        var copiedSub = 0
        val scanPaths = ArrayList<String>()

        for ((src, dest, move) in jobs) {
            try {
                if (src.absolutePath == dest.absolutePath) continue
                val ext = src.name.substringAfterLast('.', "").lowercase()
                if (move) {
                    // 이동 (rename 실패 시 복사 후 원본 삭제)
                    val ok = src.renameTo(dest)
                    if (!ok) {
                        src.copyTo(dest, overwrite = false)
                        if (!src.delete()) {
                            dest.delete()
                            failed.add(src.name)
                            continue
                        }
                    }
                    if (ext in AUDIO_EXT) movedAudio++ else movedSub++
                    scanPaths.add(src.absolutePath)
                    scanPaths.add(dest.absolutePath)
                } else {
                    // 자막 전용 폴더: 복사만 (원본·폴더 유지)
                    src.copyTo(dest, overwrite = false)
                    copiedSub++
                    scanPaths.add(dest.absolutePath)
                }
            } catch (e: Exception) {
                failed.add("${src.name} (${e.message ?: e.javaClass.simpleName})")
            }
        }

        // 빈 하위 폴더 정리 (깊은 것부터).
        // 자막만 복사한 폴더는 원본이 남아 삭제되지 않는다.
        fun deleteEmpty(dir: File) {
            if (dir == albumDir) return
            val children = dir.listFiles() ?: return
            for (c in children) {
                if (c.isDirectory) deleteEmpty(c)
            }
            val left = dir.listFiles()
            if (left != null && left.isEmpty()) {
                dir.delete()
            }
        }
        albumDir.listFiles()?.filter { it.isDirectory }?.forEach { deleteEmpty(it) }

        if (scanPaths.isNotEmpty()) {
            try {
                val latch = CountDownLatch(scanPaths.size)
                MediaScannerConnection.scanFile(
                    context,
                    scanPaths.toTypedArray(),
                    null
                ) { _, _ -> latch.countDown() }
                latch.await(60, TimeUnit.SECONDS)
            } catch (_: Throwable) {
            }
        }

        return Result(movedAudio, movedSub, copiedSub, failed)
    }
}
