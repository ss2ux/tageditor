package com.ss2ux.tageditor

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.view.inputmethod.InputMethodManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.time.YearMonth

/**
 * 수정 화면에서 "저장"을 눌렀을 때 만들어지는 요청.
 * null 인 항목 = 바꾸지 않음 (6단계의 태그 쓰기가 이걸 받아서 처리한다).
 * year: "" = 지우기, "2026" 또는 "2026.11.04" 형식
 * trackNo: 0 = 0번 트랙으로 저장, 음수(-1) = 지우기
 */
data class EditRequest(
    val trackIds: List<Long>,
    val title: String? = null,
    val trackNo: Int? = null,
    val album: String? = null,
    val artist: String? = null,
    val albumArtist: String? = null,
    val year: String? = null,
    val genre: String? = null,
    val artJpeg: ByteArray? = null,  // 1500x1500 JPEG
    val renameFolder: String? = null // 저장 후 앨범 폴더를 이 이름으로 바꿈 (null = 안 바꿈)
) {
    fun changedNames(): List<String> = buildList {
        if (title != null) add("트랙명")
        if (trackNo != null) add("트랙번호")
        if (album != null) add("앨범")
        if (artist != null) add("아티스트")
        if (albumArtist != null) add("앨범 아티스트")
        if (year != null) add("연도")
        if (genre != null) add("장르")
        if (artJpeg != null) add("앨범아트")
    }
}

// 폴더명 끝의 RJ/DLJ 번호(및 숫자 뒤 접미사 -CHS-mp3 등)는 앨범명 기본값에서 뺀다.
// 예: "제목 RJ123456", "[DLJ-00000000]", "… DLJ-00000000-CHS-mp3"
private val rjTail = Regex(
    """[\s_\-]*[\[(（【]?\s*(?:RJ|DLJ-?)\d{6,}(?:[-_][A-Za-z0-9]+)*\s*[\])）】]?\s*$""",
    RegexOption.IGNORE_CASE
)

private fun stripRj(name: String): String {
    var r = name.trim()
    while (true) {
        val n = rjTail.replace(r, "").trim()
        if (n == r) break
        r = n
    }
    return r.ifBlank { name }   // 폴더명이 RJ번호뿐이면 그대로 둔다
}

// ----------------------------------------------------------------------
// 연도 입력: 숫자만 입력하면 점이 자동으로 들어간다 (20261104 -> 2026.11.04)
// 내부에는 숫자만 저장하고, 화면에만 점을 끼워서 보여준다.
// ----------------------------------------------------------------------

private class YearVisualTransformation : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val d = text.text
        val sb = StringBuilder()
        for (i in d.indices) {
            if (i == 4 || i == 6) sb.append('.')
            sb.append(d[i])
        }
        val mapping = object : OffsetMapping {
            override fun originalToTransformed(offset: Int): Int =
                if (offset <= 4) offset else if (offset <= 6) offset + 1 else offset + 2

            override fun transformedToOriginal(offset: Int): Int {
                val o = if (offset <= 4) offset else if (offset <= 7) offset - 1 else offset - 2
                return o.coerceIn(0, d.length)
            }
        }
        return TransformedText(AnnotatedString(sb.toString()), mapping)
    }
}

/** 숫자 4자리(yyyy) 또는 8자리(yyyymmdd, 실제 있는 날짜)만 허용. 비어 있는 것도 허용(지우기) */
private fun isValidYear(d: String): Boolean {
    if (d.isEmpty()) return true
    if (d.length != 4 && d.length != 8) return false
    val y = d.substring(0, 4).toInt()
    if (y < 1000) return false
    if (d.length == 4) return true
    val m = d.substring(4, 6).toInt()
    val day = d.substring(6, 8).toInt()
    if (m !in 1..12) return false
    return day in 1..YearMonth.of(y, m).lengthOfMonth()
}

private fun formatYear(d: String): String =
    if (d.length == 8) "${d.substring(0, 4)}.${d.substring(4, 6)}.${d.substring(6, 8)}" else d

// ----------------------------------------------------------------------
// 수정 화면 (전체 화면)
// ----------------------------------------------------------------------

/**
 * track == null  -> 앨범 모드: 앨범 전체 곡에 일괄 적용
 * track != null  -> 트랙 모드: 그 곡에만 적용 (트랙명, 트랙번호 입력칸이 추가됨)
 *
 * 값이 곡마다 다른 항목(여러 값)은 빈칸으로 시작하고, 비워 두면 "변경 안 함"이다.
 * 단 장르는 예외: 항상 빈칸으로 시작하고, 비운 채 저장하면 모든 곡의 장르를 지운다.
 * 앨범명은 RJ번호를 뺀 값(또는 폴더명)을 보여 주고, 실제 태그와 다르면 저장할 때 전 곡에 써 넣는다.
 */
@Composable
fun EditScreen(
    album: Album,
    tags: AlbumTags,
    track: Track?,
    currentArt: Bitmap?,
    onClose: () -> Unit,
    onSave: (EditRequest) -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // 기기 장르 목록 (다중 장르 추천용). 수정 화면을 열 때 한 번 읽는다.
    var deviceGenres by remember { mutableStateOf(GenreIndex.names) }
    LaunchedEffect(Unit) {
        deviceGenres = withContext(Dispatchers.IO) { GenreIndex.load(ctx) }
    }
    val trackMode = track != null
    val tTag = track?.let { tags.perTrack[it.id] }

    // 시작값
    // 트랙명: 태그에 제목이 있으면 그 값, 없으면 파일명(삭제문구 .mp3 제외)을 그대로 보여준다.
    // 비교 기준(iTitle)은 처음 보여준 값이라, 건드리지 않으면 트랙명 태그는 바뀌지 않는다.
    val fileTitle = NameCleaner.clean(track?.displayName ?: "")
    val rawTitle = tTag?.title ?: ""
    val iTitle = if (rawTitle.isBlank()) NameCleaner.clean(track?.displayName ?: "") else rawTitle
    val startTitle = if (rawTitle.isBlank()) iTitle else NameCleaner.clean(rawTitle)
    val iTrackNo = if (tTag != null && tTag.hasTrackNo) tTag.trackNo.toString() else ""
    // 앨범명 기본값: 태그가 비어 있거나 곡마다 다르면 폴더명을 넣어 둔다
    val folderName = remember(album) {
        val p = album.path.trimEnd('/')
        if ('/' !in p) "" else stripRj(p.substringAfterLast('/'))   // Download/Music 바로 아래 낱개 곡은 폴더명 없음
    }
    // 실제 태그에 들어 있는 앨범명 (앨범 모드에서 곡마다 다르면 ""). 바뀌었는지는 이 값과 비교한다.
    val tagAlbum = if (trackMode) (tTag?.album ?: "") else if (tags.album.mixed) "" else tags.album.value
    // 화면에 처음 보여 줄 값: 앨범 모드에서는 RJ번호를 뺀 값, 비어 있거나 곡마다 다르면 폴더명
    // (보여 주는 값이 실제 태그와 다르면 "바뀐 것"으로 쳐서 저장할 때 모든 곡에 실제로 써 넣는다)
    // 폴더명 바꾸기(앨범 모드, RJ 폴더일 때만): 폴더의 RJ번호와 "폴더에 한 앨범만 있는지"를 본다
    val rawFolderName = remember(album) {
        val p = album.path.trimEnd('/')
        if ('/' !in p) "" else p.substringAfterLast('/')
    }
    val rjCode = remember(rawFolderName) { RjSearch.extract(rawFolderName) }
    val canRenameFolder = !trackMode && rjCode != null && rawFolderName.isNotBlank()
    var renameChecked by remember { mutableStateOf(FolderPrefs.renameOnSave(ctx)) }
    val iAlbum = NameCleaner.clean(if (trackMode) tagAlbum else stripRj(tagAlbum).ifBlank { folderName })
    val iArtist = if (trackMode) (tTag?.artist ?: "") else if (tags.artist.mixed) "" else tags.artist.value
    val iAlbumArtist =
        if (trackMode) (tTag?.albumArtist ?: "") else if (tags.albumArtist.mixed) "" else tags.albumArtist.value
    // 장르: 파일에 있는 값을 그대로 보여 준다. 곡마다 다르면 빈칸 + mixed 표시.
    // 사용자가 비우고 저장할 때만 장르 프레임을 삭제한다.
    val iGenre =
        if (trackMode) (tTag?.genre ?: "") else if (tags.genre.mixed) "" else tags.genre.value
    val genreHas = if (trackMode) !(tTag?.genre).isNullOrBlank() else (tags.genre.value.isNotBlank() || tags.genre.mixed)
    val mGenre = !trackMode && tags.genre.mixed
    val iYear = (if (trackMode) (tTag?.year ?: "") else if (tags.year.mixed) "" else tags.year.value)
        .filter { it.isDigit() }.take(8)

    // 새로 추가한 곡처럼 이 곡의 값이 비어 있으면, 앨범에서 가장 많은 값(다수값)을 자동으로 채운다.
    // (Agg.value 는 곡마다 값이 달라도 "가장 많은 값"이 들어 있다)
    val albumArtistMajor = if (trackMode) tags.albumArtist.value.trim() else ""
    val artistMajor = if (trackMode) tags.artist.value.trim() else ""
    val yearMajor = if (trackMode) tags.year.value.filter { it.isDigit() }.take(8) else ""
    val autoArtist = if (trackMode && iArtist.isBlank()) artistMajor else ""
    val autoAlbumArtist = if (trackMode && iAlbumArtist.isBlank()) albumArtistMajor else ""
    val autoYear = if (trackMode && iYear.isBlank()) yearMajor else ""
    val autoFilledNames = buildList {
        if (autoArtist.isNotEmpty()) add("아티스트")
        if (autoAlbumArtist.isNotEmpty()) add("앨범 아티스트")
        if (autoYear.isNotEmpty()) add("연도")
    }

    val mAlbum = !trackMode && tags.album.mixed && iAlbum.isBlank()
    val mArtist = !trackMode && tags.artist.mixed
    val mAlbumArtist = !trackMode && tags.albumArtist.mixed
    val mYear = !trackMode && tags.year.mixed

    // 입력 중인 값
    // 처음부터 전체가 선택된 상태로 열어서, 바로 타이핑하면 통째로 바뀌고 방향키/탭으로 일부만 고칠 수도 있다
    var titleTv by remember { mutableStateOf(TextFieldValue(startTitle, TextRange(0, startTitle.length))) }
    val title = titleTv.text
    val titleFocus = remember { FocusRequester() }
    var titleRect by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    // 앨범명도 DeepL/Google 번역 메뉴 사용 (트랙명과 동일 툴바)
    var albumTv by remember { mutableStateOf(TextFieldValue(iAlbum, TextRange(0, iAlbum.length))) }
    val albumText = albumTv.text
    val view = LocalView.current
    val toolbar = remember(view) { TranslateTextToolbar(view) }
    val clipboard = LocalClipboardManager.current

    // ---- DeepL / Google 번역 ----
    // PROCESS_TEXT 결과 또는 (번역 시작 이후 바뀐) 클립보드로 선택 구간을 교체한다.
    // 예전에 복사해 둔 클립보드는 시작 시점 스냅샷과 같으면 무시한다.
    var translateRange by remember { mutableStateOf<TextRange?>(null) }
    var translateSource by remember { mutableStateOf<String?>(null) }
    var clipboardAtLaunch by remember { mutableStateOf<String?>(null) }

    fun readClipboardSys(): String? {
        return try {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip ?: return null
            if (clip.itemCount <= 0) return null
            clip.getItemAt(0).coerceToText(ctx)?.toString()?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    // 번역 대상: title | album
    var translateField by remember { mutableStateOf("title") }

    fun applyFieldTranslation(out: String, r: TextRange): Boolean {
        if (out.isBlank()) return false
        val t = if (translateField == "album") albumTv else titleTv
        val a = r.min.coerceIn(0, t.text.length)
        val b = r.max.coerceIn(a, t.text.length)
        val rep = out.replace('\n', ' ')
        val next = TextFieldValue(t.text.substring(0, a) + rep + t.text.substring(b), TextRange(a + rep.length))
        if (translateField == "album") albumTv = next else titleTv = next
        return true
    }

    fun tryApplyFieldTranslation(processText: String?) {
        val r = translateRange ?: return
        val src = translateSource
        val snap = clipboardAtLaunch
        val fromResult = processText?.takeIf { it.isNotBlank() }
        val fromClip = readClipboardSys()
        // 클립보드는 (1) 원문과 다르고 (2) 번역 시작 전 클립보드와도 다를 때만 사용
        val out = when {
            !fromResult.isNullOrBlank() -> fromResult
            !fromClip.isNullOrBlank() && fromClip != src && fromClip != snap -> fromClip
            else -> null
        }
        if (out != null && applyFieldTranslation(out, r)) {
            Toast.makeText(ctx, "번역문을 반영했어요", Toast.LENGTH_SHORT).show()
            translateRange = null
            translateSource = null
            clipboardAtLaunch = null
        }
    }

    val translateLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val out = result.data?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
        tryApplyFieldTranslation(out)
        if (translateRange != null) tryApplyFieldTranslation(null)
    }

    fun startTranslate(engine: String) {
        val t = if (translateField == "album") albumTv else titleTv
        // 선택한 글자가 없으면 칸 전체 번역
        val sel = if (t.selection.collapsed) TextRange(0, t.text.length) else t.selection
        val src = t.text.substring(sel.min, sel.max)
        if (src.isBlank()) {
            Toast.makeText(ctx, "번역할 글자가 없어요", Toast.LENGTH_SHORT).show()
            return
        }
        val pm = ctx.packageManager
        fun matches(ri: android.content.pm.ResolveInfo): Boolean {
            val pkg = ri.activityInfo.packageName
            val label = ri.loadLabel(pm).toString()
            return when (engine) {
                "deepl" ->
                    pkg.contains("deepl", true) || label.contains("deepl", true)
                else ->
                    pkg.contains("google.android.apps.translate", true) ||
                        pkg.contains("google.translate", true) ||
                        (label.contains("Google", true) && label.contains("번역", true)) ||
                        (label.contains("Google", true) && label.contains("Translate", true)) ||
                        label.equals("Translate", true)
            }
        }
        val engineName = if (engine == "deepl") "DeepL" else "Google 번역"
        try {
            translateRange = sel
            translateSource = src
            clipboardAtLaunch = readClipboardSys() // 예전 복사본 스냅샷
            val pt = pm.queryIntentActivities(
                Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain"),
                PackageManager.MATCH_DEFAULT_ONLY
            ).firstOrNull { matches(it) }
            if (pt != null) {
                translateLauncher.launch(
                    Intent(Intent.ACTION_PROCESS_TEXT)
                        .setClassName(pt.activityInfo.packageName, pt.activityInfo.name)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_PROCESS_TEXT, src)
                        .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false)
                )
                Toast.makeText(ctx, "번역 후 복사하면 돌아와 자동 반영돼요", Toast.LENGTH_SHORT).show()
                return
            }
            val sd = pm.queryIntentActivities(
                Intent(Intent.ACTION_SEND).setType("text/plain"),
                PackageManager.MATCH_DEFAULT_ONLY
            ).firstOrNull { matches(it) }
            if (sd != null) {
                ctx.startActivity(
                    Intent(Intent.ACTION_SEND)
                        .setClassName(sd.activityInfo.packageName, sd.activityInfo.name)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, src)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                Toast.makeText(ctx, "번역문을 복사한 뒤 돌아오면 자동 반영돼요", Toast.LENGTH_LONG).show()
                return
            }
            translateRange = null
            translateSource = null
            clipboardAtLaunch = null
            Toast.makeText(ctx, "$engineName 앱을 찾지 못했어요", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            translateRange = null
            translateSource = null
            clipboardAtLaunch = null
            Toast.makeText(ctx, "$engineName 을(를) 열지 못했어요", Toast.LENGTH_SHORT).show()
        }
    }
    SideEffect {
        toolbar.onTranslateDeepl = { startTranslate("deepl") }
        toolbar.onTranslateGoogle = { startTranslate("google") }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (translateRange != null) tryApplyFieldTranslation(null)
    }
    LaunchedEffect(Unit) {
        if (trackMode) {
            try {
                titleFocus.requestFocus()
            } catch (e: Exception) {
                // 포커스를 못 줘도 직접 눌러서 편집 가능
            }
            // 열리자마자 잘라내기/복사/붙여넣기 메뉴도 같이 띄운다
            delay(350)
            val r = titleRect
            if (r != null) {
                toolbar.showMenu(
                    rect = r,
                    onCopyRequested = {
                        val t = titleTv
                        if (!t.selection.collapsed) {
                            clipboard.setText(AnnotatedString(t.text.substring(t.selection.min, t.selection.max)))
                        }
                        toolbar.hide()
                    },
                    onPasteRequested = {
                        val t = titleTv
                        val clip = (clipboard.getText()?.text ?: "").replace('\n', ' ')
                        val nt = t.text.substring(0, t.selection.min) + clip + t.text.substring(t.selection.max)
                        titleTv = TextFieldValue(nt, TextRange(t.selection.min + clip.length))
                        toolbar.hide()
                    },
                    onCutRequested = {
                        val t = titleTv
                        if (!t.selection.collapsed) {
                            clipboard.setText(AnnotatedString(t.text.substring(t.selection.min, t.selection.max)))
                            titleTv = TextFieldValue(t.text.removeRange(t.selection.min, t.selection.max), TextRange(t.selection.min))
                        }
                        toolbar.hide()
                    },
                    onSelectAllRequested = {
                        titleTv = titleTv.copy(selection = TextRange(0, titleTv.text.length))
                        toolbar.hide()
                    }
                )
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose { toolbar.hide() }
    }
    var trackNoText by remember { mutableStateOf(iTrackNo) }
    var artistText by remember { mutableStateOf(ArtistCleaner.clean(iArtist.ifBlank { autoArtist })) }
    var albumArtistText by remember { mutableStateOf((iAlbumArtist.ifBlank { autoAlbumArtist }).trim()) }
    // 장르: 예전 앨범 아티스트처럼 다중(·) + 추천
    var genreText by remember { mutableStateOf(ArtistCleaner.cleanAlbumArtist(iGenre)) }
    var yearDigits by remember { mutableStateOf(iYear.ifBlank { autoYear }) }

    // 실시간 치환: 설정 기본값으로 시작. ON이면 원문에 규칙을 미리 적용, OFF면 원문 복구
    val origTitle = startTitle
    val origAlbum = iAlbum
    val origArtist = ArtistCleaner.clean(iArtist.ifBlank { autoArtist })
    val origAlbumArtist = (iAlbumArtist.ifBlank { autoAlbumArtist }).trim()
    val origGenre = ArtistCleaner.cleanAlbumArtist(iGenre)
    var liveReplaceOn by remember { mutableStateOf(Prefs.liveReplace(ctx)) }

    fun ruleEngineNow() = TagRuleEngine(
        TagRules.load(ctx).filter { it.enabled },
        TagRules.fixJosa(ctx),
        TagRules.protect(ctx),
        TagRules.chainReplace(ctx)
    )

    fun applyLiveReplace(on: Boolean) {
        liveReplaceOn = on
        if (on) {
            val e = ruleEngineNow()
            if (trackMode) {
                val t = e.clean(origTitle)
                titleTv = TextFieldValue(t, TextRange(0, t.length))
            }
            val a = e.clean(origAlbum)
            albumTv = TextFieldValue(a, TextRange(0, a.length))
            // 아티스트 / 앨범 아티스트는 치환 대상 아님 (원문 유지)
            artistText = origArtist
            albumArtistText = origAlbumArtist
            genreText = ArtistCleaner.cleanAlbumArtist(e.clean(origGenre))
        } else {
            if (trackMode) {
                titleTv = TextFieldValue(origTitle, TextRange(0, origTitle.length))
            }
            albumTv = TextFieldValue(origAlbum, TextRange(0, origAlbum.length))
            artistText = origArtist
            albumArtistText = origAlbumArtist
            genreText = origGenre
        }
    }

    LaunchedEffect(Unit) {
        if (liveReplaceOn) applyLiveReplace(true)
    }

    var newArt by remember { mutableStateOf<NewArt?>(null) }
    var artBusy by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }

    // 확정된 원본/영역 (다시 조정할 때 사용) 과, 지금 조정 화면에 올라가 있는 것
    var srcBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var srcCrop by remember { mutableStateOf<CropRect?>(null) }
    var pendingBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var pendingCrop by remember { mutableStateOf<CropRect?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            artBusy = true
            scope.launch {
                val bmp = withContext(Dispatchers.IO) { ArtProcessor.decode(ctx, uri) }
                artBusy = false
                if (bmp != null) {
                    pendingBitmap = bmp
                    pendingCrop = ArtProcessor.initialCrop(bmp)
                } else {
                    Toast.makeText(ctx, "이미지를 읽지 못했어요", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // 무엇이 바뀌었나
    val yearOk = yearDigits == iYear || isValidYear(yearDigits)
    val cTitle = trackMode && title.trim() != iTitle.trim()
    val cTrackNo = trackMode && trackNoText != iTrackNo
    val cAlbum = albumText.trim() != tagAlbum.trim()
    // 아티스트: 공백·/ → " / " . 장르: 중점 " · " 로 여러 값. 앨범 아티스트는 단순 문자열.
    val artistFinal = ArtistCleaner.clean(artistText.trim().trimEnd('/').trim())
    val albumArtistFinal = albumArtistText.trim()
    val genreFinal = ArtistCleaner.cleanAlbumArtist(normalizeMultiArtist(genreText))
    // 원본 태그에 "성우"가 들어 있어도 정리된 값과 다르면 저장 대상이 된다
    val cArtist = artistFinal != iArtist.trim()
    val cAlbumArtist = albumArtistFinal != iAlbumArtist.trim()
    // 장르: 정리된 값이 원본(정리 후)과 다를 때만 변경 (빈칸이면 삭제)
    val cGenre = genreFinal != ArtistCleaner.cleanAlbumArtist(iGenre)
    val cYear = yearDigits != iYear
    val anyChange = cTitle || cTrackNo || cAlbum || cArtist || cAlbumArtist || cGenre || cYear || newArt != null
    // 바꿀 폴더 이름 = 앨범 입력칸의 제목(치환 규칙 적용) + 공백 + RJ번호
    // 앨범 태그는 저장할 때 치환 규칙이 적용되므로, 폴더명도 같은 규칙을 거쳐서 둘이 같게 맞춘다
    // 규칙·제외 단어·조사 보정 설정이 바뀌면 다음 재구성 때 엔진이 새로 만들어진다
    val ruleEngine = TagRuleEngine(TagRules.load(ctx), TagRules.fixJosa(ctx), TagRules.protect(ctx), TagRules.chainReplace(ctx))
    val folderBuilt = if (canRenameFolder && rjCode != null) {
        FolderRename.buildNameFitted(NameCleaner.clean(ruleEngine.clean(albumText.trim())), rjCode)
    } else null
    val folderTarget = folderBuilt?.name ?: ""
    val folderTruncated = folderBuilt?.truncated == true
    val folderRenameOn = canRenameFolder && renameChecked && folderTarget.isNotBlank() && folderTarget != rawFolderName
    // 화면 값에는 손 안 대도, 치환 규칙을 적용하면 달라지는 필드가 있으면 저장 가능
    val rulesWouldChange = remember(
        title, albumText, artistFinal, albumArtistFinal, genreText, trackMode, TagRules.load(ctx).size
    ) {
        val probe = EditRequest(
            trackIds = emptyList(),
            title = if (trackMode) NameCleaner.clean(title).ifBlank { null } else null,
            album = NameCleaner.clean(albumText).ifBlank { null },
            artist = artistFinal.ifBlank { null },
            albumArtist = albumArtistFinal.ifBlank { null },
            genre = genreFinal.ifEmpty { null }
        )
        TagRules.applyTo(ctx, probe).second.isNotEmpty()
    }
    val canSave = (anyChange || folderRenameOn || rulesWouldChange) && yearOk && !artBusy

    BackHandler(enabled = pendingBitmap == null) { if (anyChange) confirmDiscard = true else onClose() }

    Box(modifier = Modifier.fillMaxSize()) {
    Surface(modifier = Modifier.fillMaxSize()) {
        // 상단 바(닫기/제목/치환/저장)는 스크롤·IME와 무관하게 항상 화면 맨 위에 고정
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { if (anyChange) confirmDiscard = true else onClose() }) {
                    Icon(Icons.Default.Close, contentDescription = "닫기")
                }
                Text(
                    if (trackMode) "트랙 수정" else "앨범 수정",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                Text("치환", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Switch(
                    checked = liveReplaceOn,
                    onCheckedChange = { applyLiveReplace(it) },
                    modifier = Modifier.padding(end = 4.dp)
                )
                TextButton(
                    enabled = canSave,
                    onClick = {
                        // 치환 규칙만으로 바뀌는 경우에도 해당 칸 값을 넘겨야 규칙이 적용된다
                        val built = EditRequest(
                                trackIds = if (track != null) listOf(track.id) else album.tracks.map { it.id },
                                title = if (trackMode && (cTitle || rulesWouldChange)) NameCleaner.clean(title) else null,
                                trackNo = if (cTrackNo) (trackNoText.toIntOrNull() ?: -1) else null,
                                album = if (cAlbum || rulesWouldChange) NameCleaner.clean(albumText) else null,
                                // 아티스트/앨범 아티스트는 치환 대상 아님 → 값이 바뀐 경우만 저장
                                artist = if (cArtist) artistFinal else null,
                                albumArtist = if (cAlbumArtist) albumArtistFinal else null,
                                year = if (cYear) formatYear(yearDigits) else null,
                                // 장르가 바뀐 경우에만 전달. 빈 문자열이면 프레임 삭제, null 이면 손대지 않음
                                genre = if (cGenre || (rulesWouldChange && genreFinal.isNotEmpty())) {
                                    genreFinal
                                } else null,
                                artJpeg = newArt?.jpeg,
                                renameFolder = if (folderRenameOn) folderTarget else null
                        )
                        // 치환 규칙 적용: 바뀐 게 있으면 작은 알림으로 알려 준다
                        val (converted, ruleChanges) = TagRules.applyTo(ctx, built)
                        TagRules.notifyChanges(ctx, ruleChanges)
                        onSave(converted)
                    }
                ) { Text("저장", fontSize = 16.sp) }
            }

            // 키보드가 올라와도 상단 바는 그대로 두고, 입력 영역만 IME 패딩·스크롤
            Column(
                modifier = Modifier
                    .weight(1f)
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp)
            ) {
                // 적용 범위 안내
                Text(
                    if (track == null) "앨범 전체 ${album.tracks.size}곡에 적용돼요"
                    else "‘${track.title}’ 트랙에만 적용돼요",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)
                )

                // 앨범아트 (눌러서 이미지 선택)
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .size(220.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { picker.launch("image/*") }
                ) {
                    val shown = newArt?.bitmap ?: currentArt
                    if (shown != null) {
                        Image(
                            bitmap = shown.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Icon(
                            Icons.Default.MusicNote,
                            contentDescription = null,
                            modifier = Modifier.align(Alignment.Center),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (artBusy) {
                        CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                    }
                    Text(
                        "눌러서 이미지 선택",
                        color = Color.White,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .background(Color(0x99000000))
                            .padding(vertical = 6.dp)
                    )
                }
                val na = newArt
                if (na != null) {
                    Text(
                        "새 앨범아트 ${ArtProcessor.SIZE}×${ArtProcessor.SIZE} · ${na.jpeg.size / 1024}KB",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    )
                    Row(modifier = Modifier.align(Alignment.CenterHorizontally)) {
                        TextButton(onClick = {
                            val sb = srcBitmap
                            val sc = srcCrop
                            if (sb != null && sc != null) {
                                pendingBitmap = sb
                                pendingCrop = sc
                            }
                        }) { Text("위치·확대 조정") }
                        TextButton(onClick = {
                            newArt = null
                            srcBitmap = null
                            srcCrop = null
                        }) { Text("선택 취소") }
                    }
                }
                // 앨범아트 유무와 관계없이 RJ 검색/복사 표시
                val rj = remember(album) {
                    val pp = album.path.trimEnd('/')
                    if ('/' !in pp) null else RjSearch.extract(pp.substringAfterLast('/'))
                }
                val rjUrl = remember { Prefs.rjUrl(ctx) }
                RjSearchRow(rj, rjUrl)

                // 입력칸
                if (trackMode) {
                    // 트랙명 지우기: 키보드가 내려가 있어도(DeepL을 쓰고 돌아온 뒤 등) 누르면 바로 비워진다.
                    // 비운 뒤에는 바로 붙여넣을 수 있게 커서를 트랙명 칸으로 돌려놓고 키보드를 다시 올린다.
                    TextButton(
                        onClick = {
                            toolbar.hide()
                            titleTv = TextFieldValue("", TextRange(0))
                            scope.launch {
                                try {
                                    titleFocus.requestFocus()
                                } catch (e: Exception) {
                                    // 포커스를 못 줘도 이미 비워졌으니 괜찮다
                                }
                                delay(80)
                                try {
                                    val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                                    imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
                                } catch (e: Exception) {
                                    // 키보드는 직접 눌러서 올려도 된다
                                }
                            }
                        },
                        enabled = title.isNotEmpty(),
                        modifier = Modifier.align(Alignment.End).padding(top = 4.dp)
                    ) { Text("트랙명 지우기") }
                    JpHint(title)
                    CompositionLocalProvider(LocalTextToolbar provides toolbar) {
                    OutlinedTextField(
                        value = titleTv,
                        onValueChange = {
                            if (it.text != titleTv.text) toolbar.hide()
                            titleTv = it
                        },
                        label = { Text("트랙명") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp)
                            .onGloballyPositioned { titleRect = it.boundsInRoot() }
                            .focusRequester(titleFocus)
                            .onFocusChanged { f -> if (f.isFocused) translateField = "title" }
                    )
                    }
                    if (fileTitle.isNotBlank() && title.trim() != fileTitle) {
                        TextButton(
                            onClick = {
                                toolbar.hide()
                                titleTv = TextFieldValue(fileTitle, TextRange(fileTitle.length))
                            },
                            modifier = Modifier.align(Alignment.End)
                        ) { Text("파일명으로: $fileTitle", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                    EditField(
                        "트랙번호", trackNoText,
                        { trackNoText = it.filter { c -> c.isDigit() }.take(3) },
                        keyboardType = KeyboardType.Number
                    )
                }
                JpHint(albumText)
                CompositionLocalProvider(LocalTextToolbar provides toolbar) {
                    OutlinedTextField(
                        value = albumTv,
                        onValueChange = {
                            if (it.text != albumTv.text) toolbar.hide()
                            albumTv = it
                            translateField = "album"
                        },
                        label = { Text("앨범") },
                        placeholder = { if (mAlbum) Text("여러 값 · 그대로 두면 변경 안 함") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp)
                            .onFocusChanged { f -> if (f.isFocused) translateField = "album" }
                    )
                }
                if (albumText.isNotEmpty()) {
                    TextButton(
                        onClick = {
                            albumTv = TextFieldValue("", TextRange(0))
                            translateField = "album"
                        },
                        modifier = Modifier.align(Alignment.End)
                    ) { Text("앨범명 지우기") }
                }
                if (!trackMode && folderName.isNotBlank() && albumText != folderName) {
                    TextButton(
                        onClick = {
                            albumTv = TextFieldValue(folderName, TextRange(0, folderName.length))
                        },
                        modifier = Modifier.align(Alignment.End)
                    ) { Text("폴더명으로: $folderName", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
                if (canRenameFolder && rjCode != null) {
                    // 폴더명 바꾸기: RJ 검색 -> 제목 복사 -> 돌아와서 붙여넣기 -> 저장하면 "제목 RJ번호" 폴더로 변경
                    TextButton(
                        onClick = {
                            val clip = clipboard.getText()?.text?.replace('\n', ' ')?.trim() ?: ""
                            if (clip.isEmpty()) {
                                Toast.makeText(ctx, "클립보드가 비어 있어요", Toast.LENGTH_SHORT).show()
                            } else {
                                albumTv = TextFieldValue(clip, TextRange(clip.length))
                            }
                        },
                        modifier = Modifier.align(Alignment.End)
                    ) { Text("클립보드 내용을 앨범명으로") }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                renameChecked = !renameChecked
                                FolderPrefs.setRenameOnSave(ctx, renameChecked)
                            },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = renameChecked,
                            onCheckedChange = {
                                renameChecked = it
                                FolderPrefs.setRenameOnSave(ctx, it)
                            }
                        )
                        Text("저장할 때 폴더명도 바꾸기", fontSize = 14.sp)
                    }
                    if (renameChecked) {
                        Text(
                            when {
                                folderTarget.isBlank() -> "앨범명을 입력하면 폴더명이 정해져요"
                                folderTarget == rawFolderName -> "폴더명이 이미 같아요 · 바뀌지 않아요"
                                else -> "$rawFolderName\n→ $folderTarget"
                            },
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 12.dp, bottom = 4.dp)
                        )
                        if (folderTruncated && folderTarget.isNotBlank()) {
                            Text(
                                "폴더명이 길어 자른 형태로 저장합니다. (끝 RJ는 유지)",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(start = 12.dp, bottom = 4.dp)
                            )
                        }
                    }
                }
                if (trackMode && (artistMajor.isNotEmpty() || albumArtistMajor.isNotEmpty() || yearMajor.isNotEmpty())) {
                    Text(
                        if (autoFilledNames.isNotEmpty())
                            "비어 있던 ${autoFilledNames.joinToString(", ")}을(를) 앨범의 다수값으로 채웠어요"
                        else "아티스트·앨범 아티스트·연도를 앨범의 다수값으로 바꿀 수 있어요",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                    TextButton(
                        onClick = {
                            if (artistMajor.isNotEmpty()) artistText = ArtistCleaner.clean(artistMajor)
                            if (albumArtistMajor.isNotEmpty()) albumArtistText = albumArtistMajor.trim()
                            if (yearMajor.isNotEmpty()) yearDigits = yearMajor
                        },
                        modifier = Modifier.align(Alignment.End)
                    ) { Text("앨범 다수값 불러오기") }
                }
                JpHint(artistText)
                ArtistField("아티스트", artistText, { artistText = it }, mArtist)
                // 앨범 아티스트: 단순 입력 (다중·추천 없음)
                EditField(
                    "앨범 아티스트",
                    albumArtistText,
                    { albumArtistText = it },
                    mixed = mAlbumArtist,
                    hint = if (mAlbumArtist) "여러 값 · 그대로 두면 변경 안 함" else null
                )

                // 연도: 숫자만 입력, 점은 자동
                OutlinedTextField(
                    value = yearDigits,
                    onValueChange = { v -> yearDigits = v.filter { c -> c.isDigit() }.take(8) },
                    label = { Text("연도") },
                    placeholder = { Text(if (mYear) "여러 값 · 그대로 두면 변경 안 함" else "yyyy.mm.dd") },
                    supportingText = {
                        Text(
                            if (!yearOk) "2026 또는 20261104 처럼 숫자만 입력해 주세요"
                            else "숫자만 입력하면 점(.)이 자동으로 들어가요"
                        )
                    },
                    isError = !yearOk,
                    singleLine = true,
                    visualTransformation = YearVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
                )

                // 장르: 다중(띄어쓰기→칩, 저장 " · ") + 추천
                MultiNameField(
                    label = "장르",
                    value = genreText,
                    onChange = { genreText = it },
                    mixed = mGenre,
                    suggest = { q -> suggestGenres(q, tags, deviceGenres) }
                )

                Box(modifier = Modifier.padding(bottom = 96.dp))
            }
        }
    }


    val pb = pendingBitmap
    val pc = pendingCrop
    if (pb != null && pc != null) {
        ArtCropScreen(
            source = pb,
            initial = pc,
            onCancel = { pendingBitmap = null; pendingCrop = null },
            onConfirm = { crop ->
                pendingBitmap = null
                pendingCrop = null
                artBusy = true
                scope.launch {
                    val r = withContext(Dispatchers.Default) { ArtProcessor.render(pb, crop) }
                    artBusy = false
                    if (r != null) {
                        newArt = r
                        srcBitmap = pb
                        srcCrop = crop
                    } else {
                        Toast.makeText(ctx, "앨범아트를 만들지 못했어요", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
    }
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("변경 내용을 버릴까요?") },
            text = { Text("저장하지 않은 변경 내용이 사라져요.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDiscard = false
                    onClose()
                }) { Text("버리기") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) { Text("계속 수정") }
            }
        )
    }
}

@Composable
private fun EditField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    mixed: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    hint: String? = null
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        placeholder = {
            if (mixed) Text("여러 값 · 그대로 두면 변경 안 함") else if (hint != null) Text(hint)
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
    )
}
