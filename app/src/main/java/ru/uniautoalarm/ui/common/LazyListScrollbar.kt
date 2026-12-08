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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Вертикальный ползунок справа от ленивого списка (0.26.1, фидбек 0.26.0):
 * список языков в мастере настройки не влезает на экран, и без ползунка
 * неочевидно, что его можно листать вниз. Бегунок отражает позицию прокрутки,
 * его размер пропорционален видимой части списка, перетаскивание скроллит.
 * Готового скроллбара в Compose foundation нет — реализация на стабильных API;
 * накладывается справа НАД списком (внутри Box поверх него).
 *
 * 0.28.0 — ВИДИМ ПО КОНСТРУКЦИИ (фидбек 0.26.1 «ползунок так и не появился»
 * и 0.27.0 «…так и не появился»): две предыдущие реализации (derivedStateOf над
 * layoutInfo; canScrollForward/canScrollBackward в композиции) на устройстве
 * пользователя так и не показали бегунок — зависимость видимости от СИГНАЛОВ
 * инвалидации Foundation (invalidation layoutInfo, обновление canScroll*) в
 * реальных условиях ненадёжна. Теперь видимость и геометрия ОПРАШИВАЮТСЯ
 * напрямую: [LaunchedEffect] каждый кадр, пока composable жив, читает актуальные
 * [LazyListState.layoutInfo] и canScroll* и пишет результат в собственные
 * mutable-состояния. Опрос не зависит ни от одного механизма инвалидации:
 * значение увидено будет на ближайшем кадре, как бы ни вела себя конкретная
 * версия Foundation. Стоимость — чтение layoutInfo раз в кадр (массив видимых
 * элементов ~десяток штук), запись того же значения в mutableFloatStateOf
 * рекомпозицию не вызывает.
 *
 * Бегунок НЕ показывается, только если список гарантированно целиком виден
 * (видимых элементов столько же, сколько всего, и прокручиваемости нет).
 */
@Composable
fun LazyListScrollbar(
    state: LazyListState,
    modifier: Modifier = Modifier,
    thumbColor: Color = MaterialTheme.colorScheme.onSurfaceVariant
) {
    var progress by remember { mutableFloatStateOf(0f) }
    var thumbFraction by remember { mutableFloatStateOf(0.25f) }
    var visible by remember { mutableStateOf(false) }
    var trackPx by remember { mutableIntStateOf(0) }

    // Актуальный опрос: чтение состояния БЕЗ наблюдения, результат — в наблюдаемые
    // состояния; вызывается каждый кадр (см. LaunchedEffect ниже)
    fun recompute() {
        val info = state.layoutInfo
        val visibleItems = info.visibleItemsInfo
        if (visibleItems.isEmpty() || info.totalItemsCount == 0) {
            visible = false
            return
        }
        // Скрытый контент есть, или список сам заявляет прокручиваемость —
        // любой из признаков показывает бегунок
        val scrollable = visibleItems.size < info.totalItemsCount ||
            state.canScrollForward || state.canScrollBackward
        if (!scrollable) {
            visible = false
            return
        }
        visible = true
        val first = visibleItems.first()
        // доля прокрутки: позиция первого видимого элемента с частичным смещением
        // (offset отрицателен, когда элемент частично уехал вверх) — ход плавный
        val itemFraction = if (first.size > 0) -first.offset.toFloat() / first.size else 0f
        val maxScroll = (info.totalItemsCount - visibleItems.size).coerceAtLeast(1)
        progress = ((first.index + itemFraction) / maxScroll).coerceIn(0f, 1f)
        // доля дорожки: видимая часть / весь список (минимум 12% — ухватываемость
        // на длинных списках)
        thumbFraction = (visibleItems.size.toFloat() / info.totalItemsCount).coerceIn(0.12f, 1f)
    }

    LaunchedEffect(state) {
        // ПОКА composable жив — опрос каждый кадр. Ни события прокрутки, ни
        // инвалидация layoutInfo, ни обновление canScroll* не требуются:
        // любое изменение списка увидено на ближайшем кадре.
        while (isActive) {
            withFrameNanos { }
            recompute()
        }
    }

    // Скрыт (список целиком виден) — не рисуем и не перехватываем жесты:
    // вертикальный драг у правого края уходит внешнему скроллу
    if (!visible) return

    val scope = rememberCoroutineScope()

    Box(
        modifier = modifier
            .fillMaxHeight()
            // 28.dp — ухватываемая зона вокруг 8.dp бегунка (целевые 44px+)
            .width(28.dp)
            .onSizeChanged { trackPx = it.height }
            .pointerInput(state) {
                detectVerticalDragGestures { change, dragAmount ->
                    change.consume()
                    val track = trackPx.toFloat()
                    if (track <= 0f) return@detectVerticalDragGestures
                    val info = state.layoutInfo
                    val visibleCount = info.visibleItemsInfo.size.coerceAtLeast(1)
                    val maxScroll = (info.totalItemsCount - visibleCount).coerceAtLeast(1)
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
        Box(modifier = Modifier.width(8.dp).fillMaxHeight()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(thumbFraction)
                    .graphicsLayer {
                        val track = trackPx.toFloat()
                        val thumb = track * thumbFraction
                        translationY = progress * (track - thumb)
                    }
                    .clip(RoundedCornerShape(4.dp))
                    .background(thumbColor.copy(alpha = 0.7f))
            )
        }
    }
}
