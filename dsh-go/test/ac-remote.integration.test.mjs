import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { join } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { runInNewContext } from 'node:vm'
import { test } from 'node:test'

const PKG = 'dsh-go-ac-remote'
const TOOL_ID = 'remote'
const SUCCESS_TOAST = '已打开空调遥控器'
const root = fileURLToPath(new URL('..', import.meta.url))
const pluginEntry = join(root, 'ac-remote', 'index.mjs')

test('managed remote contribution opens the installed app without inline payloads', async () => {
  const packageJson = JSON.parse(await readFile(join(root, 'ac-remote', 'package.json'), 'utf8'))
  const [indexSource, htmlSource, adapterSource, uiSource] = await Promise.all([
    readFile(pluginEntry, 'utf8'),
    readFile(join(root, 'ac-remote', 'index.html'), 'utf8'),
    readFile(join(root, 'ac-remote', 'assets', 'adapter.js'), 'utf8'),
    readFile(join(root, 'ac-remote', 'ui.js'), 'utf8'),
  ])

  assert.equal(packageJson.name, PKG)
  assert.deepEqual(packageJson.phonehw, {
    schema: 3,
    minRuntime: 5,
    dataVersion: 1,
    ui: { entry: 'index.html' },
    permissions: ['ir.transmit'],
    title: '空调遥控器',
    actions: [{ id: 'set-temp', module: 'native', effect: 'native.ir', stateKey: 'remote',
      description: packageJson.phonehw.actions[0].description }],
    modules: [{ id: 'native', type: 'native', mode: 'oneshot', entry: 'phonehw_call', abi: 1 }],
  })
  assert.match(packageJson.phonehw.actions[0].description, /17.*30.*制冷.*风.*回读/)
  const info = JSON.parse(await readFile(join(root, 'ac-remote', 'assets', 'agent.json'), 'utf8'))
  assert.deepEqual(info.context, { key: 'remote', fields: ['power', 'temp', 'mode', 'fan'] })
  assert.deepEqual(packageJson.dshGo.contributes['composer.tools'].map(({ id }) => id), [TOOL_ID])
  assert.match(htmlSource, /src="assets\/adapter\.js"/)
  assert.match(adapterSource, /PhoneHW\.request\('native\.ir'/)
  assert.ok(uiSource.lastIndexOf('PhoneHW.ready()') > uiSource.lastIndexOf('render();'),
    'the page should report ready only after initialization')
  assert.doesNotMatch(indexSource, /native\.ir|native\.call|base64|capabilities|['"]files['"]/,
    'the launcher must not transfer local page or native files')

  const { apply, openPage, openRemote } = await import(`${pathToFileURL(pluginEntry).href}?test=${Date.now()}`)
  assert.equal(openPage, openRemote)
  const calls = []
  let registered
  const pluginContext = {
    dshGo: {
      on(id, callback) {
        registered = { id, callback }
      },
    },
  }
  const open = () => openRemote({
    cli: 'phonehw-test-cli',
    execute: async (file, args, options) => {
      calls.push({ file, args, options })
      return { stdout: JSON.stringify({ opened: true }) }
    },
  })

  apply({
    inject(services, callback) {
      assert.deepEqual(services, ['dshGo'])
      callback(pluginContext)
    },
  }, { open })

  assert.equal(registered?.id, TOOL_ID)
  assert.equal(typeof registered.callback, 'function')
  assert.deepEqual(await registered.callback(), { toast: SUCCESS_TOAST })
  assert.equal(calls.length, 1)
  assert.equal(calls[0].file, 'phonehw-test-cli')
  assert.deepEqual(calls[0].args.slice(0, 4), ['request', 'POST', '/v1/ui/open', '--input-json'])
  assert.deepEqual(JSON.parse(calls[0].args[4]), { op: 'open', id: PKG })
  assert.equal(calls[0].options.env.PHONEHW_TOKEN_FILE, '/.phonehw-page-token')
  assert.equal(calls[0].options.env.LD_LIBRARY_PATH, '/opt/phonehw')
  assert.equal('PHONEHW_TOKEN' in calls[0].options.env, false)
  assert.equal('PHONE_SENSOR_TOKEN' in calls[0].options.env, false)
})

test('UI becomes ready without transmitting until a control is tapped', async () => {
  const uiSource = await readFile(join(root, 'ac-remote', 'ui.js'), 'utf8')
  const elements = new Map()
  const listeners = new Map()
  const transmissions = []
  let readyCalls = 0
  let renderFinished = false
  const element = () => ({
    dataset: {},
    classList: { toggle() { renderFinished = true } },
    setAttribute() {},
    querySelectorAll() { return [] },
  })
  const getElementById = id => {
    if (!elements.has(id)) elements.set(id, element())
    return elements.get(id)
  }
  const remote = getElementById('remote')
  remote.addEventListener = (name, listener) => listeners.set(name, listener)
  remote.querySelectorAll = () => []
  const phonehw = {
    async call(method, state) {
      transmissions.push({ method, state })
      return { sent: true, detail: 'sent' }
    },
    async close() {},
  }

  const window = { phonehw }
  let saved = '{"power":false,"temp":23,"mode":"heat","fan":2}'
  let grants = 0
  runInNewContext(uiSource, {
    document: {
      getElementById,
      addEventListener: (name, cb) => listeners.set(name, cb),
      querySelector: () => element(),
    },
    window,
    PhoneHW: {
      readData(key) { assert.equal(key, 'remote'); return saved },
      grantAction(key) { assert.equal(key, 'set-temp'); grants++; return '{"accepted":true}' },
      ready() {
        assert.equal(renderFinished, true)
        readyCalls++
      },
    },
  })

  assert.equal(readyCalls, 1)
  assert.equal(transmissions.length, 0)
  assert.equal(getElementById('temperature-value').textContent, '23')
  const button = { disabled: false, dataset: { action: 'grant' } }
  await listeners.get('click')({ target: { closest: () => button } })
  assert.equal(grants, 1)
  assert.equal(transmissions.length, 0)
  window.onPhoneHWGrant({ action: 'set-temp', allowed: true })
  assert.match(getElementById('status-message').textContent, /已允许/)
  window.onPhoneHWGrant({ action: 'set-temp', allowed: false })
  assert.match(getElementById('status-message').textContent, /已撤销/)
  button.dataset.action = 'power'
  await listeners.get('click')({ target: { closest: () => button } })
  assert.equal(transmissions.length, 1)
  assert.equal(transmissions[0].method, 'ac.set')
  assert.equal(transmissions[0].state.power, true)
  assert.equal(transmissions[0].state.mode, 'heat')
  saved = '{"power":true,"temp":24,"mode":"cool","fan":0}'
  listeners.get('visibilitychange')()
  assert.equal(getElementById('temperature-value').textContent, '24')
  assert.match(getElementById('status-message').textContent, /未确认/)
  saved = '{"power":true,"temp":31,"mode":"cool","fan":0}'
  listeners.get('visibilitychange')()
  assert.equal(getElementById('temperature-value').textContent, '24')
  assert.equal(transmissions.length, 1)
})

test('stale remote controls refresh without resending and swing keeps the same revision', async () => {
  const elements = new Map()
  const listeners = new Map()
  const calls = []
  let revision = 0
  let saved = ''
  const element = () => ({
    dataset: {}, classList: { toggle() {} }, setAttribute() {}, querySelectorAll: () => [],
    addEventListener: (name, handler) => listeners.set(name, handler),
  })
  const getElementById = id => {
    if (!elements.has(id)) elements.set(id, element())
    return elements.get(id)
  }
  const context = {
    window: {},
    document: { getElementById, addEventListener() {}, querySelector: element },
    PhoneHW: {
      ready() {},
      readVersioned(key) {
        assert.equal(key, 'remote')
        return JSON.stringify({ stateVersion: revision, value: saved })
      },
      requestIfCurrent(method, input, version) {
        calls.push([method, input, version])
        if (version !== revision) return '{"error":"state_conflict"}'
        if (!input.endsWith(' 1')) revision++
        return JSON.stringify({ frequency_hz: 38000, version: 1, stateVersion: revision })
      },
    },
  }
  for (const file of ['assets/adapter.js', 'ui.js']) {
    runInNewContext(await readFile(join(root, 'ac-remote', file), 'utf8'), context)
  }
  const tap = action => listeners.get('click')({ target: { closest: () => ({ dataset: { action } }) } })
  await tap('power')
  await tap('swing')
  // An agent changed the setpoint while this page stayed visible.
  saved = '{"power":true,"temp":21,"mode":"cool","fan":0}'
  revision = 2
  await tap('temp-up')
  assert.equal(getElementById('temperature-value').textContent, '21')
  assert.match(getElementById('status-message').textContent, /未发射/)
  assert.deepEqual(calls, [
    ['native.ir', 'coolix 1 26 1 0 0', 0],
    ['native.ir', 'coolix 1 26 1 0 1', 1],
    ['native.ir', 'coolix 1 27 1 0 0', 1],
  ])
  await tap('temp-up')
  assert.deepEqual(calls[3], ['native.ir', 'coolix 1 22 1 0 0', 2])
})

test('a broken versioned read cannot downgrade to unchecked transmission', async () => {
  const window = {}
  let calls = 0
  const PhoneHW = {
    readVersioned() { return '' },
    request() { calls++ },
    requestIfCurrent() { calls++ },
  }
  runInNewContext(await readFile(join(root, 'ac-remote', 'assets', 'adapter.js'), 'utf8'), {window, PhoneHW})
  const result = await window.phonehw.call('ac.set', {power:true, temp:24, mode:'cool', fan:0, swing:false})
  assert.equal(result.sent, false)
  assert.equal(calls, 0)
})

test('failed persistence after emitting IR is not a reason to resend', async () => {
  const window = {}
  const calls = []
  const PhoneHW = {
    request(method, input) {
      calls.push({method, input})
      return JSON.stringify({frequency_hz: 38000, version: 1, stateSaved: false})
    },
  }
  runInNewContext(await readFile(join(root, 'ac-remote', 'assets', 'adapter.js'), 'utf8'), {window, PhoneHW})
  const result = await window.phonehw.call('ac.set', {power:true, temp:24, mode:'cool', fan:0, swing:false})
  assert.equal(result.sent, true)
  assert.equal(result.stateSaved, false)
  assert.match(result.detail, /已发射.*未确认.*保存失败.*勿重发/)
  assert.deepEqual(calls, [{method:'native.ir', input:'coolix 1 24 1 0 0'}])
})
