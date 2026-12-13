(() => {
  'use strict';

  const byId = id => document.getElementById(id);
  const video = byId('preview');
  const startButton = byId('startButton');
  const stopButton = byId('stopButton');
  const notice = byId('notice');
  const canvas = byId('sampleCanvas');
  const meter = byId('brightnessMeter');
  const value = byId('brightnessValue');
  const analysisNote = byId('analysisNote');
  const meterTrack = document.querySelector('.meter');
  const context = canvas.getContext('2d', { willReadFrequently: true });

  let stream = null;
  let state = 'stopped';
  let generation = 0;
  let frame = 0;
  let lastSample = 0;

  const messages = {
    NotAllowedError: '相机权限被拒绝或未授予。请确认系统权限与页面授权后，再点按开启。',
    PermissionDeniedError: '相机权限被拒绝。请在系统设置中允许 DSH Pod 使用相机，再重试。',
    NotFoundError: '没有找到可用的相机。',
    NotReadableError: '相机暂时无法读取，可能正在被其他应用使用。请关闭占用相机的应用后重试。',
    OverconstrainedError: '相机不支持当前预览配置。',
    SecurityError: '当前页面无法安全访问相机，请从 DSH Pod 的受管应用入口打开。',
    AbortError: '相机启动被系统中断，请稍后重试。',
    TypeError: '当前 WebView 没有提供相机接口。请检查宿主版本与页面权限声明。'
  };

  function setState(next) {
    state = next;
    document.documentElement.dataset.state = next;
    byId('statusLabel').textContent = ({
      stopped: '待机', starting: '等待授权', running: '相机已开启', error: '无法启动'
    })[next] || '待机';
    startButton.hidden = next === 'running';
    startButton.disabled = next === 'starting';
    stopButton.hidden = next !== 'running';
    byId('idleMessage').hidden = next === 'running';
  }

  function showError(error) {
    const name = typeof error?.name === 'string' ? error.name : '';
    notice.textContent = messages[name] || '无法开启相机。请检查权限和设备状态后重试。';
    notice.hidden = false;
  }

  function clearError() {
    notice.textContent = '';
    notice.hidden = true;
  }

  function stopTracks(activeStream) {
    if (!activeStream) return;
    for (const track of activeStream.getTracks()) {
      try { track.stop(); } catch { /* Continue stopping other tracks. */ }
    }
  }

  function stopPreview({ announce = false } = {}) {
    generation++;
    if (frame) cancelAnimationFrame(frame);
    frame = 0;
    const activeStream = stream;
    stream = null;
    stopTracks(activeStream);
    video.srcObject = null;
    byId('resolutionValue').textContent = '等待相机';
    value.textContent = '—';
    meter.style.width = '0%';
    meterTrack.setAttribute('aria-valuenow', '0');
    analysisNote.textContent = '启动后会低频采样小尺寸画面，仅计算平均亮度。';
    if (state !== 'error') setState('stopped');
    if (announce) clearError();
  }

  function sample(timestamp, ticket) {
    if (ticket !== generation || state !== 'running' || !stream) return;
    frame = requestAnimationFrame(next => sample(next, ticket));
    if (timestamp - lastSample < 250 || video.readyState < 2 || !video.videoWidth) return;
    lastSample = timestamp;
    try {
      context.drawImage(video, 0, 0, canvas.width, canvas.height);
      const pixels = context.getImageData(0, 0, canvas.width, canvas.height).data;
      let total = 0;
      for (let i = 0; i < pixels.length; i += 4) {
        total += .2126 * pixels[i] + .7152 * pixels[i + 1] + .0722 * pixels[i + 2];
      }
      const brightness = Math.round(total / (pixels.length / 4) / 255 * 100);
      value.textContent = `${brightness}%`;
      meter.style.width = `${brightness}%`;
      meterTrack.setAttribute('aria-valuenow', String(brightness));
      byId('resolutionValue').textContent = `${video.videoWidth} × ${video.videoHeight}`;
      analysisNote.textContent = '仅在本机对小尺寸画面计算平均亮度，没有保存图像。';
    } catch {
      stopPreview();
      setState('error');
      notice.textContent = '无法读取预览画面。请停止相机并重新开启后重试。';
      notice.hidden = false;
    }
  }

  async function startPreview(event) {
    if (!event.isTrusted || state === 'starting' || state === 'running') return;
    clearError();
    const ticket = ++generation;
    setState('starting');
    if (!window.navigator?.mediaDevices?.getUserMedia) {
      setState('error');
      showError({ name: 'TypeError' });
      return;
    }
    try {
      // The prompt is tied to this explicit user gesture. Request video only.
      const opened = await window.navigator.mediaDevices.getUserMedia({
        audio: false,
        video: { facingMode: { ideal: 'environment' }, width: { ideal: 1280 }, height: { ideal: 720 } }
      });
      if (ticket !== generation || document.hidden) {
        stopTracks(opened);
        return;
      }
      stream = opened;
      video.srcObject = opened;
      video.muted = true;
      video.playsInline = true;
      await video.play();
      if (ticket !== generation || document.hidden) {
        if (stream === opened) stopPreview(); else stopTracks(opened);
        return;
      }
      setState('running');
      lastSample = 0;
      frame = requestAnimationFrame(timestamp => sample(timestamp, ticket));
    } catch (error) {
      if (ticket !== generation) return;
      stopPreview();
      setState('error');
      showError(error);
    }
  }

  startButton.addEventListener('click', startPreview);
  stopButton.addEventListener('click', event => {
    if (!event.isTrusted || state !== 'running') return;
    stopPreview({ announce: true });
  });
  byId('backButton').addEventListener('click', event => {
    if (!event.isTrusted) return;
    event.preventDefault();
    stopPreview();
    if (window.PhoneHW && typeof window.PhoneHW.close === 'function') window.PhoneHW.close();
  });

  function releaseOnLeave() {
    if (state === 'running' || state === 'starting') stopPreview();
  }
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) releaseOnLeave();
  });
  window.addEventListener('pagehide', releaseOnLeave);

  setState('stopped');
  if (window.PhoneHW && typeof window.PhoneHW.ready === 'function') window.PhoneHW.ready();
})();
