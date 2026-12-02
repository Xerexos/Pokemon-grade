package com.pokegrade.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.pokegrade.app.MainViewModel
import com.pokegrade.app.analysis.Analysis
import com.pokegrade.core.grading.BorderWidths
import com.pokegrade.core.grading.CardBounds
import com.pokegrade.core.grading.Centering
import com.pokegrade.core.grading.ManualOutline
import kotlin.math.abs
import kotlin.math.roundToInt

/** The eight lines: the card's edges (outer) and where the border meets the artwork (inner). */
private enum class Line(val label: String, val vertical: Boolean, val outer: Boolean) {
    OUTER_LEFT("Card edge, left", true, true), OUTER_RIGHT("Card edge, right", true, true),
    OUTER_TOP("Card edge, top", false, true), OUTER_BOTTOM("Card edge, bottom", false, true),
    INNER_LEFT("Border, left", true, false), INNER_RIGHT("Border, right", true, false),
    INNER_TOP("Border, top", false, false), INNER_BOTTOM("Border, bottom", false, false),
}

/**
 * Lets the user drag the card's outline and border lines when the automatic
 * measurement is off, then re-grades with them.
 */
@Composable
fun AdjustOutlineScreen(a: Analysis, vm: MainViewModel) {
    val photo = a.workingPhoto ?: return
    val g = a.grade
    // Start from the current outline (in working-photo pixels).
    val initial = remember(a) {
        val m = a.manual
        if (m != null) {
            val b = m.bounds
            val bw = m.borders ?: BorderWidths(g.centering.borderLeftPx, g.centering.borderTopPx, g.centering.borderRightPx, g.centering.borderBottomPx)
            mapOf(
                Line.OUTER_LEFT to b.left.toFloat(), Line.OUTER_RIGHT to b.right.toFloat(),
                Line.OUTER_TOP to b.top.toFloat(), Line.OUTER_BOTTOM to b.bottom.toFloat(),
                Line.INNER_LEFT to (b.left + bw.left).toFloat(), Line.INNER_RIGHT to (b.right - bw.right).toFloat(),
                Line.INNER_TOP to (b.top + bw.top).toFloat(), Line.INNER_BOTTOM to (b.bottom - bw.bottom).toFloat(),
            )
        } else {
            val b = g.bounds
            val top = (b.top + a.offsetY).toFloat()
            val bottom = (b.bottom + a.offsetY).toFloat()
            val c = g.centering
            mapOf(
                Line.OUTER_LEFT to b.left.toFloat(), Line.OUTER_RIGHT to b.right.toFloat(),
                Line.OUTER_TOP to top, Line.OUTER_BOTTOM to bottom,
                Line.INNER_LEFT to b.left + c.borderLeftPx.toFloat(), Line.INNER_RIGHT to b.right - c.borderRightPx.toFloat(),
                Line.INNER_TOP to top + c.borderTopPx, Line.INNER_BOTTOM to bottom - c.borderBottomPx,
            )
        }
    }
    var pos by remember(a) { mutableStateOf(initial) }
    var selected by remember { mutableStateOf<Line?>(null) }
    var zoom by remember { mutableStateOf(false) }
    val image = remember(photo) { photo.asImageBitmap() }
    val density = LocalDensity.current
    val touchSlop = with(density) { 28.dp.toPx() }

    /** Moves one line, keeping outer < inner < inner < outer with at least 2 px between. */
    fun move(line: Line, value: Float) {
        val p = pos.toMutableMap()
        val max = if (line.vertical) photo.width.toFloat() else photo.height.toFloat()
        val (lo, hi) = when (line) {
            Line.OUTER_LEFT -> 0f to p[Line.INNER_LEFT]!! - 2
            Line.INNER_LEFT -> p[Line.OUTER_LEFT]!! + 2 to p[Line.INNER_RIGHT]!! - 2
            Line.INNER_RIGHT -> p[Line.INNER_LEFT]!! + 2 to p[Line.OUTER_RIGHT]!! - 2
            Line.OUTER_RIGHT -> p[Line.INNER_RIGHT]!! + 2 to max
            Line.OUTER_TOP -> 0f to p[Line.INNER_TOP]!! - 2
            Line.INNER_TOP -> p[Line.OUTER_TOP]!! + 2 to p[Line.INNER_BOTTOM]!! - 2
            Line.INNER_BOTTOM -> p[Line.INNER_TOP]!! + 2 to p[Line.OUTER_BOTTOM]!! - 2
            Line.OUTER_BOTTOM -> p[Line.INNER_BOTTOM]!! + 2 to max
        }
        p[line] = value.coerceIn(lo, maxOf(lo, hi))
        pos = p
    }

    val lr = run {
        val l = pos[Line.INNER_LEFT]!! - pos[Line.OUTER_LEFT]!!
        val r = pos[Line.OUTER_RIGHT]!! - pos[Line.INNER_RIGHT]!!
        l / maxOf(1f, l + r)
    }
    val tb = run {
        val t = pos[Line.INNER_TOP]!! - pos[Line.OUTER_TOP]!!
        val b = pos[Line.OUTER_BOTTOM]!! - pos[Line.INNER_BOTTOM]!!
        t / maxOf(1f, t + b)
    }

    Column(
        Modifier.fillMaxSize().padding(horizontal = 12.dp).padding(top = 32.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Adjust outline & centering", style = MaterialTheme.typography.titleLarge)
        Text(
            "Drag the solid lines onto the card's edges and the dashed lines onto the inside of the border " +
                "(where the artwork frame starts). Tap a line, then use the arrows for 1-pixel steps.",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            "Centering ${Centering.ratioLabel(lr.toDouble())} L/R · ${Centering.ratioLabel(tb.toDouble())} T/B",
            style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
        )

        // Photo with the lines. When zoomed, the view centres on the selected line.
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            Canvas(
                Modifier.fillMaxWidth().aspectRatio(photo.width.toFloat() / photo.height, matchHeightConstraintsFirst = true)
                    .clipToBounds()
                    .pointerInput(photo, zoom) {
                        detectTapGestures { o ->
                            val k = toImage(size, photo.width, photo.height, zoom, pos, selected)
                            selected = nearest(o, k, pos, touchSlop * 1.5f)
                        }
                    }
                    .pointerInput(photo, zoom) {
                        var dragging: Line? = null
                        detectDragGestures(
                            onDragStart = { o ->
                                val k = toImage(size, photo.width, photo.height, zoom, pos, selected)
                                dragging = nearest(o, k, pos, touchSlop)
                                if (dragging != null) selected = dragging
                            },
                            onDragEnd = { dragging = null },
                            onDragCancel = { dragging = null },
                        ) { change, drag ->
                            val line = dragging ?: return@detectDragGestures
                            change.consume()
                            val k = toImage(size, photo.width, photo.height, zoom, pos, selected)
                            move(line, pos[line]!! + (if (line.vertical) drag.x else drag.y) / k.scale)
                        }
                    },
            ) {
                val k = toImage(IntSize(size.width.toInt(), size.height.toInt()), photo.width, photo.height, zoom, pos, selected)
                drawImage(
                    image,
                    dstOffset = IntOffset(k.dx.roundToInt(), k.dy.roundToInt()),
                    dstSize = IntSize((photo.width * k.scale).roundToInt(), (photo.height * k.scale).roundToInt()),
                )
                val dash = PathEffect.dashPathEffect(floatArrayOf(14f, 10f))
                for (line in Line.entries) {
                    val v = pos[line]!!
                    val color = when {
                        line == selected -> Color(0xFFFFEB3B)
                        line.outer -> Color(0xFF00E5FF)
                        else -> Color(0xFFFF4081)
                    }
                    val w = if (line == selected) 5f else 3f
                    val effect = if (line.outer) null else dash
                    if (line.vertical) {
                        val x = k.dx + v * k.scale
                        drawLine(Color.Black.copy(alpha = 0.5f), Offset(x + 1, 0f), Offset(x + 1, size.height), w + 2)
                        drawLine(color, Offset(x, 0f), Offset(x, size.height), w, pathEffect = effect)
                    } else {
                        val y = k.dy + v * k.scale
                        drawLine(Color.Black.copy(alpha = 0.5f), Offset(0f, y + 1), Offset(size.width, y + 1), w + 2)
                        drawLine(color, Offset(0f, y), Offset(size.width, y), w, pathEffect = effect)
                    }
                }
            }
        }

        // Fine control for the selected line.
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val s = selected
            Text(s?.label ?: "Tap a line to select it", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            if (s != null) {
                FilledTonalIconButton(onClick = { move(s, pos[s]!! - 1) }) {
                    Icon(if (s.vertical) Icons.AutoMirrored.Filled.KeyboardArrowLeft else Icons.Default.KeyboardArrowUp, "Move 1 px")
                }
                FilledTonalIconButton(onClick = { move(s, pos[s]!! + 1) }) {
                    Icon(if (s.vertical) Icons.AutoMirrored.Filled.KeyboardArrowRight else Icons.Default.KeyboardArrowDown, "Move 1 px")
                }
            }
            OutlinedButton(onClick = { zoom = !zoom }, enabled = s != null || zoom) { Text(if (zoom) "Zoom out" else "Zoom") }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = vm::closeAdjust, modifier = Modifier.weight(1f)) { Text("Cancel") }
            OutlinedButton(onClick = { pos = initial; selected = null }, modifier = Modifier.weight(1f)) { Text("Reset") }
            Button(
                onClick = {
                    val ol = pos[Line.OUTER_LEFT]!!.roundToInt(); val orr = pos[Line.OUTER_RIGHT]!!.roundToInt()
                    val ot = pos[Line.OUTER_TOP]!!.roundToInt(); val ob = pos[Line.OUTER_BOTTOM]!!.roundToInt()
                    vm.applyOutline(
                        ManualOutline(
                            CardBounds(ol, ot, orr, ob),
                            BorderWidths(
                                left = (pos[Line.INNER_LEFT]!! - ol).roundToInt(), top = (pos[Line.INNER_TOP]!! - ot).roundToInt(),
                                right = (orr - pos[Line.INNER_RIGHT]!!).roundToInt(), bottom = (ob - pos[Line.INNER_BOTTOM]!!).roundToInt(),
                            ),
                        ),
                    )
                },
                modifier = Modifier.weight(1f),
            ) { Text("Apply") }
        }
        Spacer(Modifier.height(4.dp).width(1.dp))
    }
}

/** Photo-to-screen mapping: screen = d + image * scale. */
private data class Mapping(val scale: Float, val dx: Float, val dy: Float)

private fun toImage(view: IntSize, w: Int, h: Int, zoom: Boolean, pos: Map<Line, Float>, selected: Line?): Mapping {
    val fit = minOf(view.width.toFloat() / w, view.height.toFloat() / h)
    if (!zoom) return Mapping(fit, (view.width - w * fit) / 2, (view.height - h * fit) / 2)
    // 4x around the selected line's middle (or the card's corner area).
    val scale = fit * 4
    val cx = when {
        selected == null -> pos[Line.OUTER_LEFT]!!
        selected.vertical -> pos[selected]!!
        else -> (pos[Line.OUTER_LEFT]!! + pos[Line.OUTER_RIGHT]!!) / 2
    }
    val cy = when {
        selected == null -> pos[Line.OUTER_TOP]!!
        !selected.vertical -> pos[selected]!!
        else -> (pos[Line.OUTER_TOP]!! + pos[Line.OUTER_BOTTOM]!!) / 2
    }
    return Mapping(scale, view.width / 2f - cx * scale, view.height / 2f - cy * scale)
}

/** The line closest to a touch, within [slop] screen pixels. */
private fun nearest(o: Offset, k: Mapping, pos: Map<Line, Float>, slop: Float): Line? =
    Line.entries.map { l ->
        val d = if (l.vertical) abs(o.x - (k.dx + pos[l]!! * k.scale)) else abs(o.y - (k.dy + pos[l]!! * k.scale))
        l to d
    }.filter { it.second <= slop }.minByOrNull { it.second }?.first
