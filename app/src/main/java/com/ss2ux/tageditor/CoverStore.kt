package com.ss2ux.tageditor

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 그룹(아티스트/장르 등) 대표 앨범아트 저장.
 * 키 예: "artist:이름", "albumArtist:이름", "genre:이름"
 * 값: Album.key
 */
class CoverStore private constructor(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("covers", Context.MODE_PRIVATE)

    var version by mutableStateOf(0)
        private set

    fun keyOf(groupKey: String): String? {
        val v = version
        return if (v >= 0) prefs.getString(groupKey, null) else null
    }

    fun set(groupKey: String, albumKey: String) {
        prefs.edit().putString(groupKey, albumKey).apply()
        version++
    }

    fun clear(groupKey: String) {
        prefs.edit().remove(groupKey).apply()
        version++
    }

    /**
     * 저장된 대표가 목록에 있으면 그것.
     * 없거나 미정이면 **최근 추가** 앨범을 대표로 잡고 저장.
     */
    fun pick(groupKey: String, albums: List<Album>): Album? {
        if (albums.isEmpty()) return null
        val saved = keyOf(groupKey)
        if (saved != null) {
            val found = albums.firstOrNull { it.key == saved }
            if (found != null) return found
        }
        val first = albums.maxByOrNull { it.addedAt } ?: albums.first()
        prefs.edit().putString(groupKey, first.key).apply()
        return first
    }

    companion object {
        @Volatile private var instance: CoverStore? = null
        fun get(ctx: Context): CoverStore =
            instance ?: synchronized(this) {
                instance ?: CoverStore(ctx.applicationContext).also { instance = it }
            }
    }
}

@Composable
fun rememberCoverStore(): CoverStore = CoverStore.get(LocalContext.current)

@Composable
fun CoverPickerDialog(
    title: String,
    albums: List<Album>,
    currentKey: String?,
    onPick: (Album) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit
) {
    val ctx = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            if (albums.isEmpty()) {
                Text("고를 수 있는 앨범이 없어요", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(96.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)
                ) {
                    items(albums, key = { it.key }) { a ->
                        val selected = a.key == currentKey
                        Column(Modifier = Modifier.clickable { onPick(a) }) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(1f)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                            ) {
                                var bmp by remember(a.key) { mutableStateOf(ThumbCache.peek(a.key)) }
                                LaunchedEffect(a.key) {
                                    if (bmp == null) bmp = ThumbCache.load(ctx, a)
                                }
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
                                        imageVector = Icons.Default.MusicNote,
                                        contentDescription = null,
                                        modifier = Modifier.size(28.dp).align(Alignment.Center),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Default.CheckCircle,
                                        contentDescription = "선택됨",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.align(Alignment.TopEnd).padding(4.dp)
                                    )
                                }
                            }
                            Text(
                                a.name,
                                fontSize = 11.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onReset) { Text("최근 추가로 초기화") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("닫기") }
        }
    )
}
