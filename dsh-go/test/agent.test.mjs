import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { agent } from '../skills/phonehw-native/scripts/agent.mjs'

const info = {
  runtime: 5, id: 'dsh-go-display', title: '屏幕模式', description: '查询刷新率',
  current: '1.2.0', actions: [{ id: 'read-display', module: 'display', description: '读显示模式' }],
  grants: ['read-display'], audit: ['private'], activation: 'private',
}
const run = ['run', info.id, 'read-display', '{}']
function host(status, action) {
  const calls = []
  async function request(raw) {
    const body = JSON.parse(raw)
    calls.push(body)
    if (body.op === 'status') return JSON.stringify(status)
    if (body.op === 'action') return JSON.stringify(await action(body))
    throw Error('unexpected call')
  }
  return { calls, request }
}

test('IR delivery exposes a recoverable ID on timeout and fails closed on unsupported hosts', async () => {
  const remote = { ...info, revision: 7, irReceipts: true, grants: ['set-temp'],
    actions: [{ id: 'set-temp', effect: 'native.ir' }] }
  const command = ['run', remote.id, 'set-temp', '24']
  const lost = host(remote, () => { throw Error('timeout') })
  const result = await agent(command, lost.request)
  assert.equal(result.status, 'unknown')
  assert.match(result.requestId, /^[a-f0-9-]{36}$/)
  assert.equal(lost.calls[1].requestId, result.requestId)
  assert.equal(lost.calls.length, 2)
  const legacy = host({ ...remote, irReceipts: false })
  assert.equal((await agent(['--request-id', result.requestId, ...command], legacy.request)).error, 'unsupported_request_id')
  assert.equal((await agent(['--request-id', '../bad', ...command], legacy.request)).error, 'invalid_request_id')
  assert.equal(legacy.calls.length, 1)
})

test('a renamed remote supplies its own relative adjustment rules and conditional action', async () => {
  const read = async path => JSON.parse(await readFile(new URL('../ac-remote/' + path, import.meta.url), 'utf8'))
  const { phonehw, version } = await read('package.json')
  const spec = await read('assets/agent.json')
  const app = { id: 'living-room', title: phonehw.title, description: spec.summary, agent: spec,
    current: version, revision: 9, runtime: 5, actions: phonehw.actions, grants: ['set-temp'],
    irReceipts: true, stateVersions: true }
  const calls = []
  const request = async raw => {
    const body = JSON.parse(raw)
    calls.push(body)
    const ref = { id: app.id, version, revision: app.revision }
    return JSON.stringify({
      list: { apps: [app] }, status: app,
      context: { ...ref, stateVersion: 4, result: { power: true, mode: 'cool', fan: 0, temp: 23 } },
      action: { ...ref, output: '{"sent":true}' },
    }[body.op])
  }
  const [{ id }] = (await agent(['find', '空调'], request)).result
  const help = await agent(['help', id], request)
  const [action] = help.result.actions
  assert.match(action.description, /17.*30.*制冷.*自动风速.*无设备回读/)
  assert.match(action.description, /power=true.*mode="cool".*fan=0.*temp.*询问/)
  assert.deepEqual(help.result.context, ['power', 'temp', 'mode', 'fan'])
  const pin = ['--at', help.version, String(help.revision)]
  const ctx = await agent([...pin, 'context', id], request)
  const result = await agent(['--request-id', 'adjust-1', '--state', String(ctx.stateVersion),
    ...pin, 'run', id, action.id, String(ctx.result.temp + 1)], request)
  assert.equal(result.status, 'sent_unconfirmed')
  assert.deepEqual(calls.at(-1), { op: 'action', id: app.id, action: 'set-temp', input: '24',
    expectedRevision: 9, version, expectedStateVersion: 4, requestId: 'adjust-1' })
})

test('find filters active apps and exposes only compact metadata', async () => {
  const reply = await agent(['find','屏幕 DISPLAY'], async raw => {
    assert.deepEqual(JSON.parse(raw), { op: 'list' })
    return JSON.stringify({ runtime: 5, apps: [info, { ...info, error: 'damaged_app' }, { id: 'other' }] })
  })
  assert.deepEqual(reply.result, [{ id: info.id, title: info.title, description: info.description, current: info.current }])
})

test('help omits audit, activation and unrelated grants; older hosts still allow explicit open', async () => {
  const help = await agent(['help', info.id], host(info).request)
  assert.equal(help.result.actions[0].granted, true)
  assert.doesNotMatch(JSON.stringify(help), /private/)
  assert.equal((await agent(run, host({ ...info, runtime: 4 }).request)).error, 'unsupported_runtime')
  const opened = await agent(['open', info.id], async raw => {
    assert.deepEqual(JSON.parse(raw), { op: 'open', id: info.id })
    return '{"opened":true}'
  })
  assert.equal(opened.status, 'completed')
  for (const reply of [{opened:false}, {opened:true, success:false}, {opened:true, error:'denied'}]) {
    assert.equal((await agent(['open', info.id], async () => JSON.stringify(reply))).status, 'failed')
  }
})

test('a missing grant or unknown action never triggers a side effect', async () => {
  const h = host({ ...info, grants: [] })
  assert.equal((await agent(run, h.request)).status, 'needs_confirm')
  assert.equal((await agent(['run', info.id, 'other'], h.request)).error, 'unknown_action')
  assert.deepEqual(h.calls.map(c => c.op), ['status','status'])
})

test('a granted action returns structured content without opening a page', async () => {
  const data = { currentMode: { refreshRateHz: 120 } }
  const h = host(info, () => ({ version: info.current, output: JSON.stringify(data) }))
  const result = await agent(run, h.request)
  assert.equal(result.status, 'completed')
  assert.deepEqual(result.result, data)
  assert.deepEqual(h.calls, [{ op: 'status', id: info.id }, { op: 'action', id: info.id, action: 'read-display', input: '{}' }])
})

test('denial, uncertain delivery and stale replies are never retried', async () => {
  for (const [status, respond] of [
    ['needs_confirm', () => ({ error: 'action_denied' })],
    ['needs_confirm', () => { throw Object.assign(Error('private'), { publicCode: 'action_denied' }) }],
    ['unknown', () => { throw Error('private') }],
    ['unknown', () => ({ version: 'stale', output: 'private' })],
    ['sent_unconfirmed', () => ({ version: info.current, output: '{"sent":true}' })],
    ['failed', () => ({ version: info.current, output: '{"ok":false}' })],
  ]) {
    const h = host(info, respond)
    const answer = await agent(run, h.request)
    assert.equal(answer.status, status)
    assert.doesNotMatch(JSON.stringify(answer), /private/)
    assert.equal(h.calls.length, 2)
  }
})

test('malformed and oversized inputs fail before contacting the host', async () => {
  const h = host(info)
  for (const args of [['open','../x'], ['run',info.id], [...run,'extra'], ['run',info.id,'x','中'.repeat(2731)]]) {
    assert.equal((await agent(args, h.request)).status, 'failed')
  }
  assert.equal(h.calls.length, 0)
})

test('inventory publishes its own discovery, context, lookup and version-bound route', async () => {
  const id = 'inventory', version = '1.2.0', revision = 7
  const route = { kind: 'inventory.item', sku: 4 }
  const target = { id, version, expectedRevision: revision }
  const app = { ...info, id, revision, indexed: true, aiOps: ['locate'], agent: {
    routes: { 'inventory.item': 'Open a part' }, context: { key: 'selection', fields: ['sku'] },
    lookup: { id: 'locate', description: 'Find parts' },
  } }
  const calls = []
  const request = async raw => {
    const body = JSON.parse(raw)
    calls.push(body)
    const result = { id, version, revision }
    return JSON.stringify({
      list: { apps: [app] }, status: app, context: { ...result, result: { sku: 4 } },
      lookup: { ...result, result: { count: 1, hits: [{ title: 'Cable', snippet: 'USB', route }] } },
      handoff: { ...result, opened: true, routeAccepted: true },
    }[body.op])
  }
  assert.equal((await agent(['find','locate'], request)).result[0].id, id)
  const help = await agent(['help', id], request)
  assert.deepEqual(help.result.context, ['sku'])
  assert.equal(help.result.actions.at(-1).available, true)
  assert.deepEqual((await agent(['context', id], request)).result, { sku: 4 })
  const hit = (await agent(['run', id, 'locate', 'USB'], request)).result.hits[0]
  assert.deepEqual(calls.at(-1), { op: 'lookup', ...target, action: 'locate', input: 'USB' })
  assert.deepEqual(hit.handoff, { ...target, route })
  const open = ref => agent(['handoff', id, JSON.stringify(ref)], request)
  for (const change of [{ id: 'other' }, { expectedRevision: 6 }, { version: '2' }, { route: { kind: 'other' } }])
    assert.equal((await open({ ...hit.handoff, ...change })).status, 'failed')
  assert.ok(!calls.some(c => c.op === 'handoff'))
  assert.equal((await open(hit.handoff)).status, 'completed')
  assert.deepEqual(calls.at(-1), { op: 'handoff', ...target, route })
  app.indexed = false
  assert.equal((await agent(['run', id, 'locate', 'USB'], request)).error, 'missing_index')
})

test('pinned agent calls reject changed activations and send the precondition with authorized actions', async () => {
  const app = { ...info, revision: 8, agent: { routes: { panel: 'Show display details' } } }
  const openRoute = { kind: 'panel', tab: 'modes' }
  const pinned = ['--at', info.current, '8', ...run]
  const h = host(app, () => ({ version: info.current, revision: 8, output: JSON.stringify({ openRoute }) }))
  const result = await agent(pinned, h.request)
  assert.deepEqual(result.presentation, { mode: 'handoff', handoff: {
    id: app.id, version: app.current, expectedRevision: 8, route: openRoute,
  } })
  assert.deepEqual(h.calls[1], { op: 'action', id: app.id, version: app.current,
    expectedRevision: 8, action: 'read-display', input: '{}' })
  app.revision++
  assert.equal((await agent(pinned, h.request)).error, 'revision_conflict')
  assert.equal(h.calls.length, 3)
  const stale = host(app, () => ({ version: app.current, revision: 8, output: 'stale' }))
  assert.equal((await agent(run, stale.request)).status, 'unknown')
  assert.equal(stale.calls.length, 2)
})

test('do not turn a module response into a false completion', async () => {
  for (const status of ['running', 'needs_confirm', 'sent_unconfirmed', 'failed', 'unknown']) {
    const h = host(info, () => ({ version: info.current, output: JSON.stringify({ status }) }))
    assert.equal((await agent(run, h.request)).status, status)
  }
})
