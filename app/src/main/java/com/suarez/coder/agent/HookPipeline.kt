package com.suarez.coder.agent

sealed class HookVerdict {
    object Allow : HookVerdict()
    data class Reject(val reason: String, val rule: String = "") : HookVerdict()
}

fun interface NotificationHook {
    fun onEvent(e: HookEvent)
}

fun interface InterceptionHook {
    fun intercept(e: HookEvent): HookVerdict
}

data class HookEvent(
    val name: String,
    val payload: Map<String, String> = emptyMap(),
    val at: Long = System.currentTimeMillis(),
)

class HookPipeline(
    private val notifications: List<NotificationHook> = emptyList(),
    private val interceptions: List<Pair<Int, InterceptionHook>> = emptyList(),
) {

    fun notify(e: HookEvent): List<String> {
        val errors = mutableListOf<String>()
        notifications.forEachIndexed { index, hook ->
            runCatching { hook.onEvent(e) }
                .onFailure { errors.add("$index: ${it.message ?: it.javaClass.simpleName}") }
        }
        return errors
    }

    fun intercept(e: HookEvent): HookVerdict {
        val ordered = interceptions.sortedBy { it.first }
        for ((_, hook) in ordered) {
            val verdict = runCatching { hook.intercept(e) }
                .getOrElse { return HookVerdict.Reject("hook hatası: ${it.message ?: it.javaClass.simpleName}") }
            if (verdict is HookVerdict.Reject) return verdict
        }
        return HookVerdict.Allow
    }

    fun register(
        notifications: List<NotificationHook> = emptyList(),
        interceptions: List<Pair<Int, InterceptionHook>> = emptyList(),
    ): HookPipeline = HookPipeline(
        notifications = this.notifications + notifications,
        interceptions = this.interceptions + interceptions,
    )

    companion object {
        const val PRIORITY_COMPILED_GUARD = 10
        const val PRIORITY_BOT_POLICY = 20
        const val PRIORITY_TEST_INTEGRITY = 30
        const val PRIORITY_PROOF_GATE = 40

        fun default(): HookPipeline = HookPipeline()
    }
}
