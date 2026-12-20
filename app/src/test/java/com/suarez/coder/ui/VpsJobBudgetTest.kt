package com.suarez.coder.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class VpsJobBudgetTest {
    @Test
    fun forwardsPositiveSettingAndFallsBackToDefaultOtherwise() {
        assertEquals(2.5, vpsJobBudgetUsd(2.5), 0.0)
        assertEquals(DEFAULT_VPS_JOB_BUDGET_USD, vpsJobBudgetUsd(0.0), 0.0)
        assertEquals(DEFAULT_VPS_JOB_BUDGET_USD, vpsJobBudgetUsd(-3.0), 0.0)
        assertEquals(DEFAULT_VPS_JOB_BUDGET_USD, vpsJobBudgetUsd(Double.NaN), 0.0)
    }
}
