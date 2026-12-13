import test from 'node:test'
import assert from 'node:assert/strict'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { join, resolve } from 'node:path'
import { setImmediate } from 'node:timers/promises'
import { mkdtemp, mkdir, writeFile, rm } from 'node:fs/promises'
import { apply } from '../skills/phonehw-native/hub/index.mjs'
import { agent } from '../skills/phonehw-native/scripts/agent.mjs'

const scope = { sessionId: 'one' }
const app = {
  id: 'reader', title: '本地阅读', current: '2.0.0', previous: '1.0.0',
  versions: { '1.0.0': 'a', '2.0.0': 'b' }, revision: 4, archived: false, retainsDataOnUninstall: true, aiOps: ['search'],
}
const item = (view, name) => {
  const entry = view.children.flatMap(c => c.items ?? []).find(i => (i.label ?? i.title) === name)
  assert.ok(entry, 'missing ' + name)
  return entry.action.args
}

function setup(apps = [app], run = () => ({ opened: true, version: app.current }), options = {}) {
  const calls = []
  const send = async (body, signal) => {
    calls.push(body)
    if (body.op === 'list') return { apps: apps.filter(a => a.current || a.error), retained: apps.filter(a => a.retained) }
    if (body.op === 'status') { if (api.pauseStatus) await api.pauseStatus(); return apps.find(a => a.id === body.id) }
    const result = await run(body, signal)
    if (!options.rawReplies && result && !result.error && ['archive', 'uninstall', 'clearData', 'gc'].includes(body.op)) {
      const increment = body.op !== 'gc' || (result.versions?.length + result.imports?.length > 0) ? 1 : 0
      return { id: body.id, revision: body.expectedRevision + increment, ...result }
    }
    return result
  }
  const api = {}
  const ctx = { dshGo: {
    strip: (_, handler) => { api.strip = handler },
    panel: (_, panel) => { api.panel = panel },
  } }
  apply({ inject: (_, callback) => callback(ctx) }, { send, ...options })
  const show = () => api.panel.view(scope)
  const tap = async (value, target = scope) => {
    const response = await api.panel.actions.tap(target, { value })
    return response.pending ? response.result(new AbortController().signal) : response
  }
  return { calls, send, show, tap, rawTap: value => api.panel.actions.tap(scope, { value }), set pauseStatus(fn) { api.pauseStatus = fn }, strip: api.strip, click: async name => tap(item(await show(), name)) }
}

test('catalog refreshes without re-registering plugins and hides archived tools from agent discovery', async () => {
  const apps = [{ ...app, archived: true }]
  const h = setup(apps)
  const request = async () => JSON.stringify({ apps })
  assert.equal((await agent(['find'], request)).result.length, 0)
  assert.equal((await agent(['find-archived'], request)).result[0].id, app.id)
  assert.doesNotMatch(JSON.stringify(await h.show()), /本地阅读/)
  for (let n = 0; n < 11; n++) apps.push({ ...app, id: 'app-' + n, title: 'Tool ' + n })
  assert.equal((await h.show()).children.find(c => c.type === 'list').items.length, 10)
  await h.click('下一页')
  assert.equal((await h.show()).children.find(c => c.type === 'list').items.length, 1)
  await h.click('已归档')
  await h.click(app.title)
  assert.ok(item(await h.show(), '恢复'))
})

test('AI gestures only insert a draft, open uses a revision, and stale or cross-session taps are inert', async () => {
  const h = setup()
  await h.click(app.title)
  const action = item(await h.show(), '打开')
  await h.tap(action, { sessionId: 'other' })
  assert.match((await h.click('问 AI')).insert, /reader.*2\.0\.0/)
  assert.match((await h.click('让 AI 修改')).insert, /请修改/)
  await h.tap(action)
  assert.ok(h.calls.every(c => ['list', 'status'].includes(c.op)))
  await h.click('打开')
  assert.deepEqual(h.calls.at(-1), { op: 'open', id: app.id, expectedRevision: 4 })
})

test('rollback and uninstall only run after confirmation, once, for the selected revision', async () => {
  for (const [name, body, reply] of [
    ['回滚', { op: 'rollback', version: app.previous }, { opened: true, version: app.previous }],
    ['卸载', { op: 'uninstall', version: app.current, confirm: app.id }, { uninstalled: true, retained: true }],
  ]) {
    const h = setup([app], () => reply)
    await h.click(app.title)
    await h.click(name)
    await h.click('取消')
    await h.click(name)
    const confirm = item(await h.show(), '确认' + name)
    assert.ok(!h.calls.some(c => c.op === body.op))
    await Promise.all([h.tap(confirm), h.tap(confirm)])
    await h.tap(confirm)
    assert.deepEqual(h.calls.filter(c => c.op === body.op), [{ ...body, id: app.id, expectedRevision: 4 }])
  }
})

test('a changed revision cancels confirmation and a busy host never reports success', async () => {
  const installed = { ...app }
  const h = setup([installed], () => ({ error: 'app_busy' }))
  await h.click(app.title)
  await h.click('卸载')
  installed.revision++
  assert.doesNotMatch(JSON.stringify(await h.show()), /确认卸载/)
  await h.click('返回列表')
  await h.click(app.title)
  await h.click('卸载')
  assert.match((await h.click('确认卸载')).toast, /正在使用/)
})

test('archive refreshes subscribed strips, stopping the feed detaches it', async () => {
  const installed = { ...app }
  const h = setup([installed], body => {
    assert.deepEqual(body, { op: 'archive', id: app.id, expectedRevision: 4, archived: true })
    installed.archived = true
    return { archived: true }
  })
  const events = []
  const stop = h.strip(scope, data => events.push(data.text))
  await setImmediate()
  await h.click(app.title)
  assert.equal((await h.click('归档')).toast, '已归档')
  await setImmediate()
  stop()
  assert.deepEqual(events, ['工具 1', '工具 0'])
})

const kit = process.env.DSH_KIT_DIR
test('DSH automatically re-reads the live panel after a confirmed uninstall without another tap', { skip: !kit }, async () => {
  const { createTestHost } = await import(pathToFileURL(resolve(kit, 'lib/testing.js')).href)
  const { checkView } = await import(pathToFileURL(resolve(kit, 'lib/view-check.js')).href)
  for (const wipe of [false, true]) {
    const host = createTestHost({ dir: fileURLToPath(new URL('../skills/phonehw-native/hub/', import.meta.url)) })
    const apps = [{ ...app, supportsClearDataOnUninstall: true }]
    const h = setup(apps, body => {
      assert.equal(body.op, 'uninstall')
      assert.equal(body.clearData === true, wipe)
      apps.splice(0)
      if (!wipe) apps.push({ id: app.id, retained: true, revision: 5 })
      return { uninstalled: true, retained: !wipe, cleared: wipe }
    })
    apply(host.ctx, { send: h.send })
    const feed = host.subscribe('library', scope)
    await feed.settled
    const render = async () => {
      const { view } = await host.view('library', scope)
      assert.deepEqual(checkView(view).issues, [])
      return view
    }
    const tap = (view, name) => host.invoke('library', { scope, surface: 'panel', action: 'tap', value: item(view, name) })
    await tap(await render(), app.title)
    await tap(await render(), '卸载')
    const confirmation = await render()
    const before = feed.stale
    const op = await tap(confirmation, wipe ? '卸载并清数据' : '确认卸载')
    const result = await op.settled
    assert.equal(result.issues, undefined)
    assert.deepEqual(result.effects.map(e => e.type), ['toast'])
    assert.equal(feed.stale, before + 1, 'a deferred toast does not refresh the panel')
    const list = await render()
    assert.doesNotMatch(JSON.stringify(list), /确认卸载|卸载并清数据/)
    await tap(list, '保留数据')
    assert.equal(JSON.stringify(await render()).includes(app.id), !wipe)
    feed.stop()
  }
})

test('upstream DSH kit renders the panel and normalizes real tap effects', { skip: !kit }, async () => {
  const load = file => import(pathToFileURL(resolve(kit, 'lib', file)).href)
  const { createTestHost } = await load('testing.js')
  const { checkView } = await load('view-check.js')
  const host = createTestHost({ dir: fileURLToPath(new URL('../skills/phonehw-native/hub/', import.meta.url)) })
  apply(host.ctx, { send: setup().send })
  const feed = host.subscribe('status', scope)
  await feed.settled
  await setImmediate()
  assert.equal(feed.data.text, '工具 1')
  feed.stop()
  for (const [name, effect] of [[app.title, 'refresh'], ['问 AI', 'insert'], ['卸载', 'refresh'], ['取消', 'refresh']]) {
    const { view } = await host.view('library', scope)
    const checked = checkView(view)
    assert.deepEqual(checked.issues, [])
    const result = await host.invoke('library', { scope, surface: 'panel', action: 'tap', value: item(view, name) })
    assert.deepEqual(result.issues, [])
    assert.equal(result.effects[0].type, effect)
  }
})

test('busy tools take priority on the strip and do not offer uninstall', async () => {
  const h = setup([{ ...app, busy: true }])
  const events = []
  const stop = h.strip(scope, value => events.push(value.text))
  await setImmediate()
  stop()
  assert.deepEqual(events, ['使用中 · 本地阅读'])
  await h.click(app.title)
  assert.doesNotMatch(JSON.stringify(await h.show()), /"label":"卸载"/)
})

test('legacy hosts cannot accidentally delete data through the new uninstall button', async () => {
  const h = setup([{ ...app, retainsDataOnUninstall: undefined }])
  await h.click(app.title)
  assert.doesNotMatch(JSON.stringify(await h.show()), /"label":"卸载"/)
})

test('retained data is separate from installed apps and requires a second explicit confirmation', async () => {
  const saved = { id: app.id, revision: 5, retained: true }
  const h = setup([saved], () => ({ cleared: true }))
  assert.doesNotMatch(JSON.stringify(await h.show()), /reader/)
  await h.click('保留数据')
  await h.click(saved.id)
  assert.doesNotMatch(JSON.stringify(await h.show()), /"label":"打开"/)
  await h.click('清除数据')
  await h.click('取消')
  assert.ok(!h.calls.some(c => c.op === 'clearData'))
  await h.click('清除数据')
  const view = await h.show()
  assert.match(JSON.stringify(view), /无法撤销/)
  const confirm = item(view, '确认清除数据')
  assert.match((await h.tap(confirm)).toast, /已清除/)
  await h.tap(confirm)
  assert.deepEqual(h.calls.filter(c => c.op === 'clearData'), [
    { op: 'clearData', id: app.id, expectedRevision: 5, confirm: app.id },
  ])
})

test('reinstallation closes an outstanding data removal confirmation', async () => {
  const apps = [{ id: app.id, revision: 5, retained: true }]
  const h = setup(apps)
  await h.click('保留数据')
  await h.click(app.id)
  await h.click('清除数据')
  const confirm = item(await h.show(), '确认清除数据')
  apps[0] = { ...app, revision: 6 }
  assert.doesNotMatch(JSON.stringify(await h.show()), /确认清除数据/)
  await h.tap(confirm)
  assert.ok(!h.calls.some(c => c.op === 'clearData'))
})

test('upstream DSH wait budget covers slow rollback, cancelling open cannot replay the old tap', { skip: !kit }, async () => {
  const { createTestHost } = await import(pathToFileURL(resolve(kit, 'lib/testing.js')).href)
  const host = createTestHost({ dir: fileURLToPath(new URL('../skills/phonehw-native/hub/', import.meta.url)) })
  const h = setup([app], (body, signal) => new Promise(resolveWork => {
    if (body.op === 'rollback') setTimeout(() => resolveWork({ opened: true, version: app.previous }), 3100)
    else signal.addEventListener('abort', () => resolveWork({ error: 'offline' }), { once: true })
  }))
  apply(host.ctx, { send: h.send })
  const value = async name => item((await host.view('library', scope)).view, name)
  const invoke = value => host.invoke('library', { scope, surface: 'panel', action: 'tap', value })
  await invoke(await value(app.title))
  const open = await value('打开')
  const first = await invoke(open)
  assert.ok(first.pending.timeoutMs > 5500)
  first.cancel()
  assert.equal((await first.settled).reason, 'cancelled')
  await setImmediate()
  await invoke(open)
  assert.equal(h.calls.filter(c => c.op === 'open').length, 1)
  await invoke(await value('回滚'))
  const confirm = await value('确认回滚')
  const result = await invoke(confirm)
  assert.ok(result.pending.timeoutMs > 5500)
  const settled = await result.settled
  assert.equal(settled.t, 'done')
  assert.deepEqual(settled.effects, [{ type: 'toast', text: '已回滚至 ' + app.previous }])
  assert.equal(settled.issues, undefined)
  await invoke(confirm)
  assert.equal(h.calls.filter(c => c.op === 'rollback').length, 1)
})

test('hub displays storage info, supports one-step uninstall with clearData, and cleans old versions via gc', async () => {
  const rich = {
    ...app,
    supportsClearDataOnUninstall: true,
    storageBytes: 512000,
    codeBytes: 400000,
    dataBytes: 112000,
    reclaimableVersions: 2,
    reclaimableImports: 0,
    reclaimableBytes: 128000,
  }
  const h = setup([rich], body => {
    if (body.op === 'gc') return { apply: true, versions: ['0.1.0', '0.2.0'], imports: [], reclaimedBytes: 128000, revision: 5 }
    if (body.op === 'uninstall' && body.clearData) return { uninstalled: true, retained: false, cleared: true, freedBytes: 512000, revision: 5 }
    return { opened: true, version: rich.current }
  })
  await h.click(rich.title)
  const detail = JSON.stringify(await h.show())
  assert.match(detail, /本机占用/)
  assert.match(detail, /清理旧版本/)
  await h.click('清理旧版本')
  const gcReply = await h.click('确认清理旧版本')
  assert.match(gcReply.toast, /已清理 2 项.*释放/)
  assert.deepEqual(h.calls.filter(c => c.op === 'gc'), [{ op: 'gc', apply: true, id: rich.id, expectedRevision: 4 }])

  await h.click(rich.title)
  await h.click('卸载')
  const confirmView = await h.show()
  const keepToken = item(confirmView, '确认卸载')
  const wipeToken = item(confirmView, '卸载并清数据')
  const wipeReply = await h.tap(wipeToken)
  assert.match(wipeReply.toast, /已卸载并清除本机数据.*释放/)
  // Sibling confirm button on the stale screen must be revoked once either confirm button is tapped.
  const staleReply = await h.tap(keepToken)
  assert.equal(staleReply.refresh, true)
  assert.match(staleReply.toast, /列表已变化/)
  assert.deepEqual(h.calls.filter(c => c.op === 'uninstall'), [
    { op: 'uninstall', version: rich.current, confirm: rich.id, clearData: true, id: rich.id, expectedRevision: 4 },
  ])
})

test('hub surfaces damaged apps with recovery guidance and counts them as errors on the strip', async () => {
  const broken = { id: 'broken-tool', archived: false, error: 'damaged_app', storageBytes: 4096 }
  const h = setup([app, broken])
  const events = []
  const stop = h.strip(scope, data => events.push(data.text))
  await setImmediate()
  stop()
  assert.deepEqual(events, ['工具 2 · 有错误记录 1'])
  const listView = await h.show()
  assert.match(JSON.stringify(listView), /broken-tool.*清单损坏/)
  await h.click('broken-tool')
  const detail = JSON.stringify(await h.show())
  assert.match(detail, /状态异常/)
  assert.match(detail, /我的应用/)
})

test('clear-on-uninstall requires the distinct host capability', async () => {
  for (const [capability, available] of [[undefined, false], [false, false], [true, true]]) {
    const h = setup([{ ...app, supportsClearDataOnUninstall: capability }])
    await h.click(app.title)
    await h.click('卸载')
    assert.equal(JSON.stringify(await h.show()).includes('"label":"卸载并清数据"'), available)
  }
})

test('a deferred result is consumed once, including before abort and after refresh or cancel', async () => {
  for (const scenario of ['repeat', 'abort', 'refresh', 'cancel', 'expired']) {
    const h = setup([app], () => ({ uninstalled: true, retained: true }))
    await h.click(app.title)
    await h.click('卸载')
    const view = await h.show()
    const confirm = item(view, '确认卸载')
    const effect = await h.rawTap(confirm)
    if (scenario === 'refresh' || scenario === 'cancel') await h.rawTap(item(view, scenario === 'refresh' ? '刷新' : '取消'))
    const controller = new AbortController()
    if (scenario === 'abort') controller.abort()
    const now = Date.now
    if (scenario === 'expired') Date.now = () => now() + 61000
    try {
      await effect.result(controller.signal)
      await effect.result(new AbortController().signal)
    } finally { Date.now = now }
    assert.equal(h.calls.filter(c => c.op === 'uninstall').length, scenario === 'repeat' ? 1 : 0, scenario)
  }
})

test('a stale concurrent view cannot replace the callbacks of the latest view', async () => {
  const h = setup()
  await h.click(app.title)
  let release
  h.pauseStatus = () => new Promise(resolve => { release = resolve })
  const oldView = h.show()
  await setImmediate()
  h.pauseStatus = null
  const latest = await h.show()
  release()
  await oldView
  assert.ok((await h.rawTap(item(latest, '卸载'))).refresh)
})

test('contradictory and non-boolean operation results never report success', async () => {
  for (const reply of [{ uninstalled: true, retained: true, cleared: true }, { uninstalled: true, retained: 1 }, { uninstalled: 1, retained: true }]) {
    const h = setup([app], () => reply)
    await h.click(app.title)
    await h.click('卸载')
    assert.match((await h.click('确认卸载')).toast, /未确认/)
  }
})

test('damaged detail refresh rechecks the catalog and strip counts damaged active apps', async () => {
  const apps = [{ id: 'broken-tool', archived: false, error: 'damaged_app' }]
  const h = setup(apps)
  const events = []
  const stop = h.strip(scope, data => events.push(data.text))
  await setImmediate()
  stop()
  assert.equal(events[0], '工具 1 · 有错误记录 1')
  await h.click('broken-tool')
  const damagedView = await h.show()
  await h.rawTap(item(damagedView, '刷新'))
  assert.match(JSON.stringify(await h.show()), /状态异常/)
  assert.ok(!h.calls.some(c => c.op === 'status'))
  apps[0] = { ...app, id: 'broken-tool' }
  await h.click('刷新')
  assert.match(JSON.stringify(await h.show()), /"label":"打开"/)
})

test('catalog shows Android storage summary and retained data management', async () => {
  const h = setup([{ ...app, storageBytes: 2048, reclaimableBytes: 1024 }, { id: 'saved', revision: 1, retained: true, dataBytes: 512, storageBytes: 512 }])
  const view = JSON.stringify(await h.show())
  assert.match(view, /Android.*占用.*2\.5 KB/)
  assert.match(view, /可回收旧版本.*1\.0 KB/)
  assert.match(view, /保留数据/)
  await h.click('存储管理')
  const storageView = JSON.stringify(await h.show())
  assert.match(storageView, /Ubuntu.*源码/)
  assert.match(storageView, /独立 DSH/)
})

test('rendering after confirmation cannot recreate the pending confirmation', async () => {
  const h = setup([app], () => ({ uninstalled: true, retained: true }))
  await h.click(app.title)
  await h.click('卸载')
  const effect = await h.rawTap(item(await h.show(), '确认卸载'))
  assert.doesNotMatch(JSON.stringify(await h.show()), /确认卸载/)
  await effect.result(new AbortController().signal)
  assert.equal(h.calls.filter(c => c.op === 'uninstall').length, 0)
})

test('storage totals identify incomplete fields instead of claiming an exact total', async () => {
  const h = setup([{ ...app, storageBytes: 2048 }, { id: 'missing', current: '1', revision: 1, archived: false }])
  const view = JSON.stringify(await h.show())
  assert.match(view, /占用 · 至少 2\.0 KB/)
  assert.match(view, /可回收旧版本 至少 0 B/)
})

test('Ubuntu inventory runs on demand and refresh shows its independent project summary', async () => {
  const root = await mkdtemp(join(process.cwd(), '.hub-inventory-'))
  try {
    await mkdir(join(root, 'apps', 'orphan'), { recursive: true })
    await mkdir(join(root, '.dsh', 'profiles', 'web'), { recursive: true })
    await writeFile(join(root, '.dsh', 'profiles', 'web', 'package.json'), JSON.stringify({ dependencies: {} }))
    await writeFile(join(root, 'apps', 'orphan', 'package.json'), JSON.stringify({ name: 'orphan', phonehw: { schema: 3 } }))
    const { inventory } = await import('../skills/phonehw-native/scripts/library.mjs')
    const paths = { roots: [join(root, 'apps')], profile: join(root, '.dsh', 'profiles', 'web'), hub: join(root, 'hub') }
    const h = setup(undefined, undefined, { scan: catalog => inventory(catalog, paths) })
    await h.click('存储管理')
    const view = await h.show()
    assert.doesNotMatch(JSON.stringify(view), /Ubuntu 源码盘点 ·/)
    const effect = await h.rawTap(item(view, '盘点 Ubuntu 源码'))
    assert.ok(effect.pending.timeoutMs > 1200)
    assert.match((await effect.result(new AbortController().signal)).toast, /盘点完成/)
    assert.match((await effect.result(new AbortController().signal)).toast, /重新选择/)
    const result = JSON.stringify(await h.show())
    assert.match(result, /Ubuntu 源码盘点 · 1 个工程/)
    assert.match(result, /孤立工程 1/)
    assert.match((await h.click('让 AI 盘点')).insert, /Ubuntu.*旧版独立 DSH/)
  } finally {
    await rm(root, { recursive: true, force: true })
  }
})

test('management replies verify identity and exact revision while retaining legacy compatibility', async () => {
  for (const [capability, reply, success] of [
    [true, { id: 'reader', revision: 5 }, true],
    [true, { id: 'other', revision: 5 }, false],
    [true, { revision: 5 }, false],
    [true, { id: 'reader', revision: 4 }, false],
    [true, { id: 'reader', revision: 6 }, false],
    [false, { revision: 5 }, true],
    [false, { id: 'other', revision: 5 }, false],
  ]) {
    const h = setup([{ ...app, supportsClearDataOnUninstall: capability }], () => ({ uninstalled: true, retained: true, ...reply }), { rawReplies: true })
    await h.click(app.title)
    await h.click('卸载')
    assert.match((await h.click('确认卸载')).toast, success ? /已卸载/ : /未确认/)
  }
})

test('archive, retained-data removal, and gc verify returned id and revision', async () => {
  for (const op of ['archive', 'clearData', 'gc']) {
    for (const wrong of ['id', 'revision']) {
      const record = op === 'clearData'
        ? { id: app.id, revision: 4, retained: true, supportsClearDataOnUninstall: true }
        : { ...app, supportsClearDataOnUninstall: true, reclaimableVersions: 1 }
      const reply = op === 'archive' ? { archived: true } : op === 'clearData' ? { cleared: true } : { apply: true, versions: ['1.0.0'], imports: [] }
      const h = setup([record], () => ({ ...reply, id: wrong === 'id' ? 'other' : app.id, revision: wrong === 'revision' ? 4 : 5 }), { rawReplies: true })
      if (op === 'clearData') await h.click('保留数据')
      await h.click(op === 'clearData' ? app.id : app.title)
      if (op !== 'archive') await h.click(op === 'gc' ? '清理旧版本' : '清除数据')
      const result = await h.click(op === 'archive' ? '归档' : op === 'gc' ? '确认清理旧版本' : '确认清除数据')
      assert.match(result.toast, /未确认/, op + ' ' + wrong)
    }
  }
})

test('inventory excludes registered and unknown projects from the orphan count', async () => {
  const h = setup(undefined, undefined, { scan: async () => ({ incomplete: true, projects: [
    { installed: false, retained: false, registered: true, bytes: 3 },
    { installed: false, retained: false, registered: null, bytes: null },
    { installed: false, retained: false, registered: false, bytes: 4, orphaned: true, staleLink: true },
  ] }) })
  await h.click('存储管理')
  await h.click('盘点 Ubuntu 源码')
  const result = JSON.stringify(await h.show())
  assert.match(result, /至少 7 B/)
  assert.match(result, /孤立工程 1/)
  assert.match(result, /已注册独立入口 1/)
  assert.match(result, /结果不完整/)
  assert.match(result, /重新加载/)
  await h.click('返回列表')
  await h.click('存储管理')
  assert.doesNotMatch(JSON.stringify(await h.show()), /孤立工程 1/)
})

test('negative status flags override a superficially successful uninstall receipt', async () => {
  const h = setup([app], () => ({ ok: false, uninstalled: true, retained: true }))
  await h.click(app.title)
  await h.click('卸载')
  assert.match((await h.click('确认卸载')).toast, /未确认/)
})

test('DSH action groups, pending labels and toasts fit the limits including concurrent wipe taps', async () => {
  const h = setup([{ ...app, supportsClearDataOnUninstall: true, reclaimableVersions: 1 }],
    () => ({ uninstalled: true, cleared: true, retained: false, freedBytes: Number.MAX_SAFE_INTEGER }))
  const checked = async () => {
    const view = await h.show()
    for (const group of view.children.filter(c => c.type === 'actions')) assert.ok(group.items.length <= 4)
    return view
  }
  await h.rawTap(item(await checked(), '存储管理'))
  await h.rawTap(item(await checked(), '返回列表'))
  await h.rawTap(item(await checked(), app.title))
  await h.rawTap(item(await checked(), '卸载'))
  const view = await checked()
  const [wipe, keep] = await Promise.all(['卸载并清数据', '确认卸载'].map(k => h.rawTap(item(view, k))))
  assert.ok(wipe.pending.label.length <= 16)
  assert.ok(!keep.pending && keep.toast.length <= 40)
  const result = await wipe.result(new AbortController().signal)
  assert.match(result.toast, /已卸载并清除/)
  assert.ok(result.toast.length <= 40)
  assert.equal(h.calls.filter(c => c.op === 'uninstall').length, 1)
})

test('cancel before a pending wipe starts never sends it even when a render is delayed', async () => {
  const h = setup([{ ...app, supportsClearDataOnUninstall: true }])
  await h.click(app.title)
  await h.click('卸载')
  const view = await h.show()
  const wipe = await h.rawTap(item(view, '卸载并清数据'))
  await h.rawTap(item(view, '取消'))
  await wipe.result(new AbortController().signal)
  assert.equal(h.calls.filter(c => c.op === 'uninstall').length, 0)
})

test('first visit offers editable offline examples without publishing or sending anything', async () => {
  const h = setup([])
  const view = await h.show()
  assert.doesNotMatch(JSON.stringify(view), /可回收旧版本/)
  assert.match((await h.click('离线计数器')).insert, /计数器.*清零/)
  assert.match((await h.click('待办清单')).insert, /待办.*本机/)
  assert.ok(h.calls.every(c => c.op === 'list'))
  await h.click('已归档')
  assert.doesNotMatch(JSON.stringify(await h.show()), /离线计数器/)
  const existing = setup([{ ...app, archived: true }])
  assert.doesNotMatch(JSON.stringify(await existing.show()), /离线计数器/)
})
