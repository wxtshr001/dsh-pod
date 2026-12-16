"""Generate the debug-only, offline dual DEX acceptance launcher and assets."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
SOURCE = HERE / 'dex-witness'
JAVA = HERE.parent / 'app/src/main/java'


def run(*args):
    subprocess.run(args, check=True)


def replace(path, old, new):
    text = path.read_text(encoding='utf-8')
    if text.count(old) != 1:
        raise ValueError(f'unexpected {path.name}: {old}')
    path.write_text(text.replace(old, new), encoding='utf-8')


def stage(host, output):
    assets = output / 'assets/dex-witness'
    assets.mkdir(parents=True, exist_ok=True)
    sdk = Path(os.environ['ANDROID_HOME'])
    android = sdk / 'platforms/android-36/android.jar'
    d8 = sdk / 'build-tools/36.0.0/d8'
    for name in ('index.html', 'ui.js', 'style.css'):
        shutil.copyfile(SOURCE / name, assets / name)
    for module in ('observe', 'query'):
        destination = assets / 'modules' / module
        destination.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory() as tmp:
            classes = Path(tmp)
            run('javac', '--release', '8', '-cp', android, '-sourcepath', JAVA, '-d', classes,
                SOURCE / 'modules' / module / 'java/local/plugin/Main.java')
            run(d8, '--min-api', '31', '--lib', android, '--classpath', classes,
                '--output', destination, *sorted((classes / 'local/plugin').glob('*.class')))
        (destination / 'classes.dex').replace(destination / 'backend.dex')
    project = json.loads((SOURCE / 'package.json').read_text(encoding='utf-8'))
    files = []
    for path in sorted(assets.rglob('*')):
        if path.is_file() and path.name != 'manifest.json':
            raw = path.read_bytes()
            files.append(dict(path=path.relative_to(assets).as_posix(), size=len(raw),
                              sha256=hashlib.sha256(raw).hexdigest()))
    (assets / 'manifest.json').write_text(json.dumps(dict(id=project['name'], version=project['version'],
                                                        phonehw=project['phonehw'], files=files)),
                                           encoding='utf-8')
    gradle = host / 'app/android/app/build.gradle.kts'
    replace(gradle, 'applicationIdSuffix = ".debug"', 'applicationIdSuffix = ".dexwitness"')
    replace(gradle, ' = "DSH Pod Debug"', ' = "DSH Pod DEX Lab"')
    replace(output / 'AndroidManifest.xml', '    </application>', '''        <activity android:name="io.github.localsensorbridge.DexWitnessLauncher"
            android:exported="true" android:label="双 DEX 验收"
            android:taskAffinity="${applicationId}.dexwitness"
            android:theme="@android:style/Theme.Material.Light.NoActionBar">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>''')
