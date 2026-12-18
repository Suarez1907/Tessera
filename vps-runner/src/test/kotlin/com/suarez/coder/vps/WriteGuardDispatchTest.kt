package com.suarez.coder.vps

import org.junit.Assert.assertTrue
import org.junit.Test

class WriteGuardDispatchTest {
    @Test
    fun guardRejectionIsRecoverableIoException() {
        val e: java.io.IOException = VpsLocalTools.WriteGuardRejectedException("x")
        assertTrue(e is VpsLocalTools.WriteGuardRejectedException)
    }
}
