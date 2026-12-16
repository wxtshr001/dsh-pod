const el = id => document.getElementById(id)
let session, latest, pending, timer, n = 0
let ticks = []
const text = (id, value) => { el(id).textContent = value }
function reset(reason) {
  clearTimeout(timer)
  pending = session = latest = undefined
  ticks = []
  text('state', reason)
}
function evaluate() {
  if (!pending?.result) return
  const q = pending.result
  const during = ticks.filter(v => q.start < v.t && v.t < q.end)
  const after = ticks.find(v => v.t > q.end)
  if (!after) return
  clearTimeout(timer)
  const pass = during.length >= 2 && after.tick > during.at(-1).tick
  text('state', pass ? '通过：两个 DEX 实际重叠执行' : '未通过：单次调用期间未观察到至少 2 个会话 tick')
  text('evidence', JSON.stringify({pass, session, observePid: pending.pid, query: q, during, after}, null, 2))
  pending = undefined
}
el('start').onclick = () => {
  if (session) return
  const r = JSON.parse(PhoneHW.dexSession('start', ''))
  if (!r.accepted || !r.id) { text('state', r.error || '会话未启动'); return }
  session = r.id
  text('evidence', '')
  text('state', '等会话开始跳 tick')
}
el('stop').onclick = () => {
  const r = JSON.parse(PhoneHW.dexSession('stop', ''))
  reset(r.error || '已请求停止')
}
el('query').onclick = () => {
  if (pending) return
  if (!latest) { text('state', '先启动会话，等 tick 出现'); return }
  const id = 'query-' + (++n)
  const r = JSON.parse(PhoneHW.requestDex('query', '', id))
  if (!r.accepted) { text('state', r.error || '查询未接受'); return }
  pending = {id, pid: latest.pid}
  text('state', '测量中，保持页面在前台')
  text('evidence', '')
  timer = setTimeout(() => {
    if (pending?.id !== id) return
    text('state', '未通过：超时，缺少查询结果或查询结束后的 tick')
    text('evidence', JSON.stringify({query: pending.result || null, latest}, null, 2))
    pending = undefined
  }, 13000)
}
window.onPhoneHWDexSession = msg => {
  if (msg.id !== session) return
  if (msg.state !== 'event') {
    if (['starting', 'running', 'started'].includes(msg.state) && !msg.error) return
    reset(msg.error || msg.state)
    return
  }
  const v = JSON.parse(msg.output)
  if (latest && (latest.pid !== v.pid || latest.tick >= v.tick)) {
    reset('未通过：会话 PID 改变或 tick 退回')
    return
  }
  latest = v
  ticks.push(v)
  if (ticks.length > 200) ticks.shift()
  text('session', 'observe PID ' + v.pid + ' · tick ' + v.tick)
  evaluate()
}
window.onPhoneHWResult = (id, reply) => {
  if (pending?.id !== id) return
  if (reply.error) {
    clearTimeout(timer)
    text('state', reply.error)
    pending = undefined
    return
  }
  const q = JSON.parse(reply.output)
  if (q.module !== 'query' || q.pid === pending.pid || !(q.end > q.start)) {
    clearTimeout(timer)
    text('state', '未通过：模块、进程或时间戳不符合预期')
    text('evidence', JSON.stringify(q))
    pending = undefined
    return
  }
  pending.result = q
  evaluate()
}
PhoneHW.ready()
