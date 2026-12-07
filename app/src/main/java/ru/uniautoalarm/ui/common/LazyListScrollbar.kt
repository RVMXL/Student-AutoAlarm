package ru.uniautoalarm.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Тонкий вертикальный ползунок справа от ленивого списка (0.26.1, фидбек 0.26.0):
 * список языков в мастере настройки не влезает на экран, и без ползунка неочевидно,
 * что его можно листать вниз. Бегунок отражает позицию прокрутки, его размер
 * пропорционален видимой части списка, перетаскивание прокручивает список.
 * Готового скроллбара в Compose foundation нет — минимальная реализация на
 * стабильных API; накладывается справа НАД списком (внутри Box поверх него).
 *
 * Ничего не рисует, если список целиком виден.
 */
@Composable
fun LazyListScrollbar(
    state: LazyListState,
    modifier: Modifier = Modifier,
    thumbColor: Color = MaterialTheme.colorScheme.onSurfaceVariant
) {
    // Список вообще прокручивается: видимых элементов меньше общего числа
    val scrollable by remember(state) {
        derivedStateOf {
            val info = state.layoutInfo
            val visible = info.visibleItemsInfo
            visible.isNotEmpty() && visible.size < info.totalItemsCount
        }
    }
    if (!scrollable) return

    // Доля прокрутки 0..1: позиция первого видимого элемента с частичным смещением
    // (offset отрицателен, когда элемент частично уехал вверх) — бегунок ходит
    // плавно, а не скачками по строкам
    val progress by remember(state) {
        derivedStateOf {
            val info = state.layoutInfo
            val visible = info.visibleItemsInfo
            if (visible.isEmpty()) return@derivedStateOf 0f
            val first = visible.first()
            val itemFraction = if (first.size > 0) -first.offset.toFloat() / first.size else 0f
            val maxScroll = (info.totalItemsCount - visible.size).coerceAtLeast(1)
            ((first.index + itemFraction) / maxScroll).coerceIn(0f, 1f)
        }
    }
    // Доля дорожки, занимаемая бегунком: видимая часть / весь список (с минимумом,
    // чтобы на длинных списках бегунок оставался ухватываемым)
    val thumbFraction by remember(state) {
        derivedStateOf {
            val info = state.layoutInfo
            val visible = info.visibleItemsInfo
            if (visible.isEmpty()) 1f
            else (visible.size.toFloat() / info.totalItemsCount).coerceIn(0.12f, 1f)
        }
    }

    var trackPx by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()

    Box(
        modifier = modifier
            .fillMaxHeight()
            // 24.dp — ухватываемая зона вокруг 4.dp бегунка (целевые 44px+)
            .width(24.dp)
            .onSizeChanged { trackPx = it.height }
            .pointerInput(state) {
                detectVerticalDragGestures { change, dragAmount ->
                    change.consume()
                    val track = trackPx.toFloat()
                    if (track <= 0f) return@detectVerticalDragGestures
                    val info = state.layoutInfo
                    val visible = info.visibleItemsInfo.size.coerceAtLeast(1)
                    val maxScroll = (info.totalItemsCount - visible).coerceAtLeast(1)
                    // драг в пикселях дорожки (за вычетом бегунка) → в элементах списка
                    val usable = (track - track * thumbFraction).coerceAtLeast(1f)
                    val delta = dragAmount / usable * maxScroll
                    val target = (state.firstVisibleItemIndex + delta).roundToInt()
                        .coerceIn(0, maxScroll)
                    scope.launch { state.scrollToItem(target) }
                }
            },
        contentAlignment = Alignment.CenterEnd
    ) {
        Box(modifier = Modifier.width(4.dp).fillMaxHeight()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(thumbFraction)
                    .graphicsLayer {
                        val track = trackPx.toFloat()
                        val thumb = track * thumbFraction
                        translationY = progress * (track - thumb)
                    }
                    .clip(RoundedCornerShape(2.dp))
                    .background(thumbColor.copy(alpha = 0.55f))
            )
        }
    }
}
