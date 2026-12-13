import subprocess,shlex,uuid,sys,tarfile
from pathlib import Path
pkg='io.github.ccch1mneyyy.dsh_app.test'
def adb(*args):
    return subprocess.check_output(['adb',*args],timeout=240).decode(errors='replace').strip()
def shell(cmd):
    return adb('shell','run-as '+pkg+' sh -c '+shlex.quote('cd files/runtime/rootfs && '+cmd))
def push(path,command):
    tmp='/data/local/tmp/'+uuid.uuid4().hex
    try:
        adb('push',str(path),tmp)
        print(adb('shell','cat '+tmp+' | run-as '+pkg+' sh -c '+shlex.quote('cd files/runtime/rootfs && '+command)))
    finally: adb('shell','rm','-f',tmp)
def guest(cmd):
    libs=adb('shell','pm','path',pkg).split(':',1)[1].rsplit('/',1)[0]+'/lib/arm64'
    print(shell(libs+'/libtawcroot.so -s -r "$PWD" -b "$PWD/../dev-view:/dev" -b /proc:/proc -b /sys:/sys -- /usr/bin/env -i HOME=/root PATH=/usr/local/bin:/usr/bin:/bin /bin/sh -c '+shlex.quote(cmd)))
if __name__=='__main__':
    if sys.argv[1]=='tools':
        push('build/arm.tar.gz','mkdir -p opt/phonehw/toolchain && tar xzf - -C opt/phonehw/toolchain')
        guest('sh /opt/phonehw/toolchain/cc --version')
    if sys.argv[1]=='guest': guest(sys.argv[2])
    if sys.argv[1]=='push':
        with tarfile.open('build/remote.tar','w') as t:
            t.add('dsh-go/ac-remote','ac-remote',filter=lambda e: None if e.name.endswith('.so') else e)
            for path in ['build/page','build/libphonehw.so.3','ubuntu/native/phonehw_plugin.h']:
                t.add(path,Path(path).name)
        push('build/remote.tar','mkdir -p opt/phonehw && tar xf - -C opt/phonehw && chmod 700 opt/phonehw/page')
