import json, glob, os, unittest

import _paths  # noqa: F401
import mine_tasks as m


class BuildPromptTest(unittest.TestCase):
    def test_full_message_kept_and_trailers_stripped(self):
        msg = ("feat(x): add the thing\n\nBody line one.\nBody line two.\n\n"
               "Co-Authored-By: Someone <a@b.c>\nClaude-Session: https://claude.ai/code/session_X\n"
               "Signed-off-by: Dev <d@e.f>\n")
        prompt, complete, source = m.build_prompt(msg)
        self.assertTrue(complete)
        self.assertEqual(source, 'commit_message')
        self.assertEqual(prompt, "feat(x): add the thing\n\nBody line one.\nBody line two.")
        for bad in ('Co-Authored-By', 'Someone', 'session_X', 'Signed-off-by'):
            self.assertNotIn(bad, prompt)

    def test_generated_footer_removed(self):
        prompt, _, _ = m.build_prompt("fix: y\n\nDetails here.\n\n🤖 Generated with [Claude Code](https://claude.com/claude-code)\n")
        self.assertEqual(prompt, "fix: y\n\nDetails here.")

    def test_long_message_cut_at_word_boundary_with_ellipsis(self):
        words = " ".join(f"word{i}" for i in range(3000))
        prompt, complete, _ = m.build_prompt("feat: big\n\n" + words, limit=6000)
        self.assertTrue(complete)
        self.assertLessEqual(len(prompt), 6000)
        self.assertTrue(prompt.endswith('…'))
        last = prompt[:-1].split()[-1]
        self.assertIn(last, words.split())  # a whole word, not a fragment

    def test_short_message_not_cut(self):
        self.assertEqual(m.clip("abc def", 6000), "abc def")

    def test_runner_cut_subject_detected_and_flagged(self):
        full = "You are working on `Org/Repo` (JVM `:core` and Kotlin server `:vps-runner`) on top of the latest main branch now"
        desc = full[:100]
        self.assertEqual(desc[-3:], 'mai')  # the runner cut lands inside "main"
        msg = "feat(vps): " + desc + "\n"
        self.assertTrue(m.is_cut_subject(msg))
        prompt, complete, source = m.build_prompt(msg)
        self.assertFalse(complete)
        self.assertEqual(source, 'cut_commit_subject')
        self.assertTrue(prompt.endswith('…'))
        self.assertTrue(prompt[:-1].endswith('the latest'))  # the fragment "mai" is dropped, not shown as a word
        self.assertIn(prompt[:-1].split()[-1], full.split())

    def test_complete_long_subject_is_not_a_cut(self):
        msg = "fix(pricing,vps,critic): dynamic OpenRouter pricing catalog, provider actualUsd, single-model VPS binding, and Critic 36-symbol cap"
        self.assertFalse(m.is_cut_subject(msg))
        self.assertTrue(m.build_prompt(msg)[1])

    def test_pr_description_used_when_subject_cut(self):
        msg = "feat(vps): " + "x" * 99 + "y"
        pr = {'title': 'Add retry policy', 'body': 'Retry failed jobs up to 3 times.\n\n## Test plan\n- run it\n\nCo-Authored-By: A <a@b>'}
        prompt, complete, source = m.build_prompt(msg, pr)
        self.assertTrue(complete)
        self.assertEqual(source, 'pull_request')
        self.assertEqual(prompt, 'Add retry policy\n\nRetry failed jobs up to 3 times.')

    def test_runner_report_pr_body_is_not_a_description(self):
        subject = "feat(vps): " + ("You are working on `Org/Repo` on top of the latest main branch and must add a detector " * 2)[:100]
        pr = {'title': subject, 'body': subject + "\n\nDeğişmez Kanıtı: 0/0 geçti\n\n## git diff --stat\n a.kt | 3 +++\n"}
        prompt, complete, _ = m.build_prompt(subject, pr)
        self.assertFalse(complete)
        self.assertNotIn('diff', prompt)


class TaskFilesTest(unittest.TestCase):
    """The committed task set: no prompt may be a runner-cut subject presented as complete, and none ends mid-word."""

    def test_no_truncated_prompt_presented_as_complete(self):
        files = sorted(glob.glob(os.path.join(_paths.BENCH, 'tasks', '*.json')))
        self.assertTrue(files)
        for f in files:
            with open(f) as fh:
                t = json.load(fh)
            self.assertFalse(m.is_cut_subject(t['prompt']), t['id'])
            self.assertIn('prompt_complete', t, t['id'])
            if t['prompt_complete'] is False:
                self.assertTrue(t['prompt'].endswith('…'), t['id'])
            self.assertNotRegex(t['prompt'], r'(?im)^(Co-Authored-By|Claude-Session|Signed-off-by):', t['id'])
            self.assertNotIn('noreply@anthropic.com', t['prompt'], t['id'])


if __name__ == '__main__':
    unittest.main()
