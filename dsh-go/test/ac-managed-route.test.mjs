import assert from 'node:assert/strict'
import { chmod, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { delimiter, dirname, join, resolve } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { Readable } from 'node:stream'
import { test } from 'node:test'

const PKG = 'dsh-go-ac-remote'
const TOOL_ID = 'remote'
const SUCCESS_TOAST = '已打开空调遥控器'

test('composer tool registration invokes PhoneHW to open the AC remote', { skip: !process.env.DSH_BRIDGE_DIR }, async () => {
  const bridgeDir = process.env.DSH_BRIDGE_DIR
  assert.ok(bridgeDir, 'Set DSH_BRIDGE_DIR to the upstream dsh-go-bridge package root')

  const root = fileURLToPath(new URL('..', import.meta.url))
  const pluginEntry = join(root, 'ac-remote', 'index.mjs')
  const importBridge = (name) => import(pathToFileURL(resolve(bridgeDir, 'lib', 'native', name)).href)
  const [{ NativeCore }, { createNativeRoutes }, { LIMITS }, { normalize }] = await Promise.all([
    importBridge('core.js'),
    importBridge('routes.js'),
    importBridge('limits.js'),
    importBridge('effects.js'),
  ])

  const bridgeContext = {
    get(name) {
      if (name === 'loader') return loader
      return undefined
    },
    logger: { warn() {} },
  }
  const fiber = { uid: `ac-remote-test-${process.pid}` }
  const entry = {
    options: { name: pathToFileURL(pluginEntry).href },
    parent: { tree: { ctx: { baseUrl: pathToFileURL(pluginEntry).href } } },
    fiber,
  }
  fiber.entry = entry
  const loader = { entries: () => [entry] }
  const core = new NativeCore(bridgeContext, LIMITS, 'test')
  const routes = createNativeRoutes(core)
  const disposers = []
  const pluginContext = {
    fiber,
    effect(effect) {
      const dispose = effect()
      if (typeof dispose === 'function') disposers.push(dispose)
      return dispose
    },
  }
  const dshGo = Object.create(core.service)
  dshGo.ctx = pluginContext
  pluginContext.dshGo = dshGo

  let tempDir
  const previousCli = process.env.PHONEHW_CLI
  const previousPath = process.env.PATH
  let stubCapture

  try {
    const { apply } = await import(pathToFileURL(pluginEntry).href)
    apply({
      inject(services, callback) {
        assert.deepEqual(services, ['dshGo'])
        callback(pluginContext)
      },
    })

    assert.ok(core.registration(PKG, 'handlers', TOOL_ID), 'apply(ctx) must register the remote handler')

    if (previousCli) {
      // An explicitly supplied command is the real phonehw CLI (or its caller-provided equivalent).
      process.env.PHONEHW_CLI = previousCli
    } else {
      // Keep the test safe to run without PhoneHW installed; this executable records the exact CLI request.
      tempDir = await mkdtemp(join(tmpdir(), 'dsh-go-ac-remote-'))
      stubCapture = join(tempDir, 'phonehw-call.json')
      const stubPath = join(tempDir, 'phonehw-test-stub.mjs')
      const stubSource = `#!/usr/bin/env node\nimport { writeFile } from 'node:fs/promises'\nawait writeFile(${JSON.stringify(stubCapture)}, JSON.stringify(process.argv.slice(2)))\nprocess.stdout.write(JSON.stringify({ opened: true }))\n`
      await writeFile(stubPath, stubSource, 'utf8')
      await chmod(stubPath, 0o755)
      process.env.PHONEHW_CLI = stubPath
      // The shebang resolves Node through PATH even when the test runner was started by absolute path.
      process.env.PATH = [dirname(process.execPath), previousPath].filter(Boolean).join(delimiter)
    }

    const contributions = await dispatch(routes, 'GET', '/dsh-go/v1/contributions?v=1&app=0.2.1')
    const plugin = contributions.plugins.find((candidate) => candidate.pkg === PKG)
    assert.ok(plugin, `${PKG} must be discovered from its package manifest`)
    assert.equal(plugin.state, 'ok')
    assert.deepEqual(plugin.contributes['composer.tools'].map(({ id }) => id), [TOOL_ID])
    assert.equal(plugin.contributes['composer.tools'][0].ready, true)

    const invoked = await dispatch(routes, 'POST', '/dsh-go/v1/invoke', {
      v: 1,
      pkg: PKG,
      id: TOOL_ID,
      surface: 'composer.tools',
    })
    assert.deepEqual(invoked.effects, normalize({ toast: SUCCESS_TOAST }, { panels: new Set() }).effects)
    assert.equal(invoked.effects[0]?.text, SUCCESS_TOAST)

    if (stubCapture) {
      const args = JSON.parse(await readFile(stubCapture, 'utf8'))
      assert.deepEqual(args.slice(0, 4), ['request', 'POST', '/v1/ui/open', '--input-json'])
      const page = JSON.parse(args[4])
      assert.deepEqual(page, {id:PKG, op:'open'})
    }
  } finally {
    for (const dispose of disposers.reverse()) dispose()
    routes.dispose()
    core.dispose()
    if (previousCli === undefined) delete process.env.PHONEHW_CLI
    else process.env.PHONEHW_CLI = previousCli
    if (previousPath === undefined) delete process.env.PATH
    else process.env.PATH = previousPath
    if (tempDir) await rm(tempDir, { recursive: true, force: true })
  }
})

async function dispatch(routes, method, path, body) {
  const url = new URL(path, 'http://dsh-go-native.test')
  const req = Readable.from(body === undefined ? [] : [Buffer.from(JSON.stringify(body))])
  req.method = method
  req.headers = body === undefined ? {} : { 'content-type': 'application/json' }

  const res = {
    headersSent: false,
    writeHead(status, headers) {
      this.statusCode = status
      this.headers = headers
      this.headersSent = true
      return this
    },
    end(chunk) {
      this.body = chunk === undefined ? '' : String(chunk)
      this.writableEnded = true
    },
    destroy() {
      this.destroyed = true
    },
  }

  const handled = await routes.handle(req, res, url.pathname, url)
  assert.equal(handled, true, `native route should handle ${method} ${url.pathname}`)
  assert.equal(res.statusCode, 200, res.body)
  return res.body === '' ? undefined : JSON.parse(res.body)
}
