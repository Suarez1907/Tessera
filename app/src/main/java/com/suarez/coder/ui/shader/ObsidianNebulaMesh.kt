package com.suarez.coder.ui.shader

import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush

/**
 * Obsidian Nebula Mesh — safir / çivit ışık kuyuları olan koyu OLED arka plan.
 *
 * Shader sözleşmesi:
 *  - [AGSL] gerçek AGSL sözdizimi (uniform float2 iResolution + half4 main(float2 fragCoord))
 *  - [runtimeShader] her zaman null dönebilir (runCatching)
 *  - [fallbackBrush] SDK < 33 için temiz Brush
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
    float2 p = (fragCoord - 0.5 * res) / min(res.x, res.y);
    p.y += uScrollOffset;

    float2 warp = float2(
        fbm(p * 1.7 + float2(0.0, uScrollOffset * 0.5)),
        fbm(p * 1.9 + float2(5.2, 1.3))
    );
    float2 q = p + 0.85 * (warp - 0.5);

    float w1 = fbm(q * 2.1);
    float w2 = fbm(q * 3.4 + float2(9.7, 4.1));
    float w3 = fbm(q * 5.2 + float2(2.3, 8.9));

    float3 base = float3(0.0275, 0.0353, 0.0549);
    float3 sapphire = float3(0.106, 0.263, 0.612);
    float3 indigo = float3(0.180, 0.145, 0.451);

    float3 col = base;
    col += sapphire * pow(smoothstep(0.45, 0.95, w1), 2.0) * 0.55;
    col += indigo * pow(smoothstep(0.50, 1.00, w2), 2.2) * 0.40;
    col += sapphire * pow(smoothstep(0.55, 1.00, w3), 3.0) * 0.18;

    float vig = smoothstep(1.25, 0.25, length(uv - 0.5) * 1.6);
    col *= mix(0.72, 1.0, vig);

    float grain = hash21(fragCoord + float2(uScrollOffset * 61.0, uScrollOffset * 37.0)) - 0.5;
    col += grain * (2.4 / 255.0);

    return half4(half3(clamp(col, 0.0, 1.0)), 1.0);
}
"""

    /**
     * Shader fabrikası — SDK < 33 veya derleme hatasında null döner.
     * Uniform set etme işlemi try (runCatching) içindedir.
     */
    fun runtimeShader(scrollOffset: Float = 0f): RuntimeShader? = runCatching {
        if (Build.VERSION.SDK_INT >= 33) {
            RuntimeShader(AGSL).apply {
                setFloatUniform("uScrollOffset", scrollOffset)
            }
        } else {
            null
        }
    }.getOrNull()

    /** API < 33 için temiz Brush: koyu radial gradient + hafif safir tint. */
    fun fallbackBrush(): Brush = Brush.radialGradient(
        colors = listOf(
            Color(0xFF121A2E),
            Color(0xFF0D111B),
            Color(0xFF07090E),
        ),
    )

    /**
     * Arka plan modifier'ı. Shader / brush nesneleri remember + drawWithCache ile
     * bir kez oluşturulur; per-frame yalnızca uniform güncellenir.
     */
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
            AuraState.STREAMING -> 0.10f
            AuraState.BOTS_ACTIVE -> 0.14f
            AuraState.ARCHITECT_TAKEOVER -> 0.12f
            AuraState.CI_GREEN -> 0.16f
            AuraState.ALERT -> 0.18f
        }
        return this.drawWithCache {
            if (shader != null) {
                runCatching { shader.setFloatUniform("iResolution", size.width, size.height) }
            }
            val brush: Brush = if (shader != null) ShaderBrush(shader) else fallback
            onDrawBehind {
                if (shader != null) {
                    val scroll = scrollOffset + (state.frameTimeSec.toFloat() * driftSpeed)
                    runCatching { shader.setFloatUniform("uScrollOffset", scroll) }
                }
                drawRect(brush = brush)
                if (aura != AuraState.IDLE) {
                    val alpha = if (state.clockRunning) 0.06f else 0.03f
                    drawRect(color = aura.colorA.copy(alpha = alpha))
                }
            }
        }
    }
}
