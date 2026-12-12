import os, shutil, subprocess, tempfile, unittest

import _paths  # noqa: F401
import run


def git(*args, cwd):
    env = dict(os.environ, GIT_AUTHOR_NAME='t', GIT_AUTHOR_EMAIL='t@t', GIT_COMMITTER_NAME='t',
               GIT_COMMITTER_EMAIL='t@t', GIT_CONFIG_NOSYSTEM='1')
    return subprocess.run(['git', *args], cwd=cwd, check=True, capture_output=True, text=True, env=env).stdout.strip()


class OneCommitWorkspaceTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix='bench-test-')
        self.repo = os.path.join(self.tmp, 'repo')
        os.makedirs(os.path.join(self.repo, 'core/src/test'))
        git('init', '-q', cwd=self.repo)
        with open(os.path.join(self.repo, 'a.txt'), 'w') as f:
            f.write('v1\n')
        git('add', '-A', cwd=self.repo)
        git('commit', '-qm', 'first', cwd=self.repo)
        with open(os.path.join(self.repo, 'a.txt'), 'w') as f:
            f.write('v2\n')
        git('commit', '-qam', 'second (base)', cwd=self.repo)
        self.base = git('rev-parse', 'HEAD', cwd=self.repo)
        with open(os.path.join(self.repo, 'a.txt'), 'w') as f:
            f.write('SECRET-SOLUTION\n')
        with open(os.path.join(self.repo, 'core/src/test/HiddenTest.kt'), 'w') as f:
            f.write('hidden\n')
        git('add', '-A', cwd=self.repo)
        git('commit', '-qm', 'third (fix)', cwd=self.repo)
        self.fix = git('rev-parse', 'HEAD', cwd=self.repo)
        self.fix_blob = git('rev-parse', f'{self.fix}:a.txt', cwd=self.repo)
        self.task = dict(id='t-1', base_sha=self.base, fix_sha=self.fix, repo='Org/Repo',
                         hidden_test_files=['core/src/test/HiddenTest.kt'], verify='true')

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def all_objects(self, d):
        out = git('cat-file', '--batch-all-objects', '--batch-check=%(objectname)', cwd=d)
        return set(out.split())

    def test_single_commit_and_no_later_objects(self):
        d = run.prepare_workspace(self.repo, self.task, self.tmp)
        self.assertEqual(git('rev-list', '--all', '--count', cwd=d), '1')
        self.assertEqual(open(os.path.join(d, 'a.txt')).read(), 'v2\n')
        objs = self.all_objects(d)
        self.assertNotIn(self.fix, objs)
        self.assertNotIn(self.base, objs)  # not even the real base commit: history is gone entirely
        self.assertNotIn(self.fix_blob, objs)
        self.assertFalse(os.path.exists(os.path.join(d, 'core/src/test/HiddenTest.kt')))
        self.assertEqual(git('status', '--porcelain', cwd=d), '')
        # the hidden tests arrive only afterwards
        run.apply_hidden_tests(self.repo, self.task, d)
        self.assertEqual(open(os.path.join(d, 'core/src/test/HiddenTest.kt')).read(), 'hidden\n')

    def test_publish_scratch_leaves_only_the_base(self):
        bare = os.path.join(self.tmp, 'scratch.git')
        git('init', '-q', '--bare', bare, cwd=self.tmp)
        # stale content from an earlier run: a later commit on another branch, and a tag
        git('push', '-q', bare, f'{self.fix}:refs/heads/old', cwd=self.repo)
        git('push', '-q', bare, f'{self.fix}:refs/tags/v9', cwd=self.repo)
        d = run.prepare_workspace(self.repo, self.task, self.tmp)
        sha = run.publish_scratch(d, bare, 'main')
        refs = git('for-each-ref', '--format=%(refname)', cwd=bare).split()
        self.assertEqual(refs, ['refs/heads/main'])
        self.assertEqual(git('rev-parse', 'refs/heads/main', cwd=bare), sha)
        clone = os.path.join(self.tmp, 'clone')
        # file:// = the transport a network clone uses (a plain path would hard-link every object, reachable or not)
        git('clone', '-q', '--mirror', 'file://' + bare, clone, cwd=self.tmp)
        self.assertEqual(git('rev-list', '--all', '--count', cwd=clone), '1')
        self.assertNotIn(self.fix, self.all_objects(clone))

    def test_remote_verify_fits_and_fetches_tests_after(self):
        cmd = run.remote_verify_command(dict(self.task, verify="./gradlew :core:test --tests 'a.b.HiddenTest' --no-daemon -q"))
        self.assertLessEqual(len(cmd), 400)
        self.assertIn(f'codeload.github.com/Org/Repo/tar.gz/{self.fix}', cmd)
        self.assertIn(f'Repo-{self.fix}/core/src/test/HiddenTest.kt', cmd)
        self.assertTrue(cmd.endswith("--tests 'a.b.HiddenTest' --no-daemon -q"))

    def test_remote_verify_shortens_when_too_long(self):
        many = ' '.join(f"--tests 'com.example.very.long.pkg.name.Class{i}Test'" for i in range(6))
        t = dict(self.task, hidden_test_files=[f'core/src/test/java/com/example/very/long/pkg/name/Class{i}Test.kt' for i in range(6)],
                 verify=f"./gradlew :core:test {many} --no-daemon -q")
        cmd = run.remote_verify_command(t)
        self.assertLessEqual(len(cmd), 400)
        self.assertIn("--wildcards '*/core/src/test'", cmd)
        self.assertIn("--tests '*.Class5Test'", cmd)


if __name__ == '__main__':
    unittest.main()
