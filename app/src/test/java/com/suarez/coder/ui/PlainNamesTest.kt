package com.suarez.coder.ui

import com.suarez.coder.cost.Pricing
import org.junit.Assert.assertEquals
import org.junit.Test

class PlainNamesTest {
    @Test
    fun aMonthIsNamedAndAnythingElseStays() {
        assertEquals("Aralık 2026", monthName("2026-12"))
        assertEquals("Ocak 2027", monthName("2027-01"))
        for (other in listOf("2026", "2026-13", "bilinmiyor", "")) assertEquals(other, monthName(other))
    }

    @Test
    fun smallAmountsKeepTheirDigitsAndWholeDollarsHaveCents() {
        assertEquals("$4.93", Pricing.formatUsd(4.932))
        assertEquals("$1.05", Pricing.formatUsd(1.0499))
        assertEquals("$0.132", Pricing.formatUsd(0.132))
    }
}
