package com.suarez.coder.ui.motion

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize

/**
 * Tessera 120Hz Silky Motion Choreography:
 * - Soft tab/page crossfade + subtle scale-in (no jarring jumps)
 * - Tactile press spring physics with subtle haptic feedback
 * - Smooth content expansion spring for trace capsules, diffs, and approval cards
 */
object TesseraMotion {
    val pressSpring: SpringSpec<Float> = spring(dampingRatio = 0.75f, stiffness = 500f)
    val expandSpring: SpringSpec<IntSize> = spring(dampingRatio = 0.84f, stiffness = 380f)
    val dockSpring: SpringSpec<Dp> = spring(dampingRatio = 0.82f, stiffness = 420f)

    val tabTransitionSpec: ContentTransform
        get() = (fadeIn(animationSpec = tween(220)) +
            scaleIn(initialScale = 0.985f, animationSpec = tween(220)))
            .togetherWith(fadeOut(animationSpec = tween(160)))
}

/**
 * Tactile spring compression (`0.965f`) on press without consuming pointer events,
 * so `clickable`, `onClick`, and lazy scrolling remain 100% responsive.
 */
fun Modifier.pressScale(
    enabled: Boolean = true,
    targetScale: Float = 0.965f,
    hapticOnPress: Boolean = true,
): Modifier = composed {
    if (!enabled) return@composed this
    val haptic = LocalHapticFeedback.current
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed) targetScale else 1f,
        animationSpec = TesseraMotion.pressSpring,
        label = "tesseraPressScale",
    )
    this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .pointerInput(enabled, hapticOnPress) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    when (event.type) {
                        PointerEventType.Press -> {
                            if (!pressed) {
                                pressed = true
                                if (hapticOnPress) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            }
                        }
                        PointerEventType.Release,
                        PointerEventType.Exit -> {
                            pressed = false
                        }
                        PointerEventType.Move -> {
                            if (event.changes.none { it.pressed }) {
                                pressed = false
                            }
                        }
                    }
                }
            }
        }
}
