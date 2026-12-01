package com.suarez.coder.ui.shader

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Liquid Glass Refraction — füme safir tonlama + speküler üst kenar + mikro kromatik kırılma.
 *
 * Shader sözleşmesi:
 *  - [AGSL] gerçek AGSL sözdizimi, content geçiren shader (uniform shader content + content.eval)
 *  - [runtimeShader] runCatching ile sarılı, null dönebilir
 *  - [fallbackBrush] SDK < 33 için temiz Brush
 */
object LiquidGlassRefraction {

    const val AGSL: String = """
uniform shader content;
uniform float2 iResolution;
uniform float uRefraction;

half4 main(float2 fragCoord) {
    float2 res = max(iResolution, float2(1.0, 1.0));
    float2 dir = normalize(fragCoord - 0.5 * res + float2(0.0001, 0.0001));
    float2 off = dir * uRefraction;

    half4 cR = content.eval(fragCoord + off);
    half4 cG = content.eval(fragCoord);
    half4 cB = content.eval(fragCoord - off);

    half3 refr = half3(cR.r, cG.g, cB.b);
    half contentAlpha = max(cG.a, max(cR.a, cB.a));
    half alpha = max(contentAlpha, half(0.72));

    half3 smoke = half3(0.0588, 0.0824, 0.1333);
    half3 col = mix(refr, smoke * alpha, half(0.72));

    half spec = half(1.0 - smoothstep(0.0, 1.0, fragCoord.y));
    half3 specColor = half3(0.647, 0.882, 1.0);
    col += specColor * (spec * half(0.28) * alpha);

    return half4(min(col, half3(alpha)), alpha);
}
"""

    /**
     * Shader fabrikası — SDK < 33 veya derleme hatasında null döner.
     * Uniform set etme işlemi try (runCatching) içindedir.
     */
    fun runtimeShader(refractionPx: Float = 1.2f): RuntimeShader? = runCatching {
        if (Build.VERSION.SDK_INT >= 33) {
            RuntimeShader(AGSL).apply {
                setFloatUniform("uRefraction", refractionPx.coerceIn(1.0f, 1.5f))
            }
        } else {
            null
        }
    }.getOrNull()

    /** API < 33 için temiz Brush: #0F1522 @ 72% alpha. */
    fun fallbackBrush(): Brush = Brush.verticalGradient(
        colors = listOf(Color(0xB80F1522), Color(0xB80F1522)),
    )

    @RequiresApi(33)
    private fun buildRenderEffect(
        shader: RuntimeShader,
        blurPx: Float,
    ): androidx.compose.ui.graphics.RenderEffect? = runCatching {
        val shaderEffect = RenderEffect.createRuntimeShaderEffect(shader, "content")
        RenderEffect.createBlurEffect(
            blurPx,
            blurPx,
            shaderEffect,
            Shader.TileMode.CLAMP,
        ).asComposeRenderEffect()
    }.getOrNull()

    /**
     * Liquid Glass modifier'ı. RenderEffect zinciri remember ile bir kez kurulur;
     * kurulamazsa (SDK < 33 / constructor fail) fallback background brush çizilir.
     */
    @Composable
    fun Modifier.liquidGlass(
        blurRadius: Dp = 22.dp,
        refractionPx: Float = 1.2f,
        enabled: Boolean = true,
    ): Modifier {
        val density = LocalDensity.current
        val blurPx = with(density) { blurRadius.toPx() }
        val shader = remember(refractionPx) { runtimeShader(refractionPx) }
        val fallback = remember { fallbackBrush() }
        val effect = remember(shader, blurPx, enabled) {
            if (enabled && shader != null && Build.VERSION.SDK_INT >= 33) {
                buildRenderEffect(shader, blurPx)
            } else {
                null
            }
        }
        return if (effect != null && shader != null) {
            this
                .drawWithCache {
                    runCatching { shader.setFloatUniform("iResolution", size.width, size.height) }
                    onDrawWithContent { drawContent() }
                }
                .graphicsLayer { renderEffect = effect }
        } else {
            this.drawWithCache {
                onDrawBehind { drawRect(brush = fallback) }
            }
        }
    }
}
