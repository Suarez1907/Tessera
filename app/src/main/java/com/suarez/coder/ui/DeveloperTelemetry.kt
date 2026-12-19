package com.suarez.coder.ui

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Geliştirici telemetrisinin (AGSL kare hızı, ham maliyet rozeti, teşhis satırları) görünürlüğü.
 *
 * Varsayılan KAPALI. Üst çubukta ve Kokpit'te yalnızca temiz durum etiketi görünür. Bu değer
 * bir [androidx.compose.runtime.CompositionLocal] olduğu için ileride bir ayar anahtarı
 * `CompositionLocalProvider(LocalDeveloperTelemetry provides ...)` ile açılabilir.
 */
val LocalDeveloperTelemetry = staticCompositionLocalOf { false }

/**
 * Üst çubuk durum etiketi (geliştirici telemetrisi kapalıyken). Öncelik: çalışıyor, VPS hazır, hazır.
 */
fun cleanStatusLabel(
    working: Boolean,
    vpsReady: Boolean,
): String =
    when {
        working -> "Çalışıyor"
        vpsReady -> "VPS Hazır"
        else -> "Hazır"
    }
