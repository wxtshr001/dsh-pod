window.phonehw = {
  close: () => PhoneHW.close(),
  async call(method, state) {
    if (method !== 'ac.set') throw new Error('未知操作')
    const mode = ['auto','cool','dry','fan','heat'].indexOf(state.mode)
    const fields = [Number(state.power), state.temp, mode, state.fan, Number(state.swing)].join(' ')
    try {
      const guarded = typeof globalThis.PhoneHW?.readVersioned === 'function' ||
        typeof globalThis.PhoneHW?.requestIfCurrent === 'function'
      if (guarded && (!Number.isSafeInteger(state.stateVersion) || state.stateVersion < 0 ||
          typeof PhoneHW.requestIfCurrent !== 'function')) {
        return { sent: false, detail: '设定版本不可用，未发射。请重新打开遥控器' }
      }
      const result = JSON.parse(guarded
        ? PhoneHW.requestIfCurrent('native.ir', `coolix ${fields}`, state.stateVersion)
        : PhoneHW.request('native.ir', `coolix ${fields}`))
      if (!result || typeof result !== 'object' || Array.isArray(result)) {
        throw new Error('PhoneHW 返回格式不正确')
      }
      if (result.error) {
        if ((result.error.code ?? result.error) === 'state_conflict') {
          return { sent: false, conflict: true, detail: '设定已更改，本次未发射。请核对最新设定' }
        }
        throw new Error(String(result.error.code ?? result.error.message ?? result.error).slice(0, 160))
      }
      if (result.sent === false || result.ok === false || result.transmitted === false) {
        throw new Error('PhoneHW 报告未发射')
      }
      if (!Number.isFinite(result.frequency_hz) || result.frequency_hz <= 0 ||
          !Number.isFinite(result.version) || result.version <= 0) {
        throw new Error('PhoneHW 未返回有效的频率或编码器版本')
      }
      if (result.stateSaved === false) {
        return { sent: true, stateSaved: false, detail: '已发射，未确认接收。设置保存失败，请勿重发' }
      }
      return { sent: true, stateVersion: result.stateVersion, detail: '手机报告已发射，未确认空调接收' }
    } catch (error) {
      const detail = String(error?.message || '未知错误').slice(0, 160)
      return { sent: false, detail: `发送未确认：${detail}` }
    }
  }
}
