import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import vm from 'node:vm'

const assets = new URL('../skills/phonehw-native/assets/webcamera/', import.meta.url)
const html = readFileSync(new URL('index.html', assets), 'utf8')
const css = readFileSync(new URL('style.css', assets), 'utf8')
const source = readFileSync(new URL('ui.js', assets), 'utf8')

function openCamera({ getUserMedia = async () => makeStream(), play = async () => {}, pixels } = {}) {
  const elements = new Map()
  const rafs = []
  let readyCount = 0
  let closeCount = 0
  const makeElement = id => ({
    id, value: '', textContent: '', hidden: false, disabled: false, muted: false,
    playsInline: false, srcObject: null, readyState: 2, videoWidth: 640, videoHeight: 480,
    dataset: {}, attributes: {}, style: { width: '' }, handlers: {},
    addEventListener(type, handler) { this.handlers[type] = handler },
    setAttribute(name, value) { this.attributes[name] = value },
    async play() { return play(this) },
  })
  const element = id => {
    if (!elements.has(id)) elements.set(id, makeElement(id))
    return elements.get(id)
  }
  const image = pixels || [255, 255, 255, 255]
  const ctx = {
    drawImage() {},
    getImageData() { return { data: Uint8ClampedArray.from(image) } },
  }
  const doc = {
    hidden: false, handlers: {},
    documentElement: element('root'),
    getElementById: element,
    querySelector(selector) { assert.equal(selector, '.meter'); return element('meter') },
    addEventListener(type, handler) { this.handlers[type] = handler },
  }
  element('sampleCanvas').getContext = type => { assert.equal(type, '2d'); return ctx }
  const scope = {
    handlers: {},
    document: doc,
    navigator: { mediaDevices: { getUserMedia } },
    PhoneHW: { ready() { readyCount++ }, close() { closeCount++ } },
    requestAnimationFrame(fn) { rafs.push(fn); return rafs.length },
    cancelAnimationFrame() {},
    performance: { now: () => 300 },
    addEventListener(type, handler) { this.handlers[type] = handler },
  }
  scope.window = scope
  vm.runInNewContext(source, scope)
  const click = (id, isTrusted = true) => element(id).handlers.click({ isTrusted, preventDefault() {} })
  return { click, doc, element, elements, rafs, scope, readyCount: () => readyCount, closeCount: () => closeCount }
}

function makeStream() {
  const track = { stopped: 0, stop() { this.stopped++ } }
  return { getTracks: () => [track], track }
}

test('template uses local assets and describes explicit permission and local-only processing', () => {
  assert.match(html, /<html lang="zh-CN">/)
  assert.match(html, /href="style\.css"/)
  assert.match(html, /src="ui\.js" defer/)
  assert.doesNotMatch(html, /<script(?![^>]*\bsrc=)[^>]*>/i)
  assert.doesNotMatch(html, /\sstyle=/i)
  assert.match(html, /系统会请求相机权限/)
  assert.match(html, /不会保存或上传/)
  assert.match(css, /\.viewfinder/)
  assert.doesNotMatch(css, /https?:\/\//i)
  assert.doesNotMatch(source, /\b(?:fetch|XMLHttpRequest|localStorage|indexedDB)\b/)
})

test('camera does not open on load or synthetic click and requests rear video only after a user gesture', async () => {
  const calls = []
  const env = openCamera({ getUserMedia: async options => { calls.push(options); return makeStream() } })
  assert.equal(env.readyCount(), 1)
  assert.deepEqual(calls, [])
  await env.click('startButton', false)
  assert.deepEqual(calls, [])
  await env.click('startButton')
  assert.equal(calls.length, 1)
  assert.equal(calls[0].audio, false)
  assert.equal(calls[0].video.facingMode.ideal, 'environment')
  assert.equal(env.element('preview').muted, true)
  assert.equal(env.element('preview').playsInline, true)
  assert.equal(env.element('root').dataset.state, 'running')
})

test('camera denial explains permissions and does not retry automatically', async () => {
  let attempts = 0
  const env = openCamera({ getUserMedia: async () => {
    attempts++
    throw Object.assign(new Error('denied'), { name: 'NotAllowedError' })
  } })
  await env.click('startButton')
  assert.equal(attempts, 1)
  assert.match(env.element('notice').textContent, /点按/)
  assert.doesNotMatch(env.element('notice').textContent, /被拒绝/)
  assert.equal(env.element('root').dataset.state, 'error')
  await Promise.resolve()
  assert.equal(attempts, 1)
})

test('stop button closes every video track and clears the preview', async () => {
  const stream = makeStream()
  const env = openCamera({ getUserMedia: async () => stream })
  await env.click('startButton')
  env.click('stopButton')
  assert.equal(stream.track.stopped, 1)
  assert.equal(env.element('preview').srcObject, null)
  assert.equal(env.element('root').dataset.state, 'stopped')
  assert.equal(env.element('brightnessValue').textContent, '—')
})

test('leaving the foreground stops tracks and never automatically reopens the camera', async () => {
  const stream = makeStream()
  let attempts = 0
  const env = openCamera({ getUserMedia: async () => { attempts++; return stream } })
  await env.click('startButton')
  env.doc.hidden = true
  env.doc.handlers.visibilitychange()
  assert.equal(stream.track.stopped, 1)
  assert.equal(env.element('root').dataset.state, 'stopped')
  assert.equal(attempts, 1)
  env.doc.hidden = false
  env.doc.handlers.visibilitychange()
  assert.equal(attempts, 1)
  await env.click('startButton')
  assert.equal(attempts, 2)
})

test('pending permission result is stopped when page becomes hidden', async () => {
  let resolveCamera
  const pending = new Promise(resolve => { resolveCamera = resolve })
  const env = openCamera({ getUserMedia: () => pending })
  const starting = env.click('startButton')
  assert.equal(env.element('root').dataset.state, 'starting')
  env.doc.hidden = true
  env.doc.handlers.visibilitychange()
  const stream = makeStream()
  resolveCamera(stream)
  await starting
  assert.equal(stream.track.stopped, 1)
  assert.equal(env.element('preview').srcObject, null)
  assert.equal(env.element('root').dataset.state, 'stopped')
})

test('camera frames are sampled locally at low resolution and summarized as brightness', async () => {
  const env = openCamera({ pixels: [255, 255, 255, 255, 0, 0, 0, 255] })
  await env.click('startButton')
  assert.equal(env.rafs.length, 1)
  env.rafs.shift()(300)
  assert.equal(env.element('brightnessValue').textContent, '50%')
  assert.equal(env.element('meter').attributes['aria-valuenow'], '50')
  assert.equal(env.element('resolutionValue').textContent, '640 × 480')
})

test('camera is stopped when the page is hidden and before host navigation', async () => {
  const stream = makeStream()
  const env = openCamera({ getUserMedia: async () => stream })
  await env.click('startButton')
  env.click('backButton')
  assert.equal(stream.track.stopped, 1)
  assert.equal(env.closeCount(), 1)
})

