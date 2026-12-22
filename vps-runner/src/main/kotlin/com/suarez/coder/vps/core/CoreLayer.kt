package com.suarez.coder.vps.core

import com.suarez.coder.vps.harness.HarnessFlagOverrides

/**
 * What a layer costs. A [FREE] layer spends no extra model call and runs for every model. A [PAID] layer spends extra
 * calls or a longer dialogue to lift a weak model, so it runs for cheap workers only.
 */
internal enum class LayerCost { FREE, PAID }

/**
 * An optional part on top of the plain loop. The loop works without any layer. A layer that throws is switched off for
 * the rest of the job, and the loop goes on as if it had never been there.
 */
internal interface CoreLayer {
    val id: String
    val cost: LayerCost

    /** False for a layer that has yet to show in measurements that it is worth its cost. Its switch still turns it on. */
    val onByDefault: Boolean get() = true

    /** Text for the fixed system message. Read once, before the first call; it must not depend on time or on the job id. */
    fun systemNote(): String = ""

    /** Text that follows [task] in the first message. Read once, when a conversation starts. */
    fun taskNote(task: String): String = ""

    /** Runs before every model call. */
    suspend fun beforeCall(session: CoreSession) {}

    /** Runs before a shell command of the model. A [CommandSwap] runs another command in its place, and the model is told so. */
    suspend fun onCommand(
        command: String,
        session: CoreSession,
    ): CommandSwap? = null

    /** Runs after the tool results of a turn. A non-blank note is appended to the newest result. */
    suspend fun afterTurn(session: CoreSession): String = ""

    /** Runs when the model wants to finish. A non-empty list sends the model back to work. */
    suspend fun onFinish(
        session: CoreSession,
        summary: String,
    ): List<String> = emptyList()

    /** Runs when a limit ends the job before the model finished. */
    suspend fun onForcedStop(
        session: CoreSession,
        stop: CoreStop,
    ) {
    }
}

/** [command] runs in place of the one the model sent; [note] stands under its result. */
internal data class CommandSwap(
    val command: String,
    val note: String,
)

/** Reads the switch of each layer: per-job override, then environment, then the default for the worker's price tier. */
internal class LayerSwitches(
    private val overrides: HarnessFlagOverrides,
    private val env: (String) -> String?,
    private val cheapWorker: Boolean,
) {
    fun isOn(
        id: String,
        cost: LayerCost,
        defaultOn: Boolean = true,
    ): Boolean =
        overrides.isEnabled(
            flagName = flagName(id),
            envProvider = env,
            defaultValue = defaultOn && (cost == LayerCost.FREE || cheapWorker),
        )

    companion object {
        /** `landing` is switched by `TESSERA_CORE_LANDING`. */
        fun flagName(id: String): String = "TESSERA_CORE_" + id.uppercase()
    }
}
