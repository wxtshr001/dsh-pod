import assert from 'node:assert/strict'
import { execFile as execFileCallback } from 'node:child_process'
import { createHash } from 'node:crypto'
import { lstat, mkdtemp, mkdir, readFile, readdir, rm, symlink, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { test } from 'node:test'
import { promisify } from 'node:util'
import { runCli } from '../skills/phonehw-native/scripts/release.mjs'

const execFile = promisify(execFileCallback)

const manifestFor = (backend = 'web') => ({
  schema: 2,
  minRuntime: 2,
  ui: { entry: 'index.html' },
  mode: 'oneshot',
  dataVersion: 1,
  permissions: [],
  backend: {
    type: backend,
    entry: backend === 'web' ? 'index.html' : backend === 'native' ? 'phonehw_call' : 'local.plugin.Main',
    abi: 1,
  },
})

const schema3Module = (type, mode = 'oneshot', id = type) => ({
  id,
  type,
  mode,
  entry: type === 'native' ? (mode === 'session' ? 'phonehw_session' : 'phonehw_call') : 'local.plugin.Main',
  abi: 1,
})

const manifest3 = (modules = [], permissions = []) => ({
  schema: 3,
  minRuntime: 4,
  ui: { entry: 'index.html' },
  dataVersion: 1,
  permissions,
  modules,
})

const so = Buffer.alloc(64)
so.set([127, 69, 76, 70, 2, 1])
so.set([3, 0, 183, 0], 16)
const dex = Buffer.alloc(112)
dex.write('dex\n035\0')
dex.writeUInt32LE(dex.length, 32)

async function makeProject({ backend = 'web', version = '1.2.3', packageChanges = {} } = {}) {
  const dir = await mkdtemp(join(tmpdir(), 'phonehw-release-'))
  await writeFile(join(dir, 'package.json'), JSON.stringify({
    name: 'phonehw-release-test', version, phonehw: manifestFor(backend), ...packageChanges,
  }))
  await writeFile(join(dir, 'index.html'), '<main>release test</main>')
  await writeFile(join(dir, 'style.css'), 'body { color: teal }')
  await writeFile(join(dir, 'ui.js'), 'const marker = "private-resource-content"')
  await writeFile(join(dir, 'README.md'), 'project-only file')
  await mkdir(join(dir, 'assets', 'icons'), { recursive: true })
  await writeFile(join(dir, 'assets', 'icons', 'mark.txt'), 'asset')
  if (backend === 'native') await writeFile(join(dir, 'backend.so'), so)
  if (backend === 'dex') await writeFile(join(dir, 'backend.dex'), dex)
  return dir
}

async function defaultHostResponse(raw) {
  const req = JSON.parse(raw)
  switch (req.op) {
    case 'list': return '{"apps":[]}'
    case 'open':
    case 'rollback': return JSON.stringify({ opened: true, ...(req.version ? { version: req.version } : {}) })
    case 'publish': return '{"published":true}'
    case 'import': return JSON.stringify({ imported: true, sha256: req.sha256 })
    case 'gc': return JSON.stringify({ apply: req.apply, versions: [], imports: [], revision: 7 })
    case 'action': return '{"output":"ok"}'
    case 'screenshot': return '{"exported":true}'
    default: return JSON.stringify({ id: req.id, runtime: 5 })
  }
}

async function invoke(dir, args, { requestHost = defaultHostResponse, inboxRoot } = {}) {
  let stdout = ''
  let stderr = ''
  const code = await runCli(args, {
    cwd: dir,
    inboxRoot: inboxRoot ?? join(dir, '.inbox-test'),
    requestHost,
    stdout: { write(value) { stdout += value; return true } },
    stderr: { write(value) { stderr += value; return true } },
  })
  return { code, stdout, stderr }
}

const digest = value => createHash('sha256').update(value).digest('hex')

test('check and publish reject truncated or wrong backend formats before contacting the host', async t => {
  for (const [backend, file, valid, other] of [['native','backend.so',so,dex], ['dex','backend.dex',dex,so]]) {
    const dir = await makeProject({backend})
    t.after(() => rm(dir, {recursive:true, force:true}))
    const damaged = Buffer.from(valid)
    damaged[backend === 'native' ? 18 : 32] ^= 1
    let calls = 0
    for (const bytes of [Buffer.alloc(0), valid.subarray(0, 50), other, damaged]) {
      await writeFile(join(dir,file), bytes)
      for (const cmd of ['check','publish']) {
        const result = await invoke(dir,[cmd],{requestHost: async () => { calls++; return '{}' }})
        assert.equal(result.code, 1, cmd + ' ' + file)
      }
    }
    assert.equal(calls,0)
    await writeFile(join(dir,file), valid)
    assert.equal((await invoke(dir,['publish'])).code, 0)
  }
})

test('mutating CLI sends only a valid explicitly requested revision', async () => {
  const dir = await makeProject()
  const previous = process.env.PHONEHW_EXPECTED_REVISION
  try {
    process.env.PHONEHW_EXPECTED_REVISION = '12'
    const calls = []
    const options = {requestHost: async input => { const req = JSON.parse(input); calls.push(req); return JSON.stringify({ opened: true, version: req.version }) }}
    assert.equal((await invoke(dir, ['rollback','1.2.3'], options)).code, 0)
    assert.equal(calls[0].expectedRevision, 12)
    process.env.PHONEHW_EXPECTED_REVISION = '-1'
    assert.notEqual((await invoke(dir, ['publish'], options)).code, 0)
    assert.equal(calls.length, 1)
  } finally {
    if (previous === undefined) delete process.env.PHONEHW_EXPECTED_REVISION
    else process.env.PHONEHW_EXPECTED_REVISION = previous
    await rm(dir, {recursive:true,force:true})
  }
})

test('only the native session entry on runtime 3 can request microphone access', async () => {
  const dir = await makeProject({ backend: 'native' })
  const spec = { ...manifestFor('native'), mode: 'session', minRuntime: 3,
    permissions: ['microphone'], backend: { type: 'native', entry: 'phonehw_session', abi: 1 } }
  const check = async overrides => {
    await writeFile(join(dir, 'package.json'), JSON.stringify({
      name: 'session-test', version: '0.1.0', phonehw: { ...spec, ...overrides },
    }))
    return (await invoke(dir, ['check'])).code
  }
  try {
    assert.equal(await check({}), 0)
    assert.equal(await check({ permissions: [] }), 0)
    assert.equal(await check({ minRuntime: 5 }), 0)
    for (const invalid of [
      { minRuntime: 2 }, { minRuntime: 4.5 }, { minRuntime: 6 }, { mode: 'background' }, { permissions: ['camera'] },
      { permissions: ['microphone', 'microphone'] }, { backend: manifestFor('native').backend },
      { backend: manifestFor('web').backend }, { backend: manifestFor('dex').backend },
      { ...manifestFor('native'), permissions: ['microphone'] },
    ]) assert.notEqual(await check(invalid), 0)
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('schema 2 accepts integer runtimes from 2 through 5 and preserves its exact shape', async () => {
  const dir = await makeProject()
  try {
    for (const minRuntime of [2, 3, 4, 5]) {
      await writeFile(join(dir, 'package.json'), JSON.stringify({
        name: 'schema-two-test', version: '1.0.0', phonehw: { ...manifestFor(), minRuntime },
      }))
      assert.equal((await invoke(dir, ['check'])).code, 0)
    }
    for (const minRuntime of [1, 6, 2.5, '3']) {
      await writeFile(join(dir, 'package.json'), JSON.stringify({
        name: 'schema-two-test', version: '1.0.0', phonehw: { ...manifestFor(), minRuntime },
      }))
      assert.equal((await invoke(dir, ['check'])).code, 1)
    }
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('WebView capture requires explicit runtime 5 permissions without a native module or shader', async () => {
  const dir = await makeProject()
  try {
    for (const [minRuntime, permissions, valid] of [
      [5, ['camera.web'], true], [5, ['microphone.web'], true],
      [5, ['camera.web', 'microphone.web'], true], [4, ['camera.web'], false],
      [4, ['microphone.web'], false], [5, ['camera.web', 'camera.web'], false],
      [5, ['camera.web', 'camera'], false], [5, ['microphone'], false], [5, ['capture.web'], false],
    ]) {
      const phonehw = { ...manifest3([], permissions), minRuntime }
      await writeFile(join(dir, 'package.json'), JSON.stringify({ name: 'web-capture', version: '1.0.0', phonehw }))
      const result = await invoke(dir, ['check'])
      assert.equal(result.code === 0, valid, JSON.stringify(phonehw))
    }
  } finally { await rm(dir, { recursive: true, force: true }) }
})

test('schema 3 validates modules and permissions and collects one artifact per module type', async () => {
  const dir = await makeProject()
  const modules = [schema3Module('native', 'session', 'audio'), schema3Module('dex', 'oneshot', 'display')]
  const phonehw = { ...manifest3(modules, ['microphone', 'ir.transmit']), minRuntime: 5,
    title: 'Sensor suite', description: 'A paired module app', runtime: 'phonehw',
    actions: [{ id: 'read-display', module: 'display', description: 'Read the display module' }] }
  await writeFile(join(dir, 'package.json'), JSON.stringify({ name: 'schema-three-test', version: '1.0.0', phonehw }))
  await writeFile(join(dir, 'backend.so'), so)
  await writeFile(join(dir, 'backend.dex'), dex)
  try {
    const result = await invoke(dir, ['check'])
    assert.equal(result.code, 0, result.stderr)
    const output = JSON.parse(result.stdout)
    assert.deepEqual(output.phonehw, phonehw)
    assert.deepEqual(output.files.map(file => file.path), [
      'assets/icons/mark.txt', 'backend.dex', 'backend.so', 'index.html', 'style.css', 'ui.js',
    ])
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('only explicit json-v1 one-shot modules can serve multiple independent actions', async () => {
  for (const type of ['native', 'dex']) {
    const dir = await makeProject({ backend: type })
    const module = { ...schema3Module(type), actionProtocol: 'json-v1' }
    const actions = ['count', 'upper'].map(id => ({ id, module: type, description: id }))
    const base = { ...manifest3([module]), minRuntime: 5, actions }
    async function check(change) {
      await writeFile(join(dir, 'package.json'), JSON.stringify({
        name: 'shared-test', version: '1.0.0', phonehw: { ...base, ...change },
      }))
      return (await invoke(dir, ['check'])).code
    }
    try {
      assert.equal(await check({}), 0)
      assert.equal(await check({ actions: actions.slice(0, 1) }), 0)
      assert.notEqual(await check({ modules: [schema3Module(type)] }), 0)
      assert.notEqual(await check({ modules: [{ ...module, actionProtocol: 'unknown' }] }), 0)
      assert.notEqual(await check({ actions: [actions[0], actions[0]] }), 0)
      assert.notEqual(await check({ actions: [], minRuntime: 4 }), 0)
      if (type === 'native') {
        assert.notEqual(await check({ permissions: ['ir.transmit'],
          actions: [{ ...actions[0], effect: 'native.ir', stateKey: 'remote' }] }), 0)
        assert.notEqual(await check({ modules: [{ ...schema3Module(type, 'session'), actionProtocol: 'json-v1' }],
          permissions: ['microphone'], actions: [] }), 0)
      }
    } finally {
      await rm(dir, { recursive: true, force: true })
    }
  }
})

test('only a foreground DEX can own camera without a preview shader', async t => {
  const dir = await makeProject({ backend: 'dex' })
  t.after(() => rm(dir, { recursive: true, force: true }))
  const shader = join(dir, 'assets', 'filter.glsl')
  const check = async (mode, command = 'check') => {
    const phonehw = { ...manifest3([schema3Module('dex', mode)], ['camera']), minRuntime: 5 }
    await writeFile(join(dir, 'package.json'), JSON.stringify({ name: 'camera-test', version: '1.0.0', phonehw }))
    return (await invoke(dir, [command])).code
  }
  assert.equal(await check('oneshot'), 1)
  assert.equal(await check('session'), 0)
  assert.equal(await check('session', 'publish'), 0)
  for (const size of [0, 65537]) {
    await writeFile(shader, Buffer.alloc(size))
    assert.equal(await check('session'), 1)
  }
  await writeFile(shader, 'vec3 phonehwFilter(vec3 rgb, vec2 uv, float amount, int mode) { return rgb; }')
  assert.equal(await check('session'), 0)
  assert.equal(await check('oneshot'), 0)
})

test('schema 3 rejects malformed modules, permissions, and optional metadata', async () => {
  const dir = await makeProject()
  const base = manifest3([schema3Module('native')])
  const invalidManifests = [
    { ...base, minRuntime: 3 },
    { ...base, minRuntime: 6 },
    { ...base, backend: manifestFor('native').backend },
    { ...base, mode: 'oneshot' },
    { ...base, permissions: ['microphone'] },
    { ...base, permissions: ['ir.transmit', 'ir.transmit'] },
    { ...base, permissions: ['camera'] },
    { ...base, permissions: ['files.pick'] },
    { ...base, permissions: ['haptic'] },
    { ...base, modules: [schema3Module('native', 'oneshot', 'same'), schema3Module('dex', 'oneshot', 'same')] },
    { ...base, modules: [schema3Module('native'), schema3Module('native', 'session', 'other')] },
    { ...base, modules: [{ ...schema3Module('native'), extra: true }] },
    { ...base, modules: [{ ...schema3Module('dex'), entry: 'phonehw_call' }] },
    { ...base, modules: [{ ...schema3Module('dex'), mode: 'session' }] },
    { ...base, modules: [{ ...schema3Module('native'), id: 'Bad' }] },
    { ...base, title: '' },
    { ...base, title: '   ' },
    { ...base, title: 't'.repeat(81) },
    { ...base, description: '\t ' },
    { ...base, description: 'd'.repeat(513) },
    { ...base, runtime: 'other' },
    { ...base, unknown: true },
    { ...base, minRuntime: 5, actions: [{ id: 'Bad', module: 'native', description: 'Invalid ID' }] },
    { ...base, minRuntime: 5, actions: [{ id: 'good', module: 'missing', description: 'Missing module' }] },
    { ...base, minRuntime: 5, actions: [{ id: 'good', module: 'native', description: '   ' }] },
    { ...base, minRuntime: 5, actions: [{ id: 'good', module: 'native', description: 'd'.repeat(121) }] },
    { ...base, minRuntime: 5, actions: [{ id: 'good', module: 'native', description: 'First' },
      { id: 'good', module: 'native', description: 'Duplicate ID' }] },
    { ...base, minRuntime: 5, actions: [{ id: 'one', module: 'native', description: 'First' },
      { id: 'two', module: 'native', description: 'Same module' }] },
    { ...base, minRuntime: 5, actions: [{ id: 'good', module: 'native', description: 'Valid', extra: true }] },
    { ...base, minRuntime: 5, actions: Array.from({ length: 17 }, (_, i) => ({
      id: `action-${i}`, module: 'native', description: 'Action',
    })) },
  ]
  try {
    for (const phonehw of invalidManifests) {
      await writeFile(join(dir, 'package.json'), JSON.stringify({ name: 'schema-three-test', version: '1.0.0', phonehw }))
      assert.equal((await invoke(dir, ['check'])).code, 1)
    }
    await writeFile(join(dir, 'package.json'), JSON.stringify({
      name: 'schema-three-test', version: '1.0.0', phonehw: { ...manifest3(), permissions: ['ir.transmit'] },
    }))
    assert.equal((await invoke(dir, ['check'])).code, 0)

    const legacySession = { ...manifest3([schema3Module('native', 'session', 'audio')]),
      permissions: ['microphone', 'ir.transmit'] }
    await writeFile(join(dir, 'package.json'), JSON.stringify({ name: 'schema-three-test', version: '1.0.0', phonehw: legacySession }))
    await writeFile(join(dir, 'backend.so'), so)
    assert.equal((await invoke(dir, ['check'])).code, 0, 'schema 3 runtime 4 keeps legacy permissions')

    const camera = { ...manifest3(), minRuntime: 5, permissions: ['camera', 'files.pick', 'haptic'] }
    await writeFile(join(dir, 'package.json'), JSON.stringify({ name: 'schema-three-test', version: '1.0.0', phonehw: camera }))
    assert.equal((await invoke(dir, ['check'])).code, 1, 'camera release requires its shader')
    for (const size of [0, 65537]) {
      await writeFile(join(dir, 'assets', 'filter.glsl'), Buffer.alloc(size))
      assert.equal((await invoke(dir, ['check'])).code, 1, 'shader must be 1–65536 bytes')
    }
    await writeFile(join(dir, 'assets', 'filter.glsl'), 'vec3 phonehwFilter(vec3 rgb, vec2 uv, float amount, int mode) { return rgb; }')
    const cameraResult = await invoke(dir, ['check'])
    assert.equal(cameraResult.code, 0, cameraResult.stderr)
    assert.ok(JSON.parse(cameraResult.stdout).files.some(file => file.path === 'assets/filter.glsl'))
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('check validates the package and prints a deterministic resource manifest without contacting the host', async () => {
  const dir = await makeProject()
  try {
    let called = false
    const result = await invoke(dir, ['check'], { requestHost: async () => { called = true; return '{}' } })
    assert.equal(result.code, 0)
    assert.equal(result.stderr, '')
    assert.equal(called, false)
    const output = JSON.parse(result.stdout)
    assert.equal(output.id, 'phonehw-release-test')
    assert.equal(output.version, '1.2.3')
    assert.deepEqual(output.files.map(file => file.path), [
      'assets/icons/mark.txt', 'index.html', 'style.css', 'ui.js',
    ])
    const { sha256, ...manifest } = output
    assert.equal(sha256, digest(JSON.stringify(manifest)))
    assert.equal(output.files.find(file => file.path === 'ui.js').sha256,
      digest('const marker = "private-resource-content"'))
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('publish streams only allowed resources, writes a manifest and history record, then removes its ticket', async () => {
  const dir = await makeProject()
  const large = Buffer.alloc(160000, 23)
  await writeFile(join(dir, 'assets', 'large.bin'), large)
  const inboxRoot = join(dir, 'isolated-inbox')
  const response = '{"published":true,"version":"1.2.3"}\n'
  try {
    let requestBody
    let stagedManifest
    const result = await invoke(dir, ['publish'], {
      inboxRoot,
      requestHost: async input => {
        requestBody = JSON.parse(input)
        assert.equal(requestBody.op, 'publish')
        assert.equal(requestBody.id, 'phonehw-release-test')
        assert.match(requestBody.ticket, /^[0-9a-f-]{36}$/)
        const ticketDir = join(inboxRoot, requestBody.ticket)
        const bytes = await readFile(join(ticketDir, '.manifest.json'))
        assert.equal(requestBody.sha256, digest(bytes))
        stagedManifest = JSON.parse(bytes)
        assert.deepEqual(stagedManifest.files.map(file => file.path), [
          'assets/icons/mark.txt', 'assets/large.bin', 'index.html', 'style.css', 'ui.js',
        ])
        assert.equal(await readFile(join(ticketDir, 'assets', 'icons', 'mark.txt'), 'utf8'), 'asset')
        assert.equal(digest(await readFile(join(ticketDir, 'assets', 'large.bin'))), digest(large))
        assert.equal(stagedManifest.files[1].sha256, digest(large))
        return response
      },
    })
    assert.equal(result.code, 0)
    assert.equal(result.stdout, response)
    assert.equal(result.stderr, '')
    assert.equal((await readdir(inboxRoot)).length, 0)
    const history = await readFile(join(dir, '.phonehw', 'history', '1.2.3.json'), 'utf8')
    const historyRecord = JSON.parse(history)
    assert.equal(historyRecord.sha256, requestBody.sha256)
    assert.deepEqual(historyRecord.files, stagedManifest.files)
    assert.equal(history.includes('private-resource-content'), false)
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('model imports require a declared capability, a named single weight and an exact receipt', async () => {
  const dir = await makeProject()
  const input = join(dir, 'imports', 'vision')
  const inboxRoot = join(dir, 'staging')
  const command = ['import-model', 'imports/vision', 'vision']
  let supported = false, sends = 0, badReceipt = false
  const requestHost = async raw => {
    const req = JSON.parse(raw)
    if (req.op === 'capabilities') return JSON.stringify({ runtime: 5, modelFiles: supported })
    sends++
    assert.equal(req.op, 'import')
    assert.equal(req.model, true)
    assert.equal(req.name, 'vision')
    const staged = JSON.parse(await readFile(join(inboxRoot, req.ticket, '.manifest.json'), 'utf8'))
    assert.equal(staged.model, true)
    assert.deepEqual(staged.files.map(f => f.path), ['model.bin'])
    return JSON.stringify({ imported: true, model: !badReceipt, name: req.name, sha256: req.sha256, revision: 1 })
  }
  const send = async (args = command) => (await invoke(dir, args, { inboxRoot, requestHost })).code
  try {
    await mkdir(input, { recursive: true })
    await writeFile(join(input, 'model.bin'), 'weights')
    assert.notEqual(await send(), 0)
    const phonehw = { ...manifest3([], ['model.files', 'wasm', 'sensors', 'location', 'system.actions']), minRuntime: 5 }
    await writeFile(join(dir, 'package.json'), JSON.stringify({ name: 'vision', version: '1.0.0', phonehw }))
    assert.notEqual(await send(), 0)
    supported = true
    assert.notEqual(await send(command.slice(0, 2)), 0)
    assert.equal(sends, 0)
    assert.equal(await send(), 0)
    badReceipt = true
    assert.notEqual(await send(), 0)
    await writeFile(join(input, 'another.onnx'), 'extra')
    assert.notEqual(await send(), 0)
    assert.equal(sends, 2)
  } finally { await rm(dir, { recursive: true, force: true }) }
})

test('import preserves paths but stages only the selected project subdirectory', async () => {
  const dir = await makeProject()
  await mkdir(join(dir, 'imports', 'nested'), { recursive: true })
  await writeFile(join(dir, 'imports', 'nested', 'input.bin'), Buffer.from([8, 9, 10]))
  await mkdir(join(dir, 'another-project'))
  await writeFile(join(dir, 'another-project', 'private.txt'), 'must not upload')
  const inboxRoot = join(dir, 'isolated-inbox')
  try {
    let staged
    const result = await invoke(dir, ['import', 'imports', 'named-snapshot'], {
      inboxRoot,
      requestHost: async input => {
        const request = JSON.parse(input)
        assert.equal(request.name, 'named-snapshot')
        assert.equal(request.op, 'import')
        const ticketDir = join(inboxRoot, request.ticket)
        staged = JSON.parse(await readFile(join(ticketDir, '.manifest.json'), 'utf8'))
        assert.deepEqual(staged.files.map(file => file.path), ['nested/input.bin'])
        assert.deepEqual([...await readFile(join(ticketDir, 'nested', 'input.bin'))], [8, 9, 10])
        return '{"imported":true}'
      },
    })
    assert.equal(result.code, 0)
    assert.deepEqual(staged.files.map(file => file.path), ['nested/input.bin'])

    const escaped = await invoke(dir, ['import', '..'], { inboxRoot })
    assert.equal(escaped.code, 1)
    assert.match(escaped.stderr, /operation failed/)
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('import name is optional and validated before the host request', async () => {
  const dir = await makeProject()
  await mkdir(join(dir, 'imports'), { recursive: true })
  await writeFile(join(dir, 'imports', 'input.bin'), 'data')
  try {
    let request
    const legacy = await invoke(dir, ['import', 'imports'], {
      requestHost: async input => { request = JSON.parse(input); return JSON.stringify({ imported: true, sha256: request.sha256 }) },
    })
    assert.equal(legacy.code, 0)
    assert.equal(Object.hasOwn(request, 'name'), false)
    for (const name of ['Bad', '../escape', 'a'.repeat(33)]) {
      let contacted = false
      const result = await invoke(dir, ['import', 'imports', name], {
        requestHost: async () => { contacted = true; return '{}' },
      })
      assert.equal(result.code, 1)
      assert.equal(contacted, false)
    }
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

function setRevision(t, value) {
  const old = process.env.PHONEHW_EXPECTED_REVISION
  t.after(() => {
    if (old === undefined) delete process.env.PHONEHW_EXPECTED_REVISION
    else process.env.PHONEHW_EXPECTED_REVISION = old
  })
  if (value === undefined) delete process.env.PHONEHW_EXPECTED_REVISION
  else process.env.PHONEHW_EXPECTED_REVISION = value
}

test('gc previews by default and sends explicit apply and keep versions', async t => {
  setRevision(t, '7')
  const dir = await makeProject()
  try {
    for (const [args, expected] of [
      [['gc'], { op: 'gc', id: 'phonehw-release-test', apply: false, keep: [] }],
      [['gc', '1.2.3', '4.5.6'], { op: 'gc', id: 'phonehw-release-test', apply: false, keep: ['1.2.3', '4.5.6'] }],
      [['gc', '--apply', '1.2.3'], { op: 'gc', id: 'phonehw-release-test', apply: true, keep: ['1.2.3'], expectedRevision: 7 }],
    ]) {
      const result = await invoke(dir, args, {
        requestHost: async input => { assert.deepEqual(JSON.parse(input), expected); return defaultHostResponse(input) },
      })
      assert.equal(result.code, 0)
    }
    for (const args of [['gc', 'bad'], ['gc', '--apply', '--unknown'], ['gc', '1.2.3', '--apply']]) {
      let contacted = false
      const result = await invoke(dir, args, { requestHost: async () => { contacted = true; return '{}' } })
      assert.equal(result.code, 1)
      assert.equal(contacted, false)
    }
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('action sends the selected action and arbitrary bounded UTF-8 input', async () => {
  const dir = await makeProject()
  try {
    for (const [args, expectedInput] of [
      [['action', 'square'], ''],
      [['action', 'square', 'hello 🌱'], 'hello 🌱'],
      [['action', 'square', 'é'.repeat(4096)], 'é'.repeat(4096)],
    ]) {
      const result = await invoke(dir, args, {
        requestHost: async input => {
          assert.deepEqual(JSON.parse(input), {
            op: 'action', id: 'phonehw-release-test', action: 'square', input: expectedInput,
          })
          return '{"output":"ok"}'
        },
      })
      assert.equal(result.code, 0)
    }
    for (const args of [['action', 'Bad'], ['action', 'square', 'x'.repeat(8193)], ['action', 'square', 'x', 'extra']]) {
      let contacted = false
      const result = await invoke(dir, args, { requestHost: async () => { contacted = true; return '{}' } })
      assert.equal(result.code, 1)
      assert.equal(contacted, false)
    }
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('open, status, and rollback send only their specified request fields', async () => {
  const dir = await makeProject()
  try {
    for (const [args, expected] of [
      [['open'], { op: 'open', id: 'phonehw-release-test' }],
      [['status'], { op: 'status', id: 'phonehw-release-test' }],
      [['rollback', '0.9.8'], { op: 'rollback', id: 'phonehw-release-test', version: '0.9.8' }],
    ]) {
      const raw = args[0] === 'open'
        ? '{ "opened": true }'
        : args[0] === 'rollback'
          ? '{ "opened": true, "version": "0.9.8" }'
          : '{ "id": "phonehw-release-test", "runtime": 5 }'
      const result = await invoke(dir, args, {
        requestHost: async body => {
          assert.deepEqual(JSON.parse(body), expected)
          return raw
        },
      })
      assert.equal(result.code, 0)
      assert.equal(result.stdout, raw)
    }
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('open requires positive confirmation and read commands reject malformed and failed replies', async t => {
  const dir = await makeProject()
  t.after(() => rm(dir, { recursive: true, force: true }))
  for (const cmd of ['open', 'status', 'diagnose']) {
    const replies = ['bad', 'null', '[]', 'true', '{}', '{"error":"private"}', '{"ok":false}', '{"success":false}']
    if (cmd === 'open') replies.push('{"opened":false}', '{"opened":1}', '{"ok":true}')
    for (const reply of replies) {
      const result = await invoke(dir, [cmd], { requestHost: async () => reply })
      assert.equal(result.code, 1, cmd + ' ' + reply)
      assert.equal(result.stdout, '')
      assert.doesNotMatch(result.stderr, /private/)
    }
  }
})

test('list is independent of project metadata and sends no id', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'phonehw-list-test-'))
  try {
    const result = await invoke(dir, ['list'], {
      requestHost: async body => {
        assert.deepEqual(JSON.parse(body), { op: 'list' })
        return '{"apps":[]}'
      },
    })
    assert.equal(result.code, 0)
    assert.equal(result.stdout, '{"apps":[]}')
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('logs, inspect, and diagnose filter the app status response', async () => {
  const dir = await makeProject()
  const status = { errors: [{ code: 'missing_artifact' }], inspection: { modules: ['native'] }, state: 'ready' }
  try {
    for (const [command, expected] of [
      ['logs', JSON.stringify(status.errors)],
      ['inspect', JSON.stringify(status.inspection)],
      ['diagnose', JSON.stringify(status)],
    ]) {
      const result = await invoke(dir, [command], {
        requestHost: async body => {
          assert.deepEqual(JSON.parse(body), { op: 'status', id: 'phonehw-release-test' })
          return JSON.stringify(status)
        },
      })
      assert.equal(result.code, 0)
      assert.equal(result.stdout, expected)
    }
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('screenshot writes a UUID ticket, copies page.png locally, and cleans the ticket', async () => {
  const dir = await makeProject()
  const inboxRoot = join(dir, 'isolated-inbox')
  const imageBytes = Buffer.from([137, 80, 78, 71, 13, 10, 26, 10, 1, 2, 3])
  try {
    const result = await invoke(dir, ['screenshot'], {
      inboxRoot,
      requestHost: async body => {
        const request = JSON.parse(body)
        assert.deepEqual(Object.keys(request).sort(), ['id', 'op', 'ticket'])
        assert.equal(request.op, 'screenshot')
        assert.equal(request.id, 'phonehw-release-test')
        assert.match(request.ticket, /^[0-9a-f-]{36}$/)
        const ticketDir = join(inboxRoot, request.ticket)
        await writeFile(join(ticketDir, 'page.png'), imageBytes)
        return '{"exported":true}'
      },
    })
    assert.equal(result.code, 0, result.stderr)
    assert.equal(result.stdout, 'phonehw-preview.png\n')
    assert.deepEqual(await readFile(join(dir, 'phonehw-preview.png')), imageBytes)
    assert.deepEqual(await readdir(inboxRoot), [])
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('screenshot cleans its private ticket when the host request fails', async () => {
  const dir = await makeProject()
  const inboxRoot = join(dir, 'isolated-inbox')
  try {
    const result = await invoke(dir, ['screenshot'], {
      inboxRoot,
      requestHost: async body => {
        const request = JSON.parse(body)
        assert.deepEqual(Object.keys(request).sort(), ['id', 'op', 'ticket'])
        assert.equal(request.op, 'screenshot')
        assert.equal((await readdir(join(inboxRoot, request.ticket))).length, 0)
        throw new Error('private host failure')
      },
    })
    assert.equal(result.code, 1)
    assert.equal(result.stderr.includes('private host failure'), false)
    assert.deepEqual(await readdir(inboxRoot), [])
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('invalid package metadata and symlink resources fail without exposing values', async t => {
  const invalidDir = await makeProject({ packageChanges: { phonehw: { ...manifestFor(), schema: 1 } } })
  try {
    const result = await invoke(invalidDir, ['check'])
    assert.equal(result.code, 1)
    assert.equal(result.stdout, '')
    assert.match(result.stderr, /operation failed/)
    assert.equal(result.stderr.includes('phonehw-release-test'), false)
  } finally {
    await rm(invalidDir, { recursive: true, force: true })
  }

  const dir = await makeProject()
  try {
    try {
      await symlink(join(dir, 'ui.js'), join(dir, 'assets', 'shortcut.js'))
    } catch (error) {
      if (['EPERM', 'EACCES', 'ENOTSUP'].includes(error.code)) return t.skip('platform cannot create symlinks')
      throw error
    }
    assert.equal((await lstat(join(dir, 'assets', 'shortcut.js'))).isSymbolicLink(), true)
    const result = await invoke(dir, ['check'])
    assert.equal(result.code, 1)
    assert.equal(result.stderr.includes('shortcut.js'), false)
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('status and rollback still work when an edited draft cannot be published', async () => {
  const dir = await makeProject({version:'broken'})
  try {
    assert.equal((await invoke(dir, ['publish'])).code, 1)
    assert.equal((await invoke(dir, ['status'], {requestHost: async () => '{"id":"phonehw-release-test","runtime":5}'})).code, 0)
    assert.equal((await invoke(dir, ['rollback','1.0.0'])).code, 0)
  } finally {
    await rm(dir, {recursive:true,force:true})
  }
})

test('failed host publish cleans staging and does not write history or expose stderr contents', async () => {
  const dir = await makeProject()
  const inboxRoot = join(dir, 'isolated-inbox')
  try {
    const result = await invoke(dir, ['publish'], {
      inboxRoot,
      requestHost: async () => { throw new Error('private token value') },
    })
    assert.equal(result.code, 1)
    assert.equal(result.stderr.includes('private token value'), false)
    assert.equal((await readdir(inboxRoot)).length, 0)
    await assert.rejects(readFile(join(dir, '.phonehw', 'history', '1.2.3.json')))
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('CLI preserves recognized revision, screenshot, app, and activation error codes', async () => {
  const dir = await makeProject()
  try {
    for (const code of ['revision_conflict', 'screenshot_failed', 'app_not_found', 'activation_denied',
      'page_blank', 'page_startup_error', 'page_assertion_failed', 'page_health_unavailable', 'page_health_timeout']) {
      const result = await invoke(dir, ['status'], {
        requestHost: async () => { throw Object.assign(new Error('private host details'), { stderr: `page: ${code}` }) },
      })
      assert.equal(result.code, 1)
      assert.equal(result.stderr, `release: ${code}\n`)
    }
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})


test('the reader ships its capability declaration separately from the opt-in lookup index', async () => {
  const dir = await makeProject()
  try {
    const spec = await readFile(new URL('../reader/assets/agent.json', import.meta.url))
    await writeFile(join(dir, 'assets', 'agent.json'), spec)
    await mkdir(join(dir, 'imports'))
    await writeFile(join(dir, 'imports', 'agent-index.jsonl'), '{"text":"fixture"}\n')
    const checked = await invoke(dir, ['check'])
    assert.equal(checked.code, 0)
    const files = JSON.parse(checked.stdout).files
    assert.equal(files.find(f => f.path === 'assets/agent.json').sha256, createHash('sha256').update(spec).digest('hex'))
    assert.ok(!files.some(f => f.path.includes('agent-index')))
    const inboxRoot = join(dir, '.inbox-test')
    let paths
    const imported = await invoke(dir, ['import', 'imports'], { inboxRoot, requestHost: async raw => {
      const ticket = JSON.parse(raw).ticket
      const manifest = JSON.parse(await readFile(join(inboxRoot, ticket, '.manifest.json'), 'utf8'))
      paths = manifest.files.map(f => f.path)
      return '{"imported":true}'
    } })
    assert.equal(imported.code, 0)
    assert.deepEqual(paths, ['agent-index.jsonl'])
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('native.ir needs a declared emitter, one-shot native module and a safe state key', async () => {
  const dir = await makeProject({ backend: 'native' })
  const pkg = JSON.parse(await readFile(new URL('../ac-remote/package.json', import.meta.url)))
  const base = pkg.phonehw
  const [set] = base.actions
  const check = async phonehw => {
    await writeFile(join(dir, 'package.json'), JSON.stringify({ ...pkg, phonehw }))
    return (await invoke(dir, ['check'])).code
  }
  try {
    assert.equal(await check(base), 0)
    assert.notEqual(await check({ ...base, permissions: [] }), 0)
    for (const change of [{ effect: 'other' }, { stateKey: '../file' }, { stateKey: undefined }, { effect: undefined }]) {
      assert.notEqual(await check({ ...base, actions: [{ ...set, ...change }] }), 0)
    }
    await writeFile(join(dir, 'backend.dex'), dex)
    assert.notEqual(await check({ ...base, modules: [schema3Module('dex', 'oneshot', 'native')] }), 0)
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
})

test('mutating and query commands require positive host confirmation and reject empty objects', async t => {
  const dir = await makeProject()
  t.after(() => rm(dir, { recursive: true, force: true }))
  await mkdir(join(dir, 'imports'), { recursive: true })
  await writeFile(join(dir, 'imports', 'data.txt'), 'hello')
  const inboxRoot = join(dir, 'isolated-inbox')

  for (const args of [
    ['publish'],
    ['rollback', '1.2.3'],
    ['import', 'imports'],
    ['gc'],
    ['action', 'ping'],
    ['list'],
    ['screenshot'],
  ]) {
    const result = await invoke(dir, args, { inboxRoot, requestHost: async () => '{}' })
    assert.equal(result.code, 1, args.join(' '))
    assert.equal(result.stdout, '', args.join(' '))
  }
  await assert.rejects(readFile(join(dir, '.phonehw', 'history', '1.2.3.json')))

  assert.equal((await invoke(dir, ['publish'], {
    inboxRoot,
    requestHost: async () => '{"published":true,"version":"9.9.9"}',
  })).code, 1)
  assert.equal((await invoke(dir, ['rollback', '1.2.3'], {
    requestHost: async () => '{"opened":true,"version":"9.9.9"}',
  })).code, 1)
  assert.equal((await invoke(dir, ['import', 'imports'], {
    inboxRoot,
    requestHost: async () => '{"imported":true,"sha256":"0000"}',
  })).code, 1)
})

test('publish preserves stdout and exit code 0 when post-confirmation history save fails', async t => {
  const dir = await makeProject()
  t.after(() => rm(dir, { recursive: true, force: true }))
  await writeFile(join(dir, '.phonehw'), 'blocking regular file')
  const response = '{"opened":true,"version":"1.2.3","revision":2}'
  const result = await invoke(dir, ['publish'], { requestHost: async () => response })
  assert.equal(result.code, 0)
  assert.equal(result.stdout, response)
  assert.match(result.stderr, /history_save_failed/)
})

test('host JSON error codes and timeouts are preserved without leaking private text', async t => {
  const dir = await makeProject()
  t.after(() => rm(dir, { recursive: true, force: true }))

  const blank = await invoke(dir, ['publish'], {
    requestHost: async () => '{"error":"page_blank"}',
  })
  assert.equal(blank.code, 1)
  assert.equal(blank.stderr, 'release: page_blank\n')

  const privateErr = await invoke(dir, ['status'], {
    requestHost: async () => '{"error":"secret_internal_token_leak"}',
  })
  assert.equal(privateErr.code, 1)
  assert.equal(privateErr.stderr, 'release: operation failed\n')
  assert.doesNotMatch(privateErr.stderr, /secret/)

  for (const timeoutError of [
    Object.assign(new Error('page exited'), { code: 1, killed: false, stderr: 'status=-1 Connection timed out\n' }),
    Object.assign(new Error('timed out'), { killed: true }),
    Object.assign(new Error('timed out'), { code: 'ETIMEDOUT' }),
  ]) {
    const timedOut = await invoke(dir, ['publish'], {
      requestHost: async () => { throw timeoutError },
    })
    assert.equal(timedOut.code, 1)
    assert.equal(timedOut.stderr, 'release: host_timeout\n')
  }
})

test('publish records Git source commit and clean/dirty status without leaking file contents', async t => {
  const dir = await makeProject()
  const inboxRoot = await mkdtemp(join(tmpdir(), 'phonehw-git-inbox-'))
  t.after(() => rm(dir, { recursive: true, force: true }))
  t.after(() => rm(inboxRoot, { recursive: true, force: true }))
  const git = (...args) => execFile('git', args, { cwd: dir })

  await git('init', '-q')
  await git('config', 'user.name', 'Test User')
  await git('config', 'user.email', 'test@example.com')
  await writeFile(join(dir, '.gitignore'), '.phonehw/\nignored.tmp\n')
  await git('add', '.')
  await git('commit', '-q', '-m', 'init')
  const headCommit = (await git('rev-parse', 'HEAD')).stdout.trim()

  await writeFile(join(dir, 'ignored.tmp'), 'ignored build output')
  const cleanPublish = await invoke(dir, ['publish'], {
    inboxRoot,
    requestHost: async () => {
      await writeFile(join(dir, 'ui.js'), 'const later = true')
      await git('commit', '-qam', 'Change workspace during host activation')
      return '{"opened":true,"version":"1.2.3"}'
    },
  })
  assert.equal(cleanPublish.code, 0, cleanPublish.stderr)
  const cleanRaw = await readFile(join(dir, '.phonehw', 'history', '1.2.3.json'), 'utf8')
  const cleanRecord = JSON.parse(cleanRaw)
  assert.deepEqual(cleanRecord.source, { commit: headCommit, clean: true })
  assert.equal(cleanRaw.includes('private-resource-content'), false)

  await writeFile(join(dir, 'ui.js'), 'const marker = "private-resource-content-edited"')
  await writeFile(join(dir, 'package.json'), JSON.stringify({
    name: 'phonehw-release-test', version: '1.2.4', phonehw: manifestFor('web'),
  }))
  const dirtyPublish = await invoke(dir, ['publish'], {
    inboxRoot,
    requestHost: async () => '{"published":true,"version":"1.2.4"}',
  })
  assert.equal(dirtyPublish.code, 0, dirtyPublish.stderr)
  const dirtyRaw = await readFile(join(dir, '.phonehw', 'history', '1.2.4.json'), 'utf8')
  const dirtyRecord = JSON.parse(dirtyRaw)
  assert.equal(dirtyRecord.source.commit, (await git('rev-parse', 'HEAD')).stdout.trim())
  assert.equal(dirtyRecord.source.clean, false)
  assert.ok(dirtyRecord.source.dirtyFiles.includes('ui.js'))
  assert.ok(dirtyRecord.source.dirtyFiles.includes('package.json'))
  assert.equal(dirtyRecord.source.dirtyFiles.some(p => p.includes('.phonehw') || p.includes('ignored.tmp')), false)
  assert.equal(dirtyRaw.includes('private-resource-content'), false)
})

test('lifecycle CLI commands enforce expectedRevision, confirmation, --id resolution, and response verification', async t => {
  const dir = await makeProject()
  const emptyDir = await mkdtemp(join(tmpdir(), 'phonehw-empty-'))
  t.after(() => rm(dir, { recursive: true, force: true }))
  t.after(() => rm(emptyDir, { recursive: true, force: true }))
  setRevision(t)

  const calls = []
  const host = async raw => {
    const req = JSON.parse(raw)
    calls.push(req)
    if (req.op === 'status') return JSON.stringify({ id: req.id, current: '1.2.3', revision: 7, retainsDataOnUninstall: true, supportsClearDataOnUninstall: true })
    if (req.op === 'archive') return JSON.stringify({ archived: req.archived, revision: req.expectedRevision + 1 })
    if (req.op === 'uninstall') {
      return JSON.stringify(req.clearData
        ? { id: req.id, uninstalled: true, retained: false, cleared: true, freedBytes: 2048, revision: req.expectedRevision + 1 }
        : { id: req.id, uninstalled: true, retained: true, freedBytes: 1024, revision: req.expectedRevision + 1 })
    }
    if (req.op === 'clearData') return JSON.stringify({ cleared: true, freedBytes: 512, revision: req.expectedRevision + 1 })
    if (req.op === 'gc') return JSON.stringify({ apply: req.apply, versions: [], imports: [], reclaimedBytes: 0, revision: 7 })
    return '{}'
  }

  // Missing PHONEHW_EXPECTED_REVISION must fail before contacting the host.
  for (const args of [
    ['gc', '--apply'],
    ['gc', '--id', 'example', '--apply'],
    ['archive'],
    ['restore'],
    ['uninstall', '1.2.3', '--confirm', 'phonehw-release-test'],
    ['clear-data', '--confirm', 'phonehw-release-test'],
  ]) {
    assert.equal((await invoke(dir, args, { requestHost: host })).code, 1, args.join(' '))
  }
  assert.equal(calls.length, 0)

  // --id works outside any project directory (e.g., for status, gc, archive, restore, uninstall, clear-data).
  const statusOut = await invoke(emptyDir, ['status', '--id', 'standalone-tool'], { requestHost: host })
  assert.equal(statusOut.code, 0, statusOut.stderr)
  assert.deepEqual(calls.at(-1), { op: 'status', id: 'standalone-tool' })

  const gcOut = await invoke(emptyDir, ['gc', '--id', 'standalone-tool'], { requestHost: host })
  assert.equal(gcOut.code, 0, gcOut.stderr)
  assert.deepEqual(calls.at(-1), { op: 'gc', id: 'standalone-tool', apply: false, keep: [] })

  process.env.PHONEHW_EXPECTED_REVISION = '7'
  assert.equal((await invoke(dir, ['archive'], { requestHost: host })).code, 0)
  assert.deepEqual(calls.at(-1), { op: 'archive', id: 'phonehw-release-test', archived: true, expectedRevision: 7 })

  assert.equal((await invoke(emptyDir, ['restore', '--id', 'standalone-tool'], { requestHost: host })).code, 0)
  assert.deepEqual(calls.at(-1), { op: 'archive', id: 'standalone-tool', archived: false, expectedRevision: 7 })

  // Wrong confirmation or bad version rejected locally.
  const beforeInvalid = calls.length
  assert.equal((await invoke(dir, ['uninstall', '1.2.3', '--confirm', 'wrong-id'], { requestHost: host })).code, 1)
  assert.equal((await invoke(dir, ['uninstall', 'bad-ver', '--confirm', 'phonehw-release-test'], { requestHost: host })).code, 1)
  assert.equal((await invoke(dir, ['clear-data', '--confirm', 'wrong-id'], { requestHost: host })).code, 1)
  assert.equal((await invoke(emptyDir, ['archive', '--id', 'Bad_ID'], { requestHost: host })).code, 1)
  assert.equal(calls.length, beforeInvalid)

  // Default uninstall retains data; --clear-data wipes data; clear-data wipes retained data.
  assert.equal((await invoke(dir, ['uninstall', '1.2.3', '--confirm', 'phonehw-release-test'], { requestHost: host })).code, 0)
  assert.deepEqual(calls.at(-1), {
    op: 'uninstall', id: 'phonehw-release-test', version: '1.2.3', confirm: 'phonehw-release-test', expectedRevision: 7,
  })

  assert.equal((await invoke(emptyDir, ['uninstall', '--id', 'standalone-tool', '1.2.3', '--confirm', 'standalone-tool', '--clear-data'], { requestHost: host })).code, 0)
  assert.deepEqual(calls.at(-1), {
    op: 'uninstall', id: 'standalone-tool', version: '1.2.3', confirm: 'standalone-tool', clearData: true, expectedRevision: 7,
  })

  assert.equal((await invoke(emptyDir, ['clear-data', '--id', 'standalone-tool', '--confirm', 'standalone-tool'], { requestHost: host })).code, 0)
  assert.deepEqual(calls.at(-1), {
    op: 'clearData', id: 'standalone-tool', confirm: 'standalone-tool', expectedRevision: 7,
  })

  // Unverified host response (e.g. legacy host ignoring clearData) must fail with non-zero exit.
  const unverified = await invoke(dir, ['uninstall', '1.2.3', '--confirm', 'phonehw-release-test', '--clear-data'], {
    requestHost: async () => JSON.stringify({ uninstalled: true, retained: true }),
  })
  assert.equal(unverified.code, 1)
})

const uninstallArgs = ['uninstall', '--id', 'demo', '1.0.0', '--confirm', 'demo']
const installed = { id: 'demo', current: '1.0.0', revision: 7, retainsDataOnUninstall: true, supportsClearDataOnUninstall: true }

test('uninstall checks capability and exact target before either destructive request', async t => {
  setRevision(t, '7')
  for (const [override, wipe, error] of [
    [{ retainsDataOnUninstall: undefined }, false, 'unsupported_uninstall'],
    [{ retainsDataOnUninstall: 'true' }, true, 'unsupported_uninstall'],
    [{ supportsClearDataOnUninstall: undefined }, true, 'unsupported_clear_data'],
    [{ id: 'other' }, false, 'revision_conflict'],
    [{ current: '1.0.1' }, true, 'revision_conflict'],
    [{ revision: 8 }, false, 'revision_conflict'],
    [{ busy: true }, true, 'app_busy'],
  ]) {
    const calls = []
    const result = await invoke('.', [...uninstallArgs, ...(wipe ? ['--clear-data'] : [])], {
      requestHost: async raw => { calls.push(JSON.parse(raw)); return JSON.stringify({ ...installed, ...override }) },
    })
    assert.deepEqual(calls, [{ op: 'status', id: 'demo' }])
    assert.equal(result.code, 1)
    assert.match(result.stderr, new RegExp(error))
  }
})

test('lifecycle operations reject contradictory or incomplete receipts and wrong revisions', async t => {
  setRevision(t, '7')
  const wiped = [...uninstallArgs, '--clear-data']
  const contradiction = { id: 'demo', uninstalled: true, retained: true, cleared: true, revision: 8 }
  const gc = ['gc', '--id', 'demo', '--apply']
  for (const [args, reply] of [
    [uninstallArgs, contradiction], [wiped, contradiction],
    [uninstallArgs, { ...contradiction, cleared: null }],
    [['clear-data', '--id', 'demo', '--confirm', 'demo'], { cleared: true, retained: null, revision: 8 }],
    [uninstallArgs, { uninstalled: true, retained: true, revision: 8 }],
    [wiped, { uninstalled: true, retained: false, cleared: true, revision: 8 }],
    [wiped, { id: 'demo', uninstalled: true, cleared: true, revision: 8 }],
    [uninstallArgs, { id: 'demo', uninstalled: true, retained: true, revision: 7 }],
    [uninstallArgs, { uninstalled: true, retained: true, id: 'other', revision: 8 }],
    [['clear-data', '--id', 'demo', '--confirm', 'demo'], { cleared: true, retained: true, revision: 8 }],
    [['archive', '--id', 'demo'], { archived: true }],
    [['restore', '--id', 'demo'], { archived: false, revision: 9 }],
    [gc, { versions: [] }],
    [gc, { apply: false, versions: [], imports: [], revision: 7 }],
    [gc, { apply: true, versions: ['0.2.0'], imports: [], revision: 7 }],
    [gc, { apply: true, versions: [], imports: [], revision: 8 }],
  ]) {
    const result = await invoke('.', args, {
      requestHost: async raw => JSON.stringify(JSON.parse(raw).op === 'status' ? installed : reply),
    })
    assert.equal(result.code, 1, JSON.stringify(reply))
    assert.equal(result.stdout, '')
  }
})

test('retention-only hosts can still uninstall without a receipt id, while archive accepts a no-op', async t => {
  setRevision(t, '7')
  const result = await invoke('.', uninstallArgs, {
    requestHost: async raw => JSON.stringify(JSON.parse(raw).op === 'status'
      ? { ...installed, supportsClearDataOnUninstall: undefined }
      : { uninstalled: true, retained: true, revision: 8 }),
  })
  assert.equal(result.code, 0)
  const archived = await invoke('.', ['archive', '--id', 'demo'], {
    requestHost: async () => JSON.stringify({ archived: true, revision: 7 }),
  })
  assert.equal(archived.code, 0)
})

test('partial wipe is reconciled read-only and never retried', async t => {
  setRevision(t, '7')
  const calls = []
  const result = await invoke('.', [...uninstallArgs, '--clear-data'], {
    requestHost: async raw => {
      calls.push(JSON.parse(raw).op)
      return JSON.stringify([installed, { uninstalled: true, retained: true, revision: 8 },
        { id: 'demo', retained: true, revision: 8 }][calls.length - 1])
    },
  })
  assert.equal(result.code, 1)
  assert.deepEqual(calls, ['status', 'uninstall', 'status'])
  assert.match(result.stderr, /uninstalled_data_retained/)
  assert.equal(result.stdout, '')
})

test('runtime 6 packages named DEXes, preserving payloads and rejecting ambiguity', async t => {
  const spec = { ...manifest3([schema3Module('dex', 'session', 'camera'), schema3Module('dex', 'oneshot', 'query')]), minRuntime: 6,
    actions: [{ id:'query', module:'query', description:'Query' }] }
  const dir = await makeProject({ packageChanges: { phonehw: spec } })
  t.after(() => rm(dir, { recursive: true, force: true }))
  const pkgPath = join(dir, 'package.json')
  const pkg = JSON.parse(await readFile(pkgPath, 'utf8'))
  const camera = join(dir, 'modules/camera')
  const query = join(dir, 'modules/query')
  for (const [path, marker] of [[camera, 1], [query, 2]]) {
    await mkdir(path, { recursive: true })
    const bytes = Buffer.from(dex)
    bytes[100] = marker
    await writeFile(join(path, 'backend.dex'), bytes)
  }
  assert.equal((await invoke(dir, ['dex-build-plan'])).stdout, 'camera\nquery\n')
  const checked = await invoke(dir, ['check'])
  assert.equal(checked.code, 0, checked.stderr)
  const manifest = JSON.parse(checked.stdout)
  const records = manifest.files.filter(f => f.path.startsWith('modules/'))
  assert.deepEqual(records.map(f => f.path), ['modules/camera/backend.dex', 'modules/query/backend.dex'])
  assert.notEqual(records[0].sha256, records[1].sha256)
  for (const invalid of [
    { ...spec, minRuntime: 5 },
    { ...spec, modules: spec.modules.map(m => ({ ...m, mode: 'session' })), actions: [] },
    { ...spec, actions: [{ id:'query', module:'camera', description:'Wrong lane' }] },
    { ...spec, modules: spec.modules.map(m => ({ ...m, id:'query' })) },
  ]) {
    await writeFile(pkgPath, JSON.stringify({ ...pkg, phonehw: invalid }))
    assert.notEqual((await invoke(dir, ['check'])).code, 0)
  }
  await writeFile(pkgPath, JSON.stringify(pkg))
  await rm(join(query, 'backend.dex'))
  assert.notEqual((await invoke(dir, ['check'])).code, 0)
  await symlink(join(camera, 'backend.dex'), join(query, 'backend.dex'))
  assert.notEqual((await invoke(dir, ['check'])).code, 0)
})
