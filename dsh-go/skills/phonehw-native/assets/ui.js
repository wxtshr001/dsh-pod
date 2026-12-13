const el = id => document.getElementById(id)
if (document.body.dataset.backend === 'native') el('prompt').textContent = '输入整数，计算平方'
const pending = new Set()
let sequence = 0

const showError = error => {
  el('result').textContent = '调用失败 · ' + String(error)
  el('process').textContent = ''
}

window.onPhoneHWResult = (requestId, resultObject) => {
  if (!pending.delete(requestId)) return
  if (!resultObject || typeof resultObject !== 'object') {
    showError('无效的异步结果')
  } else if (typeof resultObject.error === 'string') {
    showError(resultObject.error)
  } else if (typeof resultObject.output !== 'string' || typeof resultObject.pid !== 'number') {
    showError('无效的异步结果')
  } else {
    el('result').textContent = resultObject.output
    el('process').textContent = 'Android Dex · PID ' + resultObject.pid
  }
}

el('back').addEventListener('click', event => {
  if (event.isTrusted) PhoneHW.close()
})
function submit(event) {
  if (!event.isTrusted) return
  const inputString = el('input').value
  el('process').textContent = ''
  if (document.body.dataset.backend === 'web') {
    el('result').textContent = inputString
    el('process').textContent = PhoneHW.writeData('last', inputString) ? '已保存' : '保存失败'
    return
  }
  if (document.body.dataset.backend === 'dex' || event.currentTarget.id === 'dex-run') {
    const requestId = `dex-${Date.now()}-${++sequence}`
    pending.add(requestId)
    try {
      const reply = JSON.parse(PhoneHW.requestAsync('dex.call', inputString, requestId))
      if (typeof reply.error === 'string') throw Error(reply.error)
      if (reply.accepted !== true) throw Error('请求未受理')
      if (pending.has(requestId)) {
        el('result').textContent = '处理中…'
        el('process').textContent = '等待异步结果'
      }
    } catch (error) {
      pending.delete(requestId)
      showError(error.message)
    }
    return
  }
  try {
    const reply = JSON.parse(PhoneHW.request('native.call', inputString))
    if (reply.error) throw Error(reply.error)
    el('result').textContent = reply.output
    el('process').textContent = 'Android Native · PID ' + reply.pid
  } catch (error) {
    showError(error.message)
  }
}
el('run').addEventListener('click', submit)
if (document.body.dataset.backend === 'hybrid') {
  el('prompt').textContent = '输入整数，选择计算平方或读取原文'
  el('run').textContent = '计算平方'
  const extra = document.createElement('button')
  extra.id = 'dex-run'
  extra.textContent = '读取原文'
  extra.addEventListener('click', submit)
  el('run').after(extra)
}
if (document.body.dataset.backend === 'web') el('input').value = PhoneHW.readData('last') || '12'
PhoneHW.ready()
