import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import vm from 'node:vm'

const source = readFileSync(new URL('../skills/phonehw-native/assets/session/ui.js', import.meta.url), 'utf8')

function openMic(...replies) {
  const elements = new Map(), calls = []
  const element = id => {
    if (!elements.has(id)) elements.set(id, {
      value: '', classList: { toggle() {} },
      addEventListener(type, fn) { this[type] = fn }
    })
    return elements.get(id)
  }
  const scope = {
    document: { getElementById: element },
    PhoneHW: { ready() {}, session(action, payload) {
      calls.push([action, payload])
      return JSON.stringify(replies.shift() ?? {accepted:true, id:'two'})
    } }
  }
  scope.window = scope
  // Exercise a microphone tool built from the generic counter template.
  vm.runInNewContext(source.replace("callSession('start', 'none')", "callSession('start', 'mic')"), scope)
  const click = (id, isTrusted = true) => element(id).click({isTrusted})
  return {scope, element, calls, click}
}

for (const stopFirst of [true, false]) {
  test(`prompt during resume retires the old session (stopped ${stopFirst ? 'before' : 'after'} grant)`, () => {
    const ok = {accepted:true, id:'one'}
    const {scope, element, calls, click} = openMic(ok, ok, {error:'permission_pending'})
    click('start')
    click('pause')
    click('resume')
    const stop = () => scope.onPhoneHWSession({id:'one',state:'stopped'})
    if (stopFirst) stop()
    assert.equal(element('state').textContent, '等待授权')
    assert.match(element('note').textContent, /请求麦克风权限/)
    assert.equal(element('start').disabled, true)
    assert.equal(element('resume').disabled, true)
    click('resume')
    click('start')
    scope.onPhoneHWMicrophonePermission({granted:true})
    if (!stopFirst) stop()
    assert.match(element('note').textContent, /再次点按.*开始/)
    assert.equal(element('state').textContent, '已停止')
    assert.equal(element('start').disabled, false)
    assert.equal(element('resume').disabled, true)
    click('start', false)
    assert.equal(calls.length, 3)
    click('start')
    assert.deepEqual(calls[3], ['start','mic'])
    scope.onPhoneHWSession({id:'two',state:'running'})
    scope.onPhoneHWMicrophonePermission({granted:false,error:'microphone_denied'})
    assert.equal(element('state').textContent, '运行中')
    assert.doesNotMatch(element('note').textContent, /未获允许/)
  })
}

test('a fresh prompt clears an earlier error and allows retry after cancellation or denial', () => {
  const pending = {error:'permission_pending'}
  const {scope, element, calls, click} = openMic({error:'session_busy'}, pending, pending)
  click('start')
  assert.equal(element('state').textContent, '会话出错')
  for (const [error, note] of [['permission_cancelled', /授权已取消/], ['microphone_denied', /麦克风权限未获允许/]]) {
    click('start')
    assert.equal(element('state').textContent, '等待授权')
    assert.equal(element('start').disabled, true)
    scope.onPhoneHWMicrophonePermission({granted:false,error})
    assert.match(element('note').textContent, note)
    assert.equal(element('state').textContent, '已停止')
    assert.equal(element('start').disabled, false)
  }
  assert.equal(calls.length, 3)
})
