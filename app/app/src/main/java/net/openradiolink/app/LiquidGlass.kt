@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package net.openradiolink.app

import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt

internal val LocalReducedMotion = staticCompositionLocalOf { false }

internal class Haptics(private val view: android.view.View) {
    fun tick() {
        runCatching { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
    }
    fun click() {
        runCatching {
            val code = if (Build.VERSION.SDK_INT >= 23) HapticFeedbackConstants.CONTEXT_CLICK else HapticFeedbackConstants.KEYBOARD_TAP
            view.performHapticFeedback(code)
        }
    }
    fun heavy() {
        runCatching { view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
    }
}

@Composable internal fun rememberHaptics(): Haptics {
    val view = LocalView.current
    return remember(view) { Haptics(view) }
}

internal fun Modifier.pressableSpring(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    pressedScale: Float = 0.97f,
): Modifier = composed {
    val reduced = LocalReducedMotion.current
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (enabled && pressed && !reduced) pressedScale else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "pressSpring",
    )
    this.scale(scale)
}

@Composable internal fun AmbientGlassBackdrop(
    activity: RadioActivity,
    modifier: Modifier = Modifier,
) {
    val dark = LocalRadioDark.current
    val reduced = LocalReducedMotion.current
    val baseBg by animateColorAsState(
        targetValue = if (dark) Color(0xFF050608) else Color(0xFFF3F4F8),
        animationSpec = tween(360),
        label = "ambientBase",
    )
    val orbAColor by animateColorAsState(
        targetValue = when (activity) {
            RadioActivity.RECEIVE -> if (dark) Color(0x4022C55E) else Color(0x3316A34A)
            RadioActivity.TRANSMIT -> if (dark) Color(0x47EF4444) else Color(0x38DC2626)
            RadioActivity.IDLE -> if (dark) Color(0x33FF5A1F) else Color(0x2AE84E1B)
        },
        animationSpec = tween(550),
        label = "orbA",
    )
    val orbBColor by animateColorAsState(
        targetValue = when (activity) {
            RadioActivity.RECEIVE -> if (dark) Color(0x3010B981) else Color(0x2834D399)
            RadioActivity.TRANSMIT -> if (dark) Color(0x35F97316) else Color(0x2AF97316)
            RadioActivity.IDLE -> if (dark) Color(0x2438BDF8) else Color(0x2660A5FA)
        },
        animationSpec = tween(550),
        label = "orbB",
    )
    val orbCColor by animateColorAsState(
        targetValue = if (dark) Color(0x228B5CF6) else Color(0x1E8B5CF6),
        animationSpec = tween(550),
        label = "orbC",
    )
    val drift = if (reduced) 0f else {
        val inf = rememberInfiniteTransition(label = "ambientDrift")
        inf.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(9000, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "driftPhase",
        ).value
    }

    Canvas(modifier.fillMaxSize().background(baseBg)) {
        val w = size.width
        val h = size.height
        val rA = maxOf(w, h) * 0.56f
        val rB = maxOf(w, h) * 0.50f
        val rC = maxOf(w, h) * 0.46f
        val cA = Offset(w * (0.14f + 0.08f * drift), h * (0.06f + 0.04f * drift))
        val cB = Offset(w * (0.90f - 0.07f * drift), h * (0.28f + 0.06f * drift))
        val cC = Offset(w * (0.36f + 0.06f * (1f - drift)), h * (0.90f - 0.05f * drift))
        drawCircle(Brush.radialGradient(listOf(orbAColor, Color.Transparent), center = cA, radius = rA), radius = rA, center = cA)
        drawCircle(Brush.radialGradient(listOf(orbBColor, Color.Transparent), center = cB, radius = rB), radius = rB, center = cB)
        drawCircle(Brush.radialGradient(listOf(orbCColor, Color.Transparent), center = cC, radius = rC), radius = rC, center = cC)
    }
}

@Composable internal fun GlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(20.dp),
    elevated: Boolean = false,
    accentBorder: Color? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val dark = LocalRadioDark.current
    val reduced = LocalReducedMotion.current
    val haptics = rememberHaptics()
    val interaction = remember { MutableInteractionSource() }
    val fill = when {
        reduced && dark -> if (elevated) Color(0xFF1A1C23) else Color(0xFF121318)
        reduced -> Color.White
        dark && elevated -> Color(0xCC1E212B)
        dark -> Color(0xB8171922)
        elevated -> Color(0xE0FFFFFF)
        else -> Color(0xCCFFFFFF)
    }
    val rimTop = accentBorder?.copy(alpha = if (dark) 0.65f else 0.55f)
        ?: if (dark) Color.White.copy(alpha = if (elevated) 0.22f else 0.16f) else Color.White.copy(alpha = 0.96f)
    val rimBottom = accentBorder?.copy(alpha = if (dark) 0.26f else 0.22f)
        ?: if (dark) Color.White.copy(alpha = 0.05f) else Color(0xFF0F172A).copy(alpha = 0.09f)
    val borderBrush = Brush.verticalGradient(listOf(rimTop, rimBottom))
    val shadowElev = if (dark) 0.dp else if (elevated) 10.dp else 4.dp

    val baseMod = modifier
        .then(if (onClick != null) Modifier.pressableSpring(interaction, enabled) else Modifier)
        .shadow(shadowElev, shape, ambientColor = Color(0x1E0F172A), spotColor = Color(0x240F172A))
        .clip(shape)
        .background(fill)
        .border(BorderStroke(1.dp, borderBrush), shape)
        .then(
            if (onClick != null) {
                Modifier.clickable(
                    interactionSource = interaction,
                    indication = ripple(bounded = true),
                    enabled = enabled,
                    onClick = { haptics.tick(); onClick() },
                )
            } else Modifier
        )
    Box(baseMod) { content() }
}

@Composable internal fun LiquidSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    activeColor: Color? = null,
) {
    val dark = LocalRadioDark.current
    val reduced = LocalReducedMotion.current
    val haptics = rememberHaptics()
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val onTint = activeColor ?: green
    val trackColor by animateColorAsState(
        targetValue = when {
            !enabled -> if (dark) Color(0xFF22252E) else Color(0xFFE2E5EC)
            checked -> onTint
            else -> if (dark) Color(0xFF262A35) else Color(0xFFD9DCE5)
        },
        animationSpec = tween(200),
        label = "switchTrack",
    )
    val thumbWidth by animateDpAsState(
        targetValue = if (pressed && enabled && !reduced) 26.dp else 22.dp,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "switchStretch",
    )
    val trackW = 50.dp
    val trackH = 28.dp
    val pad = 3.dp
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) trackW - pad * 2 - thumbWidth else 0.dp,
        animationSpec = if (reduced) snap() else spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
        label = "switchSlide",
    )
    val borderCol = if (checked && enabled) onTint.copy(alpha = 0.65f) else if (dark) Color.White.copy(alpha = 0.14f) else Color(0xFF0F172A).copy(alpha = 0.10f)

    Box(
        modifier
            .size(trackW, trackH)
            .clip(CircleShape)
            .background(trackColor)
            .border(1.dp, borderCol, CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Switch,
                onClick = { haptics.click(); onCheckedChange(!checked) },
            )
            .padding(pad),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .offset(x = thumbOffset)
                .size(width = thumbWidth, height = trackH - pad * 2)
                .shadow(if (enabled) 3.dp else 0.dp, CircleShape)
                .clip(CircleShape)
                .background(if (enabled) Color.White else Color.White.copy(alpha = 0.65f))
                .border(0.8.dp, Color.White.copy(alpha = 0.9f), CircleShape),
        )
    }
}

@Composable internal fun LiquidSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
    steps: Int = 0,
    enabled: Boolean = true,
    bipolarZero: Boolean = false,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val dark = LocalRadioDark.current
    val reduced = LocalReducedMotion.current
    val haptics = rememberHaptics()
    val accent = MaterialTheme.colorScheme.primary
    val trackBg = if (dark) Color.White.copy(alpha = 0.14f) else Color(0xFF0F172A).copy(alpha = 0.12f)
    val zeroColor = if (dark) Color.White.copy(alpha = 0.42f) else Color(0xFF0F172A).copy(alpha = 0.30f)

    var widthPx by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    var lastSnapped by remember { mutableFloatStateOf(value) }

    val minV = valueRange.start
    val maxV = valueRange.endInclusive
    val span = (maxV - minV).coerceAtLeast(0.0001f)

    fun snap(raw: Float): Float {
        val clamped = raw.coerceIn(minV, maxV)
        return if (steps > 0) {
            val idx = ((clamped - minV) / span * (steps + 1)).roundToInt().coerceIn(0, steps + 1)
            minV + span * idx / (steps + 1)
        } else clamped
    }

    fun valueForX(x: Float): Float {
        if (widthPx <= 1f) return value
        val pad = 16f
        val usable = (widthPx - pad * 2).coerceAtLeast(1f)
        val frac = ((x - pad) / usable).coerceIn(0f, 1f)
        return snap(minV + frac * span)
    }

    fun emitValue(next: Float) {
        if (abs(next - lastSnapped) > 0.0001f) {
            val atEnd = abs(next - minV) < 0.001f || abs(next - maxV) < 0.001f
            val atZero = bipolarZero && abs(next) < 0.001f
            if (atEnd || atZero) haptics.click() else haptics.tick()
            lastSnapped = next
        }
        onValueChange(next)
    }

    val animVal by animateFloatAsState(
        targetValue = value.coerceIn(minV, maxV),
        animationSpec = if (dragging || reduced) snap() else spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMedium),
        label = "sliderVal",
    )
    val trackHeight by animateDpAsState(
        targetValue = if (dragging && enabled && !reduced) 9.dp else 6.dp,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
        label = "sliderTrackH",
    )
    val thumbProgress by animateFloatAsState(
        targetValue = if (dragging && enabled && !reduced) 1f else 0f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "sliderThumbMorph",
    )

    Box(
        modifier
            .fillMaxWidth()
            .height(42.dp)
            .onSizeChanged { widthPx = it.width.toFloat() }
            .pointerInput(enabled, minV, maxV, steps, widthPx) {
                if (!enabled) return@pointerInput
                detectTapGestures { offset ->
                    val next = valueForX(offset.x)
                    emitValue(next)
                    onValueChangeFinished?.invoke()
                }
            }
            .pointerInput(enabled, minV, maxV, steps, widthPx) {
                if (!enabled) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        dragging = true
                        emitValue(valueForX(offset.x))
                    },
                    onDragEnd = {
                        dragging = false
                        onValueChangeFinished?.invoke()
                    },
                    onDragCancel = {
                        dragging = false
                        onValueChangeFinished?.invoke()
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        emitValue(valueForX(change.position.x))
                    },
                )
            }
            .semantics { stateDescription = "${value.roundToInt()}" },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val pad = 16.dp.toPx()
            val usable = (size.width - pad * 2).coerceAtLeast(1f)
            val cy = size.height / 2f
            val th = trackHeight.toPx()
            val cr = CornerRadius(th / 2f, th / 2f)

            drawRoundRect(trackBg, Offset(pad, cy - th / 2f), Size(usable, th), cr)

            val frac = ((animVal - minV) / span).coerceIn(0f, 1f)
            val tx = pad + usable * frac

            if (bipolarZero && minV < 0f && maxV > 0f) {
                val zFrac = ((0f - minV) / span).coerceIn(0f, 1f)
                val zx = pad + usable * zFrac
                drawLine(zeroColor, Offset(zx, cy - th * 1.15f), Offset(zx, cy + th * 1.15f), strokeWidth = 1.5.dp.toPx())
                val left = minOf(zx, tx)
                val w = abs(tx - zx)
                if (w > 0.5f) {
                    val fillColor = if (!enabled) trackBg else if (animVal >= 0f) accent else accent.copy(alpha = 0.65f)
                    drawRoundRect(fillColor, Offset(left, cy - th / 2f), Size(w, th), cr)
                }
            } else if (tx > pad + 0.5f) {
                val fillBrush = if (enabled) Brush.horizontalGradient(listOf(accent.copy(alpha = 0.85f), accent), pad, tx)
                else Brush.horizontalGradient(listOf(trackBg, trackBg), pad, tx)
                drawRoundRect(fillBrush, Offset(pad, cy - th / 2f), Size(tx - pad, th), cr)
            }

            // Liquid Glass Thumb (morphs into translucent glass lens while dragging)
            val tw = (24.dp.toPx() + 8.dp.toPx() * thumbProgress)
            val thumH = (18.dp.toPx() + 4.dp.toPx() * thumbProgress)
            val thumbCr = CornerRadius(thumH / 2f, thumH / 2f)
            if (thumbProgress > 0.05f && enabled) {
                drawRoundRect(
                    accent.copy(alpha = 0.22f * thumbProgress),
                    Offset(tx - tw / 2f - 4.dp.toPx(), cy - thumH / 2f - 4.dp.toPx()),
                    Size(tw + 8.dp.toPx(), thumH + 8.dp.toPx()),
                    CornerRadius((thumH + 8.dp.toPx()) / 2f),
                )
            }
            val thumbAlpha = if (!enabled) 0.55f else (0.98f - 0.52f * thumbProgress)
            drawRoundRect(
                Color.White.copy(alpha = thumbAlpha),
                Offset(tx - tw / 2f, cy - thumH / 2f),
                Size(tw, thumH),
                thumbCr,
            )
            val ringCol = if (thumbProgress > 0.1f) Color.White.copy(alpha = 0.92f)
            else if (dark) Color.White.copy(alpha = 0.35f) else Color(0xFF0F172A).copy(alpha = 0.15f)
            drawRoundRect(
                ringCol,
                Offset(tx - tw / 2f, cy - thumH / 2f),
                Size(tw, thumH),
                thumbCr,
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = (1.3f + 0.6f * thumbProgress).dp.toPx()),
            )
        }
    }
}

@Composable internal fun LiquidToastHost(hostState: SnackbarHostState, modifier: Modifier = Modifier) {
    SnackbarHost(hostState = hostState, modifier = modifier.padding(horizontal = 18.dp, vertical = 10.dp)) { data ->
        GlassSurface(shape = CircleShape, elevated = true) {
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(Modifier.size(8.dp).background(blue, CircleShape))
                Text(
                    data.visuals.message,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                )
            }
        }
    }
}

internal class UpwardOverscrollBlocker : NestedScrollConnection {
    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset = if (available.y < 0f) Offset(0f, available.y) else Offset.Zero

    override suspend fun onPostFling(
        consumed: Velocity,
        available: Velocity,
    ): Velocity = if (available.y < 0f) Velocity(0f, available.y) else Velocity.Zero
}

@Composable internal fun GlassModalBottomSheet(
    onDismissRequest: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val dark = LocalRadioDark.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val upwardBlocker = remember { UpwardOverscrollBlocker() }
    val maxSheetHeight = (LocalConfiguration.current.screenHeightDp * 0.86f).dp
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = if (dark) Color(0xF0161820) else Color(0xF5FFFFFF),
        scrimColor = Color.Black.copy(alpha = if (dark) 0.62f else 0.34f),
        contentWindowInsets = { WindowInsets(0) },
        dragHandle = {
            Box(
                Modifier
                    .padding(top = 12.dp, bottom = 6.dp)
                    .size(width = 40.dp, height = 4.5.dp)
                    .clip(CircleShape)
                    .background(if (dark) Color.White.copy(alpha = 0.24f) else Color(0xFF0F172A).copy(alpha = 0.18f))
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxSheetHeight)
                .nestedScroll(upwardBlocker)
                .navigationBarsPadding()
                .imePadding(),
            content = content,
        )
    }
}
