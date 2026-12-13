import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { runInNewContext } from 'node:vm'

const source = await readFile(new URL('../../app/src/main/java/io/github/localsensorbridge/PageBootstrap.java',import.meta.url),'utf8')
const script = source.split('"""')[1]
function page() {
  const timers = new Map(), events = {}, errors = []
  let seq = 0, now = 0
  const on = (name, callback) => { events[name] = callback }
  const window = {
    setTimeout(callback, delay) { timers.set(++seq,{callback,due:now+delay}); return seq },
    clearTimeout(id) { timers.delete(id) },
    document: {hidden:false, addEventListener:on},
    performance: {now:()=>now},
    PhoneHW: {report:s=>errors.push(s)}, addEventListener:on,
  }
  window.window = window
  runInNewContext(script, window)
  const step = ms => {
    now += ms
    for (const [id, task] of [...timers]) if (task.due <= now && timers.delete(id)) task.callback()
  }
  return {window,events,errors,timers,step}
}
test('background pauses only that page and resumes outstanding timers without catch-up', () => {
  const a = page(), b = page()
  let x=0,y=0
  a.window.setInterval(()=>x++,50)
  b.window.setInterval(()=>y++,50)
  a.step(25)
  a.window.__phonehwVisibility(true)
  a.step(10000)
  b.step(50)
  assert.equal(x,0)
  assert.equal(y,1)
  assert.equal(a.timers.size,0)
  a.window.__phonehwVisibility(false)
  a.step(24)
  assert.equal(x,0)
  a.step(1)
  assert.equal(x,1)
})
test('visibility events and activity lifecycle must both allow dispatch', () => {
  const {window,events,step,timers} = page()
  window.document.hidden = true
  events.visibilitychange()
  const task = window.setTimeout(()=>assert.fail(),1)
  window.clearTimeout(task)
  let n = 0
  window.setTimeout(value=>n=value,30,9)
  window.__phonehwVisibility(true)
  window.document.hidden = false
  events.visibilitychange()
  assert.equal(timers.size,0)
  window.__phonehwVisibility(false)
  step(30)
  assert.equal(n,9)
  assert.equal(timers.size,0)
})
test('JS and rejected promises reach diagnostics', () => {
  const {events,errors} = page()
  events.error({lineno:8,message:'failure'})
  events.unhandledrejection({reason:'rejected'})
  assert.deepEqual(errors,['JS 8 failure','promise rejected'])
})
