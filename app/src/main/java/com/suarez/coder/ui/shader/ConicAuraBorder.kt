package com.suarez.coder.ui.shader

import android.annotation.SuppressLint
import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Aura durumları ve paletleri.
 *
 * IDLE               -> #1F2633
 * STREAMING          -> #38BDF8 -> #818CF8
 * BOTS_ACTIVE        -> #34D399 -> #38BDF8 -> #A78BFA
 * ARCHITECT_TAKEOVER -> #FBBF24 -> #F97316
 * CI_GREEN           -> #10B981 -> #2DD4BF (900ms tek seferlik zümrüt dalga)
 * ALERT              -> #FB7185 -> #F43F5E
 */
enum class AuraState(val palette: List<Color>) {
    IDLE(listOf(Color(0xFF1F2633))),
    STREAMING(listOf(Color(0xFF38BDF8), Color(0xFF818CF8))),
    BOTS_ACTIVE(listOf(Color(0xFF34D399), Color(0xFF38BDF8), Color(0xFFA78BFA))),
    ARCHITECT_TAKEOVER(listOf(Color(0xFFFBBF24), Color(0xFFF97316))),
    CI_GREEN(listOf(Color(0xFF10B981), Color(0xFF2DD4BF))),
    ALERT(listOf(Color(0xFFFB7185), Color(0xFFF43F5E)));

    val colorA: Color get() = palette.first()
    val colorB: Color get() = palette.getOrElse(1) { colorA }
    val colorC: Color get() = palette.getOrElse(2) { colorB }
    val hasThird: Boolean get() = palette.size > 2
}

object ConicAuraBorder {

    const val AGSL = """
uniform float2 uResolution;
uniform float uTime;
uniform float uTokenRate;
uniform float uRadius;
uniform float uBorder;
uniform float uWaveStart;
uniform half3 uColorA;
uniform half3 uColorB;
uniform half3 uColorC;
uniform float uHasColorC;

float sdRoundBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + r;
    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r;
}

half4 main(float2 fragCoord) {
    float2 res = max(uResolution, float2(1.0));
    float2 p = fragCoord - res * 0.5;
    float2 b = res * 0.5 - uBorder * 0.5;
    float d = sdRoundBox(p, b, min(uRadius, min(b.x, b.y)));
    float band = 1.0 - smoothstep(0.0, max(uBorder, 0.5), abs(d));
    if (band <= 0.002) {
        return half4(0.0);
    }

    float ang = atan(p.y, p.x);
    float t = uTime * uTokenRate;
    float h1 = 0.5 + 0.5 * sin(ang - t * 1.7);
    float h2 = 0.5 + 0.5 * sin(ang * 2.0 + t * 2.6);
    float m = clamp(h1 * 0.65 + h2 * 0.35, 0.0, 1.0);

    half3 col = mix(uColorA, uColorB, half(m));
    col = mix(col, uColorC, half(uHasColorC * smoothstep(0.55, 1.0, m)));

    float waveAge = uTime - uWaveStart;
    if (waveAge >= 0.0 && waveAge < 0.9) {
        float k = waveAge / 0.9;
        float sweep = -3.14159265 + 6.2831853 * k;
        float delta = atan(sin(ang - sweep), cos(ang - sweep));
        float pulse = exp(-delta * delta * 3.0) * (1.0 - k);
        col += half3(0.06, 0.72, 0.51) * half(pulse * 1.4);
        band = clamp(band + pulse * 0.6, 0.0, 1.0);
    }

    float a = clamp(band, 0.0, 1.0);
    return half4(col * half(a), half(a));
}
"""

    fun runtimeShader(): RuntimeShader? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { RuntimeShader(AGSL) }.getOrNull()
        } else {
            null
        }

    fun fallbackBrush(state: AuraState): Brush {
        val stops = state.palette + state.palette.first()
        return Brush.sweepGradient(stops)
    }
}

/**
 * Konik aura kenarlığı. IDLE durumunda saat durur (0 FPS) ve uTokenRate = 0 olur.
 *
 * @param waveStartMs CI_GREEN için tek seferlik dalganın başlangıç zamanı (uptimeMillis cinsinden).
 */
@SuppressLint("NewApi")
@Composable
fun Modifier.conicAura(
    state: AuraState,
    tokenRate: Float = 1f,
    cornerRadius: Dp = 20.dp,
    borderWidth: Dp = 1.5.dp,
    waveStartMs: Long = 0L,
): Modifier {
    val shader = remember { ConicAuraBorder.runtimeShader() }
    val rate = if (state == AuraState.IDLE) 0f else tokenRate.coerceIn(0.4f, 2.2f)

    val clock = remember { mutableFloatStateOf(0f) }
    val originMs = remember { mutableLongStateOf(0L) }

    LaunchedEffect(state) {
        if (state == AuraState.IDLE) {
            clock.floatValue = 0f
            originMs.longValue = 0L
            return@LaunchedEffect
        }
        val origin = withFrameMillis { it }
        originMs.longValue = origin
        while (true) {
            val now = withFrameMillis { it }
            clock.floatValue = (now - origin) / 1000f
        }
    }

    if (shader == null) {
        val brush = remember(state) { ConicAuraBorder.fallbackBrush(state) }
        return this.then(
            Modifier.drawWithCache {
                val strokePx = borderWidth.toPx().coerceAtLeast(1f)
                val radiusPx = cornerRadius.toPx()
                val corner = CornerRadius(radiusPx, radiusPx)
                val half = strokePx * 0.5f
                onDrawWithContent {
                    drawContent()
                    drawRoundRect(
                        brush = brush,
                        topLeft = Offset(half, half),
                        size = Size(size.width - strokePx, size.height - strokePx),
                        cornerRadius = corner,
                        style = Stroke(width = strokePx),
                    )
                }
            }
        )
    }

    return this.then(
        Modifier.drawWithCache {
            val strokePx = borderWidth.toPx().coerceAtLeast(1f)
            val radiusPx = cornerRadius.toPx()
            val corner = CornerRadius(radiusPx, radiusPx)
            val half = strokePx * 0.5f
            val a = state.colorA
            val b = state.colorB
            val c = state.colorC
            shader.setFloatUniform("uResolution", size.width, size.height)
            shader.setFloatUniform("uRadius", radiusPx)
            shader.setFloatUniform("uBorder", strokePx)
            shader.setFloatUniform("uColorA", a.red, a.green, a.blue)
            shader.setFloatUniform("uColorB", b.red, b.green, b.blue)
            shader.setFloatUniform("uColorC", c.red, c.green, c.blue)
            shader.setFloatUniform("uHasColorC", if (state.hasThird) 1f else 0f)
            val brush = ShaderBrush(shader)
            onDrawWithContent {
                val start = originMs.longValue
                val waveStart = if (state == AuraState.CI_GREEN && waveStartMs > 0L && start > 0L) {
                    (waveStartMs - start) / 1000f
                } else {
                    -1000f
                }
                shader.setFloatUniform("uTime", clock.floatValue)
                shader.setFloatUniform("uTokenRate", rate)
                shader.setFloatUniform("uWaveStart", waveStart)
                drawContent()
                drawRoundRect(
                    brush = brush,
                    topLeft = Offset(half, half),
                    size = Size(size.width - strokePx, size.height - strokePx),
                    cornerRadius = corner,
                    style = Stroke(width = strokePx),
                )
            }
        }
    )
}
