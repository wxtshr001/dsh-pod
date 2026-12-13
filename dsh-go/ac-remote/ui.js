(() => {
  const remote = document.getElementById('remote');
  const statusBar = document.getElementById('status-bar');
  const statusMessage = document.getElementById('status-message');
  const temperatureValue = document.getElementById('temperature-value');
  const targetLabel = document.getElementById('target-label');
  const modeNote = document.getElementById('mode-note');
  const temperatureCaption = document.getElementById('temperature-caption');
  const fanCurrent = document.getElementById('fan-current');
  const powerButton = document.getElementById('power-button');
  const powerLabel = document.getElementById('power-label');
  const temperaturePanel = document.querySelector('.temperature-panel');

  const modeInfo = {
    auto: { note: '自动运行', caption: '智能调节 · 舒适随行' },
    cool: { note: '冷风运行', caption: '舒适制冷 · 清爽宜人' },
    heat: { note: '暖风运行', caption: '温暖制热 · 静享舒适' },
    dry: { note: '除湿运行', caption: '清新除湿 · 干爽自在' },
    fan: { note: '送风运行', caption: '自然送风 · 轻柔流动' },
  };
  const fanNames = ['自动', '低速', '中速', '高速'];
  const defaults = {
    power: false,
    temp: 26,
    mode: 'cool',
    fan: 0,
  };
  const state = { ...defaults };

  let sending = false;
  let lastSaved = '';
  let stateVersion;

  function restore() {
    if (sending || document.hidden || typeof PhoneHW === 'undefined') return;
    try {
      let raw, version;
      if (typeof PhoneHW.readVersioned === 'function') {
        const record = JSON.parse(PhoneHW.readVersioned('remote'));
        version = record.stateVersion;
        raw = record.value;
        if (!Number.isSafeInteger(version) || version < 0 || typeof raw !== 'string') throw Error();
      } else {
        if (!PhoneHW.readData) return;
        raw = PhoneHW.readData('remote');
      }
      if (raw === lastSaved && version === stateVersion) return;
      if (raw === '') {
        stateVersion = version;
        lastSaved = '';
        Object.assign(state, defaults);
        render();
        return;
      }
      const {power, temp, mode, fan} = JSON.parse(raw);
      if (typeof power !== 'boolean' || !Number.isInteger(temp) || temp < 17 || temp > 30 ||
          typeof mode !== 'string' || !Object.hasOwn(modeInfo, mode) ||
          !Number.isInteger(fan) || fan < 0 || fan > 3) throw Error();
      Object.assign(state, {power, temp, mode, fan});
      lastSaved = raw;
      stateVersion = version;
      render();
      setStatus('idle', '上次发射的设定，未确认空调接收');
    } catch (_) {
      stateVersion = undefined;
      setStatus('idle', '无法读取上次设定');
    }
  }

  document.addEventListener('visibilitychange', restore);
  window.addEventListener?.('focus', restore);
  window.onPhoneHWGrant = ({ action, allowed }) => {
    if (action === 'set-temp') setStatus('idle', allowed ? '已允许 AI 调温' : '已撤销 AI 调温授权');
  };

  function setStatus(kind, message) {
    statusBar.dataset.status = kind;
    statusMessage.textContent = message;
    statusMessage.title = message;
  }

  function setBusy(value) {
    sending = value;
    remote.classList.toggle('is-busy', value);
    remote.querySelectorAll('button[data-action]').forEach((button) => {
      button.disabled = value;
    });
  }

  function render() {
    temperatureValue.textContent = String(state.temp);
    targetLabel.textContent = `设定 ${state.temp}°C`;

    const mode = modeInfo[state.mode];
    modeNote.textContent = mode.note;
    temperatureCaption.textContent = state.power ? mode.caption : '可先调设定，再点开机发送';
    temperaturePanel.classList.toggle('is-off', !state.power);

    powerButton.classList.toggle('is-on', state.power);
    powerButton.setAttribute('aria-pressed', String(state.power));
    powerButton.setAttribute('aria-label', state.power ? '关闭空调' : '开启空调');
    powerLabel.textContent = state.power ? '关机' : '开机';

    remote.querySelectorAll('[data-mode]').forEach((button) => {
      const selected = button.dataset.mode === state.mode;
      button.classList.toggle('is-selected', selected);
      button.setAttribute('aria-pressed', String(selected));
    });

    remote.querySelectorAll('[data-fan]').forEach((button) => {
      const selected = Number(button.dataset.fan) === state.fan;
      button.classList.toggle('is-selected', selected);
      button.setAttribute('aria-pressed', String(selected));
    });
    fanCurrent.textContent = fanNames[state.fan];

  }

  async function sendCurrentState(toggleSwing) {
    if (sending) return;

    setBusy(true);
    setStatus('sending', '正在发送至华凌空调…');
    let conflict;

    try {
      if (!window.phonehw || typeof window.phonehw.call !== 'function') {
        throw new Error('设备桥接暂不可用');
      }

      const result = await window.phonehw.call('ac.set', {
        power: state.power,
        temp: state.temp,
        mode: state.mode,
        fan: state.fan,
        swing: toggleSwing,
        stateVersion,
      });

      if (!result || typeof result.sent !== 'boolean' || typeof result.detail !== 'string') {
        throw new Error('遥控器返回了无效结果');
      }

      if (result.conflict) {
        stateVersion = undefined;
        conflict = result.detail;
        return;
      }
      if (result.sent && result.stateSaved !== false && !toggleSwing) {
        lastSaved = '';
        stateVersion = result.stateVersion;
      }
      setStatus(result.sent && result.stateSaved !== false ? 'success' : 'error', result.detail);
    } catch (error) {
      const detail = error && typeof error.message === 'string' ? error.message : '请检查设备连接后重试';
      setStatus('error', `发送失败：${detail}`);
    } finally {
      setBusy(false);
      if (conflict) {
        restore();
        setStatus('error', stateVersion === undefined ? '无法刷新设定，本次未发射。请重新打开遥控器' : conflict);
      }
    }
  }

  async function closeRemote() {
    if (sending) return;

    setBusy(true);
    setStatus('sending', '正在返回…');
    try {
      if (!window.phonehw || typeof window.phonehw.close !== 'function') {
        throw new Error('设备桥接暂不可用');
      }
      await window.phonehw.close();
      setStatus('success', '已返回');
    } catch (error) {
      const detail = error && typeof error.message === 'string' ? error.message : '返回失败，请重试';
      setStatus('error', detail);
    } finally {
      setBusy(false);
    }
  }

  remote.addEventListener('click', async (event) => {
    const button = event.target.closest('button[data-action]');
    if (!button || sending || button.disabled) return;

    const action = button.dataset.action;
    if (action === 'grant') {
      try {
        const response = JSON.parse(PhoneHW.grantAction('set-temp'));
        if (!response.accepted) throw new Error();
      } catch (_) {
        setStatus('error', '暂时无法管理授权，请检查应用版本');
      }
      return;
    }
    if (action === 'close') {
      await closeRemote();
      return;
    }

    switch (action) {
      case 'power':
        state.power = !state.power;
        break;
      case 'temp-up':
        state.temp = Math.min(30, state.temp + 1);
        break;
      case 'temp-down':
        state.temp = Math.max(17, state.temp - 1);
        break;
      case 'mode':
        if (modeInfo[button.dataset.mode]) state.mode = button.dataset.mode;
        break;
      case 'fan': {
        const value = Number(button.dataset.fan);
        if (Number.isInteger(value) && value >= 0 && value <= 3) state.fan = value;
        break;
      }
      case 'swing':
        break;
      default:
        return;
    }

    render();
    if (!state.power && action !== 'power' && action !== 'swing') {
      setStatus('idle', '设定已修改，点「开机」发送');
      return;
    }
    await sendCurrentState(action === 'swing');
  });

  render();
  restore();
  if (typeof PhoneHW !== 'undefined' && typeof PhoneHW.ready === 'function') PhoneHW.ready();
})();
