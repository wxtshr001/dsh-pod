import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { validateSchema3 } from '../skills/phonehw-native/scripts/release.mjs'

const base = { schema: 3, minRuntime: 6, ui: { entry: 'index.html' },
  dataVersion: 1, permissions: [], modules: [] }
test('share declarations are optional, bounded and only valid on Runtime 6', () => {
  assert.equal(validateSchema3(base), true)
  assert.equal(validateSchema3({ ...base, shareMimeTypes: ['image/*', 'application/pdf'] }), true)
  assert.equal(validateSchema3({ ...base, shareMimeTypes: ['*/*'] }), true)
  for (const shareMimeTypes of [[], ['image/*', 'image/*'], ['*/png'], ['Image/png'],
      ['image/png\n'], ['/png'], 'image/*', [true], Array.from({ length: 17 }, (_, i) => 'image/x-' + i)])
    assert.equal(validateSchema3({ ...base, shareMimeTypes }), false)
  assert.equal(validateSchema3({ ...base, minRuntime: 5, shareMimeTypes: ['image/*'] }), false)
})
test('both build manifests route SEND and SEND_MULTIPLE only into the share chooser', () => {
  for (const manifest of ['bridge/AndroidManifest.xml', 'app/src/main/AndroidManifest.xml']) {
    const xml = readFileSync(new URL('../../' + manifest, import.meta.url), 'utf8')
    const activity = xml.match(/<activity[^>]*\.ShareInbox"[^>]*>[\s\S]*?<\/activity>/)?.[0]
    assert.ok(activity)
    assert.match(activity, /android:exported="true"/)
    assert.match(activity, /android.intent.action.SEND"/)
    assert.match(activity, /android.intent.action.SEND_MULTIPLE"/)
    assert.match(xml, /\.PluginPage" android:exported="false"/)
  }
})
