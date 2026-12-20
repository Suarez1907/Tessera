package com.suarez.coder.vps

import java.util.Locale

/**
 * Parser for runner flags that are active by default. Only an explicit `off`, `false` or `0` (case-insensitive,
 * surrounding whitespace ignored) disables the flag. Unset, blank, and any other value keep it active.
 */
object DefaultOnFlag {
    private val EXPLICIT_OFF = setOf("off", "false", "0")

    fun isActive(raw: String?): Boolean = raw?.trim()?.lowercase(Locale.ROOT) !in EXPLICIT_OFF
}
