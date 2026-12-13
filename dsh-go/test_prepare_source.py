import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZipFile

import prepare_source as src


class SourceTest(unittest.TestCase):
    def test_source_filter(self):
        for path in ('app/assets/pets/deepy-whale/pack.json', 'app/ios/icon.png',
                     'app/tool/whale_src/input.svg', 'app/test/foo/goldens/icon.png',
                     'docs/assets/demo.webp', 'app/tool/pet_src/pink-fish/1.png',
                     'app/assets/companion/whale-girl.zip', 'app/ohos/example.ets',
                     'site/home/index.html', 'app/lib/ui/shell/brand_glyph.g.dart'):
            self.assertFalse(src.include(path), path)
        for path in ('app/lib/main.dart', 'app/android/app/build.gradle.kts',
                     'runtime/build-runtime.sh', 'packages/dsh_client/pubspec.yaml',
                     'app/tool/make_brand_mark.py', 'app/assets/fonts/DshIcons.ttf'):
            self.assertTrue(src.include(path), path)

    def test_block_private_and_unsafe_paths(self):
        for p in ('../foo', '/absolute', 'x/../key', 'C:/private', 'secret.jks',
                  'x/.env.local', 'x/key.properties', 'x/old.apk', 'a\\..\\b', 'x/.git/HEAD'):
            with self.assertRaises(ValueError, msg=p):
                src.checked(p)

    def test_archive_does_not_pick_up_build_outputs(self):
        with TemporaryDirectory() as folder:
            root = Path(folder)
            file = root / 'run.sh'
            file.write_bytes(b'echo ok\n')
            archive = root / 'source.zip'
            src.write_archive(root, archive, {'run.sh'})
            with ZipFile(archive) as z:
                self.assertEqual(['run.sh'], z.namelist())
                self.assertEqual(z.read('run.sh'), b'echo ok\n')
                self.assertTrue((z.getinfo('run.sh').external_attr >> 16) & 0o111)


if __name__ == '__main__':
    unittest.main()
