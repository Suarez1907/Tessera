package com.suarez.coder.ui.chat

import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.WorkStep

/** The work behind an answer the way the chat tells it: what the model said in between and what it did, in that order. */
internal data class WorkStory(
    val lines: List<StoryLine>,
    /** What the model did. Its words and the checks of the job itself do not count. */
    val steps: Int,
    val changedFiles: Int,
) {
    /** The last thing the agent saw. When it builds a page, this is the result. */
    val lastSight: StoryLine.Sight? = lines.filterIsInstance<StoryLine.Sight>().lastOrNull { it.step.picture != null }
}

internal sealed interface StoryLine {
    data class Words(
        val text: String,
    ) : StoryLine

    /** Files it read and searches it ran in a row. Nobody needs a line for each. */
    data class Look(
        val steps: List<WorkStep>,
    ) : StoryLine {
        val files get() = steps.filter { it.kind == WorkStep.Kind.READ }.map { it.target }.distinct()
        val searches get() = steps.filter { it.kind == WorkStep.Kind.SEARCH }.map { it.target }.distinct()
        val isRunning get() = steps.any { it.state == WorkStep.State.RUNNING }
    }

    /** What it looked up on the web in a row. */
    data class Web(
        val steps: List<WorkStep>,
    ) : StoryLine {
        val searches get() = steps.filter { it.tool == WorkStep.WEB_SEARCH }.map { it.target }.distinct()
        val pages get() = steps.filter { it.tool != WorkStep.WEB_SEARCH }.map { it.target }.distinct()
        val isRunning get() = steps.any { it.state == WorkStep.State.RUNNING }

        /** Pages that could not be read. */
        val closed get() = pages.filter { page -> steps.none { it.target == page && it.state != WorkStep.State.FAILED } }
    }

    /** Something it saw: a page in a browser, a screenshot, an icon. */
    data class Sight(
        val step: WorkStep,
        val report: String?,
    ) : StoryLine {
        val name get() = step.target.substringBefore(" · ").trimEnd('/').substringAfterLast('/').ifEmpty { step.target }

        /** How wide the window was, when the agent chose it. */
        val width get() = step.target.substringAfter(" · ", "")
        /** What the browser complained about. */
        val problems: List<String> =
            report.orEmpty().lines().let { lines ->
                val overflows = lines.any { it.startsWith("overflow_x=true") }
                lines.filter { it.startsWith("- ") }.map { it.removePrefix("- ") } + listOfNotNull("Sayfa ekrandan taşıyor".takeIf { overflows })
            }
    }

    /** One file, edited once or several times in a row. */
    data class Edit(
        val steps: List<WorkStep>,
        val diffs: List<String>,
        /** Why the last edit did not go in. */
        val error: String?,
    ) : StoryLine {
        val path get() = steps.last().target
        val state get() = steps.last().state
        val added get() = steps.sumOf { it.added }
        val removed get() = steps.sumOf { it.removed }
    }

    data class Command(
        val step: WorkStep,
        val output: String?,
    ) : StoryLine {
        /** The line of the output that says how it went, such as `15 passed in 0.32s`. */
        val verdict: String? =
            output?.lineSequence()?.map { it.trim(' ', '=', '\t') }?.filter { it.length in 2..MAX_VERDICT && VERDICT.containsMatchIn(it) }?.lastOrNull()
    }

    /** What a model that sees wrote down for one that does not, or why nobody could look. */
    data class Picture(
        val step: WorkStep,
        val words: String,
    ) : StoryLine

    /** Tests that the job runs by itself before it accepts the end. */
    data class Check(
        val step: WorkStep,
        val note: String?,
    ) : StoryLine

    /** The job sent the model back, because this was still missing. */
    data class Gap(
        val text: String,
    ) : StoryLine

    data class Note(
        val text: String,
        val detail: String?,
    ) : StoryLine

    private companion object {
        const val MAX_VERDICT = 100
        val VERDICT =
            Regex(
                """(?i)\b\d+ (tests? )?(passed|failed|passing|failing|errors?|completed)\b|^BUILD (SUCCESSFUL|FAILED)|^(OK|FAILED) \(|^Tests?:|^Tests run:|^test result:|^(ok|FAIL)\s+\S+\s+[\d.]+s""",
            )
    }
}

/** Tells [messages] as a story, or null when no job worked there. Errors are not part of it: they stand on their own. */
internal fun storyOf(messages: List<ChatMessage>): WorkStory? {
    val lines = ArrayList<StoryLine>()
    val changed = LinkedHashSet<String>()
    var steps = 0
    for (m in messages) {
        when (m) {
            is ChatMessage.Assistant -> if (m.text.isNotBlank()) lines += StoryLine.Words(m.text.trim())
            is ChatMessage.Notice -> {
                val step = m.step
                if (step == null) {
                    if (!m.isError) lines += StoryLine.Note(m.text, m.detail)
                    continue
                }
                if (step.kind != WorkStep.Kind.CHECK && step.kind != WorkStep.Kind.GAP) steps++
                if (step.kind == WorkStep.Kind.EDIT && step.state != WorkStep.State.FAILED) changed += step.target
                addStep(lines, step, m.detail)
            }
            is ChatMessage.Summary -> lines += StoryLine.Note("Eski mesajlar özetlendi", m.text)
            else -> Unit
        }
    }
    return if (steps == 0 && lines.none { it is StoryLine.Check || it is StoryLine.Gap }) null else WorkStory(lines, steps, changed.size)
}

private fun addStep(
    lines: MutableList<StoryLine>,
    step: WorkStep,
    detail: String?,
) {
    val last = lines.lastOrNull()
    when (step.kind) {
        WorkStep.Kind.READ, WorkStep.Kind.SEARCH ->
            if (last is StoryLine.Look) lines[lines.lastIndex] = StoryLine.Look(last.steps + step) else lines += StoryLine.Look(listOf(step))
        WorkStep.Kind.WEB ->
            if (last is StoryLine.Web) lines[lines.lastIndex] = StoryLine.Web(last.steps + step) else lines += StoryLine.Web(listOf(step))
        WorkStep.Kind.LOOK -> lines += StoryLine.Sight(step, detail)
        WorkStep.Kind.EDIT -> {
            val diff = listOfNotNull(detail?.takeIf { step.state == WorkStep.State.DONE && it.contains("@@") })
            val error = detail.takeIf { step.state == WorkStep.State.FAILED }
            if (last is StoryLine.Edit && last.path == step.target) {
                lines[lines.lastIndex] = StoryLine.Edit(last.steps + step, last.diffs + diff, error)
            } else {
                lines += StoryLine.Edit(listOf(step), diff, error)
            }
        }
        WorkStep.Kind.PICTURE -> lines += StoryLine.Picture(step, detail.orEmpty())
        WorkStep.Kind.CHECK -> lines += StoryLine.Check(step, detail)
        WorkStep.Kind.GAP -> lines += StoryLine.Gap(step.target)
        WorkStep.Kind.COMMAND, WorkStep.Kind.OTHER -> lines += StoryLine.Command(step, detail)
    }
}

/** What the model does right now, in a word or two. */
internal fun phaseOf(step: WorkStep): String =
    when (step.kind) {
        WorkStep.Kind.READ -> "Okuyor"
        WorkStep.Kind.SEARCH -> "Arıyor"
        WorkStep.Kind.EDIT -> "Kod yazıyor"
        WorkStep.Kind.COMMAND -> if (step.tool == WorkStep.COLAB) "Colab makinesinde çalışıyor" else if (TEST_COMMAND.containsMatchIn(step.target)) "Test ediyor" else "Komut çalıştırıyor"
        WorkStep.Kind.WEB -> if (step.tool == WorkStep.WEB_SEARCH) "İnternette arıyor" else "Sayfa okuyor"
        WorkStep.Kind.LOOK -> "Sayfaya bakıyor"
        WorkStep.Kind.PICTURE -> "Görsele bakıyor"
        WorkStep.Kind.CHECK -> "Denetliyor"
        WorkStep.Kind.GAP, WorkStep.Kind.OTHER -> if (step.tool == WorkStep.SERVICE) "Bağlı servise soruyor" else "Çalışıyor"
    }

private val TEST_COMMAND = Regex("""(?i)\b(pytest|unittest|jest|vitest|mocha|phpunit|rspec|ctest)\b|\btest\w*\b""")
