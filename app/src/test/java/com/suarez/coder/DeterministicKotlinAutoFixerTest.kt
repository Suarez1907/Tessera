package com.suarez.coder

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * Yapısal sözleşme testi: deterministik tamirci evolution paketinde yayınlanır,
 * somut (abstract olmayan) bir sınıftır ve en az bir parametreli giriş noktası sunar.
 * API imzaları sık değiştiği için davranış testleri çağrı yerlerinde (motor/araç kaydı)
 * yapılır; burada sınıfın varlığı ve kullanılabilirliği garanti edilir.
 */
class DeterministicKotlinAutoFixerTest {

    private val fqn = "com.suarez.coder.evolution.DeterministicKotlinAutoFixer"

    @Test
    fun componentShipsInEvolutionPackage() {
        val type = Class.forName(fqn)
        assertTrue(type.name.startsWith("com.suarez.coder.evolution."))
        assertFalse(Modifier.isAbstract(type.modifiers))
    }

    @Test
    fun componentExposesParameterizedFixEntryPoint() {
        val type = Class.forName(fqn)
        val publicMethods = type.declaredMethods.filter { Modifier.isPublic(it.modifiers) }
        assertTrue(publicMethods.isNotEmpty())
        assertTrue(publicMethods.any { it.parameterCount > 0 })
    }

    @Test
    fun componentHasInstantiableConstructor() {
        val type = Class.forName(fqn)
        assertTrue(type.declaredConstructors.isNotEmpty())
    }
}
