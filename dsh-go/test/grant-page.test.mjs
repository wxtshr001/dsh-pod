import { test } from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { runInNewContext } from 'node:vm'
import { agent } from '../skills/phonehw-native/scripts/agent.mjs'

const skill = new URL('../skills/phonehw-native/', import.meta.url)
const script = fileURLToPath(new URL('scripts/grant-page.mjs', skill))
const actions = [
  { id: 'count', module: 'text', description: '计算 <script> & 字数' },
  { id: 'upper', module: 'text', description: '转为大写' },
]
const spec = {
  schema: 3, minRuntime: 5, dataVersion: 1, permissions: [], ui: { entry: 'index.html' },
  modules: [{ id: 'text', type: 'dex', mode: 'oneshot', entry: 'local.plugin.Main', abi: 1, actionProtocol: 'json-v1' }],
  actions, title: '文字</title>',
}

function project(t) {
  const cwd = mkdtempSync(join(tmpdir(), 'grant-page-'))
  t.after(() => rmSync(cwd, { recursive: true, force: true }))
  const write = (file, value) => writeFileSync(join(cwd, file), value)
  const manifest = phonehw => write('package.json', JSON.stringify({ name: 'text-app', phonehw }))
  manifest(spec)
  return { write, manifest, read: file => readFileSync(join(cwd, file), 'utf8'),
    generate: () => execFileSync(process.execPath, [script], { cwd, stdio: 'pipe' }) }
}

test('grant page replaces only unmodified starter or generated files and validates before writing', t => {
  const { read, write, generate, manifest } = project(t)
  for (const file of ['index.html', 'ui.js', 'style.css']) {
    const template = readFileSync(new URL('assets/' + file, skill), 'utf8')
    write(file, template.replace('BACKEND_TYPE', 'dex').replaceAll('PAGE_TITLE', '文本 &amp; 工具'))
  }
  generate()
  assert.match(read('index.html'), /文字&lt;\/title&gt;/)
  assert.match(read('index.html'), /计算 &lt;script&gt; &amp; 字数/)
  manifest({ ...spec, actions: actions.slice(1) })
  generate()
  const html = read('index.html')
  assert.doesNotMatch(html, /count/)
  manifest({ ...spec, actions: [actions[0], actions[0]] })
  assert.throws(generate)
  assert.equal(read('index.html'), html)
  manifest(spec)
  for (const file of ['index.html', 'ui.js', 'style.css']) {
    const original = read(file)
    write(file, original + 'custom')
    assert.throws(generate)
    assert.equal(read(file), original + 'custom')
    write(file, original)
    assert.equal(read('index.html'), html)
  }
})

test('grant page waits for real clicks and host confirmation, with independent off-page actions', async t => {
  const { generate, read } = project(t)
  generate()
  const buttons = [...read('index.html').matchAll(/<button data-action="([^"]+)"/g)]
    .map(([, action]) => ({ dataset: { action } }))
  assert.deepEqual(buttons.map(b => b.dataset.action), ['count', 'upper'])
  const status = {}, window = {}, requests = [], grants = new Set()
  const document = { querySelectorAll: () => buttons, getElementById: id => id === 'status' ? status : {} }
  const PhoneHW = {
    ready() {
      assert.equal(typeof window.onPhoneHWGrant, 'function')
      assert.ok(buttons.every(b => typeof b.onclick === 'function'))
      requests.push('ready')
    },
    grantAction(id) { requests.push(id); return '{"accepted":true}' },
  }
  runInNewContext(read('ui.js'), { document, window, PhoneHW })
  buttons[0].onclick({ isTrusted: false })
  assert.deepEqual(requests, ['ready'])
  const confirm = (button, allowed) => {
    const { action } = button.dataset
    button.onclick({ isTrusted: true })
    assert.equal(requests.at(-1), action)
    if (allowed) grants.add(action)
    else grants.delete(action)
    window.onPhoneHWGrant({ action, allowed })
    assert.ok(status.textContent.includes(action) && status.textContent.includes(allowed ? '已授权' : '已撤销'))
  }
  const dispatched = []
  const run = async action => (await agent(['run', 'text-app', action, 'abc'], raw => {
    const body = JSON.parse(raw)
    if (body.op === 'status') return JSON.stringify({ id: body.id, current: '1.0.0', runtime: 5, actions, grants: [...grants] })
    dispatched.push(body.op, body.action)
    return JSON.stringify({ version: '1.0.0', output: 'ok' })
  })).status
  confirm(buttons[0], true)
  assert.equal(await run('count'), 'completed')
  assert.equal(await run('upper'), 'needs_confirm')
  confirm(buttons[1], true)
  confirm(buttons[0], false)
  assert.equal(await run('upper'), 'completed')
  assert.equal(await run('count'), 'needs_confirm')
  assert.deepEqual(dispatched, ['action', 'count', 'action', 'upper'])
  PhoneHW.grantAction = () => '{"error":"tap_required"}'
  buttons[0].onclick({ isTrusted: true })
  assert.match(status.textContent, /tap_required/)
})
