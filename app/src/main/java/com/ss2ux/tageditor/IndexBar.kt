package com.ss2ux.tageditor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.ceil
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// ---------------- 초성 / 글자 구분 ----------------

private const val CHOSUNG_ALL = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
private const val CHOSUNG_MERGED = "ㄱㄱㄴㄷㄷㄹㅁㅂㅂㅅㅅㅇㅈㅈㅊㅋㅌㅍㅎ"  // 쌍자음은 ㄱ ㄷ ㅂ ㅅ ㅈ에 합침

/** 인덱스 바에 나오는 글자의 전체 순서: ㄱ~ㅎ → A~Z → # */
val INDEX_ORDER: List<String> =
    "ㄱㄴㄷㄹㅁㅂㅅㅇㅈㅊㅋㅌㅍㅎ".map { it.toString() } +
            ('A'..'Z').map { it.toString() } +
            listOf("#")

/** 이름의 첫 글자를 인덱스 글자로 바꿈 (한글=초성, 영문=대문자, 나머지=#) */
fun indexLabel(name: String): String {
    val c = name.trim().firstOrNull() ?: return "#"
    if (c in '\uAC00'..'\uD7A3') {
        val i = (c - '\uAC00') / 588
        return CHOSUNG_MERGED[i].toString()
    }
    val j = CHOSUNG_ALL.indexOf(c)
    if (j >= 0) return CHOSUNG_MERGED[j].toString()
    val u = c.uppercaseChar()
    if (u in 'A'..'Z') return u.toString()
    return "#"
}

private fun labelOrder(label: String): Int {
    val i = INDEX_ORDER.indexOf(label)
    return if (i >= 0) i else INDEX_ORDER.size
}

/** 이름 순 정렬 기준: 한글(ㄱ~ㅎ) → 영문(A~Z) → 기타(#) */
fun <T> nameComparator(nameOf: (T) -> String): Comparator<T> =
    compareBy<T>({ labelOrder(indexLabel(nameOf(it))) }, { nameOf(it).trim().lowercase() })

/** 이름 목록(이미 이름 순으로 정렬됨)에서 글자별 첫 항목의 위치 */
fun firstIndexByLabel(names: List<String>): LinkedHashMap<String, Int> {
    val map = LinkedHashMap<String, Int>()
    names.forEachIndexed { i, n ->
        val l = indexLabel(n)
        if (!map.containsKey(l)) map[l] = i
    }
    return map
}

// ---------------- 화면 부품 ----------------

/** 그리드의 현재 스크롤 위치를 0~1로 */
private fun scrollFraction(ls: LazyGridState): Float {
    val total = ls.layoutInfo.totalItemsCount
    if (total <= 1) return 0f
    if (!ls.canScrollBackward) return 0f
    if (!ls.canScrollForward) return 1f
    val maxFirst = maxFirstIndex(ls)
    return (ls.firstVisibleItemIndex.toFloat() / maxFirst).coerceIn(0f, 1f)
}

/** 맨 위에 올 수 있는 가장 큰 항목 번호 (전체 - 한 화면에 보이는 개수) */
private fun maxFirstIndex(ls: LazyGridState): Int {
    val total = ls.layoutInfo.totalItemsCount
    val visible = ls.layoutInfo.visibleItemsInfo.size
    return (total - visible).coerceAtLeast(1)
}

/**
 * content(목록) 위에 오른쪽 가장자리 인덱스 바, 빠른 스크롤바, 글자 풍선을 겹쳐 그림.
 * - 평소: 인덱스 바 표시 (labels가 4개 미만이면 숨김)
 * - 스크롤하는 동안: 인덱스 바는 사라지고(눌리지 않음) 얇고 연한 스크롤바가 나타남.
 *   스크롤바를 잡고 끌면 빠르게 이동, 멈추고 잠시 뒤 다시 인덱스 바로 돌아옴
 * listState가 null이면 스크롤바 없음. labelAt(항목 번호)이 글자를 돌려주면 끄는 동안 풍선에 표시.
 */
@Composable
fun IndexScaffold(
    labels: List<String>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyGridState? = null,
    labelAt: ((Int) -> String)? = null,
    content: @Composable () -> Unit
) {
        val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    var active by remember { mutableStateOf<String?>(null) }
    var lastBubble by remember { mutableStateOf("") }
    var boxH by remember { mutableStateOf(0) }
    val boxHNow by rememberUpdatedState(boxH)
    var dragging by remember { mutableStateOf(false) }
    var dragFrac by remember { mutableStateOf(0f) }
    var thumbShown by remember { mutableStateOf(false) }

    // 스크롤바 표시 시점: 스크롤 중/끄는 중에 보이고, 멈춘 뒤 1.4초 후 사라짐. 인덱스를 누르는 중에는 안 보임
    if (listState != null) {
        LaunchedEffect(listState.isScrollInProgress, active, dragging) {
            if (active != null) {
                thumbShown = false
            } else if (dragging || listState.isScrollInProgress) {
                thumbShown = true
            } else {
                delay(1400)
                thumbShown = false
            }
        }
    }

    // 끄는 동안 풍선에 보여 줄 글자 (이름 순일 때만 labelAt이 글자를 돌려줌)
    val dragText: String? =
        if (dragging && listState != null && labelAt != null) {
            val total = listState.layoutInfo.totalItemsCount
            if (total > 0) labelAt(listState.firstVisibleItemIndex.coerceIn(0, total - 1)) else null
        } else null
    val bubble: String? = active ?: dragText?.takeIf { it.isNotEmpty() }
    LaunchedEffect(bubble) { if (bubble != null) lastBubble = bubble }

    Box(modifier = modifier.onSizeChanged { boxH = it.height }) {
        content()

        // 인덱스 바 (스크롤바가 보이는 동안은 숨김 -> 눌리지 않음)
        if (labels.size >= 4) {
            AnimatedVisibility(
                visible = !thumbShown && !dragging,
                enter = fadeIn(tween(200)),
                exit = fadeOut(tween(150)),
                modifier = Modifier.align(Alignment.CenterEnd)
            ) {
                IndexStrip(
                    labels = labels,
                    active = active,
                    onActive = { l -> active = l },
                    onSelect = onSelect
                )
            }
        }

        // 빠른 스크롤바: 얇고 연하게. 잡는 영역은 막대 주변만(그 외 부분은 목록 스크롤에 영향 없음)
        if (listState != null) {
            val thumbPx = with(density) { 48.dp.toPx() }
            val padPx = with(density) { 12.dp.toPx() }
            val slackPx = with(density) { 8.dp.toPx() }
            AnimatedVisibility(
                visible = thumbShown || dragging,
                enter = fadeIn(tween(150)),
                exit = fadeOut(tween(400)),
                modifier = Modifier.align(Alignment.TopEnd)
            ) {
                val frac = if (dragging) dragFrac else scrollFraction(listState)
                val track = (boxH - 2 * padPx - thumbPx).coerceAtLeast(0f)
                val topPx = padPx + frac * track - slackPx
                Box(
                    modifier = Modifier
                        .offset { IntOffset(0, topPx.toInt()) }
                        .width(28.dp)
                        .height(64.dp)
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown()
                                down.consume()
                                dragFrac = scrollFraction(listState)
                                dragging = true
                                do {
                                    val event = awaitPointerEvent()
                                    val ch = event.changes.firstOrNull()
                                    if (ch != null) {
                                        val dy = ch.positionChange().y
                                        val trackNow = (boxHNow - 2 * padPx - thumbPx).coerceAtLeast(1f)
                                        dragFrac = (dragFrac + dy / trackNow).coerceIn(0f, 1f)
                                        if (listState.layoutInfo.totalItemsCount > 0) {
                                            val target = (dragFrac * maxFirstIndex(listState)).toInt()
                                            scope.launch { listState.scrollToItem(target) }
                                        }
                                        ch.consume()
                                    }
                                } while (event.changes.any { it.pressed })
                                dragging = false
                            }
                        },
                    contentAlignment = Alignment.CenterEnd
                ) {
                    Box(
                        modifier = Modifier
                            .padding(end = 3.dp)
                            .width(if (dragging) 6.dp else 4.dp)
                            .height(48.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (dragging) 0.8f else 0.45f)
                            )
                    )
                }
            }
        }

        // 글자 풍선 (인덱스를 누르거나 스크롤바를 끄는 동안)
        AnimatedVisibility(
            visible = bubble != null,
            enter = fadeIn(tween(120)),
            exit = fadeOut(tween(250)),
            modifier = Modifier.align(Alignment.Center)
        ) {
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    lastBubble,
                    fontSize = 32.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

/** 눈에 덜 띄는 얇은 글자 줄. 누르거나 위아래로 끌면 해당 글자로 이동 */
@Composable
private fun IndexStrip(
    labels: List<String>,
    active: String?,
    onActive: (String?) -> Unit,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier
) {
        val density = LocalDensity.current
    var heightPx by remember { mutableStateOf(0) }
    val minSlotPx = with(density) { 12.dp.toPx() }

    // 화면이 낮아 글자가 겹치면 일부 글자를 건너뛰고 표시
    val shown = remember(labels, heightPx) {
        val fit = if (heightPx > 0) (heightPx / minSlotPx).toInt().coerceAtLeast(2) else labels.size
        if (labels.size <= fit) labels
        else {
            val step = ceil(labels.size.toDouble() / fit).toInt()
            labels.filterIndexed { i, _ -> i % step == 0 }
        }
    }

    Column(
        modifier = modifier
            .fillMaxHeight()
            .padding(vertical = 12.dp)
            .width(22.dp)
            .onSizeChanged { heightPx = it.height }
            .pointerInput(shown) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    var last: String? = null
                    fun pick(y: Float) {
                        if (shown.isEmpty()) return
                        val h = size.height.toFloat()
                        if (h <= 0f) return
                        val i = ((y / h) * shown.size).toInt().coerceIn(0, shown.size - 1)
                        val l = shown[i]
                        if (l != last) {
                            last = l
                            onActive(l)
                            onSelect(l)
                        }
                    }
                    pick(down.position.y)
                    down.consume()
                    do {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull()
                        if (change != null) {
                            pick(change.position.y)
                            change.consume()
                        }
                    } while (event.changes.any { it.pressed })
                    onActive(null)
                }
            },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        shown.forEach { l ->
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                val on = l == active
                Text(
                    l,
                    fontSize = 9.sp,
                    fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                    color = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                )
            }
        }
    }
}
