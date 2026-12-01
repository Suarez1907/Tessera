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
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Liquid Glass Refraction — füme safir tonlama + speküler üst kenar + mikro kromatik kırılma.
 *
 * Önemli: [Modifier.liquidGlass] yalnızca arka plan katmanına (`onDrawBehind`) uygulanır;
 * üstteki metin, buton ve girdi alanları asla blur `RenderEffect`'inden geçirilmez
 * (API 33+ cihazlarda tam keskinlik korunur).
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

    /** Ön plan metinlerini bulanıklaştırmadan arka plan cam katmanı çizen saf AGSL yüzey shader'ı. */
    const val SURFACE_AGSL: String = """
uniform float2 iResolution;
uniform float uRefraction;

half4 main(float2 fragCoord) {
    float2 res = max(iResolution, float2(1.0, 1.0));
    float2 uv = fragCoord / res;

    half3 deepSmoke = half3(0.0588, 0.0784, 0.1255);
    half3 sapphireSheen = half3(0.090, 0.125, 0.215);
    float diag = clamp(1.0 - (uv.x * 0.45 + uv.y * 0.75), 0.0, 1.0);
    float refractBand = sin(uv.x * 6.283185 + uRefraction) * 0.025;
    half3 col = mix(deepSmoke, sapphireSheen, half(clamp(diag * 0.26 + refractBand, 0.0, 0.36)));

    // Ultra-subtle top specular rim highlight (#FFFFFF @ 6% + whisper of sapphire)
    half spec = half(1.0 - smoothstep(0.0, 1.5, fragCoord.y));
    half3 specColor = half3(0.85, 0.94, 1.0);
    col += specColor * (spec * half(0.09));

    half alpha = half(0.88);
    return half4(col * alpha, alpha);
}
"""

    /**
     * Content-passing shader fabrikası — SDK < 33 veya derleme hatasında null döner.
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

    /** Arka plan cam yüzey shader fabrikası — ön plan metnini bozmadan çizilir. */
    fun surfaceRuntimeShader(refractionPx: Float = 1.2f): RuntimeShader? = runCatching {
        if (Build.VERSION.SDK_INT >= 33) {
            RuntimeShader(SURFACE_AGSL).apply {
                setFloatUniform("uRefraction", refractionPx.coerceIn(1.0f, 1.5f))
            }
        } else {
            null
        }
    }.getOrNull()

    /** API < 33 için temiz Brush: #0F1522 @ 82% alpha + üst speküler safir geçişi. */
    fun fallbackBrush(): Brush = Brush.verticalGradient(
        colors = listOf(Color(0xD6162238), Color(0xCC0F1522)),
    )

    @RequiresApi(33)
    fun buildRenderEffect(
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
     * Liquid Glass modifier'ı. Arka plan katmanına `onDrawBehind` ile füme safir AGSL yüzeyi
     * veya fallback brush çizer; içerik metin ve ikonları asla blur'lanmaz.
     */
    @Suppress("UNUSED_PARAMETER")
    @Composable
    fun Modifier.liquidGlass(
        blurRadius: Dp = 22.dp,
        refractionPx: Float = 1.2f,
        enabled: Boolean = true,
    ): Modifier {
        if (!enabled) return this
        val density = LocalDensity.current
        remember(blurRadius) { with(density) { blurRadius.toPx() } }
        val shader = remember(refractionPx) { surfaceRuntimeShader(refractionPx) }
        val fallback = remember { fallbackBrush() }
        return this.drawWithCache {
            if (shader != null) {
                runCatching { shader.setFloatUniform("iResolution", size.width, size.height) }
            }
            val brush: Brush = if (shader != null) ShaderBrush(shader) else fallback
            onDrawBehind {
                drawRect(brush = brush)
            }
        }
    }
}
