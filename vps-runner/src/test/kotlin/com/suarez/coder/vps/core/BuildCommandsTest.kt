package com.suarez.coder.vps.core

import com.suarez.coder.vps.VpsLocalTools
import com.suarez.coder.vps.core.BuildCommands.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BuildCommandsTest {
    @Test
    fun recognizesBuildsAndTests() {
        assertEquals(Kind.TEST, BuildCommands.kindOfLine("./gradlew :core:test --tests '*.FooTest' 2>&1 | tail -40"))
        assertEquals(Kind.TEST, BuildCommands.kindOfLine("cd android && timeout 600 ./gradlew testDebugUnitTest"))
        assertEquals(Kind.BUILD, BuildCommands.kindOfLine("JAVA_OPTS=-Xmx1g ./gradlew :core:compileKotlin -q"))
        assertEquals(Kind.TEST, BuildCommands.kindOfLine("cargo test -p taktikx-core"))
        assertEquals(Kind.BUILD, BuildCommands.kindOfLine("cargo clippy --all-targets -- -D warnings"))
        assertEquals(Kind.TEST, BuildCommands.kindOfLine("python3 -m pytest -q tests"))
        assertEquals(Kind.TEST, BuildCommands.kindOfLine("npm test"))
        assertEquals(Kind.TEST, BuildCommands.kindOfLine("sed -i 's/a/b/' x.kt; if ./gradlew test | grep -q FAILED; then echo bad; fi"))
    }

    @Test
    fun leavesOtherCommandsAlone() {
        assertNull(BuildCommands.kindOfLine("git status"))
        assertNull(BuildCommands.kindOfLine("./gradlew tasks"))
        assertNull(BuildCommands.kindOfLine("./gradlew ktlintFormat"))
        assertNull(BuildCommands.kindOfLine("cat gradlew"))
        assertNull(BuildCommands.kindOfLine("grep -rn 'cargo test' README.md"))
        assertNull(BuildCommands.kindOfLine("grep -n \"a|./gradlew test\" notes.md"))
        assertNull(BuildCommands.kindOfLine("cat <<'EOF' > run.sh\n./gradlew test | tail\nEOF\n"))
    }

    @Test
    fun aTestFilterIsNoTask() {
        assertNull(BuildCommands.kindOfLine("./gradlew help --tests test"))
        assertEquals(Kind.BUILD, BuildCommands.kindOfLine("./gradlew assembleDebug -x test"))
    }

    @Test
    fun splitsAShellLineWithoutBreakingQuotes() {
        val parts = BuildCommands.parts("rg 'a|b' src | head -3 && echo \"x; y\" 2>&1 || true # done | here\nls")
        assertEquals(listOf("rg 'a|b' src", "head -3", "echo \"x; y\" 2>&1", "true", "ls"), parts.map { it.text })
        assertEquals(listOf(true, false, false, false, false), parts.map { it.piped })
    }

    @Test
    fun logsOnlyPipedBuilds() {
        assertEquals(
            "./gradlew test 2>&1 | tee -p -a '/w/l.log'  | tail -5",
            BuildCommands.withLog("./gradlew test 2>&1 | tail -5", "/w/l.log"),
        )
        assertEquals("./gradlew test && git diff | head", BuildCommands.withLog("./gradlew test && git diff | head", "/w/l.log"))
    }

    @Test
    fun removesNoDaemonFromGradleOnly() {
        assertEquals("./gradlew :core:test -q | tail", BuildCommands.withoutNoDaemon("./gradlew :core:test --no-daemon -q | tail"))
        assertEquals("echo --no-daemon", BuildCommands.withoutNoDaemon("echo --no-daemon"))
    }

    @Test
    fun dropsSudoOnlyWhereACommandStarts() {
        assertEquals("apt-get install -y jq; ls\nmake install", BuildCommands.withoutSudo("sudo apt-get install -y jq; sudo  ls\nsudo make install"))
        for (kept in listOf("echo \"a; sudo b\"", "rg sudo docs", "cat > i.sh <<'E'\nsudo make\nE", "sudo -u ada ls", "echo it\\'s && echo sudo x", "sudoku solve")) {
            assertEquals(kept, BuildCommands.withoutSudo(kept))
        }
    }

    /** Asks only for the verdict and starts nothing. */
    @Test
    fun whatIsRefusedStaysRefusedBehindSudo() {
        for (hidden in listOf("sudo systemctl stop x", "ls && sudo systemctl stop x", "sudo sudo systemctl stop x")) {
            assertNotNull(hidden, VpsLocalTools.shellBlockReason(BuildCommands.withoutSudo(hidden)))
        }
    }

    /** Asks only for the verdict and starts nothing. */
    @Test
    fun aJobLeavesThePackagesOfTheServerAlone() {
        for (change in listOf("apt-get update -qq && apt-get install -y -qq libreoffice-impress", "apt remove git", "DEBIAN_FRONTEND=noninteractive apt-get -y install jq", "bash -lc 'apt-get install jq'", "dpkg -i a.deb", "snap install go")) {
            assertNotNull(change, VpsLocalTools.shellBlockReason(change))
            assertNull(change, VpsLocalTools.shellBlockReason(change, mayChangePackages = true))
        }
        for (look in listOf("apt-get update", "apt list --installed", "apt-get install -s jq", "apt-get download jq && dpkg -x jq*.deb .tessera/tmp/pkg", "dpkg -l", "npm install", "pip install --user six", "echo apt-get install jq")) {
            assertNull(look, VpsLocalTools.shellBlockReason(look))
        }
        assertTrue(VpsLocalTools.speaksOfPackages("jq'yu apt ile kur"))
        assertFalse(VpsLocalTools.speaksOfPackages("6 slaytlık sunum hazırla, adapte et"))
    }

    @Test
    fun runsOnlyTheNamedTasksAgain() {
        for ((asked, better) in listOf(
            "./gradlew :core:test --rerun-tasks 2>&1 | tail -40" to "./gradlew :core:test --rerun 2>&1 | tail -40",
            "./gradlew --rerun-tasks :core:test :app:testDebugUnitTest --tests '*A' -x lint && ls" to "./gradlew :core:test --rerun :app:testDebugUnitTest --rerun --tests '*A' -x lint && ls",
            "cd app && ../gradlew \":core:compileKotlin\" --rerun-tasks > out.log" to "cd app && ../gradlew \":core:compileKotlin\" --rerun > out.log",
        )) assertEquals(better, BuildCommands.withNarrowRerun(asked))
        for (kept in listOf("./gradlew :core:check --rerun-tasks", "./gradlew --rerun-tasks", "./gradlew :core:test", "rg -- '--rerun-tasks' docs")) {
            assertEquals(kept, BuildCommands.withNarrowRerun(kept))
        }
    }

    @Test
    fun callsOfAMissingWrapperGoToGradle() {
        for ((asked, better) in listOf(
            "./gradlew :app:testDebugUnitTest 2>&1 | tail -5" to "gradle :app:testDebugUnitTest 2>&1 | tail -5",
            "cd /app && CI=1 timeout 300 ./gradlew test" to "cd /app && CI=1 timeout 300 gradle test",
            "chmod +x ./gradlew && ./gradlew test; /work/x/gradlew jar" to "gradle test; gradle jar",
            "bash gradlew test" to "gradle test",
        )) assertEquals(better, BuildCommands.withoutWrapper(asked))
        for (kept in listOf("ls gradlew", "find . -name 'gradlew*'", "cat gradle/wrapper/gradle-wrapper.properties", "gradle test")) {
            assertEquals(kept, BuildCommands.withoutWrapper(kept))
        }
    }

    @Test
    fun pipelineStatusReplacesTheStaleOne() {
        val statuses = BuildCommands.parseStatuses(listOf("S 0", "C cd x", "S 0", "C ./gradlew test 2>&1", "S 0", "C tail -1", "S 1 0"))
        assertEquals(listOf(0, 1, 0), statuses.map { it.code })
    }
}
