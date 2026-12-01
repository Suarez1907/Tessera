package com.suarez.coder.ui.shader

import android.annotation.SuppressLint
import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback

object TouchCausticRipple {

    const val DURATION_SECONDS: Float = 0.75f

    const val AGSL = """
uniform float2 uResolution;
uniform float2 uTouchPos;
uniform float uTouchTime;
uniform float uDuration;
uniform half3 uColorA;
uniform half3 uColorB;

half4 main(float2 fragCoord) {
    float age = uTouchTime;
    if (age < 0.0 || age > uDuration) {
        return half4(0.0);
    }
    float k = clamp(age / max(uDuration, 0.001), 0.0, 1.0);
    float2 res = max(uResolution, float2(1.0));
    float d = distance(fragCoord, uTouchPos);
    float radius = k * max(res.x, res.y) * 0.85;
    float width = mix(16.0, 46.0, k);
    float ring = exp(-pow((d - radius) / width, 2.0));

    float2 q = fragCoord * 0.035;
    float n = 0.5 + 0.5 * sin(d * 0.09 - age * 9.0);
    float c = sin(q.x + age * 3.1) * sin(q.y - age * 2.3);
    float caustic = 0.55 + 0.45 * c * n;

    float fade = (1.0 - k) * (1.0 - k);
    float a = clamp(ring * caustic * fade, 0.0, 1.0);
    if (a <= 0.002) {
        return half4(0.0);
    }
    half3 col = mix(uColorA, uColorB, half(clamp(ring, 0.0, 1.0)));
    return half4(col * half(a), half(a));
}
"""

    fun runtimeShader(): RuntimeShader? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { RuntimeShader(AGSL) }.getOrNull()
        } else {
            null
        }

    fun fallbackBrush(
        center: Offset,
        radius: Float,
        colorA: Color = Color(0xFF38BDF8),
        colorB: Color = Color(0xFFA78BFA),
    ): Brush = Brush.radialGradient(
        0.0f to Color.Transparent,
        0.62f to colorA.copy(alpha = 0.10f),
        0.82f to colorB.copy(alpha = 0.34f),
        1.0f to Color.Transparent,
        center = center,
        radius = radius.coerceAtLeast(1f),
    )
}

/**
 * Dokunma noktasından yayılan sıvı ışık halkası. Dokunuşta haptic tetiklenir.
 * Per-frame nesne üretimi yoktur; koordinat/zaman primitive state'lerde tutulur.
 */
@SuppressLint("NewApi")
@Composable
fun Modifier.touchCaustic(
    enabled: Boolean = true,
    colorA: Color = Color(0xFF38BDF8),
    colorB: Color = Color(0xFFA78BFA),
    onDown: (Offset) -> Unit = {},
): Modifier {
    val haptic = LocalHapticFeedback.current
    val currentOnDown = rememberUpdatedState(onDown)
    val shader = remember { TouchCausticRipple.runtimeShader() }

    val touchX = remember { mutableFloatStateOf(0f) }
    val touchY = remember { mutableFloatStateOf(0f) }
    val elapsed = remember { mutableFloatStateOf(TouchCausticRipple.DURATION_SECONDS + 1f) }
    val trigger = remember { mutableIntStateOf(0) }

    LaunchedEffect(trigger.intValue) {
        if (trigger.intValue == 0) return@LaunchedEffect
        val origin = withFrameMillis { it }
        val duration = TouchCausticRipple.DURATION_SECONDS
        while (true) {
            val now = withFrameMillis { it }
            val age = (now - origin) / 1000f
            elapsed.floatValue = age
            if (age > duration) break
        }
        elapsed.floatValue = duration + 1f
    }

    val input = Modifier.pointerInput(enabled) {
        if (!enabled) return@pointerInput
        detectTapGestures(
            onPress = { offset ->
                touchX.floatValue = offset.x
                touchY.floatValue = offset.y
                elapsed.floatValue = 0f
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                trigger.intValue += 1
                currentOnDown.value(offset)
            }
        )
    }

    if (shader == null) {
        return this.then(input).then(
            Modifier.drawWithCache {
                val center = Offset(touchX.floatValue, touchY.floatValue)
                val radius = maxOf(size.width, size.height) * 0.85f
                val brush = TouchCausticRipple.fallbackBrush(center, radius, colorA, colorB)
                onDrawWithContent {
                    drawContent()
                    if (elapsed.floatValue <= TouchCausticRipple.DURATION_SECONDS) {
                        drawRect(brush = brush)
                    }
                }
            }
        )
    }

    return this.then(input).then(
        Modifier.drawWithCache {
            val a = colorA
            val b = colorB
            shader.setFloatUniform("uResolution", size.width, size.height)
            shader.setFloatUniform("uDuration", TouchCausticRipple.DURATION_SECONDS)
            shader.setFloatUniform("uColorA", a.red, a.green, a.blue)
            shader.setFloatUniform("uColorB", b.red, b.green, b.blue)
            val brush = ShaderBrush(shader)
            onDrawWithContent {
                drawContent()
                val age = elapsed.floatValue
                if (age in 0f..TouchCausticRipple.DURATION_SECONDS) {
                    shader.setFloatUniform("uTouchPos", touchX.floatValue, touchY.floatValue)
                    shader.setFloatUniform("uTouchTime", age)
                    drawRect(brush = brush)
                }
            }
        }
    )
}
