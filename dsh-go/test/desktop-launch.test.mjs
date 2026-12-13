import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'

// IrActionTest.ownership verifies the real store. Check the Android entry points that
// drive it too: a shortcut has no DSH launch worker to enforce the page deadline.
const source = await readFile(new URL('../../app/src/main/java/io/github/localsensorbridge/PluginPage.java', import.meta.url), 'utf8')
function method(signature) {
  const start = source.indexOf(signature)
  assert.notEqual(start, -1, signature)
  const indent = source.slice(source.lastIndexOf('\n', start) + 1, start).match(/^ */)[0]
  return source.slice(start, source.indexOf('\n' + indent + '}', start))
}

test('desktop loads a prepared but unprivileged page and only claims it after first visual readiness', () => {
  const load = method('private void loadInstalled(')
  assert.doesNotMatch(load, /\.activate\(/)
  assert.match(load, /preparePage\([\s\S]+display\(\)/)
  assert.match(method('public void ready()'), /postVisualStateCallback[\s\S]+onComplete[\s\S]+if \(standalone\)[\s\S]+activateDesktop\(/)
  assert.doesNotMatch(method('private void display()'), /attachMenu\(/)
  assert.match(method('private void activateDesktop('), /!active[\s\S]+isFinishing\([\s\S]+\.activate\(\)[\s\S]+attachMenu\(/)
})

test('DSH and desktop both wait for visual readiness before replacing the working page', () => {
  const ready = method('public void ready()')
  assert.ok(ready.indexOf('page.ready.countDown()') > ready.indexOf('onComplete('))
  assert.match(method('static JSONObject launch('), /page\.ready\.await[\s\S]+release\.activate\(/)
})

test('a timed out or paused desktop candidate cannot take ownership later', () => {
  assert.match(method('private void loadInstalled('), /postDelayed\([\s\S]+READY_TIMEOUT_MS/)
  assert.match(method('private void failDesktop('), /page\.expired = true[\s\S]+finish\(\)/)
  assert.match(method('private void activateDesktop('), /page\.expired[\s\S]+\.activate\(\)/)
  assert.match(method('protected void onPause()'), /desktopPending[\s\S]+failDesktop\(/)
  assert.match(method('protected void onResume()'), /!desktopPending[\s\S]+recreate\(/)
})

const launcher = await readFile(new URL('../../app/src/main/java/io/github/localsensorbridge/PhoneApps.java', import.meta.url), 'utf8')
const menu = await readFile(new URL('../../app/src/main/java/io/github/localsensorbridge/ToolMenu.java', import.meta.url), 'utf8')

test('the launcher follows system brightness and the DSH mist palette through its dialogs and bars', () => {
  assert.match(launcher, /Configuration\.UI_MODE_NIGHT_MASK/)
  assert.match(launcher, /Theme_Material_NoActionBar[\s\S]+Theme_Material_Light_NoActionBar/)
  for (const color of ['EBF1FE', 'F6F7FC', '1D222C', '1B1C23', '4B67B4', '97B1F0'])
    assert.ok(launcher.includes('0xFF' + color))
  assert.match(launcher, /APPEARANCE_LIGHT_STATUS_BARS/)
  assert.match(launcher, /APPEARANCE_LIGHT_NAVIGATION_BARS/)
  assert.match(launcher, /GradientDrawable\.Orientation\.TOP_BOTTOM/)
  assert.match(menu, /Context dialogContext = builder\.getContext\(\)/)
})

test('compact plugin navigation leaves management and removal visible without the repeated banner', () => {
  assert.doesNotMatch(launcher, /PHONEHW  \/  本机应用|管理 PhoneHW 本机应用|点可用应用的卡片/)
  assert.match(launcher, /tabs\.setBackground\(shape/)
  assert.match(launcher, /label\("我的应用", 17,/)
  assert.match(launcher, /label\(app\.title, 15,/)
  assert.match(launcher, /pillButton\("管理"/)
  assert.match(launcher, /pillButton\("卸载"/)
  assert.match(launcher, /button\.setMinimumHeight\(dp\(48\)\)/)
})

test('management and removal keep the selected revision, including the recovery menu', () => {
  for (const action of ['showManage', 'showUninstall']) {
    assert.ok(launcher.includes(`ToolMenu.${action}(this, app.id, app.title, app.revision,`))
  }
  assert.match(menu, /showUninstall\(host, id, [^,]+, revision, refresh\)/)
  assert.match(menu, /state\.getLong\("revision"\) != expectedRevision/)
  assert.match(menu, /put\("version", version\)\.put\("expectedRevision", revision\)/)
  assert.match(launcher, /damagedId[\s\S]+app\.optBoolean\("busy"\)/)
  assert.match(launcher, /uninstall\.setEnabled\(!app\.busy && app\.revision >= 0\)/)
})

test('leaving the launcher invalidates pending reads and dismisses destructive confirmations', () => {
  assert.match(launcher, /onPause\(\)[\s\S]+dialogRequest\+\+[\s\S]+managementDialog\.dismiss\(\)/)
  assert.match(menu, /isCurrentDialog\(request\)/)
  assert.match(menu, /同时永久清除[^"]*不可撤销/)
  assert.match(launcher, /putString\("section", section\.name\(\)\)/)
  assert.match(launcher, /getString\("section"/)
  assert.match(launcher, /if \(loading\)[\s\S]+refreshQueued = true/)
  assert.match(launcher, /if \(content == null\) finish\(\)/)
})

test('a late launcher acceptance reconciles the actual install state in every package', async () => {
  assert.match(launcher, /requestPinShortcut\(shortcut, [a-zA-Z]+\.getIntentSender\(\)\)/)
  assert.match(launcher, /class PinResult extends BroadcastReceiver[\s\S]+reconcileShortcut\(\)/)
  for (const file of ['app/src/main/AndroidManifest.xml', 'bridge/AndroidManifest.xml', 'dsh-go/packaging/link.py']) {
    const manifest = await readFile(new URL('../../' + file, import.meta.url), 'utf8')
    assert.match(manifest, /PhoneApps\$PinResult[^>]*android:exported="false"/)
  }
})
