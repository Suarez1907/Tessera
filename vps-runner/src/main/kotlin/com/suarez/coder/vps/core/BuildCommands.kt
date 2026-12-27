package com.suarez.coder.vps.core

/**
 * Recognizes builds and tests inside a shell line, and prepares the line so the harness learns how the build itself
 * ended. Models almost always write `./gradlew test 2>&1 | tail -40`: the shell then returns the exit code of `tail`,
 * a failed build looks like `exit=0`, and the compile errors above the last 40 lines are lost.
 */
internal object BuildCommands {
    /** One simple command of a shell line. [end] is the index right after its last character. */
    data class Part(
        val start: Int,
        val end: Int,
        val text: String,
        /** True when a single `|` follows, so another program reads the output. */
        val piped: Boolean,
    )

    /** What the shell reported for one command: its text and exit status. */
    data class Status(
        val command: String,
        val code: Int,
    )

    /** With options it may name another user, which stays refused. */
    private val SUDO = Regex("""sudo\s+(?=[^-\s])""")
    private const val WRAPPERS = """(?:(?:[A-Za-z_]\w*=\S*|time|nice(?:\s+-n\s*-?\d+)?|env|command|timeout(?:\s+-\S+)*\s+\S+|xvfb-run(?:\s+-\S+)*|bash|sh|exec)\s+)*"""
    private val GRADLE = Regex("""^\s*$WRAPPERS(?:[\w./-]*/)?gradlew?\s+(.*)$""", RegexOption.DOT_MATCHES_ALL)
    private val OTHER_TEST =
        Regex(
            """^\s*$WRAPPERS(?:cargo\s+(?:\+\S+\s+)?(?:test|nextest)|(?:python3?\s+-m\s+)?pytest|python3?\s+-m\s+unittest|(?:npm|pnpm|yarn|bun)\s+(?:run\s+)?test|""" +
                """npx\s+(?:jest|vitest|playwright|mocha)|node\s+--test|go\s+test|(?:\./)?mvnw?\s.*\b(?:test|verify)|make\s+(?:test|check)|flutter\s+test|dotnet\s+test|ctest)\b""",
        )
    private val OTHER_BUILD =
        Regex(
            """^\s*$WRAPPERS(?:cargo\s+(?:\+\S+\s+)?(?:build|check|clippy)|(?:npm|pnpm|yarn|bun)\s+run\s+(?:build|lint|typecheck|check)|npx\s+(?:tsc|eslint)|tsc|""" +
                """go\s+(?:build|vet)|(?:\./)?mvnw?\s.*\b(?:compile|package|install)|make(?:\s+(?:all|build))?\s*$|flutter\s+(?:build|analyze)|dotnet\s+build)""",
        )
    private val GRADLE_TEST_TASK =
        Regex("""^(?:.*:)?(?!(?:javaPreCompile|package|process|merge|generate|compile|bundle|extract|hilt|kapt|ksp)\w*$)(?:test|check|build|allTests|connected\w*Test|test\w*UnitTest|\w+Test)$""")
    private val GRADLE_BUILD_TASK = Regex("""^(?:.*:)?(?:compile\w*|assemble\w*|classes|testClasses|jar|installDist|lint\w*|detekt\w*|ktlint\w*Check\w*|ktlintCheck|kapt\w*|ksp\w*|package\w*|bundle\w*)$""")
    private val GRADLE_VALUE_OPTIONS = setOf("--tests", "-x", "--exclude-task", "-p", "--project-dir", "-I", "--init-script", "-g", "--gradle-user-home", "-c", "-b", "--max-workers")

    private val WORD = Regex("""\S+""")

    private val MAKE_WRAPPER_RUN = Regex("""chmod\s+\S+\s+(?:[\w./-]*/)?gradlew\s*(?:&&|;)\s*""")
    private val WRAPPER_CALL =
        Regex("""(^|[&|;(\n])(\s*(?:(?:[A-Za-z_]\w*=\S*|time|nice(?:\s+-n\s*-?\d+)?|env|timeout(?:\s+-\S+)*\s+\S+)\s+)*)(?:(?:ba)?sh\s+)?(?:[\w./-]*/)?gradlew(?=\s|$)""")

    /** [command] with `gradle` in the place of every call of `gradlew`, for a repository that has none. */
    fun withoutWrapper(command: String): String = MAKE_WRAPPER_RUN.replace(command, "").replace(WRAPPER_CALL, "$1$2gradle")

    enum class Kind { TEST, BUILD }

    /** What [command] (one simple command) checks, or null when it is no build or test. */
    fun kindOf(command: String): Kind? {
        if (GRADLE.containsMatchIn(command)) {
            val tasks = gradleTasks(command).map { it.value.trim('"', '\'') }
            return when {
                tasks.any { GRADLE_TEST_TASK.matches(it) } -> Kind.TEST
                tasks.any { GRADLE_BUILD_TASK.matches(it) } -> Kind.BUILD
                else -> null
            }
        }
        return when {
            OTHER_TEST.containsMatchIn(command) -> Kind.TEST
            OTHER_BUILD.containsMatchIn(command) -> Kind.BUILD
            else -> null
        }
    }

    /** The words of [call] that name Gradle tasks. */
    private fun gradleTasks(call: String): List<MatchResult> {
        val args = GRADLE.find(call)?.groups?.get(1) ?: return emptyList()
        val tasks = ArrayList<MatchResult>()
        var skipNext = false
        for (match in WORD.findAll(call, args.range.first)) {
            val word = match.value
            when {
                skipNext -> skipNext = false
                word in GRADLE_VALUE_OPTIONS || word.endsWith('>') || word.endsWith('<') -> skipNext = true
                word.startsWith("-") || word.contains('>') || word.contains('<') -> {}
                else -> tasks += match
            }
        }
        return tasks
    }

    private val NOISE =
        Regex(
            """^(?:> Task (\S+)(?: (?:UP-TO-DATE|NO-SOURCE|SKIPPED|FROM-CACHE))?|> Configure project .*|Calculating task graph as .*|Reusing configuration cache\.|Configuration cache entry .*|""" +
                """Starting a Gradle Daemon.*|Consider enabling configuration cache.*|\[Incubating] Problems report is available at.*|Deprecated Gradle features were used.*|""" +
                """You can use '--warning-mode all'.*|For more on this, please refer to https://docs\.gradle\.org.*|\d+ actionable tasks?: .*|Picked up JAVA_TOOL_OPTIONS.*|w: .*|""" +
                """\s+(?:Compiling|Checking|Fresh|Downloading|Downloaded|Locking) \S+ v\d.*)$""",
        )

    /** [output] without the lines of a build that say nothing about the code. The state of a test task stays. */
    fun withoutNoise(output: String): String {
        val out = ArrayList<String>()
        for (line in output.lineSequence()) {
            val noise = NOISE.find(line)
            if (noise != null && !(GRADLE_TEST_TASK.matches(noise.groupValues[1]))) continue
            if (line.isBlank() && (out.isEmpty() || out.last().isBlank())) continue
            out += line
        }
        return out.joinToString("\n").trimEnd()
    }

    private val SKIPPED_TASK = Regex("""(?m)^> Task (\S+) (?:UP-TO-DATE|FROM-CACHE)$""")

    /** Says what it means that Gradle did not run a test task again. Models take it for a gap and force a full rebuild. */
    fun upToDateNote(output: String): String {
        val tasks = SKIPPED_TASK.findAll(output).map { it.groupValues[1] }.filter { GRADLE_TEST_TASK.matches(it) }.distinct().toList()
        if (tasks.isEmpty()) return ""
        return "\n[harness] ${tasks.joinToString(", ")} did not have to run again: the same tests passed before on exactly these files."
    }

    /** The builds and tests in a whole shell line, in order. */
    fun checksIn(command: String): List<Part> = parts(command).filter { kindOf(it.text) != null }

    /** The words of a shell line that name a Gradle test task which runs without `--tests`, last one first. */
    fun wholeGradleSuites(command: String): List<Part> =
        checksIn(command).filter { GRADLE.containsMatchIn(it.text) }.flatMap { part ->
            val words = WORD.findAll(part.text).toList()
            val tasks = words.indices.filter { GRADLE_TEST_TASK.matches(words[it].value) && words.getOrNull(it - 1)?.value !in GRADLE_VALUE_OPTIONS }
            tasks.filter { at -> words.drop(at + 1).takeWhile { !GRADLE_TEST_TASK.matches(it.value) }.none { it.value.startsWith("--tests") } }
                .map { words[it] }
                .map { Part(part.start + it.range.first, part.start + it.range.last + 1, it.value, part.piped) }
        }.sortedByDescending { it.start }

    /** The strongest kind among the checks of a shell line: a test run says more than a compile. */
    fun kindOfLine(command: String): Kind? = checksIn(command).mapNotNull { kindOf(it.text) }.minOrNull()

    /**
     * [command] without `sudo`. Commands run as the runner's user anyway, and a model that writes it out of habit means the
     * command behind it, which is then checked like any other. What stands in quotes or in a here-document stays as it is.
     */
    fun withoutSudo(command: String): String {
        if ("sudo" !in command) return command
        val out = StringBuilder()
        var quote = ' '
        var isStart = true
        var i = 0
        while (i < command.length) {
            val c = command[i]
            if (quote == ' ' && command.startsWith("<<", i)) return out.append(command, i, command.length).toString()
            val sudo = if (isStart && quote == ' ') SUDO.matchAt(command, i) else null
            if (sudo != null) {
                i = sudo.range.last + 1
                continue
            }
            if (c == '\\' && quote != '\'' && i + 1 < command.length) {
                out.append(c).append(command[i + 1])
                i += 2
                isStart = false
                continue
            }
            if (c == quote) quote = ' ' else if (quote == ' ' && (c == '"' || c == '\'')) quote = c
            isStart = quote == ' ' && (c in ";&|(\n" || (isStart && c.isWhitespace()))
            out.append(c)
            i++
        }
        return out.toString()
    }

    /** Removes `--no-daemon`: a cold JVM start and configuration per run is pure waiting. */
    fun withoutNoDaemon(command: String): String {
        val checks = parts(command).filter { GRADLE.containsMatchIn(it.text) }
        var out = command
        for (part in checks.reversed()) {
            val cleaned = part.text.replace(Regex("""\s--no-daemon\b"""), "")
            if (cleaned != part.text) out = out.replaceRange(part.start, part.end, cleaned)
        }
        return out
    }

    private const val RERUN_ALL = "--rerun-tasks"

    /** Tasks that do nothing themselves; to run them again means to run what they start. */
    private val GRADLE_STARTER_TASK = Regex("""^(?:.*:)?(?:check|build|allTests|assemble\w*|classes|testClasses)$""")

    /**
     * Turns `--rerun-tasks` into `--rerun` on the tasks the line names (Gradle 7.6 and later). Models add it to see their
     * tests run once more; it also builds every module those tests need again, which takes minutes on an Android project.
     */
    fun withNarrowRerun(command: String): String {
        var out = command
        for (part in parts(command).filter { RERUN_ALL in it.text }.reversed()) {
            val tasks = gradleTasks(part.text)
            if (tasks.isEmpty() || tasks.any { GRADLE_STARTER_TASK.matches(it.value.trim('"', '\'')) }) continue
            val named = tasks.reversed().fold(part.text) { text, task -> text.replaceRange(task.range.last + 1, task.range.last + 1, " --rerun") }
            out = out.replaceRange(part.start, part.end, named.replace(Regex("""\s$RERUN_ALL\b"""), ""))
        }
        return out
    }

    /** Writes the full output of each piped build to [logPath] before the pipe filters it. */
    fun withLog(
        command: String,
        logPath: String,
    ): String {
        var out = command
        for (part in checksIn(command).reversed()) {
            // `-p` keeps tee, and with it the build, running after a reader such as `head` has closed the pipe.
            if (part.piped) out = out.replaceRange(part.end, part.end, " | tee -p -a '$logPath' ")
        }
        return out
    }

    /**
     * Shell text put before a command. Its traps write one line per command and one per exit status to the file in
     * `$__TP`. The output and exit code of the command stay as they are.
     */
    val STATUS_PRELUDE: String =
        """
        __tessera_status() { local s=("${'$'}{PIPESTATUS[@]}"); printf 'S %s\n' "${'$'}{s[*]}" >> "${'$'}__TP"; [ "${'$'}{1-}" = c ] && printf 'C %s\n' "${'$'}{BASH_COMMAND%%${'$'}'\n'*}" >> "${'$'}__TP"; return 0; }
        trap '__tessera_status' EXIT
        trap '__tessera_status c' DEBUG
        """.trimIndent() + "\n"

    /**
     * Reads the lines [STATUS_PRELUDE] wrote. Inside a pipeline a single status still belongs to the command before the
     * pipeline; the status list that follows the last stage corrects it.
     */
    fun parseStatuses(lines: List<String>): List<Status> {
        val out = ArrayList<Status>()
        for (line in lines) {
            when {
                line.startsWith("C ") -> out += Status(line.substring(2), UNKNOWN)
                line.startsWith("S ") -> {
                    val codes = line.substring(2).trim().split(' ').mapNotNull { it.toIntOrNull() }
                    if (codes.size > out.size) continue
                    for ((offset, code) in codes.withIndex()) {
                        val at = out.size - codes.size + offset
                        out[at] = out[at].copy(code = code)
                    }
                }
            }
        }
        return out
    }

    const val UNKNOWN = -1

    /**
     * Splits a shell line into simple commands. Quotes, `$(...)`, comments and here-document bodies are kept whole, so
     * a `|` inside a grep pattern is not mistaken for a pipe.
     */
    fun parts(command: String): List<Part> {
        val out = ArrayList<Part>()
        var start = 0
        var i = 0
        val n = command.length
        val heredocs = ArrayList<String>()

        fun close(
            end: Int,
            piped: Boolean,
        ) {
            val text = command.substring(start, end)
            if (text.isNotBlank()) {
                val lead = text.length - text.trimStart().length
                val body = text.trim()
                out += Part(start + lead, start + lead + body.length, body, piped)
            }
        }
        while (i < n) {
            val c = command[i]
            when {
                c == '\\' -> i += 2
                c == '\'' -> i = skipTo(command, i + 1, '\'') + 1
                c == '"' -> i = skipDoubleQuote(command, i + 1) + 1
                c == '`' -> i = skipTo(command, i + 1, '`') + 1
                c == '$' && i + 1 < n && command[i + 1] == '(' -> i = skipParens(command, i + 2)
                c == '#' && (i == 0 || command[i - 1].isWhitespace() || command[i - 1] == ';') -> {
                    val lineEnd = command.indexOf('\n', i).let { if (it < 0) n else it }
                    close(i, piped = false)
                    start = lineEnd
                    i = lineEnd
                }
                c == '<' && command.startsWith("<<", i) && !command.startsWith("<<<", i) -> {
                    val m = HEREDOC.find(command, i)
                    if (m != null && m.range.first == i) {
                        heredocs += m.groupValues[1]
                        i = m.range.last + 1
                    } else {
                        i += 2
                    }
                }
                c == '\n' -> {
                    close(i, piped = false)
                    i++
                    if (heredocs.isNotEmpty()) {
                        for (tag in heredocs) i = skipHeredoc(command, i, tag)
                        heredocs.clear()
                    }
                    start = i
                }
                c == '|' -> {
                    val double = i + 1 < n && command[i + 1] == '|'
                    val both = i + 1 < n && command[i + 1] == '&'
                    close(i, piped = !double && !both)
                    i += if (double || both) 2 else 1
                    start = i
                }
                c == '&' && !isRedirectAmpersand(command, i) -> {
                    close(i, piped = false)
                    i += if (i + 1 < n && command[i + 1] == '&') 2 else 1
                    start = i
                }
                c == ';' || c == '(' || c == ')' -> {
                    close(i, piped = false)
                    i++
                    start = i
                }
                else -> i++
            }
        }
        if (start < n) close(n, piped = false)
        return out.map { p -> stripKeyword(p) }
    }

    private val HEREDOC = Regex("""<<-?\s*['"\\]?(\w+)['"]?""")
    private val KEYWORD = Regex("""^(?:(?:if|then|else|elif|while|until|do|!|\{)\s+)+""")

    private fun stripKeyword(part: Part): Part {
        val m = KEYWORD.find(part.text) ?: return part
        return part.copy(start = part.start + m.value.length, text = part.text.substring(m.value.length))
    }

    private fun isRedirectAmpersand(
        s: String,
        i: Int,
    ): Boolean = (i > 0 && (s[i - 1] == '>' || s[i - 1] == '<')) || (i + 1 < s.length && s[i + 1] == '>')

    private fun skipTo(
        s: String,
        from: Int,
        quote: Char,
    ): Int = s.indexOf(quote, from).let { if (it < 0) s.length else it }

    private fun skipDoubleQuote(
        s: String,
        from: Int,
    ): Int {
        var i = from
        while (i < s.length && s[i] != '"') i += if (s[i] == '\\') 2 else 1
        return minOf(i, s.length)
    }

    private fun skipParens(
        s: String,
        from: Int,
    ): Int {
        var depth = 1
        var i = from
        while (i < s.length && depth > 0) {
            when (s[i]) {
                '\\' -> i++
                '\'' -> i = skipTo(s, i + 1, '\'')
                '"' -> i = skipDoubleQuote(s, i + 1)
                '(' -> depth++
                ')' -> depth--
            }
            i++
        }
        return minOf(i, s.length)
    }

    private fun skipHeredoc(
        s: String,
        from: Int,
        tag: String,
    ): Int {
        var i = from
        while (i < s.length) {
            val end = s.indexOf('\n', i).let { if (it < 0) s.length else it }
            if (s.substring(i, end).trim() == tag) return minOf(end + 1, s.length)
            i = end + 1
        }
        return s.length
    }
}
