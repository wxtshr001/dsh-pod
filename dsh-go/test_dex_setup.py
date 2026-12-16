import importlib.util
from io import BytesIO
from pathlib import Path
from tempfile import TemporaryDirectory
import tarfile
import unittest
from unittest.mock import Mock, patch
import zipfile


SCRIPT = Path(__file__).parent / 'skills/phonehw-native/scripts/setup-dex.py'
SPEC = importlib.util.spec_from_file_location('dexsetup', SCRIPT)
dex = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(dex)


class DexSetupTest(unittest.TestCase):
    def setUp(self):
        self.tmp = TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        helper = self.base / 'dex-sdk'
        helper.mkdir()
        for f in ('build-dex.sh', 'phonehw-api.jar'):
            (helper / f).write_bytes(b'pod-asset')
        self.bundled = self.base / 'bundled'
        mock = patch.object(dex.platform, 'machine', return_value='aarch64')
        mock.start()
        self.addCleanup(mock.stop)

    def write_fixture(self, pin, path):
        if pin == dex.JDK:
            with tarfile.open(path, 'w:gz') as archive:
                data = b'fixture'
                for f in ['java', 'javac', 'jar']:
                    m = tarfile.TarInfo('temurin/bin/' + f)
                    m.size, m.mode = len(data), 0o755
                    archive.addfile(m, BytesIO(data))
        else:
            with zipfile.ZipFile(path, 'w') as z:
                z.writestr('android-16/lib/d8.jar' if pin == dex.D8 else 'android-36/android.jar', b'fixture')

    def test_install_is_staged_and_reuse_is_offline(self):
        targets = []
        def verify_current(stage):
            targets.append(stage)
            self.assertTrue(all((stage / f).is_file() for f in dex.FILES))
        download = Mock(side_effect=self.write_fixture)
        dex.setup(self.base, download, verify_current, self.bundled)
        self.assertEqual(download.call_count, 3)
        self.assertNotEqual(targets[0], self.base / 'java')
        dex.setup(self.base, download, verify_current, self.bundled)
        self.assertEqual(download.call_count, 3)
        self.assertEqual(targets[1], self.base / 'java')

    def test_bad_compile_never_publishes_partial_tools(self):
        with self.assertRaisesRegex(ValueError, 'probe'):
            dex.setup(self.base, self.write_fixture, Mock(side_effect=ValueError('probe')), self.bundled)
        self.assertFalse((self.base / 'java').exists())
        self.assertEqual(list(self.base.glob('.dex-install-*')), [])

    def test_broken_existing_tools_are_not_replaced(self):
        target = self.base / 'java'
        target.mkdir()
        marker = target / 'user-file'
        marker.write_bytes(b'ours')
        dl = Mock()
        with self.assertRaises(ValueError):
            dex.setup(self.base, dl, Mock(side_effect=ValueError('broken')), self.bundled)
        self.assertEqual(marker.read_bytes(), b'ours')
        dl.assert_not_called()

    def test_bundled_tools_do_not_download(self):
        self.bundled.mkdir()
        checker, dl = Mock(), Mock()
        dex.setup(self.base, dl, checker, self.bundled)
        self.assertEqual((self.base / 'java').resolve(), self.bundled)
        checker.assert_called_once_with(self.bundled)
        dl.assert_not_called()

    def test_reject_wrong_digest_even_at_correct_size(self):
        path = self.base / 'artifact'
        path.write_bytes(b'hello')
        with self.assertRaisesRegex(ValueError, 'SHA-256'):
            dex.verify(path, ('https://example.invalid', 5, '0' * 64))


if __name__ == '__main__':
    unittest.main()
