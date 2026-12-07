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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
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
 * 0.27.0 — переписан по фидбеку «ползунок так и не появился»: прежняя реализация
 * держала видимость и геометрию на derivedStateOf над [LazyListState.layoutInfo].
 * layoutInfo — «часто меняющееся» значение (@FrequentlyChangingValue; читается
 * на каждый кадр при прокрутке), его инвалидация в композиции ненадёжна на свежих
 * версиях Foundation, и ползунок мог так и не появиться после первого измерения.
 * Теперь оба свойства разделены:
 *  - ВИДИМОСТЬ — [LazyListState.canScrollForward]/[LazyListState.canScrollBackward]:
 *    обычные mutableStateOf, Foundation обновляет их при каждом измерении списка,
 *    чтение в композиции гарантирует появление/исчезновение ползунка;
 *  - ГЕОМЕТРИЯ — layoutInfo читается НАПРЯМУЮ (актуальное значение без наблюдения)
 *    и результат кладётся в собственные mutableFloatStateOf: пересчёт происходит
 *    при переходах прокрутки (snapshotFlow на isScrollInProgress/canScroll*) и
 *    КАЖДЫЙ КАДР во время прокрутки (снапшот-цикл), поэтому бегунок ходит плавно
 *    независимо от поведения layoutInfo в конкретной версии Compose.
 *
 * Ничего не рисует, если список целиком виден.
 */
@Composable
fun LazyListScrollbar(
    state: LazyListState,
    modifier: Modifier = Modifier,
    thumbColor: Color = MaterialTheme.colorScheme.onSurfaceVariant
) {
    // Список прокручивается: контент больше вьюпорта в любую сторону
    val scrollable = state.canScrollForward || state.canScrollBackward

    var progress by remember { mutableFloatStateOf(0f) }
    var thumbFraction by remember { mutableFloatStateOf(0.2f) }
    var trackPx by remember { mutableIntStateOf(0) }

    // Свежий расчёт геометрии из layoutInfo БЕЗ наблюдения: актуальное значение
    // читается прямо при вызове, результаты пишутся в наблюдаемые состояния
    fun recompute() {
        val info = state.layoutInfo
        val visible = info.visibleItemsInfo
        if (visible.isEmpty() || info.totalItemsCount == 0) return
        val first = visible.first()
        // доля прокрутки: позиция первого видимого элемента с частичным смещением
        // (offset отрицателен, когда элемент частично уехал вверх) — ход плавный,
        // без скачков по строкам
        val itemFraction = if (first.size > 0) -first.offset.toFloat() / first.size else 0f
        val maxScroll = (info.totalItemsCount - visible.size).coerceAtLeast(1)
        progress = ((first.index + itemFraction) / maxScroll).coerceIn(0f, 1f)
        // доля дорожки: видимая часть / весь список (минимум 12% — ухватываемость
        // на длинных списках)
        thumbFraction = (visible.size.toFloat() / info.totalItemsCount).coerceIn(0.12f, 1f)
    }

    LaunchedEffect(state) {
        // Точечный пересчёт: старт/конец прокрутки, появление/исчезновение
        // прокручиваемости; ПОКА прокрутка идёт — пересчёт каждый кадр
        snapshotFlow {
            state.isScrollInProgress to (state.canScrollForward || state.canScrollBackward)
        }.collect { (_, scrollableNow) ->
            if (!scrollableNow && !state.isScrollInProgress) return@collect
            recompute()
            while (state.isScrollInProgress) {
                withFrameNanos { }
                recompute()
            }
            recompute()
        }
    }

    if (!scrollable) return

    val scope = rememberCoroutineScope()

    Box(
        modifier = modifier
            .fillMaxHeight()
            // 24.dp — ухватываемая зона вокруг 6.dp бегунка (целевые 44px+)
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
        Box(modifier = Modifier.width(6.dp).fillMaxHeight()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(thumbFraction)
                    .graphicsLayer {
                        val track = trackPx.toFloat()
                        val thumb = track * thumbFraction
                        translationY = progress * (track - thumb)
                    }
                    .clip(RoundedCornerShape(3.dp))
                    .background(thumbColor.copy(alpha = 0.7f))
            )
        }
    }
}
