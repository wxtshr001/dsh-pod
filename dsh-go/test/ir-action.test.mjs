import { test } from 'node:test'
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { createInterface } from 'node:readline'
import { once } from 'node:events'
import { join } from 'node:path'
import { agent } from '../skills/phonehw-native/scripts/agent.mjs'

const { PHONEHW_TEST_CP, PHONEHW_ENCODER, JAVA_HOME } = process.env
test('real agent, AppStore and AC encoder share state without a page or physical emitter',
  { skip: !PHONEHW_TEST_CP || !PHONEHW_ENCODER, timeout: 15000 }, async () => {
    const child = spawn(JAVA_HOME ? join(JAVA_HOME, 'bin', 'java') : 'java', [
      '-ea', '-Dfile.encoding=UTF-8', '-cp', PHONEHW_TEST_CP, 'io.github.localsensorbridge.IrActionTest', PHONEHW_ENCODER,
    ], { stdio: ['pipe', 'pipe', 'inherit'] })
    const lines = createInterface({ input: child.stdout })[Symbol.asyncIterator]()
    const exit = once(child, 'exit')
    const send = async raw => {
      child.stdin.write(raw + '\n')
      const line = await lines.next()
      assert.equal(line.done, false)
      return line.value
    }
    const fixture = async body => JSON.parse(await send(JSON.stringify(body)))
    try {
      const id = 'dsh-go-ac-remote'
      const command = ['run', id, 'set-temp', '24']
      assert.equal((await agent(['find', '空调'], send)).result[0].id, id)
      assert.equal((await agent(command, send)).status, 'needs_confirm')
      const action = { op: 'action', id, action: 'set-temp', input: '24', expectedRevision: 3 }
      assert.equal((await fixture(action)).error, 'action_denied')
      await fixture({ op: 'fixtureGrant', revokeDuringEncoding: true })
      assert.equal((await agent(command, send)).status, 'needs_confirm')
      assert.equal((await fixture({ op: 'fixtureCount' })).count, 0)
      await fixture({ op: 'fixtureGrant' })
      assert.equal((await fixture({ ...action, expectedRevision: 2 })).error, 'revision_conflict')
      const before = await agent(['context', id], send)
      assert.equal(before.stateVersion, 0)
      const pinned = ['--request-id', 'turn-20261212-test', '--state', '0', '--at', before.version, '3', ...command]
      const reply = await agent(pinned, send)
      assert.equal(reply.status, 'sent_unconfirmed')
      assert.equal(reply.requestId, 'turn-20261212-test')
      assert.deepEqual((await agent(pinned, send)).result, reply.result)
      assert.deepEqual((await agent(['receipt', id, reply.requestId], send)).result, reply.result)
      assert.equal((await agent([...pinned.slice(0,-1), '25'], send)).error, 'request_id_conflict')
      assert.equal((await agent(['receipt', id, 'missing-1234'], send)).status, 'unknown')
      assert.equal(reply.result.deviceConfirmed, false)
      assert.equal(reply.result.stateSaved, true)
      assert.equal(reply.result.stateVersion, 1)
      assert.equal(reply.result.pattern, undefined)
      assert.deepEqual(reply.result.state, { power: true, temp: 24, mode: 'cool', fan: 0 })
      const context = async () => (await agent(['context', id], send)).result
      assert.deepEqual(await context(), reply.result.state)
      assert.equal((await fixture({ op: 'fixtureCount' })).count, 1)
      const pageInput = { op: 'fixturePage', input: 'coolix 1 26 1 0 0' }
      assert.equal((await fixture({ ...pageInput, expectedStateVersion: 0 })).error, 'state_conflict')
      assert.equal((await fixture({ ...pageInput, expectedStateVersion: 1 })).stateVersion, 2)
      const stale = ['--state', '1', '--at', before.version, '3', ...command]
      assert.equal((await agent(stale, send)).error, 'state_conflict')
      assert.equal((await fixture({op:'fixtureCount'})).count, 2)
      assert.equal((await agent(['context', id], send)).stateVersion, 2)
      assert.equal((await context()).temp, 26)
      await fixture({ op: 'fixturePage', input: 'coolix 1 27 1 0 1' })
      assert.equal((await context()).temp, 26)
      assert.equal((await agent(pinned, send)).result.state.temp, 24)
      assert.equal((await context()).temp, 26)
      const pair = await fixture({ op: 'fixtureConcurrent',
        request: { ...action, input: '26', requestId: 'concurrent-26', expectedStateVersion: 2 } })
      assert.equal(pair.count, 4)
      assert.equal((await agent(['context', id], send)).stateVersion, 3)
      assert.equal((await fixture({ ...action, expectedStateVersion: 2 })).error, 'state_conflict')
      await fixture({ op: 'fixtureFail' })
      assert.equal((await agent(command, send)).error, 'ir_unavailable')
      assert.equal((await context()).temp, 26)
      assert.equal((await fixture({ op: 'fixtureCount' })).count, 4)
      const uncertain = ['--request-id', 'turn-uncertain', ...command]
      assert.equal((await agent(uncertain, send)).error, 'ir_unavailable')
      assert.equal((await agent(uncertain, send)).status, 'unknown')
      assert.equal((await fixture({ op: 'fixtureCount' })).count, 4)
    } finally {
      child.stdin.end()
      assert.equal((await exit)[0], 0)
    }
  })
