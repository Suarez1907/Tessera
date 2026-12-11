package com.suarez.coder.ui.shader

import android.annotation.SuppressLint
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer

object StreamingTypeReveal {

    const val AGSL = """
uniform shader content;
uniform float2 uResolution;
uniform float uProgress;
uniform half3 uGlow;

half4 main(float2 fragCoord) {
    half4 c = content.eval(fragCoord);
    float w = max(uResolution.x, 1.0);
    float x = fragCoord.x / w;
    float p = clamp(uProgress, 0.0, 1.0);
    float edge = p * 1.12 - 0.06;
    float mask = 1.0 - smoothstep(edge - 0.10, edge + 0.02, x);
    float live = 1.0 - step(0.999, p);
    float glow = exp(-pow((x - edge) / 0.05, 2.0)) * live;

    half4 masked = c * half(mask);
    half ga = half(clamp(glow * 0.28, 0.0, 1.0));
    half3 col = masked.rgb + uGlow * ga;
    half alpha = clamp(masked.a + ga, half(0.0), half(1.0));
    return half4(col, alpha);
}
"""

    fun runtimeShader(): RuntimeShader? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { RuntimeShader(AGSL) }.getOrNull()
        } else {
            null
        }

    fun fallbackBrush(glow: Color = Color(0xFF38BDF8)): Brush = Brush.horizontalGradient(
        0.0f to Color.Transparent,
        0.72f to Color.Transparent,
        0.92f to glow.copy(alpha = 0.18f),
        1.0f to glow.copy(alpha = 0.32f),
    )
}

/**
 * Metnin son satırında yumuşak ışık geçişli belirme maskesi.
 * SDK < 33 veya shader derlenemezse basit alpha gradient brush fallback'i uygulanır.
 */
@SuppressLint("NewApi")
@Composable
fun Modifier.streamingTypeReveal(
    progress: Float,
    glow: Color = Color(0xFF38BDF8),
): Modifier {
    val p = progress.coerceIn(0f, 1f)
    val shader = remember { StreamingTypeReveal.runtimeShader() }
    // RenderEffect oluşturulduğu anda shader'ın kopyasını alır; uniform'lar sonradan değişse de efekt
    // değişmez. Bu yüzden efekt her ilerleme değerinde (grafik katmanında) yeniden oluşturulur.
    val canEffect = remember(shader) {
        shader != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            runCatching { RenderEffect.createRuntimeShaderEffect(shader, "content") }.isSuccess
    }

    if (p >= 1f) {
        return this
    }

    if (shader != null && canEffect) {
        return this.then(
            Modifier.graphicsLayer {
                shader.setFloatUniform("uResolution", size.width, size.height)
                shader.setFloatUniform("uProgress", p)
                shader.setFloatUniform("uGlow", glow.red, glow.green, glow.blue)
                renderEffect = RenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
            }
        )
    }

    return this.then(
        Modifier.drawWithCache {
            val brush = StreamingTypeReveal.fallbackBrush(glow)
            onDrawWithContent {
                drawContent()
                if (p < 1f) {
                    drawRect(brush = brush, alpha = 1f - p)
                }
            }
        }
    )
}
