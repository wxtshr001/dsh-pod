"""Offline regression tests for phonehw dependency handling; no real installers or network."""
import contextlib
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock

SCRIPT = Path(__file__).parent / 'skills/phonehw-native/scripts/deps.py'
spec = importlib.util.spec_from_file_location('phonehw_deps', SCRIPT)
deps = importlib.util.module_from_spec(spec)
spec.loader.exec_module(deps)


class Response(io.BytesIO):
    def geturl(self):
        return 'https://example.org/model.bin'


class DepsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.project = self.root / 'project'
        self.project.mkdir()
        old = Path.cwd()
        os.chdir(self.project)
        self.addCleanup(os.chdir, old)
        home = mock.patch.object(deps.Path, 'home', return_value=self.root)
        home.start()
        self.addCleanup(home.stop)

    def fetch(self, content=b'model', name='demo', sha=None):
        sha = sha or hashlib.sha256(content).hexdigest()
        args = mock.Mock(url='https://example.org/model.bin', version='1.0',
                         sha256=sha, max_bytes=1024, project_name=name)
        args.name = 'demo'
        opener = mock.Mock()
        opener.open.return_value = Response(content)
        with mock.patch.object(deps.urllib.request, 'build_opener', return_value=opener), contextlib.redirect_stdout(io.StringIO()):
            deps.fetch(args)
        return sha, args

    def test_verified_model_copy_cache_reuse_and_preview_gc(self):
        sha, args = self.fetch()
        self.assertEqual((self.project / 'imports/demo/model.bin').read_bytes(), b'model')
        with mock.patch.object(deps.urllib.request, 'build_opener', side_effect=AssertionError('network')), contextlib.redirect_stdout(io.StringIO()):
            args.project_name = 'second'
            deps.fetch(args)
        self.assertEqual((self.project / 'imports/second/model.bin').read_bytes(), b'model')
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            deps.gc(mock.Mock(sha256=sha, apply=None))
        token = json.loads(out.getvalue())['preview']
        with self.assertRaises(ValueError):
            deps.gc(mock.Mock(sha256=sha, apply='wrong'))
        with contextlib.redirect_stdout(io.StringIO()):
            deps.gc(mock.Mock(sha256=sha, apply=token))
        self.assertFalse((deps.cache() / 'objects' / sha).exists())
        self.assertEqual((self.project / 'imports/demo/model.bin').read_bytes(), b'model')

    def test_bad_digest_and_existing_import_are_preserved(self):
        with self.assertRaises(ValueError):
            self.fetch(sha='0' * 64)
        self.assertFalse((self.project / 'imports/demo').exists())
        self.fetch()
        with self.assertRaises(ValueError):
            self.fetch(content=b'other')
        self.assertEqual((self.project / 'imports/demo/model.bin').read_bytes(), b'model')

    def test_insecure_redirect_and_unsafe_project_name_rejected(self):
        with self.assertRaises(ValueError):
            deps.check_url('http://example.org/file')
        with self.assertRaises(ValueError):
            self.fetch(name='../outside')
        handler = deps.HTTPSOnly()
        with self.assertRaises(ValueError):
            handler.redirect_request(None, None, 302, '', {}, 'http://example.org/')

    def test_unowned_cache_and_symlink_input_are_refused(self):
        (self.root / '.cache/phonehw/deps').mkdir(parents=True)
        with self.assertRaises(ValueError):
            deps.cache()
        outside = self.root / 'lock'
        outside.write_text('secret', encoding='utf8')
        try:
            (self.project / 'lock').symlink_to(outside)
        except OSError:
            self.skipTest('symlinks unavailable')
        with self.assertRaises(ValueError):
            deps.project_file('lock')

    def test_python_uses_pinned_wheels_and_new_venv(self):
        (self.project / 'requirements.lock').write_text('example==1.2.3 --hash=sha256:' + 'a' * 64 + '\n', encoding='utf8')
        with mock.patch.object(deps.subprocess, 'run') as run, contextlib.redirect_stdout(io.StringIO()):
            deps.install_python(mock.Mock(lock='requirements.lock'))
        args = run.call_args_list[-1].args[0]
        self.assertIn('--require-hashes', args)
        self.assertIn('--only-binary=:all:', args)
        self.assertIn('--no-deps', args)
        self.assertEqual(run.call_args_list[-1].kwargs['env']['PIP_CONFIG_FILE'], os.devnull)
        (self.project / 'requirements.lock').write_text('example>=1\n', encoding='utf8')
        with self.assertRaises(ValueError):
            deps.install_python(mock.Mock(lock='requirements.lock'))

    def test_npm_requires_registry_integrity_and_disables_scripts(self):
        manifest = {'name': 'test', 'version': '1.0.0', 'dependencies': {'demo': '1.0.0'}}
        lock = {'lockfileVersion': 3, 'packages': {'': manifest, 'node_modules/demo': {
            'resolved': 'https://registry.npmjs.org/demo/-/demo-1.0.0.tgz', 'integrity': 'sha512-YWJjZA=='}}}
        (self.project / 'package.json').write_text(json.dumps(manifest), encoding='utf8')
        lock_path = self.project / 'package-lock.json'
        lock_path.write_text(json.dumps(lock), encoding='utf8')
        args = mock.Mock(manifest='package.json', lock='package-lock.json')
        with mock.patch.object(deps.subprocess, 'run') as run, contextlib.redirect_stdout(io.StringIO()):
            deps.install_npm(args)
        self.assertIn('--ignore-scripts', run.call_args.args[0])
        self.assertNotEqual(Path(run.call_args.kwargs['cwd']), self.project)
        lock['packages']['node_modules/demo']['resolved'] = 'https://evil.example/demo.tgz'
        lock_path.write_text(json.dumps(lock), encoding='utf8')
        with self.assertRaises(ValueError):
            deps.install_npm(args)


if __name__ == '__main__':
    unittest.main()
