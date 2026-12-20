package com.suarez.coder.vps

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultOnFlagTest {
    @Test
    fun unsetAndUnrecognizedValuesStayActive() {
        assertTrue(DefaultOnFlag.isActive(null))
        assertTrue(DefaultOnFlag.isActive(""))
        assertTrue(DefaultOnFlag.isActive("   "))
        assertTrue(DefaultOnFlag.isActive("on"))
        assertTrue(DefaultOnFlag.isActive("true"))
        assertTrue(DefaultOnFlag.isActive("1"))
        assertTrue(DefaultOnFlag.isActive("maybe"))
    }

    @Test
    fun explicitOffValuesDisableTheFlag() {
        for (value in listOf("off", "OFF", " off ", "false", "False", "0")) {
            assertFalse(value, DefaultOnFlag.isActive(value))
        }
    }
}
