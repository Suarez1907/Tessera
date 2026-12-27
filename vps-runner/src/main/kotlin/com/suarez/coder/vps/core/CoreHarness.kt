package com.suarez.coder.vps.core

import com.suarez.coder.vps.VpsJobSpec
import com.suarez.coder.vps.VpsLocalTools
import com.suarez.coder.vps.abilities.Abilities
import com.suarez.coder.vps.colab.ColabTool
import com.suarez.coder.vps.film.FilmCamera
import com.suarez.coder.vps.film.FilmLayer
import com.suarez.coder.vps.harness.HarnessFlagOverrides
import com.suarez.coder.vps.harness.MinimalCodingLoop
import com.suarez.coder.vps.llm.Picture
import org.json.JSONObject
import java.io.File

/** Puts the core together for one worktree: tools, layers, limits and the fixed system message. */
internal class CoreHarness(
    worktreeRoot: File,
    private val tools: VpsLocalTools,
    private val setup: Setup,
    private val host: CoreHost,
    val toolbox: CoreToolbox = CoreToolbox(worktreeRoot, tools, setup.readOnly, setup.base, reveal = setup.reveal, web = setup.web, pages = setup.pages, services = setup.abilities?.services, colab = setup.colab, camera = setup.camera),
) {
    data class Setup(
        val task: String,
        /** What of [task] can be checked without a model. */
        val contract: TaskContract = TaskContract.extract(task),
        val readOnly: Boolean = false,
        /** True when [task] is one message of a running chat: the model may answer it instead of working on it. */
        val talk: Boolean = false,
        /** Users ask which model they are talking to. */
        val model: String = "",
        val limits: CoreLimits = CoreLimits(),
        val switches: LayerSwitches,
        /** Blocks for the system message, such as the repository's own rules and start hints. */
        val sections: List<String> = emptyList(),
        /** Lessons of earlier jobs. They stand last, where the runner can cut them off for a model that does not need them. */
        val lessons: String = "",
        /** True when another model reviews the change after this loop, so a review inside it would only repeat that. */
        val reviewedLater: Boolean = false,
        /** The commit that the change is measured against. */
        val base: () -> String = { TreeState.HEAD },
        /** See [CoreToolbox]. */
        val reveal: (String) -> String = { it },
        /** What the user attached to [task], for a worker that can see. */
        val pictures: List<Picture> = emptyList(),
        /** Null when the job may not use the internet. */
        val web: WebTools? = null,
        /** Null when this machine has no browser. */
        val pages: PageView? = null,
        /** Null for a job that has only its own tools. */
        val abilities: Abilities.Offer? = null,
        /** Null when the user has not signed in to Google Colab. */
        val colab: ColabTool? = null,
        /** What the user wants of every job. */
        val wishes: String = "",
        /** The rules of the film studio, for a chat that makes a film. They stand in the place of those for code. */
        val film: String = "",
        /** Null when the film is drawn. */
        val camera: FilmCamera? = null,
    )

    private val affected = AffectedTests(worktreeRoot, if (tools.gradleExecutable == null) null else "gradle", setup.base) { tools.runCommandInFull(it).output }

    /** At a finish the layers are asked in this order: cheap checks first, the build next, the second opinion last. */
    val layers: List<CoreLayer> =
        buildList {
            add(LandingLayer(setup.limits, setup.readOnly, setup.talk) { host.spentUsd() ?: it.costUsd })
            add(LoopLayer(host, setup.talk))
            if (setup.film.isNotEmpty()) {
                add(BatchLayer(readOnly = false))
                add(LanguageLayer(setup.task))
                add(FilmLayer(worktreeRoot, toolbox, host))
                return@buildList
            }
            if (!setup.readOnly) add(ArchitectLayer(host, toolbox, setup.limits, ::diffOf, isQuestion = setup.talk && setup.task.trimEnd().endsWith("?")))
            if (!setup.readOnly) add(StartLayer(setup.contract, worktreeRoot, setup.talk))
            add(BatchLayer(setup.readOnly))
            if (setup.talk) add(LanguageLayer(setup.task))
            add(MapLayer(TaskMap(worktreeRoot, toolbox.tree::files), host))
            if (setup.readOnly) return@buildList
            add(SuiteLayer(setup.task, toolbox, affected, host))
            add(MergeLayer(toolbox.tree))
            add(DownloadsLayer(toolbox.tree))
            add(WrapUpLayer(setup.contract, worktreeRoot, toolbox))
            add(ContractLayer(setup.contract, worktreeRoot, toolbox))
            add(VerifyLayer(toolbox, affected, host))
            add(TestsFirstLayer(setup.contract, worktreeRoot, toolbox))
            if (!setup.reviewedLater) add(ReviewLayer(toolbox, host, ::diffOf))
            add(StuckLayer())
            add(CheckpointLayer(toolbox, affected, host))
        }.filter { setup.switches.isOn(it.id, it.cost, it.onByDefault) }

    private val loop = CoreLoop(toolbox, layers, setup.limits, host, talk = setup.talk)

    /** A new conversation. [context] follows the task, for example the handoff of a model that got stuck. */
    fun newSession(context: String = ""): CoreSession {
        val sections = setup.sections + (if (setup.wishes.isBlank()) "" else "$WISHES\n${setup.wishes}") + (if (setup.film.isEmpty()) optional { affected.describe() } else "") + layers.map { optional { it.systemNote() } } + (if (setup.web == null) "" else WebTools.NOTE) + setup.abilities?.notes.orEmpty() + setup.lessons
        val system = if (setup.film.isEmpty()) CorePrompt.system(setup.readOnly, sections, setup.talk, setup.model) else CorePrompt.joined(setup.film, sections)
        return CoreSession(system, setup.task, withNotes(context), setup.pictures)
    }

    /** Goes on with the [earlier] messages of the chat. They stay as they are, the system message too, so the provider still has them in its cache. */
    fun continueSession(
        earlier: List<JSONObject>,
        /** What the provider counted for [earlier]. */
        earlierTokens: Long,
        context: String = "",
    ): CoreSession = CoreSession.continuing(earlier, earlierTokens, setup.task, withNotes(listOf(newWishes(earlier), newAbilities(earlier), context).filter { it.isNotEmpty() }.joinToString("\n\n")), setup.pictures)

    /** Says so when the user changed what they want of every job since the chat was last told. */
    private fun newWishes(earlier: List<JSONObject>): String {
        val told = earlier.map { it.optString("content") }.lastOrNull { WISHES in it }?.substringAfterLast(WISHES)
        return when {
            setup.wishes.isBlank() -> if (told == null || told.startsWith(NO_WISHES)) "" else "[harness] $WISHES$NO_WISHES"
            told != null && told.removePrefix(NEW_WISHES).trimStart().removePrefix(setup.wishes).let { it.length < told.trimStart().length && (it.isEmpty() || it.startsWith("\n\n")) } -> ""
            else -> "[harness] $WISHES${if (told == null) "" else NEW_WISHES}\n${setup.wishes}"
        }
    }

    /** What the model of a running chat has not been told of yet: a tool that an earlier message installed, a service that the user connected since. */
    private fun newAbilities(earlier: List<JSONObject>): String {
        val offer = setup.abilities ?: return ""
        val told = earlier.joinToString("\n") { it.optString("content") }
        val fresh = offer.lines.filter { it !in told }
        if (fresh.isEmpty()) return ""
        // The chat may be older than the first of them, and then nothing says how they are used.
        val how = offer.notes.map { it.substringBefore('\n') }.filter { note -> note !in told && offer.notes.first { it.startsWith(note) }.let { whole -> fresh.any { it in whole } } }
        return (listOf("[harness] New since this chat began, for you to use:") + how + fresh).joinToString("\n")
    }

    private fun withNotes(context: String): String = (layers.map { optional { it.taskNote(setup.task) } } + context).filter { it.isNotBlank() }.joinToString("\n\n")

    suspend fun work(session: CoreSession): CoreOutcome = loop.run(session)

    suspend fun partingWord(session: CoreSession): String? = loop.partingWord(session)

    /** The whole change of the job as a diff, new files included. The repository's own index stays as it is. */
    private fun diffOf(paths: List<String>): String {
        val tree = toolbox.tree.snapshot() ?: return ""
        return tools.runCommand(listOf("git", "diff", "--no-color", "--no-ext-diff", setup.base(), tree, "--") + paths).output
    }

    /** Text that only helps: without it the job runs just the same. */
    private fun optional(text: () -> String): String = runCatching(text).getOrDefault("")

    companion object {
        const val ENV_FLAG = "TESSERA_CORE_HARNESS"
        const val NAME = "core"
        private const val WISHES = "What the user wants of everything you do, from the settings of the app:"
        private const val NEW_WISHES = " (these replace the earlier ones)"
        private const val NO_WISHES = " nothing any more."

        /** The job's own choice counts first, then its flags, then the runner's environment. [byDefault] decides when none of them names a loop. */
        fun isEnabled(
            spec: VpsJobSpec,
            env: (String) -> String?,
            byDefault: Boolean = false,
        ): Boolean {
            val chosen = spec.harness.trim()
            if (chosen.isNotEmpty()) return chosen.equals(NAME, ignoreCase = true)
            val mode = env(MinimalCodingLoop.ENV_MODE)?.trim().orEmpty()
            val otherwise = if (mode.isEmpty() && !MinimalCodingLoop.isEnabled(spec, env)) byDefault else mode.equals(NAME, ignoreCase = true)
            return HarnessFlagOverrides(spec.harnessFlags).isEnabled(ENV_FLAG, env, defaultValue = otherwise)
        }
    }
}
