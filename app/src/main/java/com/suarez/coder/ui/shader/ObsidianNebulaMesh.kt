package com.suarez.coder.ui.shader

import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush

/**
 * Obsidian Nebula Mesh — #06080D saf OLED siyah-lacivert zemin ve yalnızca üst hero bölgesinde
 * çok yumuşak, dingin safir/çivit ortam ışığı.
 */
object ObsidianNebulaMesh {

    const val AGSL: String = """
uniform float2 iResolution;
uniform float uScrollOffset;

float hash21(float2 p) {
    p = fract(p * float2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

float vnoise(float2 p) {
    float2 i = floor(p);
    float2 f = fract(p);
    float2 u = f * f * (3.0 - 2.0 * f);
    float a = hash21(i);
    float b = hash21(i + float2(1.0, 0.0));
    float c = hash21(i + float2(0.0, 1.0));
    float d = hash21(i + float2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float fbm(float2 p) {
    float v = 0.0;
    float amp = 0.5;
    for (int i = 0; i < 3; i++) {
        v += amp * vnoise(p);
        p *= 2.03;
        amp *= 0.5;
    }
    return v;
}

half4 main(float2 fragCoord) {
    float2 res = max(iResolution, float2(1.0, 1.0));
    float2 uv = fragCoord / res;
    float2 p = (fragCoord - float2(0.5, 0.22) * res) / min(res.x, res.y);
    p.y += uScrollOffset * 0.4;

    float2 warp = float2(
        fbm(p * 1.5 + float2(0.0, uScrollOffset * 0.3)),
        fbm(p * 1.7 + float2(5.2, 1.3))
    );
    float2 q = p + 0.65 * (warp - 0.5);

    float w1 = fbm(q * 1.8);
    float w2 = fbm(q * 2.9 + float2(9.7, 4.1));

    // Pure #06080D OLED canvas
    float3 base = float3(0.0235, 0.0314, 0.0510);
    float3 sapphire = float3(0.095, 0.220, 0.490);
    float3 indigo = float3(0.140, 0.125, 0.360);

    // Concentrate subtle ambient glow exclusively in the upper hero region
    float heroMask = smoothstep(0.58, 0.0, uv.y) * smoothstep(0.95, 0.15, abs(uv.x - 0.5) * 1.6);

    float3 col = base;
    col += sapphire * pow(smoothstep(0.42, 0.96, w1), 2.1) * 0.28 * heroMask;
    col += indigo * pow(smoothstep(0.48, 1.00, w2), 2.3) * 0.22 * heroMask;

    float grain = hash21(fragCoord + float2(uScrollOffset * 61.0, uScrollOffset * 37.0)) - 0.5;
    col += grain * (1.2 / 255.0);

    return half4(half3(clamp(col, 0.0, 1.0)), 1.0);
}
"""

    fun runtimeShader(scrollOffset: Float = 0f): RuntimeShader? = runCatching {
        if (Build.VERSION.SDK_INT >= 33) {
            RuntimeShader(AGSL).apply {
                setFloatUniform("uScrollOffset", scrollOffset)
            }
        } else {
            null
        }
    }.getOrNull()

    /** API < 33 için temiz Brush: #06080D zemin + üst hero bölgesinde yumuşak safir-çivit ışık. */
    fun fallbackBrush(): Brush = Brush.verticalGradient(
        0.0f to Color(0xFF0E1629),
        0.38f to Color(0xFF090D18),
        0.72f to Color(0xFF06080D),
        1.0f to Color(0xFF06080D),
    )

    @Composable
    fun Modifier.obsidianNebula(
        state: ShaderTelemetryState,
        scrollOffset: Float = 0f,
        aura: AuraState = AuraState.IDLE,
    ): Modifier {
        val shader = remember { runtimeShader() }
        val fallback = remember { fallbackBrush() }
        val driftSpeed = when (aura) {
            AuraState.IDLE -> 0f
            AuraState.STREAMING -> 0.08f
            AuraState.BOTS_ACTIVE -> 0.10f
            AuraState.ARCHITECT_TAKEOVER -> 0.09f
            AuraState.CI_GREEN -> 0.12f
            AuraState.ALERT -> 0f
        }
        return this.drawWithCache {
            if (shader != null) {
                runCatching { shader.setFloatUniform("iResolution", size.width, size.height) }
            }
            val brush: Brush = if (shader != null) ShaderBrush(shader) else fallback
            val glowBrush = if (aura != AuraState.IDLE && aura != AuraState.ALERT) {
                Brush.radialGradient(
                    colors = listOf(aura.colorA.copy(alpha = if (state.clockRunning) 0.055f else 0.025f), Color.Transparent),
                    center = Offset(size.width * 0.5f, size.height * 0.10f),
                    radius = (size.width * 0.85f).coerceAtLeast(1f),
                )
            } else {
                null
            }
            onDrawBehind {
                if (shader != null) {
                    val scroll = scrollOffset + (state.frameTimeSec.toFloat() * driftSpeed)
                    runCatching { shader.setFloatUniform("uScrollOffset", scroll) }
                }
                drawRect(brush = brush)
                if (glowBrush != null) {
                    drawRect(brush = glowBrush)
                }
            }
        }
    }
}
