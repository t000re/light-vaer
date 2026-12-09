package io.github.t000re.vaer

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Shape and dither of the rain chart, in design px. Pure; see tests. */
object NowcastGeometry {
    const val WIDTH = 920f
    const val HEIGHT = 270f

    /** 15 minutes along the strip. Six make one 90-minute window, 918 px, so the last tick sits inside the chart. */
    const val STEP_WIDTH = 153f
    private const val POINTS_PER_STEP = WeatherMath.SCROLL_STEP_MINUTES / 5

    /** Columns in one 90-minute window. */
    val COLS = ceil(STEP_WIDTH * WeatherMath.STEPS_PER_WINDOW / Dither.CELL).toInt()
    val ROWS = (HEIGHT / Dither.CELL).toInt()

    /** Columns per drawn piece of the long strip, so only what's on screen is drawn. */
    const val PIECE_COLS = 64

    fun stripWidth(points: Int): Float = STEP_WIDTH * (points - 1) / POINTS_PER_STEP

    /** Design px per minute along the strip. */
    const val PX_PER_MINUTE = STEP_WIDTH / WeatherMath.SCROLL_STEP_MINUTES

    /** Minutes the strip runs past its start. */
    const val STRIP_MINUTES = WeatherMath.MAX_SCROLL_STEPS * WeatherMath.SCROLL_STEP_MINUTES + 90

    /**
     * Where the ticks go, in minutes past the strip's start. At rest every 15 minutes from now,
     * so "Now" and "90 min" sit on the end ticks; scrolled, on the local clock's quarter hours.
     */
    fun ticks(startEpochSeconds: Long, zone: ZoneId, scrolled: Boolean): List<Int> {
        val first = if (scrolled) WeatherMath.scrollMinutes(startEpochSeconds, zone, 1) else 0
        return (first..STRIP_MINUTES step WeatherMath.SCROLL_STEP_MINUTES).toList()
    }

    /** A tick that gets a long mark: every other one at rest, :00 and :30 when scrolled. */
    fun isLongTick(startEpochSeconds: Long, zone: ZoneId, minutes: Int, scrolled: Boolean): Boolean =
        if (scrolled) minuteOfHour(startEpochSeconds, zone, minutes) % 30 == 0 else (minutes / WeatherMath.SCROLL_STEP_MINUTES) % 2 == 0

    /** "Now" and "90 min" at rest; scrolled, the clock time at every :00 and :30. Keyed by minutes past the start. */
    fun labels(startEpochSeconds: Long, zone: ZoneId, scrolled: Boolean): List<Pair<Int, String>> =
        if (!scrolled) {
            listOf(0 to "Now", 90 to "90 min")
        } else {
            ticks(startEpochSeconds, zone, true)
                .filter { isLongTick(startEpochSeconds, zone, it, true) }
                .map { it to clock(java.time.Instant.ofEpochSecond(startEpochSeconds + it * 60L), zone) }
        }

    private fun minuteOfHour(startEpochSeconds: Long, zone: ZoneId, minutes: Int): Int =
        java.time.Instant.ofEpochSecond(startEpochSeconds + minutes * 60L).atZone(zone).minute
    /**
     * Chart level 0..1 at [x] (0..1 across the chart), a Catmull-Rom curve through the
     * points clamped to 0..1 so it never dips below the baseline or overshoots the top.
     */
    fun levelAt(levels: List<Float>, x: Float): Float {
        if (levels.isEmpty()) return 0f
        if (levels.size == 1) return levels[0]
        val pos = x.coerceIn(0f, 1f) * (levels.size - 1)
        val i = pos.toInt().coerceAtMost(levels.size - 2)
        val t = pos - i
        val p0 = levels[(i - 1).coerceAtLeast(0)]
        val p1 = levels[i]
        val p2 = levels[i + 1]
        val p3 = levels[(i + 2).coerceAtMost(levels.lastIndex)]
        val t2 = t * t
        val t3 = t2 * t
        val v = 0.5f * (2f * p1 + (-p0 + p2) * t + (2f * p0 - 5f * p1 + 4f * p2 - p3) * t2 + (-p0 + 3f * p1 - 3f * p2 + p3) * t3)
        return v.coerceIn(0f, 1f)
    }

    /** Density per spec: (0.3 + 0.65·s) · (0.55 + 0.45·depth), depth 0 at the top of the area, 1 at the baseline. */
    fun density(level: Float, depth: Float): Float = (0.3f + 0.65f * level) * (0.55f + 0.45f * depth)

    /** Ordered Bayer 8×8, like the illustrations and the radar. */
    fun mask(levels: List<Float>): DotMask {
        val width = stripWidth(levels.size)
        return Dither.mask(ceil(width / Dither.CELL).toInt(), ROWS) { col, row -> cell(levels, width, col, row) }
    }

    private fun cell(levels: List<Float>, width: Float, col: Int, row: Int): Float {
        val cx = col * Dither.CELL + Dither.CELL / 2f
        val level = levelAt(levels, cx / width)
        val h = level * HEIGHT
        val top = HEIGHT - h
        val cy = row * Dither.CELL + Dither.CELL / 2f
        return if (h < Dither.CELL / 2f || cy < top) 0f else density(level, ((cy - top) / h).coerceIn(0f, 1f))
    }
}

/**
 * The 920 × 270 dithered rain chart (no outline) with baseline and 15-minute ticks. It is a
 * window on a strip that runs 12 h 90 min ahead: [scrollMinutes] slides it (see
 * [WeatherMath.scrollMinutes]), and the dots, ticks and labels move together. At rest the
 * labels say "Now" and "90 min"; scrolled, they give the clock time every half hour.
 * [rates] (from [WeatherMath.chartStrip]) is null when there's no radar coverage. When it's
 * dry, only the flat baseline shows.
 */
@Composable
fun NowcastChart(
    rates: List<Double>?,
    startEpochSeconds: Long,
    zone: ZoneId,
    scrollMinutes: Int,
    fine: Boolean = false,
    onDoubleTap: () -> Unit = {},
    /** Shown instead of the chart when [rates] is null. */
    message: String = "No radar coverage here",
    modifier: Modifier = Modifier,
) {
    val colors = LightThemeTokens.colors
    val pieces by produceState<List<Path>>(emptyList(), rates) {
        value = withContext(Dispatchers.Default) {
            val mask = rates?.let { r -> NowcastGeometry.mask(r.map(WeatherMath::nowcastLevel)) }
            if (mask == null) {
                emptyList()
            } else {
                (0 until mask.cols step NowcastGeometry.PIECE_COLS).map { from ->
                    mask.toPath(from until minOf(from + NowcastGeometry.PIECE_COLS, mask.cols))
                }
            }
        }
    }
    val scrolled = scrollMinutes > 0
    val labels = remember(startEpochSeconds, zone, scrolled) { NowcastGeometry.labels(startEpochSeconds, zone, scrolled) }
    val ticks = remember(startEpochSeconds, zone, scrolled) {
        NowcastGeometry.ticks(startEpochSeconds, zone, scrolled).map { it to NowcastGeometry.isLongTick(startEpochSeconds, zone, it, scrolled) }
    }

    // Slides between steps (in minutes). Classic: a short eased slide per click, which stops
    // between clicks; the way back to now after the pause takes a little longer. Hi-fi: a
    // critically damped spring, which keeps its speed when the next click retargets it, so a
    // turning wheel glides and the chart settles softly when it stops.
    val offset = remember { Animatable(0f) }
    LaunchedEffect(scrollMinutes, fine) {
        if (fine) {
            offset.animateTo(scrollMinutes.toFloat(), spring(dampingRatio = 1f, stiffness = FINE_STIFFNESS))
        } else {
            val distance = abs(scrollMinutes - offset.targetValue) / WeatherMath.SCROLL_STEP_MINUTES
            offset.animateTo(scrollMinutes.toFloat(), tween((160 + 10 * distance).roundToInt().coerceAtMost(700), easing = FastOutSlowInEasing))
        }
    }
    val currentOnDoubleTap by rememberUpdatedState(onDoubleTap)

    // Chart area 270, baseline 2, ticks 12, gap 8, label 40 (Figma: baseline y=956, labels y=978).
    Box(
        modifier = modifier
            .width(920.dpx())
            .height(332.dpx())
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { currentOnDoubleTap() }) },
    ) {
        if (rates == null) {
            LightText(
                text = message,
                variant = LightTextVariant.Superfine,
                lighten = true,
                align = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().align(Alignment.Center),
            )
            return@Box
        }

        Canvas(modifier = Modifier.width(920.dpx()).height(284.dpx()).clipToBounds()) {
            val s = size.width / NowcastGeometry.WIDTH
            // Whole screen pixels, so the dots stay crisp while sliding.
            val shift = (offset.value * NowcastGeometry.PX_PER_MINUTE * s).roundToInt() / s
            val pieceWidth = NowcastGeometry.PIECE_COLS * Dither.CELL
            scale(s, pivot = Offset.Zero) {
                translate(left = -shift) {
                    val first = floor(shift / pieceWidth).toInt()
                    val last = floor((shift + NowcastGeometry.WIDTH) / pieceWidth).toInt()
                    for (i in first..last) pieces.getOrNull(i)?.let { drawPath(it, colors.content) }

                    for ((minutes, long) in ticks) {
                        val x = minutes * NowcastGeometry.PX_PER_MINUTE
                        if (x < shift - 2f || x > shift + NowcastGeometry.WIDTH) continue
                        drawRect(colors.contentSecondary, Offset(x, NowcastGeometry.HEIGHT + 2f), Size(2f, if (long) 12f else 8f))
                    }
                }
                drawRect(colors.contentSecondary.copy(alpha = 0.4f), Offset(0f, NowcastGeometry.HEIGHT), Size(NowcastGeometry.WIDTH, 2f))
            }
        }

        // Each label is centred on its tick but kept inside the chart, so "Now" starts flush left
        // and "90 min" ends flush right at rest. A label goes when its tick leaves the window.
        Layout(
            content = { labels.forEach { LightText(text = it.second, variant = LightTextVariant.Superfine, maxLines = 1) } },
            modifier = Modifier.offset(y = 292.dpx()).width(920.dpx()),
        ) { measurables, constraints ->
            val placeables = measurables.map { it.measure(Constraints()) }
            val width = constraints.maxWidth
            val perDesignPx = width / NowcastGeometry.WIDTH
            val shift = offset.value * NowcastGeometry.PX_PER_MINUTE
            layout(width, placeables.maxOfOrNull { it.height } ?: 0) {
                placeables.forEachIndexed { i, p ->
                    val tick = (labels[i].first * NowcastGeometry.PX_PER_MINUTE - shift) * perDesignPx
                    if (tick < -1f || tick > width + 1f) return@forEachIndexed
                    val x = (tick - p.width / 2f).coerceIn(0f, (width - p.width).toFloat().coerceAtLeast(0f))
                    p.place(x.roundToInt(), 0)
                }
            }
        }
    }
}

/** Hi-fi scrolling's spring: about a quarter second to settle after the last click. */
private const val FINE_STIFFNESS = 120f
