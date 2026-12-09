package io.github.t000re.vaer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.ui.LightThemeTokens
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Rain or snow falling faintly over Today (tap the illustration): one drop or flake per
 * 0.1 mm, on the same 6 px grid as everything else, moving in lo-fi hops. The wind sets the
 * direction and the pace: without wind rain falls straight down, five to seven cells a frame
 * at 12.5 frames a second; a strong westerly drives it faster, slanting in from the left.
 * Drops are streaks of three dots along their path. Only the east–west part of the wind
 * shows: the screen has no depth. Rain is a pure function of the frame; snow, being light
 * and at the wind's mercy, is a small simulation ([SnowField]). See tests.
 */
object Fall {
    const val RAIN_FRAME_MS = 80L
    const val SNOW_FRAME_MS = 100L
    /** 20 mm: past that the screen would only get busier, not more telling. */
    const val MAX = 200

    /** Drops or flakes for [mm] millimetres: one per 0.1 mm. */
    fun count(mm: Double): Int = (mm * 10).roundToInt().coerceIn(0, MAX)

    /**
     * A raindrop's cells per frame, across (positive to the right, i.e. east) and down, for its
     * own speed factor [random] (0..1), in [windSpeed] m/s from [windFrom] degrees.
     */
    fun velocity(random: Float, windSpeed: Double, windFrom: Double?): Pair<Float, Float> {
        val wind = windSpeed.coerceIn(0.0, 30.0)
        return Pair((east(windSpeed, windFrom) * 0.5).toFloat(), ((5 + random * 2) * (1 + wind / 20)).toFloat())
    }

    /** The wind towards the east in m/s: a westerly (from 270°) gives +speed, an easterly −speed. */
    fun east(windSpeed: Double, windFrom: Double?): Double =
        if (windFrom == null) 0.0 else -windSpeed.coerceIn(0.0, 30.0) * sin(Math.toRadians(windFrom))

    /** The dots of [count] raindrops at [frame], over [cols] × [rows] cells. */
    fun mask(
        count: Int,
        frame: Int,
        cols: Int,
        rows: Int,
        windSpeed: Double = 0.0,
        windFrom: Double? = null,
    ): DotMask {
        val mask = DotMask(cols, rows)
        if (cols <= 0 || rows <= 0) return mask
        val span = rows + 4 // a particle leaves at the bottom before it comes back at the top
        for (i in 0 until count) {
            val random = Random(i * 7919 + 17)
            val col0 = random.nextInt(cols)
            val phase = random.nextFloat() * span
            val (vx, vy) = velocity(random.nextFloat(), windSpeed, windFrom)
            val row = floor((phase + frame * vy) % span).toInt() - 3
            val col = col0 + (frame * vx).roundToInt()
            // Three dots along the path, a row apart: straight down without wind.
            for (k in 0..2) mask[Math.floorMod(col + (k * vx / vy).roundToInt(), cols), row + k] = true
        }
        return mask
    }

    internal val PLUS = listOf(0 to 0, -1 to 0, 1 to 0, 0 to -1, 0 to 1)
}

/**
 * Snow as flakes with their own state, stepped a frame at a time (10 a second). Flakes sink
 * slowly, half to one cell a frame, and drift with the wind at about a quarter of its m/s
 * in cells a frame, so 7 m/s carries them three times as far sideways as down. What makes
 * it look like weather rather than a program is that the wind isn't the same everywhere:
 * - Eddies: small patches of gusty air (8–20 cells across, up to four at once, about one
 *   new every 1.5 s) that come and go at random,
 *   travel with the wind a little faster than the snow, and push and swirl only the flakes
 *   inside them, fast (up to a few cells a frame), clockwise or not.
 * - Puffs: now and then a single flake is flicked off in a direction of its own, mostly
 *   downwind but anywhere within a half turn of it, and the direction curls (up to a third
 *   of a turn a frame, so sometimes a small loop) as the puff dies out over about a second.
 * - Flakes differ: each takes 75–125 % of the drift and rocks on its own rhythm and reach,
 *   which is nearly all there is in calm air.
 * Each flake has a little inertia (it moves a third of the way towards where the air would
 * take it each frame), so gusts ease in and out instead of jerking. A flake leaving at the
 * bottom comes back at the top somewhere new; sideways they wrap. Seeded, so the same steps
 * give the same snow (tests).
 */
class SnowField(val count: Int, val cols: Int, val rows: Int, seed: Int = 1) {
    private val random = Random(seed)
    private val x = FloatArray(count) { random.nextFloat() * cols }
    private val y = FloatArray(count) { random.nextFloat() * (rows + 4) - 2 }
    private val vx = FloatArray(count)
    private val vy = FloatArray(count)
    private val sink = FloatArray(count) { 0.5f + random.nextFloat() * 0.5f }
    private val phase = FloatArray(count) { random.nextFloat() * 6.28f }
    private val swayRate = FloatArray(count) { 0.15f + random.nextFloat() * 0.25f }
    private val swayReach = FloatArray(count) { 0.2f + random.nextFloat() * 0.35f }
    /** How much the wind takes this flake: flakes differ in size and shape. */
    private val catch = FloatArray(count) { 0.75f + random.nextFloat() * 0.5f }
    // A puff: its speed (decays), direction (curls) and curl per frame.
    private val puff = FloatArray(count)
    private val puffAngle = FloatArray(count)
    private val puffCurl = FloatArray(count)

    private class Eddy(var x: Float, var y: Float, val radius: Float, val strength: Float, val spin: Float, val life: Int) {
        var age = 0
    }
    private val eddies = ArrayList<Eddy>()

    var frame = 0
        private set

    /** Steps until [target] (no-op if already there): drawing may ask for the same frame twice. */
    fun advanceTo(target: Int, windSpeed: Double, windFrom: Double?) {
        while (frame < target) step(windSpeed, windFrom)
    }

    fun step(windSpeed: Double, windFrom: Double?) {
        frame++
        val east = Fall.east(windSpeed, windFrom).toFloat()
        val wind = windSpeed.coerceIn(0.0, 30.0).toFloat()
        // How lively the air is: some life even when calm, more in wind.
        val gustiness = (0.5f + wind / 8f).coerceAtMost(2f)
        val drift = east * DRIFT
        val downwind = if (east >= 0f) 0f else PI.toFloat() // screen angle: 0 is right

        // Eddies come and go: about one every 2 s, up to three at a time.
        if (eddies.size < 4 && random.nextFloat() < 0.07f) {
            eddies += Eddy(
                x = random.nextFloat() * cols,
                y = random.nextFloat() * rows,
                radius = 4f + random.nextFloat() * 6f,
                strength = gustiness * (1.2f + random.nextFloat() * 1.8f),
                spin = if (random.nextBoolean()) 1f else -1f,
                life = 8 + random.nextInt(15),
            )
        }
        for (e in eddies) {
            e.age++
            e.x += drift * 1.6f + (random.nextFloat() - 0.5f) * 0.6f
            e.y += 0.3f + (random.nextFloat() - 0.5f) * 0.6f
        }
        eddies.removeAll { it.age >= it.life }

        for (i in 0 until count) {
            // Where the air would take the flake this frame.
            var tx = drift * catch[i] + sin(frame * swayRate[i] + phase[i]) * swayReach[i]
            var ty = sink[i] * (1f + wind / 40f)
            for (e in eddies) {
                var dx = x[i] - e.x
                if (dx > cols / 2f) dx -= cols
                if (dx < -cols / 2f) dx += cols
                val dy = y[i] - e.y
                val d = kotlin.math.sqrt(dx * dx + dy * dy)
                if (d >= e.radius) continue
                // Strongest in the middle, swelling and fading over the eddy's life.
                val k = e.strength * (1f - d / e.radius) * sin(PI.toFloat() * e.age / e.life)
                val push = if (east == 0f) 0f else kotlin.math.sign(east)
                val nd = d.coerceAtLeast(0.5f)
                tx += k * (push + e.spin * -dy / nd)
                ty += k * (e.spin * dx / nd) * 0.8f
            }
            if (puff[i] < 0.1f && random.nextFloat() < 0.012f * gustiness) {
                puff[i] = gustiness * (1.5f + random.nextFloat() * 2f)
                puffAngle[i] = downwind + (random.nextFloat() - 0.5f) * PI.toFloat()
                // Up to about a third of a turn a frame: a puff can loop a flake right round.
                puffCurl[i] = (random.nextFloat() - 0.5f) * 2.2f
            }
            if (puff[i] >= 0.1f) {
                tx += puff[i] * kotlin.math.cos(puffAngle[i])
                ty += puff[i] * sin(puffAngle[i])
                puffAngle[i] += puffCurl[i]
                puff[i] *= 0.82f
            }
            vx[i] += (tx - vx[i]) * INERTIA
            vy[i] += (ty - vy[i]) * INERTIA
            x[i] += vx[i]
            y[i] += vy[i]
            if (y[i] > rows + 2) {
                y[i] = -2f
                x[i] = random.nextFloat() * cols
            } else if (y[i] < -4f) {
                y[i] = -4f // blown up off the screen: held there until it sinks back
            }
            x[i] = ((x[i] % cols) + cols) % cols
        }
    }

    /** Flake [i]'s column and row, unrounded. */
    fun position(i: Int): Pair<Float, Float> = Pair(x[i], y[i])

    /** Flake [i]'s last move, cells across and down. */
    fun velocity(i: Int): Pair<Float, Float> = Pair(vx[i], vy[i])

    fun mask(): DotMask {
        val mask = DotMask(cols, rows)
        for (i in 0 until count) {
            val col = x[i].roundToInt()
            val row = y[i].roundToInt()
            for ((dx, dy) in Fall.PLUS) mask[Math.floorMod(col + dx, cols), row + dy] = true
        }
        return mask
    }

    private companion object {
        /** Cells a frame per m/s of wind towards the east. */
        const val DRIFT = 0.27f
        const val INERTIA = 0.4f
    }
}

/** The falling layer, filling its parent; draws nothing for [count] 0. Runs while composed. */
@Composable
fun FallingWeather(snow: Boolean, count: Int, windSpeed: Double, windFrom: Double?, modifier: Modifier = Modifier) {
    val color = LightThemeTokens.colors.content.copy(alpha = FALL_ALPHA)
    var frame by remember { mutableIntStateOf(0) }
    LaunchedEffect(snow) {
        while (true) {
            delay(if (snow) Fall.SNOW_FRAME_MS else Fall.RAIN_FRAME_MS)
            frame++
        }
    }
    // The snow's state, made once its size is known and again if the amount or size changes.
    var field by remember { mutableStateOf<SnowField?>(null) }
    Canvas(modifier = modifier.fillMaxSize()) {
        if (count == 0) return@Canvas
        val s = size.width / DESIGN_WIDTH
        val cols = (DESIGN_WIDTH / Dither.CELL).toInt()
        val rows = (size.height / s / Dither.CELL).toInt()
        val mask = if (snow) {
            val f = field?.takeIf { it.count == count && it.cols == cols && it.rows == rows && it.frame <= frame }
                ?: SnowField(count, cols, rows).also { field = it }
            f.advanceTo(frame, windSpeed, windFrom)
            f.mask()
        } else {
            Fall.mask(count, frame, cols, rows, windSpeed, windFrom)
        }
        drawPath(mask.toPath(s), color)
    }
}

/** Very faint: weather in the background, not on top of the numbers. */
private const val FALL_ALPHA = 0.3f
