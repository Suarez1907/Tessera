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


if __name__ == '__main__':
    unittest.main()
