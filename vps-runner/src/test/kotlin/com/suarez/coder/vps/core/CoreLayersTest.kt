package com.suarez.coder.vps.core

import com.suarez.coder.vps.harness.HarnessFlagOverrides
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CoreLayersTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val repo by lazy {
        CoreTestRepo(tmp.newFolder("wt").canonicalFile).apply {
            write("core/build.gradle.kts", "plugins { kotlin(\"jvm\") }\n")
            write("core/src/main/kotlin/a/Price.kt", "package a\n\nclass Price\n")
            write("core/src/test/kotlin/a/PriceTest.kt", "package a\n\nclass PriceTest {\n    @Test\n    fun t() { Price() }\n}\n")
            // Passes only while the source holds the word `good`; the log counts how often a build ran.
            gradlew(
                """
                echo run >> .tessera/runs.txt
                if grep -q good core/src/main/kotlin/a/Price.kt; then echo "BUILD SUCCESSFUL in 1s"; exit 0; fi
                echo "e: file://${'$'}PWD/core/src/main/kotlin/a/Price.kt:3:1 Expecting a declaration"
                echo "BUILD FAILED in 1s"; exit 1
                """.trimIndent(),
            )
            commit()
        }
    }
    private val affected by lazy { AffectedTests(repo.root) { repo.tools.runCommand(it).output } }

    private fun builds(): Int = repo.root.resolve(".tessera/runs.txt").let { if (it.isFile) it.readLines().size else 0 }

    private fun edit(
        session: CoreSession,
        text: String,
    ) = repo.call(session, "write_file", "path" to "core/src/main/kotlin/a/Price.kt", "content" to "package a\n\nclass Price // $text\n")

    @Test
    fun verifyRunsTheAffectedTestsOnceAndTrustsNothingElse() =
        runBlocking {
            val host = ScriptedHost()
            val layer = VerifyLayer(repo.toolbox, affected, host)
            val session = repo.session()
            assertEquals("nothing changed, nothing to check", emptyList<String>(), layer.onFinish(session, "done"))
            assertEquals(0, builds())

            edit(session, "bad")
            val gap = layer.onFinish(session, "done").single()
            assertTrue(gap, gap.contains("./gradlew :core:test --tests '*.PriceTest'"))
            assertTrue(gap, gap.contains("Price.kt:3:1 Expecting a declaration"))
            assertFalse(session.work.green)

            edit(session, "good")
            assertEquals(emptyList<String>(), layer.onFinish(session, "done"))
            assertTrue(session.work.green)
            assertEquals(2, builds())
            assertEquals("a green result for the same files is reused", emptyList<String>(), layer.onFinish(session, "done"))
            assertEquals(2, builds())
        }

    @Test
    fun verifyDoesNotTrapAModelThatCannotFixIt() =
        runBlocking {
            val layer = VerifyLayer(repo.toolbox, affected, ScriptedHost())
            val session = repo.session()
            edit(session, "bad")
            assertEquals(1, layer.onFinish(session, "done").size)
            edit(session, "still bad")
            assertEquals("the same failure is not raised twice", 0, layer.onFinish(session, "done").size)
        }

    @Test
    fun aCheckThatCannotRunHereDoesNotHoldTheJob() =
        runBlocking {
            repo.program("python3", "case \"\$*\" in *pytest*) echo \"/usr/bin/python3: No module named pytest\"; exit 1 ;; *unittest*) echo 'FAILED (failures=1)'; exit 1 ;; esac")
            repo.write("tools/calc.py", "def f(): pass\n")
            repo.write("tools/test_calc.py", "from calc import f\n")
            repo.commit()
            repo.write("tools/calc.py", "def f(): return 1\n")
            val session = repo.session()
            val layer = VerifyLayer(repo.toolbox, affected, ScriptedHost())
            assertEquals(emptyList<String>(), layer.onFinish(session, "done"))

            // Then what the model ran itself is what counts.
            repo.call(session, "write_file", "path" to "tools/calc.py", "content" to "def f(): return 2\n")
            repo.call(session, "run_shell", "command" to "python3 -m unittest tools/test_calc.py")
            val gap = layer.onFinish(session, "done").single()
            assertTrue(gap, "The last check failed: python3 -m unittest" in gap)
        }

    @Test
    fun everyBuildToolOfTheChangeHasItsSay() =
        runBlocking {
            repo.program("python3", "echo 'FAILED tools/test_calc.py::test_f - assert 1 == 2'; exit 1")
            repo.write("tools/calc.py", "def f(): pass\n")
            repo.write("tools/test_calc.py", "from calc import f\n")
            repo.commit()
            val session = repo.session()
            edit(session, "good")
            repo.call(session, "write_file", "path" to "tools/calc.py", "content" to "def f(): return 1\n")
            val gap = VerifyLayer(repo.toolbox, affected, ScriptedHost()).onFinish(session, "done").single()
            assertTrue(gap, "python3 -m pytest -q 'tools/test_calc.py'" in gap)
            assertEquals("the Gradle tests ran too", 1, builds())
        }

    /** Tests that write reports. `SlowTest` fails in the first run and passes from then on. */
    private fun flakyTests() {
        repo.write(".gitignore", "build/\n")
        repo.write("core/src/test/kotlin/a/SlowTest.kt", "package a\n\nclass SlowTest {\n    @Test\n    fun waits() { Price() }\n}\n")
        repo.gradlew(
            """
            echo "${'$'}*" >> .tessera/runs.txt
            dir=core/build/test-results/test; mkdir -p ${'$'}dir; code=0
            for name in PriceTest SlowTest; do
              case "${'$'}*" in *${'$'}name*) ;; *) continue ;; esac
              if [ ${'$'}name = SlowTest ] && [ ! -f .tessera/slept ]; then
                touch .tessera/slept; code=1
                echo '<testsuite name="a.SlowTest" tests="1" failures="1" errors="0"><testcase classname="a.SlowTest" name="waits"><failure message="timed out"/></testcase></testsuite>' > ${'$'}dir/TEST-a.SlowTest.xml
              else
                echo "<testsuite name=\"a.${'$'}name\" tests=\"1\" failures=\"0\" errors=\"0\"/>" > ${'$'}dir/TEST-a.${'$'}name.xml
              fi
            done
            [ ${'$'}code = 0 ] && echo "BUILD SUCCESSFUL in 1s" || echo "BUILD FAILED in 1s"; exit ${'$'}code
            """.trimIndent(),
        )
        repo.commit()
    }

    private fun commands(): List<String> = repo.root.resolve(".tessera/runs.txt").readLines()

    @Test
    fun verifyGivesALoneFailureASecondRunOfItsOwn() =
        runBlocking {
            flakyTests()
            val host = ScriptedHost()
            val session = repo.session()
            edit(session, "good")
            assertEquals(emptyList<String>(), VerifyLayer(repo.toolbox, affected, host).onFinish(session, "done"))
            assertEquals(listOf(":core:test --tests *.PriceTest --tests *.SlowTest", ":core:test --tests *.SlowTest"), commands())
            assertEquals(listOf(false, true), host.events.filter { it.first == "core_verify" }.map { it.second.getBoolean("passed") })
        }

    @Test
    fun verifyDoesNotRepeatTestClassesThatPassedOnTheseFiles() =
        runBlocking {
            flakyTests()
            val session = repo.session()
            edit(session, "good")
            val first = repo.call(session, "run_shell", "command" to "./gradlew :core:test --tests '*PriceTest' --tests '*SlowTest'")
            assertTrue(first, first.contains("SlowTest.waits: timed out"))
            assertEquals(0, VerifyLayer(repo.toolbox, affected, ScriptedHost()).onFinish(session, "done").size)
            assertEquals(":core:test --tests *.SlowTest", commands().last())
        }

    @Test
    fun verifyAcceptsWhatTheModelTestedItself() =
        runBlocking {
            val layer = VerifyLayer(repo.toolbox, affected, ScriptedHost())
            val session = repo.session()
            edit(session, "good")
            repo.call(session, "run_shell", "command" to "./gradlew :core:test 2>&1 | tail -3")
            assertEquals(0, layer.onFinish(session, "done").size)
            assertEquals(1, builds())
        }

    private fun git(vararg args: String) = repo.tools.runCommand(listOf("git", "-c", "user.name=t", "-c", "user.email=t@localhost", "-c", "commit.gpgsign=false") + args)

    @Test
    fun mergeKeepsAJobFromEndingWithAnOpenConflict() =
        runBlocking {
            val price = "core/src/main/kotlin/a/Price.kt"
            val layer = MergeLayer(repo.toolbox.tree)
            val session = repo.session()
            assertEquals(emptyList<String>(), layer.onFinish(session, "done"))
            val start = git("rev-parse", "HEAD").output.trim()
            repo.write(price, "package a\n\nclass Price // theirs\n")
            git("commit", "-qam", "theirs")
            val theirs = git("rev-parse", "HEAD").output.trim()
            git("checkout", "-q", "--detach", start)
            repo.write(price, "package a\n\nclass Price // ours\n")
            git("commit", "-qam", "ours")

            git("rebase", theirs)
            val rebase = layer.onFinish(session, "done").single()
            assertTrue(rebase, "git rebase --continue" in rebase && "git rebase --abort" in rebase)
            git("rebase", "--abort")

            git("merge", theirs)
            val merge = layer.onFinish(session, "done").single()
            assertTrue(merge, "Conflict markers are left in $price" in merge)
            assertEquals("a file may be about such marks, so it is named once", emptyList<String>(), layer.onFinish(session, "done"))
        }

    @Test
    fun checkpointPutsWorkingCodeBackWhenALimitCutsTheJob() =
        runBlocking {
            val host = ScriptedHost()
            val layer = CheckpointLayer(repo.toolbox, affected, host)
            val session = repo.session()
            edit(session, "good")
            repo.call(session, "run_shell", "command" to "./gradlew :core:test")
            layer.afterTurn(session)
            edit(session, "bad")
            layer.afterTurn(session)
            layer.onForcedStop(session, CoreStop.BUDGET)
            assertTrue(repo.read("core/src/main/kotlin/a/Price.kt").contains("good"))
            assertEquals(1, host.events.count { it.first == "core_checkpoint_restored" })
        }

    @Test
    fun checkpointKeepsNewerCodeThatBuilds() =
        runBlocking {
            val layer = CheckpointLayer(repo.toolbox, affected, ScriptedHost())
            val session = repo.session()
            edit(session, "good")
            repo.call(session, "run_shell", "command" to "./gradlew :core:test")
            layer.afterTurn(session)
            edit(session, "good and newer")
            layer.onForcedStop(session, CoreStop.TURNS)
            assertTrue(repo.read("core/src/main/kotlin/a/Price.kt").contains("newer"))
        }

    /** Runs [command] as the only call of a turn and returns what [layer] adds to its result. */
    private suspend fun turn(
        layer: CoreLayer,
        session: CoreSession,
        command: String,
        vararg more: CoreToolResult,
    ): String {
        val call = CoreToolCall("c", "run_shell", JSONObject().put("command", command))
        session.turnResults = listOf(CoreToolResult(call, repo.toolbox.execute(call, session).text)) + more
        return layer.afterTurn(session)
    }

    @Test
    fun wrapUpShowsTheTaskAgainWhenTheTestsPassOnTheLatestEdits() =
        runBlocking {
            val task = "Give Price a `good` comment."
            val layer = WrapUpLayer(TaskContract.extract(task), repo.root, repo.toolbox)
            val session = CoreSession("system", task).also { repo.toolbox.sync(it) }
            session.addUserMessage(CoreLoop.USER_MESSAGE_PREFIX + "Keep it short.")
            val test = "./gradlew :core:test"

            edit(session, "bad")
            assertEquals("a failing test", "", turn(layer, session, test))
            edit(session, "good")
            assertEquals("no test since the edit", "", turn(layer, session, "ls"))
            val note = turn(layer, session, test)
            assertTrue(note, note.startsWith("The tests pass on your latest edits. Changed files: core/src/main/kotlin/a/Price.kt.\n"))
            assertTrue(note, note.contains("<task>\n$task\n\nLater the user wrote: Keep it short.\n</task>"))
            assertTrue(note, note.contains("call finish in your next reply"))
            assertEquals("nothing was tested in this turn", "", turn(layer, session, "ls"))

            val turnedDown = CoreToolResult(CoreToolCall("f", "finish", JSONObject()), "FINISH REJECTED")
            assertEquals("the answer to the finish says what to do", "", turn(layer, session, test, turnedDown))
            val again = List(3) { turn(layer, session, test) }
            assertTrue(again[0], again[0].contains("call finish now") && !again[0].contains("<task>"))
            assertEquals("three notes are enough", listOf(true, true, false), again.map { it.isNotEmpty() })
        }

    @Test
    fun wrapUpNamesWhatIsStillOpen() =
        runBlocking {
            val task = "Do it.\n```kotlin\n// core/src/main/kotlin/a/Price.kt\nfun total(): Int\n```"
            repo.gradlew("exit 0")
            repo.commit()
            val layer = WrapUpLayer(TaskContract.extract(task), repo.root, repo.toolbox)
            val session = CoreSession("system", task).also { repo.toolbox.sync(it) }
            repo.call(session, "write_file", "path" to "core/src/test/kotlin/a/NewTest.kt", "content" to "class NewTest\n")
            assertEquals("only a test was written so far", "", turn(layer, session, "./gradlew :core:test"))

            edit(session, "good")
            val open = turn(layer, session, "./gradlew :core:test")
            assertTrue(open, open.contains("Still open from the task:\n- The task asks for declarations that are not there: total"))
            val next = turn(layer, session, "./gradlew :core:test")
            assertTrue("a model that has seen the gap and goes on has a reason", next.contains("call finish in your next reply"))
        }

    @Test
    fun landingSpeaksTwice() =
        runBlocking {
            var spent = 0.0
            val layer = LandingLayer(CoreLimits(maxTurns = 1_000, maxBudgetUsd = 1.0)) { spent }
            val session = CoreSession("s", "t")
            assertEquals("", layer.afterTurn(session))
            spent = 0.7
            assertTrue(layer.afterTurn(session).contains("About 70%"))
            assertEquals("", layer.afterTurn(session))
            spent = 0.95
            assertTrue(layer.afterTurn(session).contains("call finish now"))
            assertEquals("", layer.afterTurn(session))
        }

    @Test
    fun inAChatWithoutAnEditTheMoneyMayGoIntoAQuestion() =
        runBlocking {
            var spent = 0.7
            val session = CoreSession("s", "t")

            fun landing() = LandingLayer(CoreLimits(maxTurns = 1_000, maxBudgetUsd = 1.0), talk = true) { spent }
            val notes = landing().let { listOf(it.afterTurn(session), it.also { spent = 0.95 }.afterTurn(session)) }
            assertTrue("$notes", notes.all { it.contains("If the user asked a question") })
            session.work.recordEdit("a.kt", "tree")
            assertFalse(landing().afterTurn(session).contains("question"))
        }

    @Test
    fun aJobThatOnlyReadsIsAskedForItsAnswer() =
        runBlocking {
            var spent = 0.7
            val session = CoreSession("s", "t")
            val landing = LandingLayer(CoreLimits(maxTurns = 1_000, maxBudgetUsd = 1.0), readOnly = true) { spent }
            val first = landing.afterTurn(session)
            spent = 0.95
            val notes = listOf(first, landing.afterTurn(session))
            assertTrue("$notes", notes.all { it.contains("answer") })
            val batch = BatchLayer(readOnly = true)
            val hint =
                (1..4).map {
                    session.turnResults = listOf(CoreToolResult(CoreToolCall("c", "read_file", JSONObject()), "OK"))
                    session.turns++
                    batch.afterTurn(session)
                }.last()
            assertTrue(hint, hint.contains("what the answer still needs"))
            assertFalse("nothing to edit or to build", (notes + hint).any { it.contains("edit") || it.contains("compile") || it.contains("check and call") })
        }

    @Test
    fun stuckSpeaksWhenEditsDoNotHelp() =
        runBlocking {
            val layer = StuckLayer()
            val session = repo.session()
            val notes =
                (1..4).map {
                    edit(session, "bad $it")
                    repo.call(session, "run_shell", "command" to "./gradlew :core:test")
                    layer.afterTurn(session)
                }
            assertEquals(listOf(false, false, true, false), notes.map { it.isNotEmpty() })
            assertTrue(notes[2], notes[2].contains("survived 3 different edits"))
        }

    /** An Android module with twelve test classes, one of which uses `Screen`. The layer sees jobs for [task]. */
    private fun androidSuiteLayer(task: String): SuiteLayer {
        repo.gradlew("exit 0")
        repo.write("app/build.gradle.kts", "plugins { id(\"com.android.application\") }\n")
        repo.write("app/src/main/kotlin/a/Screen.kt", "package a\n\nclass Screen\n")
        for (n in 1..12) repo.write("app/src/test/kotlin/a/Part${n}Test.kt", "package a\n\nclass Part${n}Test {\n    @Test\n    fun t() = ${if (n == 5) "Screen()" else "1"}\n}\n")
        repo.commit()
        return SuiteLayer(task, repo.toolbox, AffectedTests(repo.root) { repo.tools.runCommand(it).output }, ScriptedHost())
    }

    private fun changeScreen(session: CoreSession) =
        repo.call(session, "write_file", "path" to "app/src/main/kotlin/a/Screen.kt", "content" to "package a\n\nclass Screen(val x: Int = 1)\n")

    @Test
    fun aWholeAndroidSuiteRunsOnlyWhenTheModelInsists() =
        runBlocking {
            val layer = androidSuiteLayer("Change the screen.")
            val command = "./gradlew :app:testDebugUnitTest 2>&1 | tail -40"
            val session = repo.session()
            assertEquals("nothing is changed yet", null, layer.onCommand(command, session))
            changeScreen(session)
            val swap = layer.onCommand(command, session)!!
            assertEquals("./gradlew :app:testDebugUnitTest --tests '*.Part5Test' 2>&1 | tail -40", swap.command)
            assertTrue(swap.note, swap.note.startsWith("Of :app only the tests that mention what you changed ran: Part5Test."))
            assertEquals("it insists", null, layer.onCommand("./gradlew :app:testDebugUnitTest 2>&1 | tail -20", session))
        }

    @Test
    fun aSuiteTheTaskAsksForRunsWholeUntilItHasPassed() =
        runBlocking {
            val layer = androidSuiteLayer("Run ./gradlew :core:test :app:testDebugUnitTest at the end.")
            val command = "./gradlew :core:test :app:testDebugUnitTest"
            val session = repo.session()
            changeScreen(session)
            assertEquals(null, layer.onCommand(command, session))
            session.work.recordCheck(CheckRun(command, BuildCommands.Kind.TEST, false, session.work.editSeq, listOf("a.Part7Test.t: broken")))
            assertEquals("it failed, so it has to run again", null, layer.onCommand(command, session))
            session.work.recordCheck(CheckRun(command, BuildCommands.Kind.TEST, true, session.work.editSeq))
            val swap = layer.onCommand("./gradlew :app:testDebugUnitTest", session)!!
            assertEquals("./gradlew :app:testDebugUnitTest --tests '*.Part5Test'", swap.command)
            assertTrue(swap.note, swap.note.startsWith("The whole suite passed earlier in this job. Of :app only the tests"))
        }

    @Test
    fun startSpeaksWhenTheModelOnlyReads() =
        runBlocking {
            val layer = StartLayer(TaskContract.extract("Fix it."), repo.root)
            val session = repo.session()

            suspend fun read(turns: Int): List<Int> =
                (1..turns).mapNotNull {
                    session.turns++
                    session.turns.takeIf { layer.afterTurn(session).isNotEmpty() }
                }
            assertEquals(listOf(12, 20), read(25))
            edit(session, "good")
            assertEquals("the count starts again after an edit", listOf(26 + 12), read(14))
            session.work.recordCheck(CheckRun("./gradlew test", BuildCommands.Kind.TEST, true, session.work.editSeq, emptyList()))
            assertEquals("tested work is not a reason to start", emptyList<Int>(), read(20))
        }

    @Test
    fun oneWhoLooksAtSitesIsAskedToTellWhatTheyFound() =
        runBlocking {
            suspend fun note(
                talk: Boolean,
                looks: Int,
            ): String {
                val session = repo.session()
                session.turns = 12
                session.work.siteLooks = looks
                return StartLayer(TaskContract.extract("Nereden çekebiliriz?"), repo.root, talk).afterTurn(session)
            }
            assertTrue(note(talk = true, looks = 6).startsWith("You have looked at things outside the repository for 12 replies, and the user has seen none of it."))
            assertTrue("mostly the code was read", note(talk = true, looks = 5).startsWith("You have looked around for 12 replies"))
            assertTrue("nobody waits for an answer", note(talk = false, looks = 12).startsWith("You have looked around for 12 replies"))
        }

    @Test
    fun startNamesWhatTheTaskSpellsOut() =
        runBlocking {
            val task = "Do it.\n```kotlin\n// core/src/main/kotlin/a/Price.kt\nfun discounted(price: Int): Int\n// core/src/main/kotlin/a/Tax.kt\nclass Tax\n```"
            val layer = StartLayer(TaskContract.extract(task), repo.root)
            val session = repo.session()
            session.turns = 7
            assertEquals("", layer.afterTurn(session))
            session.turns = 8
            val note = layer.afterTurn(session)
            assertTrue(note, note.startsWith("You have looked around for 8 replies") && note.contains("The task spells out core/src/main/kotlin/a/Tax.kt, discounted in core/src/main/kotlin/a/Price.kt, and that is not in the code yet."))
        }

    @Test
    fun batchSpeaksAfterFourLookupsInARow() =
        runBlocking {
            val layer = BatchLayer()
            val session = repo.session()

            suspend fun turn(vararg tools: String): Boolean {
                session.turns++
                session.turnResults = tools.map { CoreToolResult(CoreToolCall("c", it, JSONObject()), "OK: done") }
                return layer.afterTurn(session).isNotEmpty()
            }
            assertEquals(listOf(false, false, false, true, false), (1..5).map { turn("read_file") })
            assertEquals("two calls in one reply are what it asks for", listOf(false, false, false, false), listOf(turn("rg_search"), turn("rg_search", "read_file"), turn("read_file"), turn("edit_file")))
            session.advisedAtTurn = session.turns + 4
            assertEquals("another layer spoke in that turn", listOf(false, false, false, false, true), (1..5).map { turn("rg_search") })
            assertEquals("it does not nag", 2, (1..20).count { turn("rg_search") })
        }

    @Test
    fun aLineInEnglishIsAnsweredWithTheUsersLanguage() =
        runBlocking {
            val session = repo.session()
            var words = ""

            suspend fun note(
                layer: LanguageLayer,
                said: String,
            ): Boolean {
                session.messages += JSONObject().put("role", "assistant").put("content", said)
                session.messages += JSONObject().put("role", "tool").put("content", "This is the output of a tool and it is in English.")
                words = layer.afterTurn(session)
                return words.isNotEmpty()
            }
            val turkish = LanguageLayer("Sepete indirim kuponu ekle, `the total of all` metni kalsın.")
            assertFalse(note(turkish, "Testleri çalıştırayım: `let me run all of the tests` için cargo test -q"))
            assertFalse("nothing said", note(turkish, ""))
            assertTrue(note(turkish, "I'll start by exploring the repository structure to understand the codebase."))
            assertTrue(note(turkish, "Let me verify the resulting file structure and update the other places that construct `Sepet`."))
            assertTrue("a Turkish user's note is Turkish: $words", "Türkçe yaz" in words)
            assertEquals("it does not nag", 4, (1..20).count { note(turkish, "Now let me run the full test suite.") })
            assertTrue(note(LanguageLayer("Agrega un cupón al carrito y escribe las pruebas."), "Let me look at the cart and the tests."))
            assertTrue(words, "the language of their message" in words)
            assertFalse(note(LanguageLayer("Add a coupon to the cart and write the tests for it."), "Let me look at the cart and the tests."))
        }

    @Test
    fun batchAsksForAllKnownEditsInOneReply() =
        runBlocking {
            val layer = BatchLayer()
            val session = repo.session()

            suspend fun turn(vararg results: String): String {
                session.turns++
                session.turnResults = results.map { CoreToolResult(CoreToolCall("c", "edit_file", JSONObject()), it) }
                return layer.afterTurn(session)
            }
            assertEquals("", turn("OK: edited A.kt"))
            assertEquals("", turn("OK: edited A.kt"))
            assertTrue(turn("OK: edited A.kt").contains("Your last 3 replies made one edit each"))
            assertEquals("a failed edit is alone for a reason", "", listOf("OK: edited", "OK: edited", "ERROR: not changed").map { turn(it) }.last())
            assertEquals("", listOf("OK: edited", "OK: edited").map { turn(it) }.last() + turn("OK: edited", "OK: edited"))
        }

    @Test
    fun contractRaisesEachGapOnce() =
        runBlocking {
            val contract = TaskContract.extract("Do it.\n```kotlin\n// core/src/main/kotlin/a/Price.kt\nfun total(): Int\n```")
            val layer = ContractLayer(contract, repo.root, repo.toolbox)
            val session = repo.session()
            edit(session, "good")
            assertTrue(layer.onFinish(session, "done").single().contains("total (core/src/main/kotlin/a/Price.kt)"))
            assertEquals(0, layer.onFinish(session, "done").size)
            assertTrue(layer.taskNote("").contains("A topic it only names"))
            assertEquals("a task in plain words may be read broadly", "", ContractLayer(TaskContract.extract("Make the start faster."), repo.root, repo.toolbox).taskNote(""))
        }

    @Test
    fun testsFirstAsksOnlyWhenTheTaskListsAssertions() =
        runBlocking {
            val none = TestsFirstLayer(TaskContract.extract("Fix the bug."), repo.root, repo.toolbox)
            assertEquals("", none.systemNote())

            val listed = TaskContract.extract("Must hold:\n```kotlin\nassertEquals(3, Price().sum(1, 2))\nassertTrue(Price().ok())\n```")
            val layer = TestsFirstLayer(listed, repo.root, repo.toolbox)
            assertTrue(layer.systemNote().contains("Before you change the code"))
            val session = repo.session()
            edit(session, "good")
            assertTrue(layer.onFinish(session, "done").single().contains("assertEquals(3, Price().sum(1, 2))"))

            repo.gradlew("exit 0")
            val early = TestsFirstLayer(listed, repo.root, repo.toolbox)
            assertEquals("no test ran yet", "", early.afterTurn(session))
            val note = turn(early, session, "./gradlew :core:test")
            assertTrue(note, note.startsWith("These assertions from the task are in no test yet.") && note.contains("\n  assertTrue(Price().ok())"))
            assertEquals("said once", "", turn(early, session, "./gradlew :core:test"))
            assertEquals("the finish still asks for them", 1, early.onFinish(session, "done").size)

            val second = TestsFirstLayer(listed, repo.root, repo.toolbox)
            repo.write("core/src/test/kotlin/a/SumTest.kt", "assertEquals(3,\n    Price().sum(1, 2))\nassertTrue(Price().ok())\n")
            assertEquals("", turn(second, session, "./gradlew :core:test"))
            assertEquals(0, second.onFinish(session, "done").size)
        }

    @Test
    fun reviewKeepsOnlyFindingsItCanQuote() =
        runBlocking {
            val host = ScriptedHost()
            host.answer =
                CoreReply(
                    """Here: [{"quote": "return the  total in cents", "problem": "sum() returns euros"}, {"quote": "invented rule", "problem": "x"}]""",
                    JSONObject(),
                    costUsd = 0.02,
                )
            val layer = ReviewLayer(repo.toolbox, host) { "diff text" }
            val session = CoreSession("s", "Add sum(). It must `return the total in cents`.")
            repo.toolbox.sync(session)
            edit(session, "good")
            val gap = layer.onFinish(session, "done").single()
            assertTrue(gap, gap.contains("sum() returns euros"))
            assertFalse(gap, gap.contains("invented rule"))
            assertEquals(0.02, session.costUsd, 1e-9)
            assertEquals("one review per job", 0, layer.onFinish(session, "done").size)
            assertEquals(1, host.questions.size)
        }

    @Test
    fun paidLayersAreForCheapWorkersUnlessSwitched() {
        val none = HarnessFlagOverrides(emptyMap())
        val strong = LayerSwitches(none, { null }, cheapWorker = false)
        val cheap = LayerSwitches(none, { null }, cheapWorker = true)
        assertTrue(strong.isOn("verify", LayerCost.FREE))
        assertFalse(strong.isOn("review", LayerCost.PAID))
        assertTrue(cheap.isOn("review", LayerCost.PAID))
        assertFalse(LayerSwitches(HarnessFlagOverrides(mapOf("TESSERA_CORE_VERIFY" to false)), { null }, true).isOn("verify", LayerCost.FREE))
        assertTrue(LayerSwitches(none, { if (it == "TESSERA_CORE_REVIEW") "on" else null }, false).isOn("review", LayerCost.PAID))
    }
}
