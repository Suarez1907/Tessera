"""Unit tests for bench/mine_tasks.py helpers: python3 -m unittest bench/test_mine_tasks.py"""
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(__file__))
import mine_tasks as mt  # noqa: E402

KOTLIN = '''
    @Test
    fun failureRootCause_redeclarationAddsExactFixHint() {
        val digest = FailureRootCauseExtractor.extractStructured(log)
        assertEquals("Redeclaration", digest.errorType)
        assertTrue(
            formatted.contains(
                "Aynı pakette zaten tanımlı sınıf/enum adını yeniden tanımlama; mevcut tipi kullan veya benzersiz ad ver.",
            ),
        )
        assertTrue(digest.summaryLines.size <= FailureRootCauseExtractor.MAX_LINES)
        val s = """raw ) string"""
        assertEquals("a)b", f(")"))
        Assert.assertFalse('(' == c)
    }
'''


class ExtractAssertStatementsTest(unittest.TestCase):
    def test_multiline_assert_keeps_the_exact_expected_string(self):
        stmts = mt.extract_assert_statements(KOTLIN)
        joined = [s for s in stmts if 'Aynı pakette' in s]
        self.assertEqual(len(joined), 1, stmts)
        self.assertIn('"Aynı pakette zaten tanımlı sınıf/enum adını yeniden tanımlama; mevcut tipi kullan veya benzersiz ad ver."',
                      joined[0])
        self.assertTrue(joined[0].startswith('assertTrue(formatted.contains('), joined[0])

    def test_single_line_and_parens_inside_strings(self):
        stmts = mt.extract_assert_statements(KOTLIN)
        self.assertIn('assertEquals("Redeclaration", digest.errorType)', stmts)
        self.assertIn('assertEquals("a)b", f(")"))', stmts)
        self.assertIn("Assert.assertFalse('(' == c)", stmts)
        self.assertEqual(len(stmts), 5, stmts)

    def test_keep_line_filters_by_added_lines(self):
        stmts = mt.extract_assert_statements(KOTLIN, lambda a, b: a <= 6 <= b)
        self.assertEqual(len(stmts), 1)
        self.assertIn('Aynı pakette', stmts[0])

    def test_added_lines_from_unified_diff(self):
        diff = '@@ -10,0 +11,2 @@\n+a\n+b\n@@ -20 +22 @@\n-x\n+y\n'
        self.assertEqual(mt._added_lines(diff), {11, 12, 22})


BASE_SRC = '''package demo

class GitHub(private val fetch: suspend (String) -> String) {
    fun old(): Int = 1
}
'''

FIX_SRC = '''package demo

class GitHub(private val fetch: suspend (String) -> String) {
    fun old(): Int = 1

    suspend fun listOpen(repo: String, limit: Int = 8): List<Row> {
        val local = 3
        return parseOpen(fetch(repo), emptyMap(), limit)
    }

    companion object {
        fun parseOpen(
            pullsJson: String,
            checksBySha: Map<String, String> = emptyMap(),
            limit: Int = 8,
        ): List<Row> {
            val inner = 1
            return emptyList()
        }

        private fun hidden(): Int = 2
    }
}

data class Row(val number: Int)
'''

TEST_SRC = '''package demo
class GitHubTest {
    fun t() {
        val rows = GitHub.parseOpen("[]", emptyMap())
        val r: Row = rows.first()
        GitHub { it }.listOpen("a/b")
    }
}
'''


class InterfaceForTest(unittest.TestCase):
    def test_companion_object_members_used_by_tests_are_in_the_interface(self):
        import subprocess
        import tempfile
        with tempfile.TemporaryDirectory() as d:
            def git(*a):
                subprocess.run(['git', *a], cwd=d, check=True, capture_output=True)
            git('init', '-q')
            git('config', 'user.email', 't@t')
            git('config', 'user.name', 't')
            src, test = 'core/src/main/java/demo/GitHub.kt', 'core/src/test/java/demo/GitHubTest.kt'
            os.makedirs(os.path.join(d, os.path.dirname(src)))
            os.makedirs(os.path.join(d, os.path.dirname(test)))
            open(os.path.join(d, src), 'w').write(BASE_SRC)
            git('add', '.')
            git('commit', '-qm', 'base')
            open(os.path.join(d, src), 'w').write(FIX_SRC)
            open(os.path.join(d, test), 'w').write(TEST_SRC)
            git('add', '.')
            git('commit', '-qm', 'fix')
            iface = mt.interface_for(d, 'HEAD~1', 'HEAD', [src], [test])
        self.assertIn('companion object', iface)
        self.assertIn('fun parseOpen(', iface)
        self.assertIn('checksBySha: Map<String, String> = emptyMap(),', iface)
        self.assertIn('suspend fun listOpen(repo: String, limit: Int = 8): List<Row>', iface)
        self.assertIn('data class Row(val number: Int)', iface)
        for leaked in ('hidden', 'val inner', 'val local', 'return emptyList'):
            self.assertNotIn(leaked, iface)


if __name__ == '__main__':
    unittest.main()


class BuildPromptTest(unittest.TestCase):
    def test_long_interface_is_kept_whole(self):
        iface = "\n".join(f"fun symbol{i}(a: Int): String" for i in range(1000))  # about 33 KB
        prompt = mt.build_prompt("Fix it.", iface)
        self.assertIn(iface, prompt)

    def test_over_the_limit_optional_sections_go_first_and_whole(self):
        iface = "fun f(): String"
        tests = ["T: " + "x" * 300 for _ in range(40)]  # about 12 KB of test names
        asserts = ['assertEquals("' + "y" * 280 + '", f())' for _ in range(30)]  # about 9 KB
        prompt = mt.build_prompt("Fix it.", iface, tests, asserts=asserts, max_chars=15000)
        self.assertIn(iface, prompt)
        self.assertNotIn('exact values matter', prompt)  # asserts dropped first
        self.assertIn('- T: ', prompt)  # test names still fit
        prompt2 = mt.build_prompt("Fix it.", iface, tests, asserts=asserts, max_chars=5000)
        self.assertIn(iface, prompt2)
        self.assertNotIn('- T: ', prompt2)  # then the test names
        self.assertIn('Fix it.', prompt2)

    def test_no_asserts_keeps_default_sections(self):
        prompt = mt.build_prompt("Fix it.", "fun f()", ["Cls: t"], asserts=())
        self.assertIn("- Cls: t", prompt)
        self.assertNotIn("exact values", prompt)


class DuplicateFixShaTest(unittest.TestCase):
    def test_reports_only_commits_named_by_several_tasks(self):
        tasks = [dict(id='a', fix_sha='1' * 40), dict(id='b', fix_sha='1' * 40), dict(id='c', fix_sha='2' * 40),
                 dict(id='d', fix_sha='')]
        self.assertEqual(mt.duplicate_fix_shas(tasks), {'1' * 40: ['a', 'b']})

    def test_no_duplicates(self):
        self.assertEqual(mt.duplicate_fix_shas([dict(id='a', fix_sha='1' * 40)]), {})
