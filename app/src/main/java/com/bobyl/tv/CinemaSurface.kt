package com.bobyl.tv

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private val surfaceShape = RoundedCornerShape(CinemaStyle.Corner)
// Keep the measured TV on local focus outlines. Other devices retain the animated overlay.
internal val useLocalTvFocus = android.os.Build.MODEL == "CHSTB02"
private val surfaceEasing = CubicBezierEasing(.23f, 1f, .32f, 1f)

// Idle cells have no animation jobs. Sample both transforms from the same frame.
private class SurfaceTransform(initialScale: Float, initialLift: Float) {
    val scale = mutableFloatStateOf(initialScale)
    val lift = mutableFloatStateOf(initialLift)
    private var targetScale = initialScale
    private var targetLift = initialLift
    private var animation: Job? = null

    fun update(scope: CoroutineScope, nextScale: Float, nextLift: Float, pressed: Boolean, motion: Boolean) {
        if (motion && targetScale == nextScale && targetLift == nextLift) return
        targetScale = nextScale
        targetLift = nextLift
        animation?.cancel()
        animation = null
        if (!motion) {
            scale.floatValue = nextScale
            lift.floatValue = nextLift
            return
        }
        val fromScale = scale.floatValue
        val fromLift = lift.floatValue
        val scaleMs = if (pressed) CinemaStyle.PressDuration else CinemaStyle.FocusDuration
        val liftMs = CinemaStyle.FocusDuration
        val duration = if (fromLift == nextLift) scaleMs else maxOf(scaleMs, liftMs)
        animation = scope.launch {
            animate(0f, duration.toFloat(), animationSpec = tween(duration, easing = LinearEasing)) { elapsed, _ ->
                val progress = surfaceEasing.transform((elapsed / scaleMs).coerceIn(0f, 1f))
                scale.floatValue = fromScale + (nextScale - fromScale) * progress
                if (fromLift != nextLift) {
                    val rise = if (scaleMs == liftMs) progress else surfaceEasing.transform((elapsed / liftMs).coerceIn(0f, 1f))
                    lift.floatValue = fromLift + (nextLift - fromLift) * rise
                }
            }
        }
    }
}

/** Visual treatment only. The caller remains the sole owner of input and focus. */
@Composable
internal fun Modifier.cinemaSurface(
    focused: Boolean,
    selected: Boolean = false,
    pressed: Boolean = false,
    enabled: Boolean = true,
    shape: Shape = surfaceShape,
    scaleOnFocus: Boolean = false,
    focusFrameTarget: CinemaFilmFocusTarget? = null,
): Modifier {
    val motion = cinemaMotionEnabled()
    val active = enabled && focused
    val scale = if (!motion) 1f else if (enabled && pressed) .99f else if (scaleOnFocus && active) 1.025f else 1f
    val lift = if (motion && scaleOnFocus && active && !pressed) -1.5f else 0f
    val density = LocalDensity.current.density
    val elevation = if (active) 8.dp else 2.dp
    val layerShape = shape
    val surface = when {
        !enabled -> CinemaStyle.Surface
        pressed -> CinemaStyle.Pressed
        selected -> CinemaStyle.Selected
        active -> CinemaStyle.Raised
        else -> CinemaStyle.Surface
    }
    if (useLocalTvFocus) {
        // The natural scroll clips this outline. No window overlay, shadow pass or per-frame tracking.
        return this.graphicsLayer {
            scaleX = scale
            scaleY = scale
            translationY = lift * density
            this.shape = layerShape
            clip = true
        }.background(surface).border(
            if (active) 2.dp else 1.dp,
            when {
                active -> CinemaStyle.Focus
                selected -> CinemaStyle.Outline
                else -> CinemaStyle.Outline.copy(alpha = .35f)
            }, shape)
    }
    val transform = remember { SurfaceTransform(scale, lift) }
    val scope = rememberCoroutineScope()
    SideEffect { transform.update(scope, scale, lift, pressed, motion) }
    return this
        .graphicsLayer {
            scaleX = transform.scale.floatValue
            scaleY = scaleX
            translationY = transform.lift.floatValue * density
            shadowElevation = elevation.toPx()
            this.shape = layerShape
            clip = true
            focusFrameTarget?.invalidateGeometry()
        }
        .background(surface)
        .drawWithCache {
            val light = Brush.linearGradient(
                listOf(CinemaStyle.Accent.copy(alpha = if (enabled && pressed) .18f else if (selected || active) .12f else .045f), Color.Transparent),
                start = Offset.Zero, end = Offset(size.width * .7f, size.height))
            onDrawBehind { drawRect(light) }
        }
        // Film targets delegate only their bright outline to the window overlay.
        .border(if (active && focusFrameTarget == null) 2.dp else 1.dp,
            if (active && focusFrameTarget == null) CinemaStyle.Focus else if (selected) CinemaStyle.Outline else CinemaStyle.Outline.copy(alpha = .35f), shape)
        .cinemaFilmTarget(focusFrameTarget)
}

/** Focus changes affect drawing order during placement, without changing measurement. */
internal fun MeasureScope.measureCinemaFocusZIndex(
    measurable: Measurable,
    constraints: Constraints,
    focused: State<Boolean>,
): MeasureResult {
    val placeable = measurable.measure(constraints)
    return layout(placeable.width, placeable.height) {
        placeable.place(0, 0, zIndex = if (focused.value) 1f else 0f)
    }
}

/** Soft room light, with no shader, bitmap allocation or continuously running animation. */
internal fun Modifier.cinemaBackdrop(): Modifier = if (useLocalTvFocus) background(CinemaStyle.Background)
else background(CinemaStyle.Background).drawWithCache {
    val light = Brush.radialGradient(
        listOf(CinemaStyle.Raised.copy(alpha = .55f), Color.Transparent),
        center = Offset(size.width * .55f, -size.height * .1f), radius = size.width * .75f)
    onDrawBehind { drawRect(light) }
}
