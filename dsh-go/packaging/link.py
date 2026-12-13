from pathlib import Path
import re,subprocess,os
sdk=Path(os.environ["ANDROID_HOME"])
bt=sdk/"build-tools/36.0.0"
out=Path("build/dsh-side")
s=(out/"stock.xml").read_text(encoding="utf8")
pkg="io.github.ccch1mneyyy.dsh_app"
s=s.replace('package="'+pkg+'"','package="'+pkg+'.test"').replace('android:label="DSH Go"','android:label="DSH Go · PhoneHW"')
s=s.replace('android:minSdkVersion="26"','android:minSdkVersion="31"').replace('android:allowBackup="false"', 'android:allowBackup="false" android:debuggable="true"')
s=s.replace('android:authorities="'+pkg+'.','android:authorities="'+pkg+'.test.').replace(pkg+'.DYNAMIC_RECEIVER',pkg+'.test.DYNAMIC_RECEIVER').replace('android:taskAffinity="'+pkg,'android:taskAffinity="'+pkg+'.test')
s=s.replace('@ref/0x','@0x').replace('android:launchMode="1"','android:launchMode="singleTop"').replace('android:launchMode="0"','android:launchMode="standard"')
# Keep upstream permissions. This side package targets 28 and also needs legacy Bluetooth.
permissions = ["TRANSMIT_IR", "BLUETOOTH", "BLUETOOTH_ADMIN", "BLUETOOTH_SCAN",
               "BLUETOOTH_CONNECT", "ACCESS_COARSE_LOCATION"]
extra = "".join(f'<uses-permission android:name="android.permission.{p}"/>\n    '
                for p in permissions if f'android:name="android.permission.{p}"' not in s)
s=s.replace('<application', extra+'<application', 1)
s=s.replace('</application>','''<provider android:name="io.github.localsensorbridge.PageHost" android:authorities="io.github.ccch1mneyyy.dsh_app.test.phonehw" android:exported="false"/>
        <receiver android:name="io.github.localsensorbridge.PhoneApps$PinResult" android:exported="false"/>
        <service android:name="io.github.localsensorbridge.DexService" android:exported="false" android:process=":phonehw_dex"/>
        <activity android:name="io.github.localsensorbridge.PluginPage" android:exported="false" android:theme="@android:style/Theme.Material.Light.NoActionBar" android:configChanges="orientation|screenSize|keyboardHidden|screenLayout|smallestScreenSize"/>
    </application>''')

bridge=Path('bridge/AndroidManifest.xml').read_text(encoding='utf8')
apps=re.search(r'<activity android:name="io.github.localsensorbridge.PhoneApps".*?</activity>',bridge,re.S)[0]
s=s.replace('</application>',apps.replace('${applicationId}',pkg+'.test')+'\n</application>')
refs={}
for source,ns in [('appres',pkg), ('sysres','android')]:
    for rid,name in re.findall(r"resource (0x[0-9a-f]+) (\S+)",(out/(source+'.txt')).read_text(encoding='utf8')):
        refs[int(rid,16)]='@*'+ns+':'+name
s=re.sub(r'@(0x[0-9a-f]+)',lambda m:refs[int(m[1],16)],s)
for k,v in {"0x2":"signature","0x10":"adjustResize","0x40000000":"specialUse","0x20":"mediaProjection","0x40000008":"specialUse|location","0x80":"microphone","0x40003fb4":"fontScale|layoutDirection|density|smallestScreenSize|screenSize|uiMode|screenLayout|orientation|keyboardHidden|keyboard|locale","0x1f80":"density|smallestScreenSize|screenSize|uiMode|screenLayout|orientation"}.items():
    s=s.replace('="'+k+'"','="'+v+'"')
(out/"AndroidManifest.xml").write_text(s,encoding="utf8")
subprocess.run([bt/"aapt2.exe","link","-I",sdk/"platforms/android-36/android.jar","-I","build/dsh-original.apk","--manifest",out/"AndroidManifest.xml","-o",out/"manifest.apk"],check=True)
