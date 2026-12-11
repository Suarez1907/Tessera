package com.suarez.coder.ui.shader

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.suarez.coder.data.Settings

/**
 * Pure, unit-testable clock gate. Returns false for IDLE, 0 active jobs when not streaming,
 * the 0 FPS quality mode, system power save, a zero animator duration scale, or a non-resumed lifecycle.
 */
object ClockPolicy {
    fun shouldRun(
        qualityMode: AgslQualityMode,
        resumed: Boolean,
        powerSave: Boolean,
        animatorScale: Float,
        phase: String,
    ): Boolean {
        if (phase == "IDLE") return false
        if (qualityMode == AgslQualityMode.POWER_SAVE_0FPS) return false
        if (powerSave) return false
        if (animatorScale == 0f) return false
        if (!resumed) return false
        return true
    }

    fun shouldRun(
        qualityMode: AgslQualityMode,
        resumed: Boolean,
        powerSave: Boolean,
        animatorScale: Float,
        phase: String,
        activeJobs: Int,
    ): Boolean {
        if (!shouldRun(qualityMode, resumed, powerSave, animatorScale, phase)) return false
        if (activeJobs <= 0 && phase != "STREAMING" && phase != "ARCHITECT_TAKEOVER" && phase != "CI_GREEN") {
            return false
        }
        return true
    }

    /** Resolves canonical phase: 0 active jobs & not running is strictly IDLE (0 FPS). */
    fun phaseFor(
        activeJobs: Int,
        running: Boolean = false,
        architectTakeover: Boolean = false,
    ): String = when {
        running && architectTakeover -> "ARCHITECT_TAKEOVER"
        running -> "STREAMING"
        activeJobs > 0 -> "BOTS_ACTIVE"
        else -> "IDLE"
    }
}

/**
 * Primitive-only telemetry state (no shader, no brush, no per-frame allocation).
 * [advance] is a no-op unless [ClockPolicy.shouldRun] allows the clock.
 */
@Stable
class ShaderTelemetryState(initial: AgslQualityMode = AgslQualityMode.FULL_120HZ) {
    var qualityMode by mutableStateOf(initial)
    var resumed by mutableStateOf(false)
    var powerSave by mutableStateOf(false)
    var animatorScale by mutableFloatStateOf(1f)
    var phase by mutableStateOf("IDLE")
    var activeJobs by mutableIntStateOf(0)
    var frameTimeSec by mutableDoubleStateOf(0.0)
    var fps by mutableFloatStateOf(0f)

    /** Ekranda gösterilecek FPS: saniyede en fazla iki kez değişir, metin kare başına yeniden oluşturulmaz. */
    var fpsDisplay by mutableIntStateOf(0)
        private set
    private var lastFpsPublishSec = 0.0

    val clockRunning: Boolean
        get() = ClockPolicy.shouldRun(qualityMode, resumed, powerSave, animatorScale, phase)

    fun sync(
        qualityMode: AgslQualityMode,
        resumed: Boolean,
        powerSave: Boolean,
        animatorScale: Float,
        phase: String,
    ) {
        this.qualityMode = qualityMode
        this.resumed = resumed
        this.powerSave = powerSave
        this.animatorScale = animatorScale
        this.phase = phase
        if (!clockRunning) fps = 0f
    }

    fun syncActiveJobs(
        activeJobs: Int,
        running: Boolean,
        architectTakeover: Boolean = false,
    ) {
        this.activeJobs = activeJobs.coerceAtLeast(0)
        this.phase = ClockPolicy.phaseFor(this.activeJobs, running, architectTakeover)
        if (!clockRunning) fps = 0f
    }

    fun advance(deltaMs: Long) {
        if (!clockRunning) {
            fps = 0f
            fpsDisplay = 0
            return
        }
        if (deltaMs <= 0L) return
        frameTimeSec += deltaMs / 1000.0
        val instant = 1000f / deltaMs.toFloat()
        fps = if (fps <= 0f) instant else fps + (instant - fps) * 0.2f
        if (frameTimeSec - lastFpsPublishSec >= 0.5) {
            lastFpsPublishSec = frameTimeSec
            fpsDisplay = fps.toInt()
        }
    }
}

/**
 * Remembers the telemetry state, tracks resume/pause and runs the frame ticker only while
 * [ClockPolicy.shouldRun] is true. When the gate is false the loop is not active at all (real 0 FPS);
 * a state change recomposes and restarts the effect.
 */
@Composable
fun rememberShaderTelemetryState(settings: Settings): ShaderTelemetryState {
    val context = LocalContext.current
    val state = remember { ShaderTelemetryState(settings.agslQualityMode) }

    LaunchedEffect(settings) {
        state.qualityMode = settings.agslQualityMode
    }

    LaunchedEffect(state, settings) {
        snapshotFlow { state.qualityMode }.collect { mode -> settings.agslQualityMode = mode }
    }

    LifecycleResumeEffect(state) {
        state.resumed = true
        onPauseOrDispose { state.resumed = false }
    }

    LaunchedEffect(
        state.qualityMode,
        state.phase,
        state.powerSave,
        state.animatorScale,
        state.resumed,
    ) {
        state.powerSave = readPowerSave(context)
        state.animatorScale = readAnimatorScale(context)
        if (!state.clockRunning) {
            state.fps = 0f
            return@LaunchedEffect
        }
        var lastNanos = 0L
        while (state.clockRunning) {
            withFrameNanos { now ->
                if (lastNanos == 0L) {
                    lastNanos = now
                } else {
                    val deltaNs = now - lastNanos
                    val minNs = if (state.qualityMode == AgslQualityMode.BALANCED_60HZ) 15_000_000L else 0L
                    if (deltaNs >= minNs) {
                        state.advance((deltaNs / 1_000_000L).coerceAtLeast(1L))
                        lastNanos = now
                    }
                }
            }
        }
        state.fps = 0f
    }

    return state
}

@SuppressLint("WrongConstant")
private fun readPowerSave(context: Context): Boolean = runCatching {
    (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode ?: false
}.getOrDefault(false)

@SuppressLint("WrongConstant")
private fun readAnimatorScale(context: Context): Float = runCatching {
    AndroidSettings.Global.getFloat(
        context.contentResolver,
        AndroidSettings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    )
}.getOrDefault(1f)
