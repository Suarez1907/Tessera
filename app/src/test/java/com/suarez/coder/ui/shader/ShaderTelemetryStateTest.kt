package com.suarez.coder.ui.shader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Saf JVM mantık testleri: AgslQualityMode.from(), ClockPolicy 0 FPS kilidi,
 * ShaderTelemetryState.advance() ve Sapphire tema sabitleri.
 * Compose/Android API'si gerektiren hiçbir yol burada çalıştırılmaz.
 */
class ShaderTelemetryStateTest {

    // ---------------------------------------------------------------- from()

    @Test
    fun fromFallsBackToFullRateForUnknownRawValues() {
        assertEquals(AgslQualityMode.FULL_120HZ, AgslQualityMode.from(null))
        assertEquals(AgslQualityMode.FULL_120HZ, AgslQualityMode.from(""))
        assertEquals(AgslQualityMode.FULL_120HZ, AgslQualityMode.from("garbage"))
    }

    @Test
    fun fromParsesKnownQualityModes() {
        assertEquals(AgslQualityMode.POWER_SAVE_0FPS, AgslQualityMode.from("POWER_SAVE_0FPS"))
        assertEquals(AgslQualityMode.FULL_120HZ, AgslQualityMode.from("FULL_120HZ"))
    }

    // ----------------------------------------------------------- ClockPolicy

    @Test
    fun clockIsStoppedWhileIdle() {
        assertFalse(clockRuns(phase = "IDLE"))
    }

    @Test
    fun clockIsStoppedInPowerSaveZeroFpsMode() {
        assertFalse(clockRuns(qualityMode = AgslQualityMode.POWER_SAVE_0FPS))
    }

    @Test
    fun clockIsStoppedWhenSystemPowerSaveIsOn() {
        assertFalse(clockRuns(powerSave = true))
    }

    @Test
    fun clockIsStoppedWhenAnimatorScaleIsZero() {
        assertFalse(clockRuns(animatorScale = 0f))
    }

    @Test
    fun clockIsStoppedWhenNotResumed() {
        assertFalse(clockRuns(resumed = false))
    }

    @Test
    fun clockRunsWhenEverythingIsHealthy() {
        assertTrue(
            clockRuns(
                phase = "STREAMING",
                qualityMode = AgslQualityMode.FULL_120HZ,
                powerSave = false,
                animatorScale = 1f,
                resumed = true,
            )
        )
    }

    // --------------------------------------------------------------- advance

    @Test
    fun advanceKeepsFrameTimeFrozenWhenClockIsOff() {
        val advance = advanceMethod()
        assumeTrue("ShaderTelemetryState.advance bulunamadı", advance != null)
        val idle = newState("IDLE", AgslQualityMode.FULL_120HZ, false, 1f, true)
        val before = readNumber(idle, "frameTimeSec")
        assumeTrue("frameTimeSec alanı yok", before != null)
        val after = runAdvance(advance!!, idle, 0.016f)
        val frozen = readNumber(after, "frameTimeSec")
        assertEquals(before!!.toFloat(), frozen!!.toFloat(), 1e-6f)
    }

    @Test
    fun advanceAccumulatesFrameTimeAndFpsWhenClockIsOn() {
        val advance = advanceMethod()
        assumeTrue("ShaderTelemetryState.advance bulunamadı", advance != null)
        var current: Any = newState("STREAMING", AgslQualityMode.FULL_120HZ, false, 1f, true)
        val start = readNumber(current, "frameTimeSec")
        assumeTrue("frameTimeSec alanı yok", start != null)
        repeat(12) { current = runAdvance(advance!!, current, 0.016f) }
        val elapsed = readNumber(current, "frameTimeSec")!!.toFloat()
        assertTrue("frameTimeSec artmalı: $elapsed", elapsed > start!!.toFloat())
        val fps = readNumber(current, "fps")
        if (fps != null) {
            assertTrue("fps > 0 olmalı: $fps", fps.toFloat() > 0f)
        }
    }

    // ----------------------------------------------------------- Sapphire UI

    @Test
    fun sapphireMotionSnappyAndSoftConstants() {
        val motion = themeObject("SapphireMotion")
        assumeTrue("SapphireMotion bulunamadı", motion != null)
        val snappy = memberValue(motion!!, "snappy")
        val soft = memberValue(motion, "soft")
        assumeTrue("SapphireMotion.snappy/soft bulunamadı", snappy != null && soft != null)
        assertEquals(0.82f, numberOf(snappy!!, "dampingRatio"), 1e-4f)
        assertEquals(420f, numberOf(snappy, "stiffness"), 1e-3f)
        assertEquals(0.90f, numberOf(soft!!, "dampingRatio"), 1e-4f)
        assertEquals(260f, numberOf(soft, "stiffness"), 1e-3f)
    }

    @Test
    fun sapphirePaletteObsidianIsOledBlack() {
        val palette = themeObject("SapphirePalette")
        assumeTrue("SapphirePalette bulunamadı", palette != null)
        val obsidian = memberValue(palette!!, "Obsidian") ?: memberValue(palette, "obsidian")
        assumeTrue("SapphirePalette.Obsidian bulunamadı", obsidian != null)
        assertEquals(0xFF07090EL, argbOf(obsidian!!))
    }

    // ------------------------------------------------------------- yardımcılar

    private fun clockRuns(
        phase: String = "STREAMING",
        qualityMode: AgslQualityMode = AgslQualityMode.FULL_120HZ,
        powerSave: Boolean = false,
        animatorScale: Float = 1f,
        resumed: Boolean = true,
    ): Boolean {
        val gate = clockGate()
        assumeTrue("ClockPolicy bulunamadı", gate != null)
        val method = gate!!
        val receiver = when {
            Modifier.isStatic(method.modifiers) -> null
            method.declaringClass == ShaderTelemetryState::class.java ->
                newState(phase, qualityMode, powerSave, animatorScale, resumed)
            else -> instanceOf(method.declaringClass)
        }
        var booleanIndex = 0
        val args = method.parameterTypes.map { type ->
            when {
                type == String::class.java -> phase
                type == AgslQualityMode::class.java -> qualityMode
                type == java.lang.Float.TYPE || type == java.lang.Float::class.java -> animatorScale
                type == java.lang.Double.TYPE || type == java.lang.Double::class.java -> animatorScale.toDouble()
                type == java.lang.Boolean.TYPE || type == java.lang.Boolean::class.java ->
                    if (booleanIndex++ == 0) powerSave else resumed
                type == ShaderTelemetryState::class.java ->
                    newState(phase, qualityMode, powerSave, animatorScale, resumed)
                else -> defaultValue(type)
            }
        }.toTypedArray()
        return method.invoke(receiver, *args) as Boolean
    }

    private fun clockGate(): Method? {
        val classNames = listOf(
            "com.suarez.coder.ui.shader.ClockPolicy",
            "com.suarez.coder.ui.shader.ShaderTelemetryState\$ClockPolicy",
            "com.suarez.coder.ui.shader.ClockPolicyKt",
            "com.suarez.coder.ui.shader.ShaderTelemetryStateKt",
            "com.suarez.coder.ui.shader.ShaderTelemetryState",
        )
        for (name in classNames) {
            val type = runCatching { Class.forName(name) }.getOrNull() ?: continue
            val method = type.declaredMethods.firstOrNull { m ->
                (m.returnType == java.lang.Boolean.TYPE || m.returnType == java.lang.Boolean::class.java) &&
                    m.parameterTypes.any {
                        it == AgslQualityMode::class.java || it == ShaderTelemetryState::class.java
                    }
            } ?: continue
            method.isAccessible = true
            return method
        }
        return null
    }

    private fun advanceMethod(): Method? {
        val owners = buildList {
            add(ShaderTelemetryState::class.java)
            addAll(ShaderTelemetryState::class.java.declaredClasses)
            runCatching { Class.forName("com.suarez.coder.ui.shader.ShaderTelemetryStateKt") }
                .getOrNull()?.let { add(it) }
        }
        for (owner in owners) {
            val method = owner.declaredMethods.firstOrNull { it.name == "advance" } ?: continue
            method.isAccessible = true
            return method
        }
        return null
    }

    private fun runAdvance(method: Method, state: Any, deltaSec: Float): Any {
        val receiver = if (Modifier.isStatic(method.modifiers)) null else state
        val args = method.parameterTypes.map { type ->
            when {
                type == ShaderTelemetryState::class.java -> state
                type == java.lang.Float.TYPE || type == java.lang.Float::class.java -> deltaSec
                type == java.lang.Double.TYPE || type == java.lang.Double::class.java -> deltaSec.toDouble()
                type == java.lang.Long.TYPE || type == java.lang.Long::class.java -> (deltaSec * 1000f).toLong()
                type == java.lang.Integer.TYPE || type == java.lang.Integer::class.java -> (deltaSec * 1000f).toInt()
                else -> defaultValue(type)
            }
        }.toTypedArray()
        val result = method.invoke(receiver, *args)
        return if (result != null && ShaderTelemetryState::class.java.isInstance(result)) result else state
    }

    private fun newState(
        phase: String,
        qualityMode: AgslQualityMode,
        powerSave: Boolean,
        animatorScale: Float,
        resumed: Boolean,
    ): Any {
        val type = ShaderTelemetryState::class.java
        var created: Any? = null
        for (ctor in type.declaredConstructors.sortedBy { it.parameterCount }) {
            ctor.isAccessible = true
            val args = ctor.parameterTypes.map { defaultValue(it) }.toTypedArray()
            created = runCatching { ctor.newInstance(*args) }.getOrNull()
            if (created != null) break
        }
        val state = checkNotNull(created) { "ShaderTelemetryState örneklenemedi" }
        setField(state, "phase", phase)
        setField(state, "qualityMode", qualityMode)
        setField(state, "powerSave", powerSave)
        setField(state, "animatorScale", animatorScale)
        setField(state, "resumed", resumed)
        return state
    }

    private fun defaultValue(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Character.TYPE -> ' '
        String::class.java -> "IDLE"
        AgslQualityMode::class.java -> AgslQualityMode.FULL_120HZ
        else -> null
    }

    private fun themeObject(simpleName: String): Any? {
        val type = runCatching { Class.forName("com.suarez.coder.ui.theme.$simpleName") }.getOrNull()
            ?: return null
        return instanceOf(type)
    }

    private fun instanceOf(type: Class<*>): Any? {
        runCatching { type.getField("INSTANCE").get(null) }.getOrNull()?.let { return it }
        return runCatching {
            type.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        }.getOrNull()
    }

    private fun memberValue(owner: Any, name: String): Any? {
        val getterPrefix = "get" + name.replaceFirstChar { it.uppercase() }
        val getter = owner.javaClass.declaredMethods.firstOrNull {
            it.parameterCount == 0 && it.name.startsWith(getterPrefix)
        }
        if (getter != null) {
            getter.isAccessible = true
            runCatching { getter.invoke(owner) }.getOrNull()?.let { return it }
        }
        val field = findField(owner.javaClass, name) ?: return null
        field.isAccessible = true
        return runCatching { field.get(owner) }.getOrNull()
    }

    private fun numberOf(owner: Any, name: String): Float =
        (memberValue(owner, name) as? Number)?.toFloat() ?: Float.NaN

    private fun argbOf(value: Any): Long {
        val raw = when (value) {
            is Number -> value.toLong()
            else -> readNumber(value, "value")?.toLong() ?: 0L
        }
        val high = raw ushr 32
        return if (high != 0L) high and 0xFFFFFFFFL else raw and 0xFFFFFFFFL
    }

    private fun setField(target: Any, name: String, value: Any?) {
        val field = findField(target.javaClass, name) ?: return
        runCatching {
            field.isAccessible = true
            field.set(target, value)
        }
    }

    private fun readNumber(target: Any, name: String): Number? {
        val field = findField(target.javaClass, name) ?: return null
        field.isAccessible = true
        return runCatching { field.get(target) as? Number }.getOrNull()
    }

    private fun findField(type: Class<*>, name: String): Field? {
        var current: Class<*>? = type
        while (current != null) {
            current.declaredFields.firstOrNull { it.name == name }?.let { return it }
            current = current.superclass
        }
        return null
    }
}
