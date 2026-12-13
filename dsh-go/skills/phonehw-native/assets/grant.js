const statusText = document.getElementById('status')
document.getElementById('back').onclick = event => {
  if (event.isTrusted) PhoneHW.close()
}
for (const button of document.querySelectorAll('button[data-action]')) {
  button.onclick = event => {
    if (!event.isTrusted) return
    try {
      const reply = JSON.parse(PhoneHW.grantAction(button.dataset.action))
      if (!reply.accepted) statusText.textContent = reply.error || '授权不可用'
    } catch {
      statusText.textContent = '授权不可用'
    }
  }
}
window.onPhoneHWGrant = ({ action, allowed }) => {
  statusText.textContent = action + (allowed ? ' 已授权' : ' 已撤销')
}
PhoneHW.ready()
