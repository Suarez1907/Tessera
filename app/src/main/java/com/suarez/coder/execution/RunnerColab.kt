package com.suarez.coder.execution

import org.json.JSONObject

/** The user's Google Colab account on the runner, and the machines that jobs have there. Google counts in compute units. */
data class RunnerColab(
    val state: State,
    /** Where the user allows it while the runner waits for the code. */
    val address: String = "",
    val problem: String = "",
    val email: String = "",
    /** Null while Google could not be asked. */
    val balance: Double? = null,
    /** How many units one job may use. */
    val jobLimit: Double = 0.0,
    /** What jobs used this month. */
    val month: Double = 0.0,
    val machines: List<Machine> = emptyList(),
    /** Units an hour, by the kind of machine. */
    val rates: Map<String, Double> = emptyMap(),
) {
    enum class State { OFF, INSTALLING, WAITING, CHECKING, ON, FAILED }

    data class Machine(
        val name: String,
        val kind: String,
        val sinceMs: Long,
        val units: Double,
        val isBusy: Boolean,
    )

    companion object {
        fun fromJson(o: JSONObject) =
            RunnerColab(
                state = State.entries.firstOrNull { it.name == o.optString("state") } ?: State.OFF,
                address = o.optString("address"),
                problem = o.optString("problem"),
                email = o.optString("email"),
                balance = o.optDouble("balance").takeUnless { it.isNaN() },
                jobLimit = o.optDouble("jobLimit", 0.0),
                month = o.optDouble("month", 0.0),
                machines = objects(o, "machines").map { Machine(it.optString("name"), it.optString("machine"), it.optLong("sinceMs"), it.optDouble("units", 0.0), it.optBoolean("busy")) },
                rates = objects(o, "kinds").associate { it.optString("id") to it.optDouble("rate", 0.0) },
            )

        private fun objects(
            o: JSONObject,
            name: String,
        ): List<JSONObject> = o.optJSONArray(name)?.let { list -> (0 until list.length()).mapNotNull(list::optJSONObject) }.orEmpty()
    }
}

/** What the user can do with the account. Each answer tells how things stand after it. */
sealed class ColabWish(
    internal val method: String,
    internal val path: String = "",
    internal val body: JSONObject? = null,
) {
    data object Look : ColabWish("GET")

    data object Connect : ColabWish("POST", "/connect", JSONObject())

    class Enter(
        code: String,
    ) : ColabWish("POST", "/code", JSONObject().put("code", code))

    class LimitJobs(
        units: Double,
    ) : ColabWish("PUT", body = JSONObject().put("jobLimit", units))

    class Stop(
        machine: String,
    ) : ColabWish("DELETE", "/machines/$machine")

    data object Disconnect : ColabWish("DELETE")
}

/** Null when this runner is too old to know about it. */
suspend fun PersistentVpsRunnerClient.colab(wish: ColabWish): RunnerColab? {
    val (code, answer) = ask(wish.method, "/v2/colab${wish.path}", wish.body, timeoutMs = GOOGLE_MS)
    return when {
        code == NOT_FOUND -> null
        // A code that Google does not take is no fault of the connection: the answer says what is wrong.
        answer.has("state") -> RunnerColab.fromJson(answer)
        else -> throw PersistentVpsRunnerClient.PersistentRunnerException(code, answer.optString("error").ifBlank { "Sunucu $code döndürdü" })
    }
}

private const val NOT_FOUND = 404

/** The runner asks Google before it answers. */
private const val GOOGLE_MS = 60_000L
