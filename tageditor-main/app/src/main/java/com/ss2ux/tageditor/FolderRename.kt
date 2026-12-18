package com.ss2ux.tageditor

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 폴더 이름을 바꾼 뒤, 목록을 새로 읽고 나서 다시 열어야 할 앨범의 키 (목록 화면이 읽고 비운다) */
object ReopenRequest {
    @Volatile
    var key: String? = null
}

/** "저장할 때 폴더명도 바꾸기" 체크 상태를 기억한다 */
object FolderPrefs {
    private fun sp(c: Context) = c.getSharedPreferences("folder_rename", Context.MODE_PRIVATE)
    fun renameOnSave(c: Context): Boolean = sp(c).getBoolean("renameOnSave", false)
    fun setRenameOnSave(c: Context, v: Boolean) = sp(c).edit().putBoolean("renameOnSave", v).apply()
}

class FolderRenameResult(
    /** 성공하면 바뀐 앨범의 키(= 새 RELATIVE_PATH), 실패하면 null */
    val newKey: String?,
    val error: String?,
    /** 성공 시 부가 안내 (예: 길이 때문에 자름) */
    val note: String? = null
)

data class BuiltFolderName(
    val name: String,
    /** 파일시스템 길이 제한으로 제목을 잘랐으면 true (끝 RJ는 유지) */
    val truncated: Boolean
)

/**
 * 앨범이 들어 있는 폴더의 이름을 바꾼다. (모든 파일 액세스 권한이 있어야 한다)
 * 바꾼 뒤 옛 경로/새 경로의 곡들을 미디어 DB에 다시 스캔시켜서, 목록이 새 폴더를 바로 인식하게 한다.
 */
object FolderRename {

    /**
     * 한 구간 폴더명의 최대 UTF-8 바이트.
     * Linux/Android 일반 NAME_MAX=255 보다 조금 짧게 잡아 안전하게 둔다.
     */
    private const val MAX_NAME_BYTES = 240

    /** 폴더 이름에 쓸 수 없는/문제되는 글자를 전각으로 바꾸고 공백을 정리한다 */
    fun sanitize(raw: String): String {
        val sb = StringBuilder()
        for (c in raw) {
            sb.append(
                when (c) {
                    '?' -> '？'
                    '/' -> '／'
                    '\\' -> '＼'
                    ':' -> '：'
                    '*' -> '＊'
                    '"' -> '＂'
                    '<' -> '＜'
                    '>' -> '＞'
                    '|' -> '｜'
                    '\n', '\r', '\t' -> ' '
                    else -> c
                }
            )
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim().trimEnd('.', ' ')
    }

    private fun utf8Bytes(s: String): Int = s.toByteArray(Charsets.UTF_8).size

    /** maxBytes 이하가 되도록 끝에서부터 자른다 (문자 중간 바이트 깨짐 방지) */
    private fun truncateUtf8(s: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        if (utf8Bytes(s) <= maxBytes) return s
        var end = s.length
        while (end > 0 && utf8Bytes(s.substring(0, end)) > maxBytes) end--
        return s.substring(0, end).trimEnd(' ', '.', '　')
    }

    /**
     * 앨범 제목 + 공백 + RJ번호.
     * 파일시스템 길이 한도를 넘으면 **제목 끝만** 자르고, 끝의 RJ는 반드시 남긴다.
     */
    fun buildNameFitted(title: String, rj: String): BuiltFolderName {
        val t = sanitize(title)
        val code = rj.trim()
        if (t.isEmpty()) return BuiltFolderName("", false)

        val alreadyHas = code.isNotEmpty() && t.contains(code, ignoreCase = true)
        val full = if (alreadyHas || code.isEmpty()) t else "$t $code"
        if (utf8Bytes(full) <= MAX_NAME_BYTES) return BuiltFolderName(full, false)

        // RJ를 끝에 고정하고 제목만 줄인다
        if (code.isEmpty()) {
            val cut = truncateUtf8(t, MAX_NAME_BYTES)
            return BuiltFolderName(cut, cut != t)
        }
        val suffix = " $code"
        val suffixBytes = utf8Bytes(suffix)
        if (suffixBytes >= MAX_NAME_BYTES) {
            // RJ만으로도 한도를 넘는 극단 케이스 — RJ만 최대한 유지
            return BuiltFolderName(truncateUtf8(code, MAX_NAME_BYTES), true)
        }
        val maxTitle = MAX_NAME_BYTES - suffixBytes
        val titleCut = truncateUtf8(t, maxTitle)
        if (titleCut.isEmpty()) {
            return BuiltFolderName(code, true)
        }
        // 자른 제목에 이미 RJ가 남아 있으면 중복 붙이지 않음
        val name = if (titleCut.contains(code, ignoreCase = true)) titleCut else "$titleCut $code"
        return BuiltFolderName(name, true)
    }

    /** 앨범 제목 + 공백 + RJ번호. 제목에 이미 RJ번호가 들어 있으면 붙이지 않는다. 제목이 비면 "" */
    fun buildName(title: String, rj: String): String = buildNameFitted(title, rj).name

    /** 끝쪽에 붙은 RJ/코드와 그 앞 구분 공백·기호를 떼어 제목만 남긴다 */
    private fun stripTrailingCode(name: String, code: String): String {
        val s = sanitize(name)
        val idx = s.lastIndexOf(code, ignoreCase = true)
        if (idx < 0) return s
        // 코드 뒤에 의미 있는 글자가 더 있으면(중간 출현) 그대로 둔다
        if (idx + code.length < s.length && s.substring(idx + code.length).any { !it.isWhitespace() }) {
            return s
        }
        return s.substring(0, idx).trimEnd(' ', '-', '_', '·')
    }

    fun rename(context: Context, album: Album, newName: String): FolderRenameResult {
        val base = Environment.getExternalStorageDirectory()
        val rel = album.path.trimEnd('/')
        if ('/' !in rel) return FolderRenameResult(null, "Download/Music 바로 아래 곡은 폴더명을 바꿀 수 없어요")
        val oldDir = File(base, rel)
        if (!oldDir.isDirectory) return FolderRenameResult(null, "폴더를 찾을 수 없어요")
        val parent = oldDir.parentFile ?: return FolderRenameResult(null, "상위 폴더를 찾을 수 없어요")

        // 길이 초과 시 끝 RJ는 남기고 제목만 자름
        val extractedRj = RjSearch.extract(newName).orEmpty()
        val fitted = if (extractedRj.isNotEmpty()) {
            buildNameFitted(stripTrailingCode(newName, extractedRj), extractedRj)
        } else {
            val s = sanitize(newName)
            val cut = truncateUtf8(s, MAX_NAME_BYTES)
            BuiltFolderName(cut, cut != s)
        }
        val name = fitted.name
        val truncatedNote =
            if (fitted.truncated) "폴더명이 길어 자른 형태로 저장합니다." else null

        if (name.isEmpty()) return FolderRenameResult(null, "폴더명이 비어 있어요")
        if (name == oldDir.name) return FolderRenameResult(null, "이미 같은 이름이에요")
        val newDir = File(parent, name)
        if (newDir.exists() && !name.equals(oldDir.name, ignoreCase = true)) {
            return FolderRenameResult(null, "같은 이름의 폴더가 이미 있어요")
        }
        if (!oldDir.renameTo(newDir)) {
            return FolderRenameResult(null, "이름을 바꾸지 못했어요 (권한이나 이름을 확인해 주세요)")
        }

        // 옛 경로(사라진 항목 정리) + 새 경로(새 항목 등록)를 스캔하고 끝날 때까지 기다린다.
        // 하위 폴더 묶기 시 트랙이 disc1/ 등 하위에 있을 수 있으므로 relPath 기준으로 매핑한다.
        try {
            val paths = ArrayList<String>()
            val oldPrefix = rel + "/"
            val newRel = rel.substringBeforeLast('/') + "/" + name
            val newPrefix = newRel + "/"
            for (t in album.tracks) {
                val oldRelFile = if (t.relPath.isNotEmpty()) t.relPath else oldPrefix + t.displayName
                val newRelFile = if (oldRelFile.startsWith(oldPrefix)) {
                    newPrefix + oldRelFile.removePrefix(oldPrefix)
                } else {
                    newPrefix + t.displayName
                }
                paths.add(File(base, oldRelFile).absolutePath)
                paths.add(File(base, newRelFile).absolutePath)
            }
            if (paths.isNotEmpty()) {
                val latch = CountDownLatch(paths.size)
                MediaScannerConnection.scanFile(context, paths.toTypedArray(), null) { _, _ -> latch.countDown() }
                latch.await(30, TimeUnit.SECONDS)
            }
        } catch (e: Throwable) {
            // 스캔이 늦어져도 폴더 이름 변경 자체는 끝난 상태
        }

        val parentRel = rel.substringBeforeLast('/')
        return FolderRenameResult("$parentRel/$name/", null, truncatedNote)
    }
}
