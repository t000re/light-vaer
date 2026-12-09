package io.github.t000re.vaer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.lightClickable
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter

/**
 * Design px (Figma, 1080 px wide screen) → dp. All positions in this tool are given in
 * design px so they can be checked against Figma directly.
 */
@Composable
fun Int.dpx(): Dp = toFloat().dpx()

@Composable
fun Float.dpx(): Dp = (this * LocalConfiguration.current.screenWidthDp / DESIGN_WIDTH).dp

const val DESIGN_WIDTH = 1080f

/** Content area starts below the 120 px top bar; Figma y values are screen-absolute. */
const val CONTENT_TOP = 120

/** Top of a Figma element at screen y [y], relative to the content area. */
@Composable
fun contentY(y: Int): Dp = (y - CONTENT_TOP).dpx()

enum class Destination(val label: String) {
    TODAY("TODAY"), WEEK("WEEK"), MAP("MAP");

    /** The two other screens, left then right, in a fixed order per screen. */
    val others: List<Destination>
        get() = when (this) {
            TODAY -> listOf(WEEK, MAP)
            WEEK -> listOf(TODAY, MAP)
            MAP -> listOf(WEEK, TODAY)
        }
}

/**
 * Top bar (120 px), content, bottom bar (160 px) with the two *other* screens. The SDK's
 * bars already match the Light layout: 3 and 4 grid units, 80 px side margins.
 */
@Composable
fun YrScaffold(
    title: String,
    current: Destination,
    onNavigate: (Destination) -> Unit,
    onTitleClick: (() -> Unit)? = null,
    subtitle: String? = null,
    barCenter: (@Composable BoxScope.() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LightThemeTokens.colors.background),
    ) {
        // No back arrow: the bottom bar moves between the three screens (and system back still works).
        if (subtitle == null) {
            LightTopBar(center = LightTopBarCenter.Text(title, onClick = onTitleClick))
        } else {
            TwoLineTitle(title, subtitle, onTitleClick)
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth(), content = content)
        // [barCenter] sits between the two buttons (the map's time line), not taking taps from them.
        Box(contentAlignment = Alignment.Center) {
            LightBottomBar(
                items = current.others.map { destination ->
                    LightBarButton.Text(text = destination.label, onClick = { onNavigate(destination) })
                },
            )
            barCenter?.let { Box(modifier = Modifier.matchParentSize(), contentAlignment = Alignment.Center, content = it) }
        }
    }
}

/**
 * The top bar with the place in Detail and, under it in secondary, which time the screen
 * shows ("Now" or a clock time). Both lines are one tap target, like the plain title.
 */
@Composable
private fun TwoLineTitle(title: String, subtitle: String, onClick: (() -> Unit)?) {
    Box(
        modifier = Modifier.fillMaxWidth().height(CONTENT_TOP.dpx()),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .widthIn(max = 720.dpx())
                .let { m -> if (onClick != null) m.lightClickable(onClick = onClick) else m },
        ) {
            LightText(text = title, variant = LightTextVariant.Detail, align = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
            LightText(text = subtitle, variant = LightTextVariant.Detail, lighten = true, align = TextAlign.Center, maxLines = 1)
        }
    }
}

/** LP3 scroll wheel key codes (LightDeviceKeys.RotaryTurnUp / RotaryTurnDown). Down is later in time. */
object Wheel {
    const val UP = 317
    const val DOWN = 318

    fun step(keyCode: Int): Int? = when (keyCode) {
        DOWN -> 1
        UP -> -1
        else -> null
    }
}
