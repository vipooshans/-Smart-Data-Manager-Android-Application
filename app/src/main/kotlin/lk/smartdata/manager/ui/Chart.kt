package lk.smartdata.manager.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import lk.smartdata.core.BYTES_PER_MB
import lk.smartdata.core.ConnectionId
import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.pow

data class ChartBar(val shortLabel: String, val longLabel: String, val bytes: Map<ConnectionId, Long>) {
    val total: Long get() = bytes.values.sum()
}

/** Rounds up to 1, 2, 2.5 or 5 times a power of ten, so gridlines land on readable values. */
private fun niceStep(raw: Double): Double {
    val magnitude = 10.0.pow(ceil(log10(raw)) - 1)
    return listOf(1.0, 2.0, 2.5, 5.0, 10.0).first { it * magnitude >= raw } * magnitude
}

/** Stacked columns, one hue per connection. Tap a column to read its exact values. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UsageChart(bars: List<ChartBar>, names: Map<ConnectionId, String>) {
    val data = LocalDataColors.current
    val label = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
    val measurer = rememberTextMeasurer()
    var selected by remember(bars.size) { mutableStateOf<Int?>(null) }
    val shown = bars.getOrNull(selected ?: bars.lastIndex) ?: return

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("${shown.longLabel}: ${formatBytes(shown.total)}", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ConnectionId.entries.forEach { id ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Dot(data.of(id))
                    Text("${names[id]} ${formatBytes(shown.bytes[id] ?: 0)}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        val maxMb = bars.maxOf { it.total }.toDouble() / BYTES_PER_MB
        val step = niceStep((maxMb / 3).coerceAtLeast(1.0))
        val lines = ceil(maxMb / step).toInt().coerceAtLeast(1)
        Canvas(
            Modifier.fillMaxWidth().height(200.dp)
                .semantics { contentDescription = "Column chart of data used. Exact values are in the list below." }
                .pointerInput(bars) {
                    detectTapGestures { at ->
                        val left = 52.dp.toPx()
                        val index = ((at.x - left) / ((size.width - left) / bars.size)).toInt()
                        if (at.x >= left && index in bars.indices) selected = index
                    }
                },
        ) {
            val left = 52.dp.toPx()
            val bottom = size.height - 20.dp.toPx()
            val top = 8.dp.toPx()
            val scale = (bottom - top) / (lines * step)
            for (i in 0..lines) {
                val y = bottom - (i * step * scale).toFloat()
                drawLine(if (i == 0) data.axis else data.grid, Offset(left, y), Offset(size.width, y), 1.dp.toPx())
                val text = measurer.measure(formatBytes((i * step * BYTES_PER_MB).toLong()), label)
                drawText(text, topLeft = Offset(left - text.size.width - 6.dp.toPx(), y - text.size.height / 2f))
            }
            val slot = (size.width - left) / bars.size
            val width = (slot * 0.7f).coerceAtMost(24.dp.toPx())
            val gap = 2.dp.toPx()
            val radius = CornerRadius(4.dp.toPx())
            // Labels are thinned until neighbours cannot touch. The newest may shift left by half its width.
            val widest = bars.maxOf { measurer.measure(it.shortLabel, label).size.width }
            val every = ceil((widest * 1.5f + 8.dp.toPx()) / slot).toInt().coerceAtLeast(1)
            bars.forEachIndexed { i, bar ->
                val center = left + slot * (i + 0.5f)
                val alpha = if (selected == null || selected == i) 1f else 0.45f
                var y = bottom
                val parts = ConnectionId.entries.filter { (bar.bytes[it] ?: 0) > 0 }
                parts.forEachIndexed { p, id ->
                    val full = ((bar.bytes.getValue(id).toDouble() / BYTES_PER_MB) * scale).toFloat()
                    val height = (full - if (p > 0) gap else 0f).coerceAtLeast(1f)
                    val base = y - if (p > 0) gap else 0f
                    val rect = Rect(Offset(center - width / 2, base - height), Size(width, height))
                    if (p == parts.lastIndex) {
                        drawPath(Path().apply { addRoundRect(RoundRect(rect, topLeft = radius, topRight = radius)) }, data.of(id), alpha)
                    } else {
                        drawRect(data.of(id), rect.topLeft, rect.size, alpha)
                    }
                    y -= full
                }
                if ((bars.lastIndex - i) % every == 0) {
                    val text = measurer.measure(bar.shortLabel, label)
                    val x = (center - text.size.width / 2f).coerceAtMost(size.width - text.size.width)
                    drawText(text, topLeft = Offset(x, bottom + 4.dp.toPx()))
                }
            }
        }
    }
}
