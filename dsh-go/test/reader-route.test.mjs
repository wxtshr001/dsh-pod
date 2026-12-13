import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { runInNewContext } from 'node:vm'
import { test } from 'node:test'

const script = await readFile(new URL('../reader/ui.js', import.meta.url), 'utf8')
const book = {title:'示例书',chapters:[
  { title:'序章', blocks:[{text:'序章'}, {image:'1.png'}, {image:'2.png'}, {text:'渡船靠岸。'}] },
  { title:'后记', blocks:[{text:'第二章正文'}] }
]}
const target = {kind:'reader.paragraph',chapter:0,block:3}
const settled = () => new Promise(resolve => setImmediate(resolve))

async function launch(route, {accept = true} = {}) {
  const calls = [], writes = [], ids = new Map(), images = []
  function element(tag) {
    const listeners = {}
    const e = {
      children: [], style: {}, isConnected: true,
      classList: {add(){}, remove(){}, toggle(){}}, setAttribute(){},
      addEventListener(key, fn) { (listeners[key] ??= []).push(fn) },
      fire(key) { for (const fn of listeners[key] || []) fn() },
      append(...items) { e.children.push(...items) },
      replaceChildren(fragment) {
        for (const child of e.children) child.isConnected = false
        e.children = fragment.children
      },
      querySelector: q => e.children.find(child => q.startsWith('.') ? child.className === q.slice(1) : child.tag === q),
      querySelectorAll: () => [],
      scrollIntoView() { calls.push('scroll:' + e.textContent) },
      tag
    }
    if (tag === 'img') images.push(e)
    return e
  }
  function get(id) {
    if (!ids.has(id)) ids.set(id,element('div'))
    return ids.get(id)
  }
  const document = {body:element('body'), getElementById:get, querySelector:get,
    createElement:element, createDocumentFragment:()=>element('fragment')}
  const window = element('window')
  const PhoneHW = {
    version: () => '2.0.0',
    readAsset: () => JSON.stringify(book),
    readData: () => JSON.stringify({chapter:1,bookmarks:[1],font:17}),
    writeData: (name, value) => {writes.push([name,JSON.parse(value)]);return true},
    ready: () => calls.push('ready'), close: () => calls.push('close')
  }
  if (route !== undefined) PhoneHW.openRoute = () => typeof route === 'string' ? route : JSON.stringify(route)
  if (accept) PhoneHW.acceptRoute = () => calls.push('accept')
  runInNewContext(script, {document,window,PhoneHW})
  await settled()
  return {calls,writes,get,images,window}
}

test('ordinary opens, including legacy hosts, keep saved progress and bookmarks', async () => {
  for (const route of [undefined, '']) {
    const {calls,writes,get} = await launch(route, {accept:false})
    assert.deepEqual(calls, ['ready'])
    assert.equal(get('chapter-title').textContent,'后记')
    assert.equal(get('bookmark-label').textContent,'移除书签')
    assert.deepEqual(writes, [])
  }
})

test('raw chapter and block indices survive skipped headings and lazy images', async () => {
  const {calls,writes,get,images,window} = await launch(target)
  assert.deepEqual(calls, [])
  images[0].fire('load')
  await settled()
  assert.equal(get('chapter-content').children[2].className,'route-target')
  assert.deepEqual(calls,['scroll:渡船靠岸。','accept','ready'])
  images[1].fire('load')
  assert.equal(calls.at(-1),'scroll:渡船靠岸。')
  assert.deepEqual(writes, [])
  window.fire('pointerdown')
  images[1].fire('error')
  assert.equal(calls.length,4)
  get('back-button').fire('click')
  assert.deepEqual(writes,[['reading',{chapter:0,bookmarks:[1],font:17}]])
  assert.equal(calls.at(-1),'close')
})

test('first text block need not be a heading', async () => {
  const {calls,writes} = await launch({...target,chapter:1,block:0})
  assert.deepEqual(calls,['scroll:第二章正文','accept','ready'])
  assert.deepEqual(writes, [])
})

test('unusable routes fail before ready and never overwrite progress', async () => {
  for (const route of ['{', null, {...target,kind:'other'}, {...target,chapter:2},
    {...target,chapter:'0'}, {...target,block:-1}, {...target,block:0},
    {...target,block:1}, {...target,block:3.5}, {...target,block:5}]) {
    const {get,calls,writes} = await launch(route)
    assert.deepEqual(calls, [])
    assert.deepEqual(writes, [])
    assert.match(get('error-line').textContent,/重新搜索/)
  }
  const {calls,get} = await launch(target,{accept:false})
  assert.deepEqual(calls, [])
  assert.match(get('error-line').textContent,/重新搜索/)
})

test('a missing first image cancels handoff before acceptance or writes', async () => {
  const {calls,writes,images,get} = await launch(target)
  images[0].fire('error')
  await settled()
  assert.deepEqual(calls, [])
  assert.deepEqual(writes, [])
  assert.match(get('error-line').textContent,/插图加载失败/)
})

test('an explicit bookmark saves both the routed chapter and existing marks', async () => {
  const {get,writes,images} = await launch(target)
  images[0].fire('load')
  await settled()
  get('bookmark-button').fire('click')
  assert.deepEqual(writes,[['reading',{chapter:0,bookmarks:[0,1],font:17}]])
  get('next-button').fire('click')
  assert.equal(get('chapter-title').textContent,'后记')
  assert.equal(get('chapter-content').querySelector('.route-target'),undefined)
})

test('draft preview identifies a visible or selected paragraph without rewriting progress', async () => {
  const {get, images, window, writes} = await launch(target)
  assert.equal(JSON.stringify(window.phonehwContext()), '{}')
  images[0].fire('load')
  await settled()
  const content = get('chapter-content')
  const paragraph = content.querySelector('.route-target')
  paragraph.getBoundingClientRect = () => ({ top: -4, bottom: 100 })
  window.innerHeight = 600
  const snapshot = () => JSON.parse(JSON.stringify(window.phonehwContext()))
  assert.deepEqual(snapshot(), { chapter: 0, title: '序章', route: target })
  assert.deepEqual(writes, [])
  paragraph.contains = content.contains = node => node === paragraph
  window.getSelection = () => ({ anchorNode: paragraph, focusNode: paragraph, toString: () => '渡船' })
  assert.equal(snapshot().selectedText, '渡船')
  content.contains = () => false
  assert.equal(snapshot().selectedText, undefined)
  assert.deepEqual(writes, [])
  get('next-button').fire('click')
  get('chapter-content').children[0].getBoundingClientRect = () => ({ top: 701, bottom: 720 })
  assert.deepEqual(snapshot(), { chapter: 1, title: '后记' })
})
