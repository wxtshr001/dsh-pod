const el = id => document.getElementById(id)
const validStates = new Set(['running', 'paused', 'stopped', 'error'])
const stateNames = {
  running: '运行中',
  paused: '已暂停',
  permission: '等待授权',
  stopped: '已停止',
  error: '会话出错'
}

let sessionId = ''
let sessionState = 'stopped'
let starting = false
let earlyMessages = []
let pendingNote = ''

function setNote(message, isError = false) {
  const note = el('note')
  note.textContent = message
  note.classList.toggle('error', isError)
}

function refreshControls() {
  const active = sessionId !== '' &&
    (sessionState === 'running' || sessionState === 'paused')
  el('start').disabled = starting || active || sessionState === 'permission'
  el('apply-step').disabled = !active
  el('pause').disabled = !sessionId || sessionState !== 'running'
  el('resume').disabled = !sessionId || sessionState !== 'paused'
  el('stop').disabled = !active
  el('state').textContent = pendingNote || stateNames[sessionState]
}

function showMessage(message) {
  if (validStates.has(message.state)) sessionState = message.state
  pendingNote = ''
  el('state').textContent = stateNames[sessionState]
  el('session-output').textContent = typeof message.output === 'string'
    ? message.output
    : '等待计数更新'
  el('pid').textContent = Number.isFinite(message.pid) ? String(message.pid) : '—'
  el('frames').textContent = Number.isFinite(message.frames) ? String(message.frames) : '—'
  el('dropped').textContent = Number.isFinite(message.dropped) ? String(message.dropped) : '—'
  el('latency').textContent = Number.isFinite(message.latencyMs)
    ? `${message.latencyMs.toFixed(1)} ms`
    : '—'
  if (typeof message.error === 'string' && message.error !== '') {
    setNote(message.error, true)
  } else {
    setNote('状态会按会话 ID 更新。')
  }
  refreshControls()
}

function handleSessionError(error) {
  pendingNote = ''
  if (error.message === 'permission_pending') {
    // The Android prompt can pause the activity and stop the old microphone session.
    sessionId = ''
    sessionState = 'permission'
    setNote('正在请求麦克风权限，请完成系统提示。')
  } else if (error.message === 'permission_busy') {
    if (!sessionId) sessionState = 'stopped'
    setNote('另一项权限请求正在进行，请稍后重试。')
  } else {
    sessionState = 'error'
    setNote(String(error.message || error), true)
  }
}

window.onPhoneHWMicrophonePermission = result => {
  if (sessionState !== 'permission' || typeof result?.granted !== 'boolean') return
  sessionState = 'stopped'
  const messages = {
    permission_cancelled: '授权已取消，请再次点按「开始」。',
    microphone_denied: '麦克风权限未获允许，请检查系统权限。'
  }
  setNote(result.granted ? '麦克风权限已允许，请再次点按「开始」。' :
    messages[result.error] || '暂时无法申请麦克风权限，请返回前台后重试。',
    !result.granted && result.error !== 'permission_cancelled')
  refreshControls()
}

window.onPhoneHWSession = message => {
  if (!message || typeof message !== 'object' || typeof message.id !== 'string') return
  if (sessionId && message.id === sessionId) {
    showMessage(message)
  } else if (starting && sessionId === '') {
    earlyMessages.push(message)
  }
}

function callSession(action, payloadString) {
  const reply = JSON.parse(PhoneHW.session(action, payloadString))
  if (!reply || typeof reply !== 'object') throw Error('会话返回无效结果')
  if (typeof reply.error === 'string') throw Error(reply.error)
  if (reply.accepted !== true || typeof reply.id !== 'string' || reply.id === '') {
    throw Error('会话请求未受理')
  }
  return reply.id
}

function startSession(event) {
  if (!event.isTrusted || starting || sessionState === 'permission' ||
      sessionState === 'running' || sessionState === 'paused') return
  starting = true
  sessionId = ''
  earlyMessages = []
  pendingNote = '正在启动…'
  refreshControls()
  try {
    sessionId = callSession('start', 'none')
    sessionState = 'running'
    pendingNote = '已受理，等待会话状态…'
    setNote('会话已启动。')
    const queued = earlyMessages
    earlyMessages = []
    for (const message of queued) {
      if (message.id === sessionId) showMessage(message)
    }
  } catch (error) {
    handleSessionError(error)
  } finally {
    starting = false
    refreshControls()
  }
}

function sendAction(event, action, payloadString, nextState, note) {
  if (!event.isTrusted || sessionId === '') return
  try {
    const replyId = callSession(action, payloadString)
    if (replyId !== sessionId) throw Error('会话 ID 不匹配')
    if (nextState) sessionState = nextState
    pendingNote = note
    setNote(note)
  } catch (error) {
    handleSessionError(error)
  }
  refreshControls()
}

el('back').addEventListener('click', event => {
  if (event.isTrusted) PhoneHW.close()
})
el('start').addEventListener('click', startSession)
el('apply-step').addEventListener('click', event => {
  if (!event.isTrusted) return
  const rawStep = el('step').value.trim()
  if (!/^[+-]?\d+$/.test(rawStep)) {
    setNote('请输入整数步长。', true)
    return
  }
  const numericStep = Number(rawStep)
  if (!Number.isSafeInteger(numericStep)) {
    setNote('步长超出可用范围。', true)
    return
  }
  sendAction(event, 'event', String(numericStep), null, '步长更新已受理。')
})
el('pause').addEventListener('click', event => {
  sendAction(event, 'pause', '', 'paused', '暂停请求已受理…')
})
el('resume').addEventListener('click', event => {
  sendAction(event, 'resume', '', 'running', '继续请求已受理…')
})
el('stop').addEventListener('click', event => {
  sendAction(event, 'stop', '', 'stopped', '停止请求已受理…')
})

PhoneHW.ready()
