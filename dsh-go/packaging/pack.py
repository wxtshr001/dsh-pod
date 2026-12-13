from zipfile import ZipFile
from pathlib import Path
work = Path("build/dsh-side")
with ZipFile('build/dsh-original.apk') as src, ZipFile(work/'manifest.apk') as manifest, ZipFile(work/'dsh-unsigned.apk','w') as out:
    assert 'classes2.dex' not in src.namelist()
    for entry in src.infolist():
        name=entry.filename
        if name.startswith(('META-INF/','assets/dexopt/')) or name=='AndroidManifest.xml': continue
        out.writestr(name, src.read(entry), compress_type=entry.compress_type,compresslevel=1 if entry.compress_type else None)
    out.writestr('AndroidManifest.xml',manifest.read('AndroidManifest.xml'))
    out.write(work/'page-dex/classes.dex','classes2.dex')
    for lib in ['libphonehw_host.so','libphonehw_runner.so']:
        out.write(work/'jni/arm64-v8a'/lib,'lib/arm64-v8a/'+lib)
