package com.suarez.coder.vps

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ShellWorktreeOperandGuardTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun check(command: String): String? =
        VpsLocalTools.shellWorktreeBlockReason(command, tmp.newFolder("wt-${command.hashCode()}"))

    // ---- Quoted patterns and heredoc bodies are data, not paths ----

    @Test
    fun rgPatternWithLeadingSlashIsAllowed() {
        assertNull(check("""rg "/v2/jobs" src"""))
        assertNull(check("""rg -n "/v2/jobs" src/main"""))
        assertNull(check("""rg -e "/tmp" -e "/api" src"""))
        assertNull(check("""rg --regexp="/x" src"""))
    }

    @Test
    fun grepPatternsAreAllowedButGrepOperandsStillChecked() {
        assertNull(check("""grep "/tmp" notes.txt"""))
        assertNull(check("""grep -r "/api" src"""))
        assertNotNull(check("""grep "/tmp" /etc/hosts"""))
        assertNotNull(check("""grep -r foo /etc"""))
    }

    @Test
    fun sedScriptAndEchoTextAreAllowed() {
        assertNull(check("""sed -n '/api/p' src/A.kt"""))
        assertNull(check("""echo "/tmp/x" """.trim()))
        assertNull(check("""printf '%s\n' "/v2/jobs""""))
    }

    @Test
    fun heredocBodyIsIgnoredForQuotedDelimiter() {
        assertNull(check("cat > notes.md <<'EOF'\n/api/v1\n/tmp/x\nEOF\n"))
    }

    @Test
    fun heredocBodyIsIgnoredForUnquotedDelimiterWhenNoExpansion() {
        assertNull(check("cat <<EOF > notes.md\n/api/v1\nEOF\n"))
    }

    // ---- Real path escapes stay blocked ----

    @Test
    fun bareAndQuotedAbsoluteOperandsStayBlocked() {
        assertNotNull(check("cat /etc/passwd"))
        assertNotNull(check("""cat "/etc/passwd" """.trim()))
        assertNotNull(check("""cat '/etc/passwd'"""))
        assertNotNull(check("ls /"))
    }

    @Test
    fun rgOperandAfterPatternIsStillChecked() {
        assertNotNull(check("""rg "x" /etc"""))
        assertNotNull(check("""rg -e "/v2/jobs" /etc"""))
    }

    @Test
    fun redirectionTargetsStayBlocked() {
        assertNotNull(check("echo hi > /tmp/x"))
        assertNotNull(check("echo hi >/etc/evil"))
        assertNotNull(check("cat > /etc/evil <<'EOF'\nx\nEOF\n"))
    }

    @Test
    fun heredocBodyFeedingAnInterpreterIsStillChecked() {
        assertNotNull(check("bash <<'EOF'\ncat /etc/passwd\nEOF\n"))
        assertNotNull(check("python3 - <<'EOF'\nopen('/etc/passwd').read()\nEOF\n"))
    }

    @Test
    fun unquotedHeredocWithCommandSubstitutionStillChecked() {
        assertNotNull(check("cat <<EOF\n\$(cat /etc/passwd)\nEOF\n"))
    }

    @Test
    fun interpreterInlineCodeStillChecked() {
        assertNotNull(check("""python3 -c "print(open('/etc/passwd').read())""""))
    }

    @Test
    fun regexCharacterClassWithSlashIsNotMistakenForAbsolutePath() {
        assertNull(check("""python3 -c 'import re; re.compile(r"[A-Za-z0-9+/=-]{4}")'"""))
    }
}
