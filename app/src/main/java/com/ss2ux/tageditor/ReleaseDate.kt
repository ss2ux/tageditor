package com.ss2ux.tageditor

import android.content.Context
import android.net.Uri
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * 발매일(연-월-일) 읽기.
 *
 * MediaStore 의 YEAR 열은 정수 연도 하나뿐이라 "2025-07-05" 같은 태그도 2025 로만 들어온다.
 * 그래서 같은 해의 앨범끼리는 월/일 순서가 뒤죽박죽이 된다.
 * 여기서는 MP3 의 ID3v2 태그(TDRC, TYER+TDAT, TDRL)를 직접 읽어 yyyyMMdd 정수로 돌려준다.
 *   - 20250705 = 2025년 7월 5일, 20250700 = 2025년 7월, 20250000 = 2025년만 있음, 0 = 모름
 *
 * 파일을 열어 읽는 건 곡마다 한 번뿐이다. (곡 id + 수정 시각) 으로 SharedPreferences 에 저장해 두고,
 * 파일이 수정되면(수정 시각이 바뀌면) 그 곡만 다시 읽는다.
 */
class ReleaseDateReader(private val context: Context) {

    private val prefs = context.getSharedPreferences("release_dates", Context.MODE_PRIVATE)
    private val cache = HashMap<String, Int>()
    private var dirty = false

    init {
        for ((k, v) in prefs.all) {
            if (k.startsWith(VER) && v is Int) cache[k] = v
        }
    }

    /** 곡 하나의 발매일 (yyyyMMdd). 모르면 0 */
    fun get(id: Long, modified: Long, uri: Uri): Int {
        val key = "$VER$id:$modified"
        cache[key]?.let { return it }
        val d = readFile(uri)
        cache[key] = d
        dirty = true
        return d
    }

    /** 새로 읽은 값이 있으면 저장 */
    fun save() {
        if (!dirty) return
        dirty = false
        // 수정된 파일의 옛 항목이 쌓이지 않게, 너무 커지면 비우고 다시 쌓는다
        if (cache.size > 40000) {
            prefs.edit().clear().apply()
            return
        }
        val e = prefs.edit()
        for ((k, v) in cache) e.putInt(k, v)
        e.apply()
    }

    private fun readFile(uri: Uri): Int {
        return try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                // 채널은 따로 닫지 않는다 (fd 는 pfd.use 가 닫는다)
                val ch = FileInputStream(pfd.fileDescriptor).channel
                parse(ch)
            } ?: 0
        } catch (e: Exception) {
            0
        }
    }

    // ------------------------------------------------------------------
    // ID3 읽기
    // ------------------------------------------------------------------

    private fun readAt(ch: FileChannel, pos: Long, n: Int): ByteArray? {
        if (n < 0 || pos < 0) return null
        val buf = ByteBuffer.allocate(n)
        var p = pos
        while (buf.hasRemaining()) {
            val r = ch.read(buf, p)
            if (r <= 0) return null
            p += r
        }
        return buf.array()
    }

    private fun syncsafe(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0x7F) shl 21) or ((b[o + 1].toInt() and 0x7F) shl 14) or
            ((b[o + 2].toInt() and 0x7F) shl 7) or (b[o + 3].toInt() and 0x7F)

    private fun be32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    private fun parse(ch: FileChannel): Int {
        val size = ch.size()
        val head = readAt(ch, 0, 10)
        var tdrc = ""
        var tdrl = ""
        var tyer = ""
        var tdat = ""
        var foundV2 = false

        if (head != null &&
            head[0].toInt() == 0x49 && head[1].toInt() == 0x44 && head[2].toInt() == 0x33
        ) {
            val major = head[3].toInt()
            val flags = head[5].toInt() and 0xFF
            val tagSize = syncsafe(head, 6)
            // v2.2 압축 태그, v2.2/2.3 의 태그 전체 unsynchronization 은 지원하지 않는다 (드묾)
            val supported = major in 2..4 &&
                !(major == 2 && (flags and 0x40) != 0) &&
                !(major <= 3 && (flags and 0x80) != 0)
            if (supported) {
                foundV2 = true
                val end = minOf(10L + tagSize, size)
                var pos = 10L
                if (major >= 3 && (flags and 0x40) != 0) {
                    // 확장 헤더 건너뛰기
                    val h = readAt(ch, pos, 4)
                    if (h != null) {
                        pos += if (major == 4) syncsafe(h, 0).toLong() else be32(h, 0).toLong() + 4
                    }
                }
                val hLen = if (major == 2) 6 else 10
                val idLen = if (major == 2) 3 else 4
                while (pos + hLen <= end) {
                    val h = readAt(ch, pos, hLen) ?: break
                    if (h[0].toInt() == 0) break   // 여기부터는 빈 공간(padding)
                    val rawId = String(h, 0, idLen, Charsets.ISO_8859_1)
                    val fsize = when (major) {
                        2 -> ((h[3].toInt() and 0xFF) shl 16) or ((h[4].toInt() and 0xFF) shl 8) or
                            (h[5].toInt() and 0xFF)
                        3 -> be32(h, 4)
                        else -> syncsafe(h, 4)
                    }
                    val dataPos = pos + hLen
                    if (fsize < 0 || dataPos + fsize > end) break
                    val key = if (major == 2) (V22[rawId] ?: rawId) else rawId
                    if (key in WANTED && fsize in 2..2048) {
                        val fflags = if (major >= 3) (h[9].toInt() and 0xFF) else 0
                        var skip = false
                        var off = 0
                        if (major == 4) {
                            if ((fflags and 0x0C) != 0) skip = true     // 압축/암호화
                            if ((fflags and 0x40) != 0) off += 1        // 그룹 식별
                            if ((fflags and 0x01) != 0) off += 4        // 데이터 길이 표시
                        } else if (major == 3) {
                            if ((fflags and 0xC0) != 0) skip = true     // 압축/암호화
                            if ((fflags and 0x20) != 0) off += 1        // 그룹 식별
                        }
                        if (!skip) {
                            val d = readAt(ch, dataPos, fsize)
                            if (d != null && off < d.size) {
                                val text = decode(d, off)
                                when (key) {
                                    "TDRC" -> if (tdrc.isEmpty()) tdrc = text
                                    "TDRL" -> if (tdrl.isEmpty()) tdrl = text
                                    "TYER" -> if (tyer.isEmpty()) tyer = text
                                    "TDAT" -> if (tdat.isEmpty()) tdat = text
                                }
                            }
                        }
                    }
                    pos = dataPos + fsize   // 그림(APIC) 같은 큰 프레임은 읽지 않고 건너뜀
                }
            }
        }

        if (foundV2) {
            val a = parseDate(tdrc)
            if (a != 0) return a
            val b = fromTyerTdat(tyer, tdat)
            if (b != 0) return b
            val c = parseDate(tdrl)
            if (c != 0) return c
            return 0
        }

        // ID3v2 가 없으면 파일 끝 ID3v1 의 연도(4글자)만이라도 읽는다
        if (size >= 128) {
            val t = readAt(ch, size - 128, 128)
            if (t != null && t[0].toInt() == 0x54 && t[1].toInt() == 0x41 && t[2].toInt() == 0x47) {
                val y = String(t, 93, 4, Charsets.ISO_8859_1).trim()
                return parseDate(y)
            }
        }
        return 0
    }

    private fun decode(d: ByteArray, off: Int): String {
        val enc = d[off].toInt() and 0xFF
        val start = off + 1
        if (start >= d.size) return ""
        val cs = when (enc) {
            1 -> Charsets.UTF_16        // BOM 으로 판단
            2 -> Charsets.UTF_16BE
            3 -> Charsets.UTF_8
            else -> Charsets.ISO_8859_1
        }
        val s = String(d, start, d.size - start, cs)
        return s.substringBefore('\u0000').trim().trimStart('\uFEFF')
    }

    private fun fromTyerTdat(tyer: String, tdat: String): Int {
        val y = parseDate(tyer)
        if (y == 0) return 0
        val t = tdat.trim()
        // TDAT 은 "DDMM" 4자리
        if (y % 10000 == 0 && t.length == 4 && t.all { it.isDigit() }) {
            val dd = t.substring(0, 2).toInt()
            val mm = t.substring(2, 4).toInt()
            if (mm in 1..12 && dd in 1..31) return y + mm * 100 + dd
        }
        return y
    }

    companion object {
        // 저장 형식이 바뀌면 숫자를 올려서 옛 저장값을 버린다
        private const val VER = "d1:"

        private val WANTED = setOf("TDRC", "TDRL", "TYER", "TDAT")

        private val V22 = mapOf("TYE" to "TYER", "TDA" to "TDAT")

        private val FULL8 = Regex("""^(\d{4})(\d{2})(\d{2})$""")
        private val PARTS = Regex("""^(\d{4})(?:[-./](\d{1,2})(?:[-./](\d{1,2}))?)?""")

        /**
         * "2025-07-05", "2025.7.5", "20250705", "2025-07-05T12:00", "2025-07", "2025" -> yyyyMMdd
         * 월/일이 없거나 이상하면 0 으로 채운다. 알아볼 수 없으면 0.
         */
        fun parseDate(raw: String): Int {
            val s = raw.trim()
            if (s.isEmpty()) return 0
            var y: Int
            var m = 0
            var d = 0
            val f = FULL8.find(s)
            if (f != null) {
                y = f.groupValues[1].toInt()
                m = f.groupValues[2].toInt()
                d = f.groupValues[3].toInt()
            } else {
                val p = PARTS.find(s) ?: return 0
                y = p.groupValues[1].toInt()
                m = p.groupValues[2].toIntOrNull() ?: 0
                d = p.groupValues[3].toIntOrNull() ?: 0
            }
            if (y < 1) return 0
            if (m !in 1..12) { m = 0; d = 0 }
            if (d !in 1..31) d = 0
            return y * 10000 + m * 100 + d
        }
    }
}
