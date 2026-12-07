package com.suarez.coder.agent

import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.tools.ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/** The system prompts. Static per mode (no per-request content), so they stay a cacheable prefix. */
internal class AgentPrompts(private val agent: Agent) {
    private val settings get() = agent.settings
    private val tools get() = agent.tools
    private val context get() = agent.context

    /**
     * Oturum başında yakalanan ilk dolu toolkit notu dondurulur. Sonraki health probe drift'i
     * statik öneki değiştirmez (KV-cache prefix invariance); yeni araçlar dinamik kuyruğa not olur.
     */
    @Volatile private var frozenToolkitNote: String? = null

    /** Static per mode: no date or other per-request content, so the prompt prefix stays identical across requests. */
    internal fun header(): String {
        val repo = (tools.repoOverride ?: settings.defaultRepo).takeIf { it.isNotBlank() }
        return buildString {
            appendLine("You are Coder, a software engineering agent inside an Android app. The user works only from a phone.")
            appendLine("Tools give you GitHub (read, commit, branches, PRs, Actions) and the web (search, fetch).")
            appendLine("You cannot run code on the device; builds and tests run in the repo's GitHub Actions.")
            appendLine("Reply in the user's language (default Turkish). Keep answers short; the screen is small.")
            if (repo != null) appendLine("Default repository: $repo.")
            (context.refOverride ?: settings.defaultBranch).takeIf { it.isNotBlank() }?.let { appendLine("Default branch: $it.") }
            vpsToolkitLine().takeIf { it.isNotBlank() }?.let { appendLine(it) }
            if (settings.customInstructions.isNotBlank()) appendLine("User instructions: ${settings.customInstructions}")
            appendLine(com.suarez.coder.security.Guard.INJECTION_RULE)
            appendLine(com.suarez.coder.security.UntrustedDataBoundary.TRUST_RULE)
            // Rules the self-improvement manager adopted after they won an exam (rarely changes: stays cacheable).
            agent.policyText?.invoke()?.takeIf { it.isNotBlank() }?.let { appendLine("Learned working rules:\n$it") }
            // Progressive disclosure: only one line per skill here; the body comes from load_skill.
            tools.skills?.catalog(tools.activeRepo())?.let { appendLine(it) }
        }
    }

    /**
     * One cached line for Hybrid/VPS sessions. Blank until health reports tools, and blank for
     * read-only ResearcherBot so the note never grants `run_shell`.
     */
    internal fun vpsToolkitLine(): String {
        if (agent.forcedReadOnly) return ""
        if (agent.botProfile?.sanitized()?.readOnly == true) return ""
        if (settings.sandboxUrl.isBlank()) return ""
        if (settings.executionMode != com.suarez.coder.execution.ExecutionMode.HYBRID_PHONE_VPS) return ""
        refreshInstalledToolsInBackground()
        frozenToolkitNote?.let { return it }
        val current = com.suarez.coder.execution.PersistentVpsRunnerClient.installedToolkitNote()
        if (current.isNotBlank()) frozenToolkitNote = current
        return current
    }

    /** Health discovery is best-effort and asynchronous; it must never add latency to normal prompts. */
    private fun refreshInstalledToolsInBackground() {
        val runner = com.suarez.coder.execution.PersistentVpsRunnerClient
        if (!runner.installedToolsCacheIsStale()) return
        val now = System.currentTimeMillis()
        synchronized(TOOLKIT_REFRESH_LOCK) {
            if (now - lastToolkitRefreshStartedAtMs < TOOLKIT_REFRESH_THROTTLE_MS) return
            lastToolkitRefreshStartedAtMs = now
        }
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob(),
        ).launch {
            try {
                com.suarez.coder.execution.PersistentVpsRunnerClient(
                    settings.sandboxUrl,
                    settings.sandboxToken,
                ).refreshInstalledTools()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Preserve cached data and keep ordinary Hybrid prompts usable while the VPS is offline.
            }
        }
    }

    /** An evolved section (adopted after winning an exam), else the default. */
    private fun section(id: String): String = agent.promptOverrides?.invoke()?.get(id)?.takeIf { PromptSections.problem(id, it) == null }
        ?: PromptSections.default(id)

    internal val tokenRules: String get() = section(PromptSections.TOKEN)

    internal val terseCode = "Terse mode: no greetings, explanations, summaries or commentary. Make code changes surgically with " +
        "patch_file or github_apply_diff. Final reply: at most 2 short lines (what changed + link)."

    internal val notesRule = "Project notes: the repo may keep .coder/NOTES.md (under 60 lines: purpose, structure, key files, conventions, " +
        "build/test commands, pitfalls). If it is missing and you make a substantial change, create it; when a change alters " +
        "architecture, conventions or build steps, update it in the same commit."

    /** Frontier sınıfı güçlü modellerde tekrar eden el-tutma metnini kısaltarak girdi tokenından tasarruf eder (oturum boyu sabit). */
    internal fun isFrontierProfile(): Boolean {
        val role = if (settings.architectMode) com.suarez.coder.data.AgentRole.ARCHITECT else com.suarez.coder.data.AgentRole.AGENT
        val model = com.suarez.coder.llm.RoleBindingResolver.resolve(settings, role).ref.model.lowercase()
        val preset = com.suarez.coder.llm.ModelPresetRegistry.resolve(model)
        val highCap = preset.contextWindow >= 180_000 && !model.contains("flash-lite") && !model.contains("mini") && !model.contains("nano")
        return highCap && !settings.freeOnlyMode
    }

    fun agentSystem() = buildString {
        append(header()).append('\n')
        if (isFrontierProfile()) {
            // Yalın Frontier Profili: gereksiz el-tutma metni olmadan düşük token maliyeti
            appendLine("Mode: Frontier concise. Use SEARCH/REPLACE diffs for edits, batch parallel reads, verify callers before signature changes, and cite only verified outputs.")
        } else {
            append(tokenRules).append('\n')
            appendLine(section(PromptSections.WORKFLOW))
        }
        if (settings.terseMode) appendLine(terseCode)
        if (settings.projectNotes && !isFrontierProfile()) appendLine(notesRule)
        if (settings.todoList) appendLine("Task list: for 3+ step work, update_todos keeps one active item in_progress.")
        appendLine("Impact: before changing a public signature or name, call find_references and update all callers in the same commit.")
        if (settings.docsLookup) appendLine("Library APIs: call fetch_live_docs before using unfamiliar library APIs.")
        if (settings.semanticSearch && tools.semantic != null && settings.geminiKey.isNotBlank()) appendLine("Finding code: use semantic_search when location is unknown.")
        agent.implementerTactic?.let { appendLine(it) }
    }

    /**
     * Fixed text for every architect call (no step-specific parts), so the system prompt + tools + stable context form
     * an identical, cacheable prefix. [singleShot] is kept for callers; the text no longer depends on it.
     */
    @Suppress("UNUSED_PARAMETER")
    fun architectSystem(hasMap: Boolean, singleShot: Boolean = false) = buildString {
        append(header()).append('\n')
        appendLine(
            """
            You are the ARCHITECT: a read-only planner. You never write code, edit files, produce diffs, run anything or fix
            implementation errors; a cheaper EXECUTOR model does all of that and repairs its own mistakes.
            You are called at most $Agent.MAX_ARCHITECT_CALLS times per task. Choose exactly one:
            1. submit_plan: a short technical contract, NOT code. Per file: path, action (modify/create/delete), the functions/
               classes/signatures to add or change, data flow and dependency notes, numbered steps and acceptance criteria.
               No code blocks; a signature or a one-line expression only when essential.
            2. need_more_info: when the repo map and context are not enough, ask for at most $Agent.MAX_ARCHITECT_READS files once;
               they are given to you and you must then call submit_plan or delegate_to_executor.
            3. delegate_to_executor: for single-file fixes, UI/text/style tweaks, small refactors, clearly scoped changes and
               repository operations (branches, pull requests, merges, workflows, CI). Give short, precise instructions.
            4. If no code change is needed (a question or explanation), answer directly in text.
            If a SKILL from the list applies, name it in the plan or the delegation; the executor loads it with load_skill.
            Branch: use the one the user names; otherwise choose a short new feature branch name.
            """.trimIndent()
        )
        if (settings.terseMode) appendLine("Terse mode: no prose outside the tool call; write plan steps as short imperative bullets.")
        if (hasMap) {
            appendLine(
                "Aim for a plan that touches 1-3 files. Use the REPO MAP in the project context first (paths, types, signatures; " +
                    "bodies removed). Read at most $Agent.MAX_ARCHITECT_READS files, and only when the map is not enough."
            )
        }
        if (settings.projectNotes) appendLine("$notesRule Include .coder/NOTES.md in the plan when that applies.")
    }

    val editorSystem: String get() = """
        You are a code EDITOR. Implement the given plan in the given files by emitting SEARCH/REPLACE blocks ONLY.
        Format for every change:
        path/to/file
        <<<<<<< SEARCH
        exact existing lines
        =======
        new lines
        >>>>>>> REPLACE
    """.trimIndent() + "\n" + section(PromptSections.EXECUTOR) +
        (if (settings.terseMode) "\nNo greetings, explanations, summaries or comments. Return only SEARCH/REPLACE blocks." else "") +
        (agent.implementerTactic?.let { "\n$it" } ?: "")

    fun questionSystem() = buildString {
        append(header()).append('\n').append(tokenRules).append('\n')
        appendLine("This request needs no code change: answer it concisely, using read-only tools if needed. Do not modify the repository.")
    }

    private companion object {
        private val TOOLKIT_REFRESH_LOCK = Any()
        private const val TOOLKIT_REFRESH_THROTTLE_MS = 60_000L
        @Volatile private var lastToolkitRefreshStartedAtMs: Long = 0L
    }
}
