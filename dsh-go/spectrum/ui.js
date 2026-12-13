(() => {
  'use strict';

  const canvas = document.getElementById('spectrumChart');
  const context = canvas.getContext('2d');
  const shell = document.querySelector('.session-footer');
  const sourceSelect = document.getElementById('sourceSelect');
  const gainControl = document.getElementById('gainControl');
  const gainValue = document.getElementById('gainValue');
  const notice = document.getElementById('notice');
  const sessionLabel = document.getElementById('sessionLabel');
  const stateIndicator = document.getElementById('stateIndicator');
  const startButton = document.getElementById('startButton');
  const pauseButton = document.getElementById('pauseButton');
  const resumeButton = document.getElementById('resumeButton');
  const stopButton = document.getElementById('stopButton');

  let activeSessionId = null;
  let sessionState = 'stopped';
  let spectrum = null;
  let peakFrequency = null;
  let gainTouched = false;
  const explanations = {
    microphone_denied: '需要麦克风权限。允许后再点开始，也可以改用测试音。',
    microphone_not_declared: '当前版本未声明麦克风权限，请改用测试音。',
    microphone_busy: '麦克风正在使用中，请稍后再试。',
    session_timeout: '处理超时，已停止。请重新开始。',
    session_failed: '处理已中断，请重新开始。',
    session_busy: '正在处理上一条指令，请稍后再试。',
    tap_required: '请点按按钮重试。'
  };

  function showNotice(message) {
    notice.textContent = explanations[message] || String(message || '操作失败，请重试。');
    notice.hidden = false;
  }

  function clearNotice() {
    notice.textContent = '';
    notice.hidden = true;
  }

  function callSession(action, payloadString) {
    if (!window.PhoneHW || typeof window.PhoneHW.session !== 'function') {
      throw new Error('PhoneHW 会话接口不可用。');
    }
    const response = JSON.parse(window.PhoneHW.session(action, payloadString));
    if (!response || typeof response !== 'object') {
      throw new Error('PhoneHW 返回了无效响应。');
    }
    if (response.error) throw new Error(String(response.error));
    if (response.accepted !== true) throw new Error('操作未被接受，请重试。');
    return response;
  }

  function setSessionState(state) {
    sessionState = state;
    shell.dataset.state = state;

    const labels = {
      starting: '启动中',
      running: '实时运行',
      paused: '已暂停',
      stopping: '正在停止',
      stopped: '待机',
      error: '会话错误'
    };
    sessionLabel.textContent = labels[state] || '待机';
    stateIndicator.setAttribute('aria-label', labels[state] || '待机');

    const busy = state === 'starting' || state === 'stopping';
    const active = state === 'running' || state === 'paused';
    startButton.hidden = active || busy;
    pauseButton.hidden = state !== 'running';
    resumeButton.hidden = state !== 'paused';
    stopButton.hidden = !active && state !== 'stopping';
    startButton.disabled = busy;
    pauseButton.disabled = busy;
    resumeButton.disabled = busy;
    stopButton.disabled = busy;
    sourceSelect.disabled = active || busy;
  }

  function formatInteger(value) {
    return Number.isFinite(value) ? Math.round(value).toLocaleString('zh-CN') : '—';
  }

  function formatMetric(value) {
    return Number.isFinite(value) ? Math.round(value).toLocaleString('en-US') : '—';
  }

  function updateGainLabel(value) {
    gainValue.innerHTML = `<span>${Math.round(value)}</span><small>dB</small>`;
  }

  function drawChart() {
    if (!context) return;
    const bounds = canvas.getBoundingClientRect();
    if (bounds.width <= 0 || bounds.height <= 0) return;

    const dpr = Math.max(1, window.devicePixelRatio || 1);
    const width = Math.round(bounds.width * dpr);
    const height = Math.round(bounds.height * dpr);
    if (canvas.width !== width || canvas.height !== height) {
      canvas.width = width;
      canvas.height = height;
    }
    context.setTransform(dpr, 0, 0, dpr, 0, 0);
    context.clearRect(0, 0, bounds.width, bounds.height);

    const left = 31;
    const right = 7;
    const top = 9;
    const bottom = 24;
    const plotWidth = Math.max(1, bounds.width - left - right);
    const plotHeight = Math.max(1, bounds.height - top - bottom);
    const baseY = top + plotHeight;

    context.font = '9px system-ui, sans-serif';
    context.textBaseline = 'middle';
    context.textAlign = 'right';
    context.fillStyle = '#688291';
    context.strokeStyle = 'rgba(139, 171, 188, .13)';
    context.lineWidth = 1;

    [1, 0.5, 0].forEach((level) => {
      const y = top + plotHeight * (1 - level);
      context.beginPath();
      context.moveTo(left, Math.round(y) + 0.5);
      context.lineTo(left + plotWidth, Math.round(y) + 0.5);
      context.stroke();
      context.fillText(level.toFixed(1), left - 7, y);
    });

    context.textBaseline = 'top';
    [0, 2000, 4000, 6000, 8000].forEach((frequency) => {
      const x = left + (frequency / 8000) * plotWidth;
      context.textAlign = frequency === 0 ? 'left' : frequency === 8000 ? 'right' : 'center';
      context.beginPath();
      context.moveTo(Math.round(x) + 0.5, top);
      context.lineTo(Math.round(x) + 0.5, baseY);
      context.stroke();
      context.fillText(frequency === 0 ? '0' : `${frequency / 1000}k`, x, baseY + 7);
    });

    if (!spectrum) {
      context.textAlign = 'center';
      context.textBaseline = 'middle';
      context.fillStyle = '#607b89';
      context.font = '11px system-ui, sans-serif';
      context.fillText('等待音频输入', left + plotWidth / 2, top + plotHeight / 2);
      canvas.setAttribute('aria-label', '0 到 8 千赫兹频谱图，等待音频输入');
      return;
    }

    const slotWidth = plotWidth / spectrum.length;
    const barWidth = Math.max(1, slotWidth * 0.62);
    const maxValue = Math.max(...spectrum);
    const maxIndex = spectrum.indexOf(maxValue);
    const teal = context.createLinearGradient(0, top, 0, baseY);
    teal.addColorStop(0, '#67e8c9');
    teal.addColorStop(1, '#159e92');
    const orange = context.createLinearGradient(0, top, 0, baseY);
    orange.addColorStop(0, '#ffd09e');
    orange.addColorStop(1, '#ef8f51');

    spectrum.forEach((value, index) => {
      const barHeight = Math.max(0, value) * plotHeight;
      if (barHeight <= 0) return;
      const x = left + index * slotWidth + (slotWidth - barWidth) / 2;
      context.fillStyle = index === maxIndex ? orange : teal;
      context.fillRect(x, baseY - barHeight, barWidth, barHeight);
    });

    if (Number.isFinite(peakFrequency)) {
      const markerX = left + Math.max(0, Math.min(8000, peakFrequency)) / 8000 * plotWidth;
      context.strokeStyle = 'rgba(255, 173, 104, .58)';
      context.lineWidth = 1;
      context.setLineDash([2, 4]);
      context.beginPath();
      context.moveTo(markerX, top);
      context.lineTo(markerX, baseY);
      context.stroke();
      context.setLineDash([]);
      context.fillStyle = '#ffad68';
      context.beginPath();
      context.arc(markerX, top + 2, 2.3, 0, Math.PI * 2);
      context.fill();
    }

    canvas.setAttribute('aria-label', `0 到 8 千赫兹实时频谱图，${spectrum.length} 个频段`);
  }

  function updateOutput(message) {
    if (typeof message.output !== 'string') return;
    let output;
    try {
      output = JSON.parse(message.output);
    } catch (error) {
      showNotice('无法读取频谱数据，请重新开始。');
      return;
    }
    if (!output || typeof output !== 'object') return;

    if (Number.isFinite(output.peak)) {
      peakFrequency = Math.max(0, output.peak);
      document.getElementById('peakFrequency').textContent = formatInteger(peakFrequency);
    }
    if (Number.isFinite(output.db)) {
      document.getElementById('dbfsValue').textContent = `${output.db.toFixed(1)}`;
    }
    if (Array.isArray(output.spectrum) && output.spectrum.length === 48 && output.spectrum.every(Number.isFinite)) {
      spectrum = output.spectrum.map((value) => Math.max(0, Math.min(1, value)));
      drawChart();
    }
    if (Number.isInteger(output.gain) && output.gain >= 0 && output.gain <= 36 && !gainTouched) {
      gainControl.value = String(output.gain);
      updateGainLabel(output.gain);
    }
  }

  function resetChart() {
    spectrum = null;
    peakFrequency = null;
    for (const id of ['peakFrequency', 'dbfsValue', 'pidValue', 'framesValue', 'droppedValue', 'latencyValue']) {
      document.getElementById(id).textContent = '—';
    }
    drawChart();
  }

  sourceSelect.addEventListener('change', () => {
    resetChart();
    clearNotice();
  });

  function startSession() {
    clearNotice();
    const source = sourceSelect.value;
    try {
      const response = callSession('start', source);
      if (typeof response.id !== 'string' || response.id.length === 0) {
        throw new Error('会话编号无效，请重试。');
      }
      activeSessionId = response.id;
      resetChart();
      setSessionState('starting');

      try {
        callSession('event', String(Math.round(Number(gainControl.value))));
      } catch (error) {
        showNotice(error.message || '增益设置失败。');
      }
    } catch (error) {
      activeSessionId = null;
      setSessionState('error');
      showNotice(error.message || '无法启动会话，请重试。');
    }
  }

  function sendAction(action, nextState) {
    if (!activeSessionId) {
      showNotice('当前没有可控制的会话。');
      return;
    }
    clearNotice();
    try {
      callSession(action, '');
      setSessionState(nextState);
    } catch (error) {
      showNotice(error.message || '操作失败，请重试。');
    }
  }

  startButton.addEventListener('click', startSession);
  pauseButton.addEventListener('click', () => sendAction('pause', 'paused'));
  resumeButton.addEventListener('click', () => sendAction('resume', 'running'));
  stopButton.addEventListener('click', () => sendAction('stop', 'stopping'));

  gainControl.addEventListener('input', () => {
    gainTouched = true;
    updateGainLabel(Number(gainControl.value));
  });
  gainControl.addEventListener('change', () => {
    if (sessionState !== 'running' && sessionState !== 'paused') return;
    try {
      callSession('event', String(Math.round(Number(gainControl.value))));
      clearNotice();
    } catch (error) {
      showNotice(error.message || '增益设置失败，请重试。');
    }
  });

  document.getElementById('backButton').addEventListener('click', () => {
    try {
      if (!window.PhoneHW || typeof window.PhoneHW.close !== 'function') {
        throw new Error('PhoneHW 返回接口不可用。');
      }
      window.PhoneHW.close();
    } catch (error) {
      showNotice(error.message || '无法返回。');
    }
  });

  window.onPhoneHWSession = (message) => {
    if (!message || typeof message !== 'object' || !activeSessionId) return;
    if (String(message.id) !== activeSessionId) return;
    if (['running', 'paused', 'stopped', 'error'].includes(message.state)) {
      setSessionState(message.state);
    }

    if (Number.isFinite(message.pid)) document.getElementById('pidValue').textContent = String(message.pid);
    if (Number.isFinite(message.frames)) document.getElementById('framesValue').textContent = formatMetric(message.frames);
    if (Number.isFinite(message.dropped)) document.getElementById('droppedValue').textContent = formatMetric(message.dropped);
    if (Number.isFinite(message.latencyMs)) document.getElementById('latencyValue').textContent = Number(message.latencyMs).toFixed(1);

    if (message.state === 'error') {
      showNotice(message.error || '音频会话发生错误，可重试。');
      return;
    }
    if (message.state === 'running' || message.state === 'paused') clearNotice();
    updateOutput(message);
  };

  if (typeof window.PhoneHW?.ready === 'function') {
    try {
      window.PhoneHW.ready();
    } catch (error) {
      showNotice(error.message || 'PhoneHW 初始化失败。');
    }
  } else {
    showNotice('PhoneHW 接口暂不可用，准备就绪后可重试。');
  }

  updateGainLabel(Number(gainControl.value));
  setSessionState('stopped');
  drawChart();
  if (typeof ResizeObserver === 'function') {
    new ResizeObserver(drawChart).observe(canvas);
  } else {
    window.addEventListener('resize', drawChart);
  }
})();
