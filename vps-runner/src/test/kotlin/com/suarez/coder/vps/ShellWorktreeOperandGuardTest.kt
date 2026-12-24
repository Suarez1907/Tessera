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

    /** Two thirds of the blocks in the measured jobs were patterns like these. */
    @Test
    fun globsAreNoAbsolutePaths() {
        for (command in listOf(
            "find . -path '*/build/*' -prune -o -name '*.kt' -print",
            "find . -name '*.kt' -not -path '*/test/*' | head -100",
            "find . -ipath '/src/test/*' -type f",
            "rg -n foo . --glob '!**/build/**' | head -40",
            "rg -il mutation -g '!/docs/**' src",
            "ls */build/reports src/?/main src/[ab]/main",
        )) {
            assertNull(command, check(command))
        }
    }

    @Test
    fun globsDoNotHideAnEscape() {
        for (command in listOf("cat /*/passwd", "ls /*", "cat <</*/passwd", "cat /e*/passwd", "find /etc -name '*.conf'", "rg -g '*.conf' foo /etc", "cat */../../etc/passwd", "cat \${X}/etc/passwd", "find . -name '*.kt' -exec cp {} /tmp/x \\;")) {
            assertNotNull(command, check(command))
        }
    }

    /** All of these stopped a recorded job. */
    @Test
    fun codeForAnotherInterpreterIsNoListOfPaths() {
        for (code in listOf(
            "print(sum(p) / len(p), total /count)",
            "print('/'.join(parts), path.split(\"/\"))",
            "rows = re.findall('<tr>(.*?)</tr>', page); link = '</a>'",
            "url = 'https://example.org/home/x'; r = f\"{base}/etc\"",
            "open('veri/ozet.md', 'w').write('1/2')",
            "names = [n.replace('.', '/', 1) for n in names]; print('find it: ' + str(a / b))",
            "print('ls gives', total / count, 'rows')",
        )) {
            assertNull(code, check("python3 - <<'PY'\n$code\nPY\n"))
            assertNull(code, check("cd app && python3 - <<PY | tail -3\n$code\nPY\necho ok"))
        }
        assertNull(check("""python3 -c "import re; print(re.sub('</a>', '', 'x'), 6 / 3)""""))
        assertNull(check("""node -e 'console.log(6 / 3, "/".length)'"""))
        assertNotNull(check("curl -s -o /etc/x https://example.org; rm -f /dev/null"))
        assertNull(check("curl -s -o /dev/null -w '%{http_code}' https://example.org; python3 x.py > /dev/null 2>&1"))
    }

    @Test
    fun codeForAnotherInterpreterStillStaysInTheWorktree() {
        for (code in listOf(
            "open('/etc/passwd').read()",
            "os.listdir('/')",
            "for x in os.walk(\"/\"): pass",
            "glob.glob('/*/passwd')",
            "open('../other/a.txt')",
            "Path('src/../../b')",
            "os.path.expanduser('~/.ssh')",
            "subprocess.run('cat /etc/passwd', shell=True)",
            "os.makedirs('/no-such-folder/x')",
            "open('/no-such-folder.txt', 'w')",
            "Path('/tmp/x').write_text('a')",
            "os.system('rm -rf /')",
            "subprocess.run(['rm', '-rf', '/'])",
            "subprocess.run('ls / | head', shell=True)",
            "require('child_process').execSync('du -sh /*')",
            "shutil.copy('a.txt', '/etc/cron.d/a')",
            "os.chdir('..')",
        )) {
            assertNotNull(code, check("python3 - <<'PY'\n$code\nPY\n"))
        }
        assertNotNull(check("timeout 5 python3 -c \"print(open('/etc/passwd').read())\""))
        assertNotNull("the command after the code", check("python3 - <<'PY'\nprint(1 / 2)\nPY\ncat /etc/passwd"))
        assertNotNull("the shell fills this in", check("python3 - <<PY\nprint('$(cat /etc/passwd)')\nPY\n"))
        assertNotNull("this is code for the shell", check("bash -c \"python3 x.py; ls /etc\""))
        assertNull("inside is inside", check("python3 - <<'PY'\nPath('src/../b')\nPY\n"))
    }

    @Test
    fun aCdToAFolderThatDoesNotExistIsHarmless() {
        assertNull(check("cd /no-such-folder/repo 2>/dev/null || pwd; ls"))
        assertNotNull(check("cd /etc && ls"))
        assertNotNull(check("cd /no-such-folder; cat /etc/passwd"))
        assertNotNull(check("mkdir /no-such-folder"))
    }
}
