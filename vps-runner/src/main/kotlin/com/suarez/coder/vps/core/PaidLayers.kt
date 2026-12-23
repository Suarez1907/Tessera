package com.suarez.coder.vps.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * For tasks that list assertions: the model writes them down as a test before it changes the code, so it works against
 * the exact values instead of its memory of them. Asking for tests in general costs money and changes nothing, so a task
 * without assertions gets no note.
 */
internal class TestsFirstLayer(
    private val contract: TaskContract,
    private val root: File,
    private val toolbox: CoreToolbox,
) : CoreLayer {
    override val id = "tests_first"
    override val cost = LayerCost.PAID
    private var told = false
    private var asked = false

    override fun systemNote(): String =
        if (contract.assertions.size < MIN_ASSERTIONS) {
            ""
        } else {
            "The task lists assertions. Before you change the code, put them into a test class next to the module's other tests, with set-up code that fits them. " +
                "Run that test until it passes: these exact values decide whether the work is accepted."
        }

    /** With the first green test, when the model turns to its own tests anyway. Heard only at the finish it cost up to 16 more replies. */
    override suspend fun afterTurn(session: CoreSession): String {
        if (told || contract.assertions.size < MIN_ASSERTIONS || !session.work.green || session.work.lastCheck?.kind != BuildCommands.Kind.TEST) return ""
        if (session.turnResults.any { it.call.name == CoreLoop.FINISH } || toolbox.changedPaths().isEmpty()) return ""
        told = true
        val open = openAssertions()
        return if (open.isEmpty()) "" else "These assertions from the task are in no test yet. Put them into your next test as they stand; finish asks for them:\n${listed(open)}"
    }

    override suspend fun onFinish(
        session: CoreSession,
        summary: String,
    ): List<String> {
        if (asked) return emptyList()
        asked = true
        val open = openAssertions()
        if (open.isEmpty()) return emptyList()
        return listOf("These assertions from the task are in no test you wrote, so nobody has checked them. Add them to a test, run it and fix what fails:\n${listed(open)}")
    }

    /** The assertions of the task that no changed test holds; none when only a few are left out. */
    private fun openAssertions(): List<String> {
        if (contract.assertions.size < MIN_ASSERTIONS) return emptyList()
        val changed = toolbox.changedPaths()
        if (changed.isEmpty()) return emptyList()
        val tests = changed.filter { it.contains("est") }.map { File(root, it) }.filter { it.isFile }.joinToString("\n") { it.readText() }
        val written = TaskContract.squeeze(tests)
        val open = contract.assertions.filterNot { written.contains(TaskContract.squeeze(it).trimEnd(';')) }
        return if (open.size <= contract.assertions.size * ALLOWED_OPEN_SHARE) emptyList() else open
    }

    private fun listed(open: List<String>): String =
        open.take(MAX_LISTED).joinToString("\n") { "  $it" } + if (open.size > MAX_LISTED) "\n  ... and ${open.size - MAX_LISTED} more" else ""

    companion object {
        private const val MIN_ASSERTIONS = 2
        private const val ALLOWED_OPEN_SHARE = 0.25
        private const val MAX_LISTED = 20
    }
}

/**
 * One look at the finished diff from a fresh context, which has not talked itself into the solution. It may only report
 * requirements it can quote from the task word for word; anything else is dropped.
 */
internal class ReviewLayer(
    private val toolbox: CoreToolbox,
    private val host: CoreHost,
    private val diffOf: (List<String>) -> String,
) : CoreLayer {
    override val id = "review"
    override val cost = LayerCost.PAID

    /** Eight reviews with three models cost 6 to 15% of a job each and found nothing, also in a job that failed its hidden tests. */
    override val onByDefault = false
    private var done = false

    override suspend fun onFinish(
        session: CoreSession,
        summary: String,
    ): List<String> {
        if (done) return emptyList()
        val changed = toolbox.changedPaths()
        if (changed.isEmpty()) return emptyList()
        done = true
        val diff = diffOf(changed)
        if (diff.isBlank()) return emptyList()
        host.checkpoint()
        val reply = host.ask("review", INSTRUCTIONS, "TASK\n${session.task.take(MAX_TASK_CHARS)}\n\nDIFF\n${diff.take(MAX_DIFF_CHARS)}") ?: return emptyList()
        session.costUsd += reply.costUsd
        val findings = parse(reply.text, session.task)
        host.emit(
            "core_review",
            JSONObject().put("turn", session.turns).put("findings", findings.size).put("costUsd", reply.costUsd).put("message", "Taze bağlamda inceleme: ${findings.size} bulgu"),
        )
        if (findings.isEmpty()) return emptyList()
        return listOf(
            "A second look at your diff found requirements that may be unmet. Check each one in the code, fix the real ones, and skip one that is wrong:\n" +
                findings.joinToString("\n") { "  \"${it.quote}\" - ${it.problem}" },
        )
    }

    data class Finding(
        val quote: String,
        val problem: String,
    )

    companion object {
        private const val MAX_TASK_CHARS = 30_000
        private const val MAX_DIFF_CHARS = 90_000
        private const val MAX_FINDINGS = 6
        private const val MIN_QUOTE_CHARS = 6

        const val INSTRUCTIONS =
            """You check a finished code change against its task. Another engineer wrote it and believes it is complete.

Go through the task one requirement at a time: files, names, signatures, parameter order, defaults, exact strings, numbers, edge cases, and every listed assertion. For an assertion, work out what the code in the diff returns for it.

Report only requirements that the diff clearly misses or gets wrong. Style, missing tests and ideas for improvement do not count. If a part is not visible in the diff, assume it is fine.

Answer with a JSON array and nothing else. Each entry: {"quote": "<the requirement, copied word for word from the task>", "problem": "<what is wrong, with file and function, in one or two sentences>"}. Answer [] when everything is met."""

        /** Findings whose quote really stands in the task. */
        fun parse(
            text: String,
            task: String,
        ): List<Finding> {
            val from = text.indexOf('[')
            val to = text.lastIndexOf(']')
            if (from < 0 || to <= from) return emptyList()
            val array = runCatching { JSONArray(text.substring(from, to + 1)) }.getOrNull() ?: return emptyList()
            val known = squeeze(task)
            return (0 until array.length())
                .mapNotNull { array.optJSONObject(it) }
                .map { Finding(it.optString("quote").trim().take(400), it.optString("problem").trim().take(600)) }
                .filter { it.quote.length >= MIN_QUOTE_CHARS && it.problem.isNotBlank() && known.contains(squeeze(it.quote)) }
                .take(MAX_FINDINGS)
        }

        private fun squeeze(text: String): String = text.replace(Regex("""[\s`]+"""), "").lowercase()
    }
}
