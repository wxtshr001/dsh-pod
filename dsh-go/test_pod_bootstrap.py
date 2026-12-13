"""Regression tests for the staged first-launch integration."""
import os
import json
import hashlib
import shutil
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile

from pod_bootstrap import stage_bootstrap, _REGISTER


def node_binary():
    return os.environ.get('NODE_BINARY') or shutil.which('node')


def make_register_fixture(home):
    script = home / 'register.mjs'
    hub = home / '.dsh/skills/phonehw-native/hub'
    hub.mkdir(parents=True)
    hashes = {}
    for name in ('package.json', 'cordis.patch.yml', 'index.mjs'):
        data = (Path(__file__).parent / 'skills/phonehw-native/hub' / name).read_bytes().replace(b'\r\n', b'\n')
        (hub / name).write_bytes(data)
        hashes[name] = hashlib.sha256(data).hexdigest()
    script.write_text(_REGISTER.replace('__HUB_HASHES__', json.dumps(hashes)), encoding='utf8')
    return script, hub


class BootstrapTest(unittest.TestCase):
    def test_refuses_live_checkout(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / '.git').touch()
            with self.assertRaisesRegex(ValueError, 'checkout'):
                stage_bootstrap(root)

    def test_registration_conflicts_never_change_profile(self):
        node = node_binary()
        if not node:
            self.skipTest('Node executable unavailable')
        with tempfile.TemporaryDirectory() as temp:
            home = Path(temp)
            script, hub = make_register_fixture(home)
            profile = home / '.dsh/profiles/web'
            profile.mkdir(parents=True)
            name = 'dsh-go-phonehw-hub'
            manifest = profile / 'package.json'
            for deps in ({name: 'file:someone-else'}, {}):
                original = json.dumps({'dependencies': deps})
                manifest.write_text(original, encoding='utf8')
                modules = profile / 'node_modules'
                modules.mkdir(exist_ok=True)
                conflict = modules / name
                if not deps:
                    conflict.mkdir()
                result = subprocess.run([str(node), str(script)], env={**os.environ, 'HOME': str(home)},
                                        capture_output=True, text=True)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn('conflict', result.stderr)
                self.assertEqual(manifest.read_text(encoding='utf8'), original)
                if conflict.exists():
                    conflict.rmdir()

            (hub / 'index.mjs').write_text('tampered', encoding='utf8')
            result = subprocess.run([str(node), str(script)], env={**os.environ, 'HOME': str(home)},
                                    capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('validation failed', result.stderr)
            self.assertEqual(manifest.read_text(encoding='utf8'), original)

    @unittest.skipIf(os.name == 'nt', 'mock executable exercises the Linux guest command')
    def test_first_registration_and_repeat_are_idempotent(self):
        node = node_binary()
        if not node:
            self.skipTest('Node executable unavailable')
        with tempfile.TemporaryDirectory() as temp:
            home = Path(temp)
            script, hub = make_register_fixture(home)
            bin_dir = home / 'bin'
            bin_dir.mkdir()
            dsh = bin_dir / 'dsh'
            dsh.write_text("""#!/usr/bin/env node
const fs = require('node:fs')
const path = require('node:path')
const args = process.argv.slice(2)
if (args.length !== 5 || args.slice(0, 4).join(' ') !== 'plugin --profile web add') process.exit(2)
const profile = path.join(process.env.HOME, '.dsh/profiles/web')
fs.mkdirSync(path.join(profile, 'node_modules'), {recursive: true})
fs.writeFileSync(path.join(profile, 'package.json'), JSON.stringify({dependencies:{'dsh-go-phonehw-hub':'file:' + args[4]}}))
fs.symlinkSync(args[4], path.join(profile, 'node_modules/dsh-go-phonehw-hub'), 'dir')
fs.appendFileSync(path.join(process.env.HOME, 'dsh-calls'), 'add\\n')
""", encoding='utf8')
            dsh.chmod(0o755)
            env = {**os.environ, 'HOME': str(home),
                   'PATH': os.pathsep.join((str(bin_dir), str(Path(node).resolve().parent), os.environ.get('PATH', '')))}
            for _ in range(2):
                result = subprocess.run([node, str(script)], env=env, capture_output=True, text=True)
                self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual((home / 'dsh-calls').read_text(encoding='utf8'), 'add\n')
            profile = home / '.dsh/profiles/web'
            self.assertIn('dsh-go-phonehw-hub', json.loads((profile / 'package.json').read_text())['dependencies'])
            self.assertEqual((profile / 'node_modules/dsh-go-phonehw-hub').resolve(), hub.resolve())

    @unittest.skipUnless(os.getenv('DSH_POD_UPSTREAM'), 'requires pinned upstream')
    def test_stages_safe_bounded_launch_and_assets(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            bundle = root / 'source.zip'
            path = 'app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/DshProcess.kt'
            subprocess.run(['git', '-C', os.environ['DSH_POD_UPSTREAM'], 'archive', '--format=zip', '-o', str(bundle),
                            'c38c48e12ca8f44ff39259394892c1704d144048', path], check=True)
            with zipfile.ZipFile(bundle) as source:
                source.extractall(root)
            stage_bootstrap(root)
            process = (root / path).read_text('utf8')
            self.assertIn('if (!safe', process)
            self.assertIn('PodBootstrap.prepare', process)
            self.assertIn('PodBootstrap.command', process)
            self.assertIn('if (direct)', process)
            helper = (root / path).with_name('PodBootstrap.kt').read_text('utf8')
            self.assertIn('timeout 12s', helper)
            self.assertIn('phonehw-bootstrap.tgz', helper)
            self.assertIn('phonehw-install.sh', helper)
            runner = (root / 'app/android/app/src/main/assets/phonehw-run.sh').read_text('utf8')
            self.assertIn('sh /phonehw-install.sh /phonehw-bootstrap.tgz', runner)
            self.assertIn('node /phonehw-register.mjs', runner)
            self.assertIn('set -e', runner)
            with self.assertRaises(ValueError):
                stage_bootstrap(root)


if __name__ == '__main__':
    unittest.main()
