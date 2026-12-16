import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
HISTORY = ROOT / 'scripts/release-history.py'
SCOPE = ROOT / 'scripts/ci-release-scope.py'


class ReleaseHistoryTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='myshop-history-test-')
        root = Path(self.temp.name)
        self.old, self.clean = root / 'old', root / 'clean'
        for repo in (self.old, self.clean):
            repo.mkdir()
            self.git(repo, 'init', '-q', '-b', 'main')
            self.git(repo, 'config', 'user.name', 'Fixture')
            self.git(repo, 'config', 'user.email', 'fixture@example.invalid')
            (repo / 'file').write_text(repo.name)
            self.git(repo, 'add', 'file')
            self.git(repo, 'commit', '-qm', 'accepted')
        self.accepted = self.git(self.old, 'rev-parse', 'HEAD')
        self.rewritten = self.git(self.clean, 'rev-parse', 'HEAD')
        self.tree = self.git(self.clean, 'rev-parse', f'{self.rewritten}^{{tree}}')
        (self.clean / 'file').write_text('candidate')
        self.git(self.clean, 'commit', '-qam', 'candidate')
        self.candidate = self.git(self.clean, 'rev-parse', 'HEAD')
        self.bridge = {'version': 1, 'accepted_sha': self.accepted,
                       'rewritten_sha': self.rewritten, 'rewritten_tree': self.tree}

    def tearDown(self):
        self.temp.cleanup()

    def git(self, repo, *args):
        return subprocess.check_output(['git', *args], cwd=repo, text=True).strip()

    def resolve(self, accepted=None, candidate=None, bridge=None, *extra):
        return subprocess.run([sys.executable, str(HISTORY), str(self.clean / '.git'),
                               accepted or self.accepted, candidate or self.candidate, *extra],
                              env={**os.environ, 'MYSHOP_HISTORY_BRIDGE': json.dumps(bridge or {})},
                              text=True, capture_output=True)

    def test_exact_bridge_and_normal_ancestry_fail_closed(self):
        normal = self.resolve(self.rewritten, bridge={})
        self.assertEqual(normal.returncode, 0, normal.stderr)
        self.assertEqual(normal.stdout.strip(), self.rewritten)
        self.assertNotEqual(self.resolve().returncode, 0)
        valid = self.resolve(bridge=self.bridge)
        self.assertEqual(valid.returncode, 0, valid.stderr)
        self.assertEqual(valid.stdout.strip(), self.rewritten)
        for field, value in (('accepted_sha', 'a' * 40), ('rewritten_sha', 'b' * 40),
                             ('rewritten_tree', 'c' * 40)):
            with self.subTest(field=field):
                self.assertNotEqual(self.resolve(bridge={**self.bridge, field: value}).returncode, 0)

    def test_transition_requires_both_new_images_and_private_file(self):
        manifest = Path(self.temp.name) / 'manifest.json'
        manifest.write_text(json.dumps({'source_sha': self.candidate, 'accepted_sha': self.accepted,
                                        'built_services': ['api', 'web'], 'images': {
                                            s: {'source_sha': self.candidate} for s in ('api', 'web')}}))
        bridge = Path(self.temp.name) / 'bridge.json'
        bridge.write_text(json.dumps(self.bridge))
        bridge.chmod(0o600)
        result = self.resolve(None, None, None, '--bridge-file', str(bridge), '--manifest', str(manifest))
        self.assertEqual(result.returncode, 0, result.stderr)
        data = json.loads(manifest.read_text())
        data['images']['web']['source_sha'] = self.rewritten
        manifest.write_text(json.dumps(data))
        self.assertNotEqual(self.resolve(None, None, None, '--bridge-file', str(bridge),
                                         '--manifest', str(manifest)).returncode, 0)
        bridge.chmod(0o644)
        self.assertNotEqual(self.resolve(None, None, None, '--bridge-file', str(bridge)).returncode, 0)

    def test_private_server_accepts_full_clean_bundle_across_histories(self):
        root = Path(self.temp.name)
        server = root / 'server.git'
        subprocess.run(['git', 'init', '--bare', '-q', str(server)], check=True)
        subprocess.run(['git', f'--git-dir={server}', 'fetch', '-q', str(self.old), 'main'], check=True)
        bundle = root / 'clean.bundle'
        self.git(self.clean, 'bundle', 'create', str(bundle), 'main')
        subprocess.run(['git', f'--git-dir={server}', 'fetch', '-q', str(bundle), self.candidate], check=True)
        bridge = root / 'bridge.json'
        bridge.write_text(json.dumps(self.bridge))
        bridge.chmod(0o600)
        manifest = root / 'manifest.json'
        manifest.write_text(json.dumps({'source_sha': self.candidate, 'accepted_sha': self.accepted,
                                        'built_services': ['api', 'web'], 'images': {
                                            s: {'source_sha': self.candidate} for s in ('api', 'web')}}))
        result = subprocess.run([sys.executable, str(HISTORY), str(server), self.accepted, self.candidate,
                                 '--bridge-file', str(bridge), '--manifest', str(manifest)],
                                text=True, capture_output=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), self.rewritten)

    def test_ci_transition_always_runs_full_checks_and_builds(self):
        wrapper = ("import importlib.util; "
                   f"s=importlib.util.spec_from_file_location('scope',{str(SCOPE)!r}); "
                   "m=importlib.util.module_from_spec(s); s.loader.exec_module(m); "
                   "m.validate_manual_release=lambda *a: None; m.main()")
        env = {**os.environ, 'GITHUB_SHA': self.candidate, 'GITHUB_REPOSITORY': 'fixture/repo',
               'GITHUB_RUN_ID': '1', 'GITHUB_REF': 'refs/heads/main',
               'MYSHOP_ACCEPTED_SHA': self.accepted, 'MYSHOP_HISTORY_BRIDGE': json.dumps(self.bridge)}
        result = subprocess.run([sys.executable, '-c', wrapper], cwd=self.clean, env=env,
                                text=True, capture_output=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        for key in ('api_test', 'web_test', 'compose_test', 'api_image', 'web_image',
                    'api_full_test', 'web_full_test', 'runtime'):
            self.assertIn(f'{key}=true\n', result.stdout)
        self.assertIn('migration=false\n', result.stdout)
        self.assertIn('baseline_manifest_b64=\n', result.stdout)
        migration = self.clean / 'apps/api/src/main/resources/db/migration/V1__fixture.sql'
        migration.parent.mkdir(parents=True)
        migration.write_text('select 1;\n')
        self.git(self.clean, 'add', 'apps')
        self.git(self.clean, 'commit', '-qm', 'migration')
        env['GITHUB_SHA'] = self.git(self.clean, 'rev-parse', 'HEAD')
        changed = subprocess.run([sys.executable, '-c', wrapper], cwd=self.clean, env=env,
                                 text=True, capture_output=True)
        self.assertEqual(changed.returncode, 0, changed.stderr)
        self.assertIn('migration=true\n', changed.stdout)
        env['MYSHOP_HISTORY_BRIDGE'] = json.dumps({**self.bridge, 'rewritten_tree': '0' * 40})
        invalid = subprocess.run([sys.executable, '-c', wrapper], cwd=self.clean, env=env,
                                 text=True, capture_output=True)
        self.assertNotEqual(invalid.returncode, 0)


if __name__ == '__main__':
    unittest.main()
