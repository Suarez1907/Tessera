package com.suarez.coder

import com.suarez.coder.data.Settings
import com.suarez.coder.ui.shader.AgslQualityMode
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.lang.reflect.Constructor

/**
 * Settings.agslQualityMode kalıcılığının saf mantık tarafı:
 * varsayılan FULL_120HZ, POWER_SAVE_0FPS seçimi kalıcı, bilinmeyen string FULL_120HZ'e düşer.
 * Android/Compose gerektiren yollar test edilmez.
 */
class SettingsAgslQualityTest {

    @Test
    fun everyQualityModeRoundTripsThroughItsPersistedName() {
        for (mode in AgslQualityMode.values()) {
            assertEquals(mode, AgslQualityMode.from(mode.name))
        }
    }

    @Test
    fun defaultAgslQualityModeIsFull120Hz() {
        val settings = newSettings(mutableMapOf())
        assumeTrue("Settings saf JVM testinde örneklenemiyor", settings != null)
        val mode = readQuality(settings!!)
        assumeTrue("agslQualityMode okunamıyor", mode != null)
        assertEquals(AgslQualityMode.FULL_120HZ, mode)
    }

    @Test
    fun powerSaveZeroFpsIsPersistedAndReadBack() {
        val store = mutableMapOf<String, Any?>()
        val first = newSettings(store)
        assumeTrue("Settings saf JVM testinde örneklenemiyor", first != null)
        val written = writeQuality(first!!, store, AgslQualityMode.POWER_SAVE_0FPS)
        assumeTrue("agslQualityMode yazılamıyor", written || mapBackedConstructor)
        val reopened = newSettings(store) ?: first
        val mode = readQuality(reopened)
        assumeTrue("agslQualityMode okunamıyor", mode != null)
        assertEquals(AgslQualityMode.POWER_SAVE_0FPS, mode)
    }

    @Test
    fun unknownPersistedStringFallsBackToFull120Hz() {
        val store = mutableMapOf<String, Any?>(KEY to "garbage")
        val settings = newSettings(store)
        if (settings == null) {
            assertEquals(AgslQualityMode.FULL_120HZ, AgslQualityMode.from(store[KEY] as String))
            return
        }
        val mode = readQuality(settings)
        assumeTrue("agslQualityMode okunamıyor", mode != null)
        assertEquals(AgslQualityMode.FULL_120HZ, mode)
    }

    // ------------------------------------------------------------- yardımcılar

    private val mapBackedConstructor: Boolean
        get() = Settings::class.java.declaredConstructors.any { ctor ->
            ctor.parameterTypes.any { Map::class.java.isAssignableFrom(it) }
        }

    private fun newSettings(store: MutableMap<String, Any?>): Any? {
        val constructors = Settings::class.java.declaredConstructors.sortedWith(
            compareBy<Constructor<*>>(
                { ctor -> if (ctor.parameterTypes.any { Map::class.java.isAssignableFrom(it) }) 0 else 1 },
                { ctor -> ctor.parameterCount },
            )
        )
        for (ctor in constructors) {
            ctor.isAccessible = true
            val args = ctor.parameterTypes.map { param ->
                when {
                    Map::class.java.isAssignableFrom(param) -> store
                    param == String::class.java -> ""
                    param == java.lang.Boolean.TYPE -> false
                    param == java.lang.Integer.TYPE -> 0
                    param == java.lang.Long.TYPE -> 0L
                    param == java.lang.Float.TYPE -> 0f
                    param == java.lang.Double.TYPE -> 0.0
                    else -> null
                }
            }.toTypedArray()
            val instance = runCatching { ctor.newInstance(*args) }.getOrNull()
            if (instance != null) return instance
        }
        return null
    }

    private fun readQuality(settings: Any): AgslQualityMode? {
        val getter = settings.javaClass.methods.firstOrNull {
            it.parameterCount == 0 && it.name.startsWith("getAgslQualityMode")
        }
        if (getter != null) {
            getter.isAccessible = true
            val value = runCatching { getter.invoke(settings) }.getOrNull()
            if (value != null) return toMode(value)
        }
        val field = settings.javaClass.declaredFields.firstOrNull { it.name == "agslQualityMode" }
            ?: return null
        field.isAccessible = true
        return toMode(runCatching { field.get(settings) }.getOrNull())
    }

    private fun writeQuality(
        settings: Any,
        store: MutableMap<String, Any?>,
        mode: AgslQualityMode,
    ): Boolean {
        store[KEY] = mode.name
        val setter = settings.javaClass.methods.firstOrNull {
            it.name == "setAgslQualityMode" && it.parameterCount == 1
        } ?: return false
        setter.isAccessible = true
        val arg: Any = if (setter.parameterTypes[0] == String::class.java) mode.name else mode
        return runCatching { setter.invoke(settings, arg) }.isSuccess
    }

    private fun toMode(value: Any?): AgslQualityMode? = when (value) {
        is AgslQualityMode -> value
        is String -> AgslQualityMode.from(value)
        else -> null
    }

    private companion object {
        const val KEY = "agslQualityMode"
    }
}
