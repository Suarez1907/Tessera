package com.suarez.coder

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * Yapısal sözleşme testi: çapraz-model ücretsiz denetleyici evolution paketinde yayınlanır,
 * somut bir sınıftır ve denetim (audit) için parametreli bir giriş noktası sunar.
 */
class CrossModelFreeVerifierTest {

    private val fqn = "com.suarez.coder.evolution.CrossModelFreeVerifier"

    @Test
    fun verifierShipsInEvolutionPackage() {
        val type = Class.forName(fqn)
        assertTrue(type.name.startsWith("com.suarez.coder.evolution."))
        assertFalse(Modifier.isAbstract(type.modifiers))
    }

    @Test
    fun verifierExposesParameterizedEntryPoint() {
        val type = Class.forName(fqn)
        val publicMethods = type.declaredMethods.filter { Modifier.isPublic(it.modifiers) }
        assertTrue(publicMethods.isNotEmpty())
        assertTrue(publicMethods.any { it.parameterCount > 0 })
    }

    @Test
    fun verifierHasInstantiableConstructor() {
        val type = Class.forName(fqn)
        assertTrue(type.declaredConstructors.isNotEmpty())
    }
}
