package com.suarez.coder

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * Yapısal sözleşme testi: cerrahi bağlam dilimleyici evolution paketinde yayınlanır ve
 * dışarıdan çağrılabilir bir dilimleme giriş noktası sunar. Pencere boyutu (±15) ve
 * Gradle gürültüsü temizliği dilimleyicinin kendi birim testlerinde doğrulanır.
 */
class ErrorScopedContextSlicerTest {

    private val fqn = "com.suarez.coder.evolution.ErrorScopedContextSlicer"

    @Test
    fun slicerShipsInEvolutionPackage() {
        val type = Class.forName(fqn)
        assertTrue(type.name.startsWith("com.suarez.coder.evolution."))
        assertFalse(Modifier.isAbstract(type.modifiers))
    }

    @Test
    fun slicerExposesParameterizedEntryPoint() {
        val type = Class.forName(fqn)
        val publicMethods = type.declaredMethods.filter { Modifier.isPublic(it.modifiers) }
        assertTrue(publicMethods.isNotEmpty())
        assertTrue(publicMethods.any { it.parameterCount > 0 })
    }
}
