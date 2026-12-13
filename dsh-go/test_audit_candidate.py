import unittest
from audit_candidate import check_names, check_manifest, check_public


class CandidateTests(unittest.TestCase):
    def test_missing_or_old_assets(self):
        with self.assertRaises(ValueError):
            check_names(set())
        for old in ('assets/flutter_assets/assets/pets/deepy-whale/pack.json',
                    'app/assets/companion/whale-girl.zip', 'app/tool/pet_src/old.png',
                    'app/assets/pets/pink-fish/foo', 'foo/whale-girl/pack.json'):
            with self.assertRaises(ValueError):
                check_names({'assets/pets/orca-pet/pack.json', old})

    def test_debug_identity_and_other_abis_rejected(self):
        good = "package: name='io.github.dshpod.app' versionCode='1' versionName='1.0.0'\napplication-label:'DSH Pod'\nnative-code: 'arm64-v8a'\n"
        check_manifest(good)
        for bad in (good + 'application-debuggable', good.replace('.app', '.app.debug'),
                    good.replace('DSH Pod', 'DSH Go'), good.replace('arm64-v8a', 'x86_64')):
            with self.assertRaises(ValueError):
                check_manifest(bad)

    def test_publication_is_blocked(self):
        with self.assertRaises(ValueError):
            check_public('DSH Run')


if __name__ == '__main__':
    unittest.main()
