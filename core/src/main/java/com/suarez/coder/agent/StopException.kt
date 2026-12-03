package com.suarez.coder.agent

/** Güvenli durdurma sinyali (Agent.kt'den birebir taşındı); :app ve :vps-runner ortak kullanır. */
open class StopException(message: String) : Exception(message)
