import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { copyFile, mkdtemp, rm, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { test } from 'node:test'
import { validateSchema3 } from '../skills/phonehw-native/scripts/release.mjs'

const assetDir = fileURLToPath(new URL('../skills/phonehw-native/assets/', import.meta.url))
const limitBytes = 120 * 1024

test('bundles a DEX backend and the page assets from its isolated project directory', async () => {
  const project = await createProject({})
  try {
    const { bundle } = await loadPlugin(project.dir)
    const payload = JSON.parse(await bundle())

    assert.equal(payload.id, 'dsh-go-dex-test')
    assert.deepEqual(payload.capabilities, ['dex.call'])
    assert.deepEqual(payload.files, {
      'index.html': '<main>test page</main>',
      'style.css': 'body { color: teal }',
      'ui.js': 'document.body.dataset.ready = "yes"',
    })
    assert.deepEqual(payload.dex, {
      base64: project.dex.toString('base64'),
      sha256: createHash('sha256').update(project.dex).digest('hex'),
      entry: 'local.plugin.Main',
      abi: 1,
    })
    assert.equal('native' in payload, false)
    assert.ok(Buffer.byteLength(JSON.stringify(payload)) <= limitBytes)
  } finally {
    await project.cleanup()
  }
})

test('rejects a DEX page payload larger than 120 KiB', async () => {
  const project = await createProject({ files: { 'ui.js': 'x'.repeat(limitBytes + 1) } })
  try {
    const { bundle } = await loadPlugin(project.dir)
    await assert.rejects(bundle(), /120\s*KiB|120\s*KB|120.?KiB/i)
  } finally {
    await project.cleanup()
  }
})

test('rejects a DEX backend with an invalid header', async () => {
  const project = await createProject({ dex: Buffer.from('not a DEX file') })
  try {
    const { bundle } = await loadPlugin(project.dir)
    await assert.rejects(bundle(), /DEX|dex|header|magic/i)
  } finally {
    await project.cleanup()
  }
})

test('keeps the legacy native bundle when package.json has no phonehw field', async () => {
  const so = makeArm64Elf()
  const project = await createProject({ legacy: true, so })
  try {
    const { bundle } = await loadPlugin(project.dir)
    const payload = JSON.parse(await bundle())

    assert.equal(payload.id, 'dsh-go-dex-test')
    assert.deepEqual(payload.capabilities, ['native.call'])
    assert.deepEqual(payload.files, {
      'index.html': '<main>test page</main>',
      'style.css': 'body { color: teal }',
      'ui.js': 'document.body.dataset.ready = "yes"',
    })
    assert.deepEqual(payload.native, {
      base64: so.toString('base64'),
      sha256: createHash('sha256').update(so).digest('hex'),
    })
    assert.equal('dex' in payload, false)
  } finally {
    await project.cleanup()
  }
})

test('a managed launcher only sends an app reference, never local work in progress', async () => {
  const project = await createProject({manifest:{...dexManifest,schema:2,minRuntime:2,dataVersion:1},
    files:{'ui.js':'x'.repeat(240 * 1024)}})
  try {
    const {bundle} = await loadPlugin(project.dir)
    assert.deepEqual(JSON.parse(await bundle()), {op:'open',id:'dsh-go-dex-test'})
  } finally { await project.cleanup() }
})

test('schema 3 launcher validates via validateSchema3 and opens the installed app by id', async () => {
  const manifest = {
    schema: 3,
    minRuntime: 4,
    ui: { entry: 'index.html' },
    dataVersion: 1,
    permissions: ['ir.transmit'],
    modules: [{ id: 'display', type: 'dex', mode: 'oneshot', entry: 'local.plugin.Main', abi: 1 }],
    title: 'Display module',
    description: 'A managed schema 3 application',
    runtime: 'phonehw',
  }
  assert.equal(validateSchema3(manifest), true)
  const project = await createProject({ manifest })
  try {
    assert.deepEqual(JSON.parse(await (await loadPlugin(project.dir)).bundle()), { op: 'open', id: 'dsh-go-dex-test' })
  } finally {
    await project.cleanup()
  }
})

test('schema 3 runtime 5 manifest validation accepts new permissions and one-shot actions', async () => {
  const manifest = {
    schema: 3,
    minRuntime: 5,
    ui: { entry: 'index.html' },
    dataVersion: 1,
    permissions: ['camera', 'files.pick', 'haptic'],
    modules: [{ id: 'display', type: 'dex', mode: 'oneshot', entry: 'local.plugin.Main', abi: 1 }],
    actions: [{ id: 'read-display', module: 'display', description: 'Read display values' }],
  }
  assert.equal(validateSchema3(manifest), true)
  const project = await createProject({ manifest })
  try {
    assert.deepEqual(JSON.parse(await (await loadPlugin(project.dir)).bundle()), { op: 'open', id: 'dsh-go-dex-test' })
  } finally {
    await project.cleanup()
  }
})

test('managed DEX sessions are foreground-only and bluetooth works on minRuntime 5', async () => {
  const session = { id: 'device', type: 'dex', mode: 'session', entry: 'local.plugin.Main', abi: 1 }
  const base = { schema: 3, minRuntime: 5, dataVersion: 1, ui: { entry: 'index.html' },
    permissions: ['bluetooth'], modules: [session] }
  for (const [valid, change] of [
    [true, {}], [true, { permissions: [] }], [false, { minRuntime: 4, permissions: [] }],
    [false, { minRuntime: 4 }],
    [true, { modules: [{ ...session, mode: 'oneshot' }] }],
    [true, { modules: [] }],
    [false, { modules: [{ ...session, actionProtocol: 'json-v1' }] }],
    [false, { permissions: ['microphone'] }],
    [false, { actions: [{ id: 'read', module: 'device', description: 'Read device' }] }],
  ]) {
    const manifest = { ...base, ...change }
    assert.equal(validateSchema3(manifest), valid)
    const project = await createProject({ manifest })
    try {
      const { bundle } = await loadPlugin(project.dir)
      assert.deepEqual(JSON.parse(await bundle()), { op: 'open', id: 'dsh-go-dex-test' })
    } finally { await project.cleanup() }
  }
})

test('validateSchema3 requires a supported envelope for shared DEX actions while launcher stays resilient', async () => {
  for (const protocol of ['json-v1', 'other', undefined]) {
    const manifest = {
      schema: 3, minRuntime: 5, dataVersion: 1, ui: { entry: 'index.html' }, permissions: [],
      modules: [{ id: 'text', type: 'dex', mode: 'oneshot', entry: 'local.plugin.Main', abi: 1, actionProtocol: protocol }],
      actions: ['count', 'upper'].map(id => ({ id, module: 'text', description: id })),
    }
    assert.equal(validateSchema3(manifest), protocol === 'json-v1')
    const project = await createProject({ manifest })
    try {
      const { bundle } = await loadPlugin(project.dir)
      assert.deepEqual(JSON.parse(await bundle()), { op: 'open', id: 'dsh-go-dex-test' })
    } finally {
      await project.cleanup()
    }
  }
})

test('managed launcher sends only open id regardless of draft module or permission changes and rejects invalid pkg.name', async () => {
  const manifest = {
    schema: 3,
    minRuntime: 4,
    ui: { entry: 'index.html' },
    dataVersion: 1,
    permissions: ['microphone', 'futurePermission'],
    modules: [{ id: 'display', type: 'dex', mode: 'oneshot', entry: 'local.plugin.Main', abi: 1 }],
  }
  for (const phonehw of [manifest, { ...manifest, permissions: [], title: '   ' }, { schema: 2, draftExtra: true }]) {
    const project = await createProject({ manifest: phonehw })
    try {
      assert.deepEqual(JSON.parse(await (await loadPlugin(project.dir)).bundle()), { op: 'open', id: 'dsh-go-dex-test' })
    } finally {
      await project.cleanup()
    }
  }
  for (const badName of ['BadName', '../bad', '', 123]) {
    const project = await createProject({ manifest: { schema: 3 } })
    try {
      await writeFile(join(project.dir, 'package.json'), JSON.stringify({
        name: badName, type: 'module', phonehw: { schema: 3 },
      }), 'utf8')
      await assert.rejects((await loadPlugin(project.dir)).bundle(), /app id|Invalid/i)
    } finally {
      await project.cleanup()
    }
  }
})

test('rejects unsupported legacy schema 1 manifest fields before dispatch', async () => {
  for (const change of [{mode:'session'}, {permissions:['camera']},
    {backend:{...dexManifest.backend, abi:2}}, {backend:{...dexManifest.backend, entry:'../Main'}}]) {
    const project = await createProject({ manifest: {...dexManifest, ...change} })
    try {
      const { bundle } = await loadPlugin(project.dir)
      await assert.rejects(bundle(), /manifest/)
    } finally {
      await project.cleanup()
    }
  }
})

async function createProject({ files = {}, dex = makeDex(), so, legacy = false, manifest = dexManifest } = {}) {
  const dir = await mkdtemp(join(tmpdir(), 'phonehw-dex-test-'))
  const packageJson = { name: 'dsh-go-dex-test', type: 'module' }
  if (!legacy) packageJson.phonehw = manifest

  await copyFile(join(assetDir, 'index.mjs'), join(dir, 'index.mjs'))
  await writeFile(join(dir, 'package.json'), JSON.stringify(packageJson), 'utf8')
  await writeFile(join(dir, 'index.html'), files['index.html'] ?? '<main>test page</main>', 'utf8')
  await writeFile(join(dir, 'style.css'), files['style.css'] ?? 'body { color: teal }', 'utf8')
  await writeFile(join(dir, 'ui.js'), files['ui.js'] ?? 'document.body.dataset.ready = "yes"', 'utf8')
  if (so) await writeFile(join(dir, 'backend.so'), so)
  else await writeFile(join(dir, 'backend.dex'), dex)

  return {
    dir,
    dex,
    cleanup: () => rm(dir, { recursive: true, force: true }),
  }
}

async function loadPlugin(dir) {
  const entry = pathToFileURL(join(dir, 'index.mjs')).href
  return import(`${entry}?test=${Math.random()}`)
}

function makeDex() {
  const dex = Buffer.alloc(0x70)
  dex.write('dex\n035\0', 0, 'ascii')
  dex.writeUInt32LE(dex.length, 32)
  dex.writeUInt32LE(0x70, 36)
  dex.writeUInt32LE(0x12345678, 40)
  return dex
}

function makeArm64Elf() {
  const so = Buffer.alloc(64)
  so.writeUInt32LE(0x464c457f, 0)
  so[4] = 2
  so.writeUInt16LE(3, 16)
  so.writeUInt16LE(183, 18)
  return so
}

const dexManifest = {
  schema: 1,
  ui: { entry: 'index.html' },
  backend: { type: 'dex', entry: 'local.plugin.Main', abi: 1 },
  mode: 'oneshot',
  permissions: [],
}
