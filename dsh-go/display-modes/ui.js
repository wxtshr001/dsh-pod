const byId = id => document.getElementById(id)
const button = byId('read-button')
const statusLine = byId('status')
let requestSequence = 0
let activeRequestId = null
let requestTimer = null

function setStatus(message, isError) {
  statusLine.textContent = message
  statusLine.classList.toggle('is-error', Boolean(isError))
}

function showError(message) {
  activeRequestId = null
  if (requestTimer !== null) clearTimeout(requestTimer)
  requestTimer = null
  button.disabled = false
  byId('button-label').textContent = '重新读取'
  setStatus(message || '读取失败，请重试', true)
}

function formatRate(value) {
  const rate = Number(value)
  if (!Number.isFinite(rate)) return '—'
  return (Math.round(rate * 10) / 10).toFixed(1).replace(/\.0$/, '')
}

function renderModeList(modes, currentModeId) {
  const list = byId('mode-list')
  list.replaceChildren()
  modes.forEach(mode => {
    const item = document.createElement('li')
    const sameId = Number(mode.modeId) === Number(currentModeId)
    item.className = sameId ? 'mode-item is-current' : 'mode-item'

    const resolution = document.createElement('span')
    resolution.className = 'mode-resolution'
    resolution.textContent = String(mode.widthPx) + ' × ' + String(mode.heightPx)

    const details = document.createElement('span')
    details.className = 'mode-detail'
    details.textContent = formatRate(mode.refreshRateHz) + ' Hz · ID ' + String(mode.modeId)

    item.append(resolution, details)
    list.append(item)
  })
  byId('mode-count').textContent = String(modes.length)
}

function renderOutput(output, pid) {
  let data
  try {
    data = JSON.parse(output)
  } catch (_) {
    showError('设备返回的数据无法识别')
    return
  }

  if (!data || typeof data !== 'object' || !data.currentMode) {
    showError('设备返回的数据不完整')
    return
  }

  const mode = data.currentMode
  byId('display-name').textContent = data.displayName || '主显示屏'
  byId('display-meta').textContent = '显示屏 ID ' + String(data.displayId == null ? '—' : data.displayId)
  byId('current-resolution').textContent = String(mode.widthPx) + ' × ' + String(mode.heightPx)
  byId('current-refresh').textContent = formatRate(mode.refreshRateHz)
  byId('current-mode-id').textContent = String(mode.modeId)
  byId('version-line').textContent = 'DEX v' + String(data.version || '?') + '  ·  PID ' + String(pid)

  const modes = Array.isArray(data.supportedModes) ? data.supportedModes : []
  const section = byId('supported-section')
  if (Number(data.version) >= 2) {
    renderModeList(modes, mode.modeId)
    document.querySelector('.hero').hidden = true
    section.hidden = false
  } else {
    section.hidden = true
    byId('mode-list').replaceChildren()
  }

  button.disabled = false
  byId('button-label').textContent = '再次读取'
  setStatus('读取完成', false)
}

window.onPhoneHWResult = function (requestId, resultObject) {
  if (requestId !== activeRequestId) return
  activeRequestId = null
  if (requestTimer !== null) clearTimeout(requestTimer)
  requestTimer = null

  if (!resultObject || resultObject.error) {
    showError(resultObject && resultObject.error ? String(resultObject.error) : '设备调用失败，请重试')
    return
  }
  if (typeof resultObject.output !== 'string' || typeof resultObject.pid !== 'number') {
    showError('设备返回的数据不完整')
    return
  }
  renderOutput(resultObject.output, resultObject.pid)
}

button.addEventListener('click', function () {
  if (activeRequestId !== null) return

  const requestId = 'display-' + Date.now().toString(36) + '-' + (++requestSequence).toString(36)
  activeRequestId = requestId
  button.disabled = true
  byId('button-label').textContent = '正在读取…'
  setStatus('正在向设备请求显示模式', false)

  try {
    const inputString = JSON.stringify({})
    const acknowledgment = JSON.parse(PhoneHW.requestAsync('dex.call', inputString, requestId))
    if (!acknowledgment || acknowledgment.accepted !== true) {
      showError(acknowledgment && acknowledgment.error ? String(acknowledgment.error) : '设备未接受请求')
      return
    }
  } catch (error) {
    showError(error && error.message ? '调用失败：' + error.message : '调用失败，请重试')
    return
  }

  requestTimer = setTimeout(function () {
    if (activeRequestId === requestId) showError('设备响应超时，请重试')
  }, 15000)
})

if (typeof PhoneHW.ready === 'function') PhoneHW.ready()
