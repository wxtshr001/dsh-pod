(() => {
  'use strict';

  const byId = id => document.getElementById(id);
  const root = document.documentElement;
  const startButton = byId('startButton');
  const stopButton = byId('stopButton');
  const startLabel = byId('startLabel');
  const notice = byId('notice');
  const slider = byId('intensitySlider');
  const amountOutput = byId('intensityValue');
  const filterButtons = [...document.querySelectorAll('.filter-option')];

  let state = 'stopped';
  let mode = 0;
  let amount = 0.8;
  let startTimer = 0;
  let pendingFilter = false;

  const messages = {
    permission_pending: '正在请求相机权限，请完成系统提示。',
    permission_busy: '另一项权限请求正在进行，请稍后重试。',
    permission_cancelled: '权限请求已中断，请再次点按开启预览。',
    permission_unavailable: '无法请求相机权限，请稍后重试或检查系统设置。',
    inactive: '页面已离开前台，请返回后再次点按开启预览。',
    camera_denied: '请在系统中允许使用相机，再点按开启预览。',
    camera_permission_required: '请允许相机权限后，再点按开启预览。',
    camera_permission_denied: '相机权限未开启，请在系统设置中允许后重试。',
    camera_unavailable: '当前设备暂时无法使用相机，请稍后重试。',
    rear_camera_unavailable: '此设备没有可用的后置相机，无法开启滤镜预览。',
    camera_busy: '相机正在被其他应用使用，请关闭后重试。',
    tap_required: '请点按“开启预览”后重试。'
  };

  function showNotice(value) {
    const key = String(value || '操作失败，请重试。');
    notice.textContent = messages[key] || key;
    notice.hidden = false;
  }

  function clearNotice() {
    notice.textContent = '';
    notice.hidden = true;
  }

  function callCamera(action, payload) {
    if (!window.PhoneHW || typeof window.PhoneHW.camera !== 'function') {
      throw new Error('PhoneHW 相机接口不可用。');
    }
    const reply = JSON.parse(window.PhoneHW.camera(action, payload));
    if (!reply || typeof reply !== 'object') throw new Error('PhoneHW 返回了无效响应。');
    if (reply.error) throw new Error(String(reply.error));
    if (reply.accepted !== true) throw new Error('操作未被接受，请重试。');
    return reply;
  }

  function setState(next) {
    state = next;
    root.dataset.state = next;
    const running = next === 'running';
    const starting = next === 'starting';
    const waitingPermission = next === 'permission';
    root.classList.toggle('camera-active', running);
    byId('statusLabel').textContent = running ? '实时预览' : starting ? '正在连接' : waitingPermission ? '等待授权' : next === 'error' ? '连接失败' : '待机';
    byId('idleMessage').setAttribute('aria-hidden', String(running));
    startButton.hidden = running;
    stopButton.hidden = !running;
    startButton.disabled = starting || waitingPermission;
    startLabel.textContent = starting ? '正在开启…' : waitingPermission ? '等待授权…' : next === 'error' ? '重新开启预览' : '开启预览';
    byId('frameStats').hidden = !running;
    if (!running) {
      byId('resolutionValue').textContent = '— × —';
      byId('fpsValue').textContent = '— FPS';
      byId('latencyValue').textContent = '— ms';
      byId('frameStats').textContent = '';
    }
  }

  function updateFilterControls() {
    filterButtons.forEach(button => {
      const selected = Number(button.dataset.mode) === mode;
      button.classList.toggle('is-selected', selected);
      button.setAttribute('aria-pressed', String(selected));
    });
    amount = Number(slider.value) / 100;
    amountOutput.value = `${slider.value}%`;
    amountOutput.textContent = `${slider.value}%`;
    slider.style.setProperty('--amount', `${slider.value}%`);
  }

  function applyFilter() {
    const payload = JSON.stringify({ mode, amount });
    if (state === 'starting') {
      pendingFilter = true;
      return;
    }
    if (state !== 'running') return;
    try {
      callCamera('filter', payload);
      pendingFilter = false;
      clearNotice();
    } catch (error) {
      showNotice(error.message);
    }
  }

  const viewfinder = byId('viewfinder');
  function previewBounds() {
    const box = viewfinder.getBoundingClientRect();
    const viewport = [box.left / innerWidth, box.top / innerHeight,
      box.right / innerWidth, box.bottom / innerHeight];
    return JSON.stringify({ viewport: viewport.map(v => Math.min(1, Math.max(0, v))) });
  }
  function syncBounds() {
    if (state !== 'running' && state !== 'starting') return;
    try { callCamera('viewport', previewBounds()); }
    catch (error) { showNotice(error.message); }
  }
  new ResizeObserver(syncBounds).observe(viewfinder);
  window.addEventListener('resize', syncBounds);
  window.addEventListener('scroll', syncBounds, { passive: true });

  function startPreview(event) {
    if (!event.isTrusted || state === 'permission' || state === 'starting' || state === 'running') return;
    clearNotice();
    byId('frameStats').hidden = true;
    setState('starting');
    pendingFilter = mode !== 0 || amount !== 0.8;
    try {
      if (typeof window.PhoneHW?.hardware === 'function' &&
          JSON.parse(window.PhoneHW.hardware('camera')).present === false) {
        throw new Error('rear_camera_unavailable');
      }
      callCamera('start', previewBounds());
      window.clearTimeout(startTimer);
      startTimer = window.setTimeout(() => {
        if (state === 'starting') {
          try { callCamera('stop', '{}'); } catch { /* Timeout still needs a visible error. */ }
          setState('error');
          showNotice('等待相机实时状态超时，请点按重试。');
        }
      }, 12000);
    } catch (error) {
      window.clearTimeout(startTimer);
      setState(error.message === 'permission_pending' ? 'permission' : 'error');
      showNotice(error.message);
    }
  }

  function stopPreview(event) {
    if (!event.isTrusted || state !== 'running') return;
    clearNotice();
    try {
      callCamera('stop', '{}');
      window.clearTimeout(startTimer);
      setState('stopped');
    } catch (error) {
      showNotice(error.message);
    }
  }

  window.onPhoneHWCameraPermission = result => {
    if (state !== 'permission' || typeof result?.granted !== 'boolean') return;
    setState(result.granted || result.error === 'permission_cancelled' ? 'stopped' : 'error');
    if (result.granted) showNotice('相机权限已允许，请再次点按开启预览。');
    else showNotice(result.error || 'camera_denied');
  };

  window.onPhoneHWCamera = message => {
    if (state === 'permission' || !message || typeof message !== 'object') return;
    if (message.state === 'running') {
      const wasStarting = state === 'starting';
      // Older hosts report running as soon as the session opens, even with no frames.
      if (!wasStarting && state !== 'running') return;
      if (wasStarting && !(message.rendered > 0)) return;
      window.clearTimeout(startTimer);
      setState('running');
      const width = Number(message.width);
      const height = Number(message.height);
      const fps = Number(message.fps);
      const latency = Number(message.latencyMs);
      byId('resolutionValue').textContent = width > 0 && height > 0 ? `${width} × ${height}` : '— × —';
      byId('fpsValue').textContent = Number.isFinite(fps) && fps > 0 ? `${Math.round(fps)} FPS` : '— FPS';
      byId('latencyValue').textContent = Number.isFinite(latency) && latency >= 0 ? `${Math.round(latency)} ms` : '— ms';
      const received = Number(message.received);
      const rendered = Number(message.rendered);
      const dropped = Number(message.dropped);
      byId('frameStats').textContent = `接收 ${Number.isFinite(received) ? received : '—'}  ·  渲染 ${Number.isFinite(rendered) ? rendered : '—'}  ·  丢帧 ${Number.isFinite(dropped) ? dropped : '—'}`;
      if (wasStarting && (pendingFilter || mode !== 0 || amount !== 0.8)) applyFilter();
      return;
    }
    if (message.state === 'stopped') {
      if (state === 'error') return; // Acknowledgement of the timeout's stop request.
      window.clearTimeout(startTimer);
      setState('stopped');
      return;
    }
    if (message.state === 'error') {
      window.clearTimeout(startTimer);
      setState('error');
      showNotice(message.error || '相机预览已中断，请点按重试。');
    }
  };

  byId('backButton').addEventListener('click', event => {
    if (event.isTrusted && window.PhoneHW && typeof window.PhoneHW.close === 'function') window.PhoneHW.close();
  });
  startButton.addEventListener('click', startPreview);
  stopButton.addEventListener('click', stopPreview);
  filterButtons.forEach(button => button.addEventListener('click', event => {
    if (!event.isTrusted) return;
    mode = Number(button.dataset.mode);
    updateFilterControls();
    applyFilter();
  }));
  slider.addEventListener('input', updateFilterControls);
  slider.addEventListener('input', applyFilter);

  updateFilterControls();
  setState('stopped');
  if (window.PhoneHW && typeof window.PhoneHW.ready === 'function') window.PhoneHW.ready();
})();
