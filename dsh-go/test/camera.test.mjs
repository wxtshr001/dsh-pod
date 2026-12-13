import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import vm from 'node:vm'

const source = readFileSync(new URL('../skills/phonehw-native/assets/camera/ui.js',import.meta.url),'utf8')

function openPreview() {
  let rect = {left:20,top:100,right:380,bottom:600}
  let resize
  const timers = new Map()
  const calls = [], elements = new Map()
  const element = id => {
    if (!elements.has(id)) elements.set(id, {
      value:'80',dataset:{},classList:{toggle(){}},style:{setProperty(){}},setAttribute(){},
      addEventListener(type,fn){ this[type] = fn },
      getBoundingClientRect(){ assert.equal(id,'viewfinder'); return rect }
    })
    return elements.get(id)
  }
  const scope = {
    document:{getElementById:element,documentElement:element('html'),querySelectorAll:()=>[]},
    PhoneHW:{ready(){},camera(action,payload){ calls.push([action,JSON.parse(payload)]);return '{"accepted":true}' }},
    innerWidth:400,innerHeight:800,
    ResizeObserver:class { constructor(fn){resize=fn} observe(node){ assert.equal(node,element('viewfinder')) } },
    addEventListener(type,fn){ this[type]=fn },requestAnimationFrame(fn){ fn() },
    setTimeout(fn,ms){ timers.set(fn,ms); return fn },clearTimeout(fn){ timers.delete(fn) }
  }
  scope.window = scope
  vm.runInNewContext(source,scope)
  assert.deepEqual(calls,[])
  element('startButton').click({isTrusted:true})
  assert.deepEqual(calls[0],['start',{viewport:[.05,.125,.95,.75]}])
  return { element, calls, scope, timers, resize, setRect(box){ rect=box } }
}

test('zero-frame reports cannot cancel startup timeout or resurrect an expired preview', () => {
  const { scope, element, timers, calls } = openPreview()
  scope.onPhoneHWCamera({state:'running',received:1,rendered:0})
  assert.equal(element('html').dataset.state,'starting')
  const [[expire,ms]] = timers
  assert.equal(ms,12000)
  expire()
  assert.deepEqual(calls.at(-1),['stop',{}])
  scope.onPhoneHWCamera({state:'stopped'})
  scope.onPhoneHWCamera({state:'running',rendered:1})
  assert.equal(element('html').dataset.state,'error')
  assert.match(element('notice').textContent,/超时/)
  element('startButton').click({isTrusted:true})
  scope.onPhoneHWCamera({state:'running',rendered:1})
  assert.equal(element('html').dataset.state,'running')
  assert.equal(timers.size,0)
})

test('preview follows the viewfinder on start, layout changes and rotation, stops on pause', () => {
  const { calls, scope, resize, setRect } = openPreview()
  scope.onPhoneHWCamera({state:'running',rendered:1})
  setRect({left:20,top:100,right:380,bottom:560})
  resize()
  assert.deepEqual(calls.at(-1),['viewport',{viewport:[.05,.125,.95,.7]}])
  scope.innerWidth=800
  scope.innerHeight=400
  setRect({left:20,top:40,right:480,bottom:380})
  scope.resize()
  assert.deepEqual(calls.at(-1),['viewport',{viewport:[.025,.1,.6,.95]}])
  scope.onPhoneHWCamera({state:'stopped'})
  const count = calls.length
  setRect({left:20,top:40,right:580,bottom:380})
  resize()
  assert.equal(calls.length,count)
})
