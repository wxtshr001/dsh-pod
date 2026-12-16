const el = id => document.getElementById(id)
let sessionId, sessionPid, callPid, req, seq = 0
function talk(action) {
  const reply = JSON.parse(PhoneHW.dexSession(action, ''))
  if (action === 'start' && reply.accepted) {
    sessionId = reply.id
    sessionPid = callPid = undefined
    req = undefined
    el('session').textContent = ''
    el('call').textContent = ''
  }
  el('state').textContent = reply.error || action
}
el('start').onclick = () => talk('start')
el('stop').onclick = () => talk('stop')
el('query').onclick = () => {
  req = 'query-' + ++seq
  const reply = JSON.parse(PhoneHW.requestDex('query', '', req))
  el('call').textContent = reply.error || '等待单次结果'
}
el('grant').onclick = () => {
  el('state').textContent = PhoneHW.grantAction('query')
}
window.onPhoneHWDexSession = msg => {
  if (msg.id !== sessionId) return
  if (msg.state !== 'event') { el('state').textContent = msg.error || msg.state; return }
  const result = JSON.parse(msg.output)
  sessionPid = result.pid
  el('session').textContent = `observe PID ${result.pid} · tick ${result.tick}`
  if (callPid) el('state').textContent = sessionPid !== callPid ? '两个执行槽均有响应' : '失败：PID 相同'
}
window.onPhoneHWResult = (id, reply) => {
  if (id !== req) return
  if (reply.error) { el('call').textContent = reply.error; return }
  const result = JSON.parse(reply.output)
  callPid = result.pid
  el('call').textContent = `query PID ${result.pid} · ${result.module}`
}
PhoneHW.ready()
