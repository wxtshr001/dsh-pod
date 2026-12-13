import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { runInNewContext } from 'node:vm'

const source = async file => (await readFile(new URL(
  '../../app/src/main/java/io/github/localsensorbridge/' + file + '.java', import.meta.url), 'utf8')).split('"""')[1]
const bootstrap = await source('PageBootstrap')
const inspect = await source('PageDiagnostics')
const rect = { width: 50, height: 24, top: 0, left: 0, right: 50, bottom: 24 }
const offscreen = { ...rect, left: 500, right: 550 }
function element(tagName, box = rect, parentElement = null) {
  return { tagName, parentElement, getBoundingClientRect: () => box,
    matches: selector => selector.split(',').includes(tagName.toLowerCase()) }
}
function page(nodes = [], texts = []) {
  const events = {}, capture = {}, reports = []
  const body = element('BODY')
  const document = {
    body, documentElement: {clientWidth: 360, scrollWidth: 390, scrollHeight: 640},
    querySelectorAll: () => [body, ...nodes],
    createTreeWalker: () => ({nextNode: () => texts.shift()}),
    createRange() {
      let node
      return {selectNodeContents: n => {node = n}, getBoundingClientRect: () => node.box}
    },
    addEventListener() {}
  }
  const window = {
    document, innerHeight: 600, NodeFilter: {SHOW_TEXT: 4},
    addEventListener: (name, fn, options) => {
      events[name] = fn
      if (options === true || options?.capture) capture[name] = fn
    },
    PhoneHW: {report: message => reports.push(message)},
    getComputedStyle: e => ({visibility:'visible', opacity:'1', ...e.style}),
    setTimeout, clearTimeout
  }
  window.window = window
  runInNewContext(bootstrap, window)
  return {window, events, capture, reports, check: runInNewContext(inspect, window)}
}
test('candidate needs visible content, not a container, offscreen text or a broken image', () => {
  const hidden = element('DIV')
  hidden.style = {opacity:'0'}
  const broken = {...element('IMG'), complete:true, naturalWidth:0}
  const {check} = page([element('DIV'), element('BUTTON', rect, hidden), broken, element('CANVAS', offscreen)], [
    {data:'outside', parentElement:element('P'), box:offscreen},
    {data:'hidden', parentElement:hidden, box:rect}
  ])
  const report = check(true)
  assert.equal(report.rejection, 'page_blank')
  assert.equal(report.brokenImages, 1)
  assert.equal(report.offscreenElements, 1)
})
test('text, canvas or control render; overflow is diagnostic only', () => {
  for (const candidate of [page([], [{data:'ready', parentElement:element('P'), box:rect}]),
    page([element('CANVAS')]), page([element('BUTTON')])]) {
    const report = candidate.check(true)
    assert.equal(report.horizontalOverflow, true)
    assert.equal(report.rejection, '')
  }
})
test('startup exceptions and unhandled rejections reject trials but do not gate ordinary opens', () => {
  for (const event of ['error','unhandledrejection']) {
    const {check, events} = page([element('BUTTON')])
    events[event]({message:'failed',reason:'failed'})
    assert.equal(check(true).rejection, 'page_startup_error')
    assert.equal(check(false).rejection, '')
  }
})
test('non-bubbling resource errors reject a visible candidate without logging private URLs', () => {
  for (const tag of ['SCRIPT', 'IMG', 'LINK']) {
    const {check, capture, reports} = page([element('BUTTON')])
    const target = {...element(tag), src:'https://private.invalid/?content=secret'}
    capture.error?.({target, bubbles:false})
    assert.equal(check(true).rejection, 'page_startup_error')
    assert.equal(check(false).rejection, '')
    assert.deepEqual(reports, ['resource ' + tag])
  }
})
test('optional synchronous assertion runs only on a trial and must return true', () => {
  const {window,check} = page([element('BUTTON')])
  let count = 0
  window.phonehwHealthCheck = () => {count++; return true}
  assert.equal(check(false).rejection, '')
  assert.equal(count, 0)
  assert.equal(check(true).rejection, '')
  assert.equal(count, 1)
  for (const fn of [() => false, () => {throw Error('failed')}, async () => true]) {
    window.phonehwHealthCheck = fn
    assert.equal(check(true).rejection, 'page_assertion_failed')
  }
})
