package dev.noema.design

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.noema.skills.ChartAxis
import dev.noema.skills.ChartType
import dev.noema.skills.SkillUiPayload
import kotlin.math.abs

private fun NoemaPalette.seriesColors() = listOf(
    EffortStart, DiffAddInk, EffortMid, DiffRemoveInk,
    Attention, Ink, Color(0xFF087A88), Color(0xFF7A3888),
)

@Composable
fun VectorChartDisplay(chart: SkillUiPayload.VectorChart, modifier: Modifier = Modifier) {
    val points = remember(chart) { chart.series.flatMap { it.points } }
    val xRange = remember(points) { ScaledRange(points.map { it.x }) }
    val yRange = remember(points, chart.chartType) {
        ScaledRange(points.map { it.y } + if (chart.chartType == ChartType.Bar) listOf(0.0) else emptyList())
    }
    val countX = remember(points) { points.map { it.x }.distinct().size.coerceAtLeast(1) }
    val colors = NoemaColors
    val palette = remember(colors) { colors.seriesColors() }
    val values = remember(chart) { chart.series.flatMapIndexed { index, series -> series.points.map { index to it } } }
    var selected by remember(chart) { mutableIntStateOf(-1) }
    val previous = stringResource(R.string.chart_previous)
    val next = stringResource(R.string.chart_next)
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val number = remember(locale) {
        java.text.NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 3 }
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        Text(chart.title, style = NoemaTypography.Title, color = NoemaColors.Ink)
        Text(chart.yAxis.displayLabel(), style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(chart.yAxis.formatTick(yRange.maxValue, number, locale), style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
        }
        Canvas(Modifier.fillMaxWidth().height(144.dp).semantics {
            contentDescription = chart.accessibleSummary
            customActions = listOf(CustomAccessibilityAction(previous) { selected = (selected - 1).coerceAtLeast(0); true },
                CustomAccessibilityAction(next) { selected = (selected + 1).coerceAtMost(values.lastIndex); true })
        }.pointerInput(chart) { detectTapGestures { tap ->
            val inset = 5.dp.toPx()
            val width = (size.width - 2 * inset).coerceAtLeast(1f)
            val height = (size.height - 2 * inset).coerceAtLeast(1f)
            val barGroup = if (chart.chartType == ChartType.Bar) width / countX else 0f
            selected = values.indices.minByOrNull { i ->
                val p = values[i].second
                val shift = (values[i].first - (chart.series.size - 1) / 2f) * (barGroup * .82f / chart.series.size)
                val dx = inset + barGroup / 2 + xRange.position(p.x) * (width - barGroup) + shift - tap.x
                val dy = inset + (1 - yRange.position(p.y)) * height - tap.y
                dx * dx + dy * dy
            } ?: -1
        } }) {
            val inset = 5.dp.toPx()
            val left = inset
            val bottom = (size.height - inset).coerceAtLeast(inset)
            val height = (bottom - inset).coerceAtLeast(0f)
            val width = (size.width - inset * 2).coerceAtLeast(0f)
            for (tick in 0..4) {
                val y = inset + tick * height / 4
                val x = left + tick * width / 4
                drawLine(colors.Hairline, Offset(left, y), Offset(left + width, y))
                drawLine(colors.Hairline, Offset(x, inset), Offset(x, bottom))
            }
            drawLine(colors.Hairline, Offset(left, inset), Offset(left, bottom))
            drawLine(colors.Hairline, Offset(left, bottom), Offset(left + width, bottom))
            val groupWidth = if (chart.chartType == ChartType.Bar) width / countX else 0f
            val insideWidth = width - groupWidth
            val barWidth = (groupWidth * 0.82f / chart.series.size).coerceAtLeast(0f)
            val baseline = bottom - yRange.position(0.0) * height
            for ((index, series) in chart.series.withIndex()) {
                val color = palette[index]
                fun coordinate(x: Double, y: Double) = Offset(
                    left + groupWidth / 2 + xRange.position(x) * insideWidth,
                    bottom - yRange.position(y) * height,
                )
                if (chart.chartType == ChartType.Bar) {
                    val offset = (index - (chart.series.size - 1) / 2f) * barWidth
                    for (point in series.points) {
                        val pos = coordinate(point.x, point.y)
                        drawRect(color, Offset(pos.x + offset - barWidth / 2, minOf(pos.y, baseline)), Size(barWidth, abs(baseline - pos.y)))
                    }
                } else {
                    val path = Path()
                    series.points.forEachIndexed { i, point ->
                        val pos = coordinate(point.x, point.y)
                        if (i == 0) path.moveTo(pos.x, pos.y) else path.lineTo(pos.x, pos.y)
                        drawCircle(color, 2.dp.toPx(), pos)
                    }
                    drawPath(path, color, style = Stroke(2.dp.toPx()))
                }
            }
            values.getOrNull(selected)?.let { (seriesIndex, p) ->
                val shift = (seriesIndex - (chart.series.size - 1) / 2f) * barWidth
                drawCircle(colors.Focus, 6.dp.toPx(),
                    Offset(left + groupWidth / 2 + xRange.position(p.x) * insideWidth + shift, bottom - yRange.position(p.y) * height),
                    style = Stroke(2.dp.toPx()))
            }
        }
        Text(chart.yAxis.formatTick(yRange.minValue, number, locale), style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(chart.xAxis.formatTick(xRange.minValue, number, locale), style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
            Text(chart.xAxis.formatTick(xRange.maxValue, number, locale), style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
        }
        values.getOrNull(selected)?.let { (series, point) ->
            Text("${chart.series[series].label} · ${chart.xAxis.label} ${chart.xAxis.formatTick(point.x, number, locale)} · ${chart.yAxis.label} ${chart.yAxis.formatTick(point.y, number, locale)}",
                style = NoemaTypography.BodySmall, color = NoemaColors.Ink)
        }
        Text(chart.xAxis.displayLabel(), style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium)) {
            chart.series.forEachIndexed { index, series ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall)) {
                    Canvas(Modifier.size(NoemaSpacing.Small)) { drawCircle(palette[index]) }
                    Text(series.label, style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                }
            }
        }
    }
}

private class ScaledRange(values: List<Double>) {
    private val scale = values.maxOf { abs(it) }.takeIf { it > 0.0 } ?: 1.0
    val minValue = values.min()
    val maxValue = values.max()
    private val minimum = minValue / scale
    private val maximum = maxValue / scale

    fun position(value: Double): Float =
        if (minimum == maximum) 0.5f else ((value / scale - minimum) / (maximum - minimum)).coerceIn(0.0, 1.0).toFloat()
}

@Composable
private fun ChartAxis.displayLabel() = if (unit.isBlank()) label else stringResource(R.string.chart_axis_unit, label, unit)

private fun ChartAxis.formatTick(value: Double, number: java.text.NumberFormat, locale: java.util.Locale): String = when (kind) {
    dev.noema.skills.AxisKind.Category -> categories.getOrNull(value.toInt()) ?: number.format(value)
    dev.noema.skills.AxisKind.UtcTime -> java.time.format.DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.SHORT)
        .withLocale(locale).withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.ofEpochMilli(value.toLong()))
    dev.noema.skills.AxisKind.Number -> number.format(value)
}
