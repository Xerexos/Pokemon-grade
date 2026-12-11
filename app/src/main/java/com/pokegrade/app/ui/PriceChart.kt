package com.pokegrade.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pokegrade.core.pricing.PriceEstimator
import com.pokegrade.core.pricing.PriceSeries
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlin.math.abs

private val UP = Color(0xFF16A34A)
private val DOWN = Color(0xFFDC2626)

enum class ChartRange(val label: String, val days: Int?) {
    WEEK("1W", 7), MONTH("1M", 30), QUARTER("3M", 90), HALF("6M", 180), YEAR("1Y", 365), ALL("All", null)
}

/** A point on a chart: x in days since 1970 (fractions allowed), y the value. */
data class ChartPoint(val x: Double, val y: Double)

/**
 * Price chart for one card: a line per price source (TCGplayer variants,
 * Cardmarket), time ranges, and drag along the line to read any day's price.
 */
@Composable
fun CardPriceChart(series: List<PriceSeries>, preferredKey: String?) {
    if (series.isEmpty()) return
    var key by remember(series) {
        mutableStateOf((series.firstOrNull { it.key == "tcgplayer:$preferredKey" } ?: series.first()).key)
    }
    val s = series.firstOrNull { it.key == key } ?: series.first()
    if (series.size > 1) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            series.forEach { x -> FilterChip(selected = x.key == s.key, onClick = { key = x.key }, label = { Text(x.label) }) }
        }
    }
    val today = System.currentTimeMillis() / 86_400_000.0
    ValueChart(
        points = s.points.map { ChartPoint(it.day.toDouble(), it.price) },
        endX = maxOf(s.checkedDay.toDouble() + 0.999, s.points.last().day.toDouble()).coerceAtMost(today),
        currency = s.currency,
        step = true,
    )
    val first = s.points.first().day
    val note = buildString {
        append("Tracked by PokéGrade since ${fmtDay(first.toDouble())}")
        if (s.seeded) append("; the first weeks are Cardmarket's 30-day and 7-day averages")
        append(". Updated daily.")
    }
    Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/**
 * A line chart with time ranges and a scrubber: drag (or tap) to read the
 * value on any day; otherwise it shows the latest value and the change over
 * the chosen range.
 */
@Composable
fun ValueChart(points: List<ChartPoint>, endX: Double, currency: String, step: Boolean, height: Int = 160) {
    if (points.isEmpty()) return
    var range by remember { mutableStateOf(ChartRange.MONTH) }
    var touchX by remember { mutableStateOf<Float?>(null) }

    val startX = range.days?.let { endX - it } ?: points.first().x
    fun valueAt(x: Double): Double? =
        if (step) points.lastOrNull { it.x <= x }?.y
        else interpolate(points, x)
    // What's visible: the value carried in at the start, the points inside, and the end.
    val visible = buildList {
        valueAt(startX)?.let { add(ChartPoint(startX, it)) }
        points.filter { it.x > startX && it.x <= endX }.forEach(::add)
        valueAt(endX)?.let { add(ChartPoint(endX, it)) }
    }.ifEmpty { points.takeLast(2) }
    val x0 = minOf(startX, visible.first().x)
    val ys = visible.map { it.y }
    val lo = ys.min()
    val hi = ys.max()
    val pad = ((hi - lo) * 0.1).takeIf { it > 0 } ?: (hi * 0.05).coerceAtLeast(0.01)
    val yMin = (lo - pad).coerceAtLeast(0.0)
    val yMax = hi + pad

    val startValue = visible.first().y
    val endValue = visible.last().y
    val rising = endValue >= startValue
    val lineColor = if (rising) UP else DOWN

    var widthPx by remember { mutableStateOf(1f) }
    val selX = touchX?.let { x0 + (endX - x0) * (it / widthPx).coerceIn(0f, 1f) }
    val selValue = selX?.let(::valueAt)

    // Header: the value under the finger, or the latest value and the change over the range.
    Column {
        Text(
            currency + PriceEstimator.fmt(selValue ?: endValue),
            fontSize = 22.sp, fontWeight = FontWeight.Bold,
        )
        if (selX != null) {
            Text(fmtDay(selX), style = MaterialTheme.typography.bodySmall)
        } else {
            val diff = endValue - startValue
            val pct = if (startValue > 0) diff / startValue * 100 else 0.0
            Text(
                (if (diff >= 0) "+" else "−") + currency + PriceEstimator.fmt(abs(diff)) +
                    " (" + (if (diff >= 0) "+" else "−") + "%.1f".format(abs(pct)) + "%) " +
                    (range.days?.let { "past ${range.label}" } ?: "since ${fmtDay(x0)}"),
                color = if (abs(diff) < 0.005) MaterialTheme.colorScheme.onSurfaceVariant else lineColor,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    Spacer(Modifier.height(6.dp))
    Row(Modifier.fillMaxWidth()) {
        Text(currency + PriceEstimator.fmt(hi), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val grid = MaterialTheme.colorScheme.outlineVariant
    val marker = MaterialTheme.colorScheme.onSurface
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(height.dp)
            .pointerInput(range) {
                detectHorizontalDragGestures(
                    onDragStart = { touchX = it.x },
                    onDragEnd = { touchX = null },
                    onDragCancel = { touchX = null },
                    onHorizontalDrag = { change, _ -> touchX = change.position.x },
                )
            }
            .pointerInput(range) {
                detectTapGestures(onPress = { touchX = it.x; tryAwaitRelease(); touchX = null })
            },
    ) {
        widthPx = size.width
        fun px(x: Double) = ((x - x0) / (endX - x0).coerceAtLeast(1e-6) * size.width).toFloat()
        fun py(y: Double) = (size.height - (y - yMin) / (yMax - yMin).coerceAtLeast(1e-9) * size.height).toFloat()
        // Grid: top, middle, bottom.
        listOf(0f, size.height / 2, size.height).forEach {
            drawLine(grid, Offset(0f, it), Offset(size.width, it), 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)))
        }
        val path = Path()
        visible.forEachIndexed { i, p ->
            val x = px(p.x); val y = py(p.y)
            if (i == 0) path.moveTo(x, y)
            else {
                if (step) path.lineTo(x, py(visible[i - 1].y))
                path.lineTo(x, y)
            }
        }
        val fill = Path().apply {
            addPath(path)
            lineTo(px(visible.last().x), size.height)
            lineTo(px(visible.first().x), size.height)
            close()
        }
        drawPath(fill, Brush.verticalGradient(listOf(lineColor.copy(alpha = 0.25f), Color.Transparent)))
        drawPath(path, lineColor, style = Stroke(width = 4f, cap = StrokeCap.Round))
        if (selX != null && selValue != null) {
            val x = px(selX)
            drawLine(marker.copy(alpha = 0.5f), Offset(x, 0f), Offset(x, size.height), 2f)
            drawCircle(lineColor, 9f, Offset(x, py(selValue)))
            drawCircle(Color.White, 4f, Offset(x, py(selValue)))
        }
    }
    Row(Modifier.fillMaxWidth()) {
        Text(currency + PriceEstimator.fmt(lo), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(fmtDay(x0), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(fmtDay(endX), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Row(
        Modifier.fillMaxWidth().padding(top = 4.dp).horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ChartRange.entries.forEach { r ->
            FilterChip(selected = r == range, onClick = { range = r }, label = { Text(r.label) })
        }
    }
}

private fun interpolate(points: List<ChartPoint>, x: Double): Double? {
    if (points.isEmpty() || x < points.first().x) return null
    val i = points.indexOfLast { it.x <= x }
    val a = points[i]
    val b = points.getOrNull(i + 1) ?: return a.y
    return a.y + (b.y - a.y) * ((x - a.x) / (b.x - a.x).coerceAtLeast(1e-9))
}

private fun fmtDay(x: Double): String =
    LocalDate.ofEpochDay(x.toLong()).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
