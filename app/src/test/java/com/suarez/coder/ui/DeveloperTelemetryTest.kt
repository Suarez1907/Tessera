package com.suarez.coder.ui

import com.suarez.coder.execution.HotSandboxBackend
import org.junit.Assert.assertEquals
import org.junit.Test

class DeveloperTelemetryTest {
    @Test
    fun cleanStatusLabelPrefersWorkingThenVpsReady() {
        assertEquals("Çalışıyor", cleanStatusLabel(working = true, vpsReady = true))
        assertEquals("Çalışıyor", cleanStatusLabel(working = true, vpsReady = false))
        assertEquals("VPS Hazır", cleanStatusLabel(working = false, vpsReady = true))
        assertEquals("Hazır", cleanStatusLabel(working = false, vpsReady = false))
    }

    @Test
    fun cockpitHealthLabelReflectsLastSandboxProbe() {
        assertEquals("Bilinmiyor", cockpitHealthLabel(null))
        assertEquals("İyi", cockpitHealthLabel(HotSandboxBackend.SandboxTelemetry(ok = true, elapsedMs = 120L)))
        assertEquals("Erişilemiyor", cockpitHealthLabel(HotSandboxBackend.SandboxTelemetry(ok = false, elapsedMs = 0L)))
    }
}
