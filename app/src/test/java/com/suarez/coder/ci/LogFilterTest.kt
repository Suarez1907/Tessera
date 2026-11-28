package com.suarez.coder.ci

import org.junit.Test
import org.junit.Assert.*

class LogFilterTest {

    @Test
    fun legalBoilerplate_doesNotTriggerError() {
        val license = """
            /*
             * Copyright (c) 2023 Example Corp.
             *
             * THIS SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
             * EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES
             * OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
             * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS BE LIABLE FOR
             * ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF
             * CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN
             * CONNECTION WITH THE SOFTWARE. FAILURE OF ESSENTIAL PURPOSE
             * IS NOT WARRANTED. EXCEPTION TO LIABILITY LIMITATIONS APPLY.
             */
        """.trimIndent()

        val result = LogFilter.extract(license)

        assertTrue("Should contain fallback header", result.contains("(Belirgin hata satırı bulunamadı; logun son 40 satırı)"))
    }

    @Test
    fun realGradleFailure_triggersError() {
        val log = """
            2024-01-01T00:00:00Z > Task :compileKotlin FAILED
            2024-01-01T00:00:01Z e: /path/File.kt: Unresolved reference: foo
            2024-01-01T00:00:02Z FAILURE: Build failed with an exception.
        """.trimIndent()

        val result = LogFilter.extract(log)

        assertTrue("Should contain FAILED", result.contains("FAILED"))
        assertTrue("Should contain Unresolved reference", result.contains("Unresolved reference"))
        assertFalse("Should not contain fallback header", result.contains("(Belirgin hata satırı bulunamadı; logun son 40 satırı)"))
    }

    @Test
    fun dockerManifestUnknownErrorDetected() {
        val log = """
            Pulling image myimage:latest
            Error response from daemon: manifest unknown: manifest unknown
        """.trimIndent()

        val result = LogFilter.extract(log)

        assertTrue("Should contain manifest unknown", result.contains("manifest unknown"))
        assertFalse("Should not contain fallback header", result.contains("(Belirgin hata satırı bulunamadı; logun son 40 satırı)"))
    }

    @Test
    fun dockerManifestNotFoundErrorDetected() {
        val log = """
            Pulling image myimage:latest
            Error response from daemon: manifest not found
        """.trimIndent()

        val result = LogFilter.extract(log)

        assertTrue("Should contain manifest not found", result.contains("manifest not found"))
        assertFalse("Should not contain fallback header", result.contains("(Belirgin hata satırı bulunamadı; logun son 40 satırı)"))
    }

    @Test
    fun testKotlinCompilerErrorsAreExtracted() {
        val log = """
            e: file:///dummy.kt:10: Overload resolution ambiguity between candidates: fun <T> Array<out T>.isNotEmpty(): Boolean
            e: file:///dummy.kt:10: Cannot infer type for this parameter. Please specify it explicitly.
            e: file:///dummy.kt:10: Cannot infer type for type parameter 'T'. Specify it explicitly.
            e: file:///dummy.kt:10: Type 'State<Float>' has no method 'getValue(Nothing?, KProperty0<*>)', so it cannot serve as a delegate.
            e: file:///dummy.kt:10: None of the following candidates is applicable because of a receiver type mismatch: fun <T> Collection<T>.isNotEmpty(): Boolean
            e: file:///dummy.kt:10: Argument type mismatch: actual type is 'TweenSpec<uninferred T>', but 'InfiniteRepeatableSpec<Float>' was expected.
        """.trimIndent()

        val result = LogFilter.extract(log)

        assertFalse("Should not contain fallback header", result.contains("(Belirgin hata satırı bulunamadı"))
        assertTrue("Should contain Overload resolution ambiguity", result.contains("Overload resolution ambiguity"))
        assertTrue("Should contain Cannot infer type", result.contains("Cannot infer type"))
        assertTrue("Should contain has no method", result.contains("has no method"))
        assertTrue("Should contain receiver type mismatch", result.contains("receiver type mismatch"))
        assertTrue("Should contain Argument type mismatch", result.contains("Argument type mismatch"))
    }
}
