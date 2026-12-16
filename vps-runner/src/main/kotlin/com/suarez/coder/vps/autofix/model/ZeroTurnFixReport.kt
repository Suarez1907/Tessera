package com.suarez.coder.vps.autofix.model

data class ZeroTurnFixReport(
    val filesModified: Int,
    val rulesApplied: List<String>,
)
