// Run inside the test phone's Ubuntu with DSH foreground. No grants or user books needed.
import assert from 'node:assert/strict'
import { execFile } from 'node:child_process'
import { createHash, randomUUID } from 'node:crypto'
import { mkdir, rm, writeFile } from 'node:fs/promises'
import { setTimeout as delay } from 'node:timers/promises'
import { promisify } from 'node:util'

const id = 'dsh-go-book-check-' + randomUUID()
const hash = data => createHash('sha256').update(data).digest('hex')
async function call(op, args = {}) {
  const { stdout } = await promisify(execFile)('/opt/phonehw/page',
    ['request', 'POST', '/v1/ui/open', '--input-json', JSON.stringify({ id, op, ...args })],
    { env: { LD_LIBRARY_PATH: '/opt/phonehw', PHONEHW_TOKEN_FILE: '/.phonehw-page-token' }, timeout: 15000 })
  const reply = JSON.parse(stdout)
  assert.ok(!reply.error, reply.error)
  return reply
}

async function stage(op, version, contents) {
  const ticket = randomUUID(), dir = '/opt/phonehw/.inbox/' + ticket
  await mkdir(dir + '/assets', { recursive: true })
  try {
    const files = []
    for (const [path, data] of Object.entries(contents)) {
      await writeFile(dir + '/' + path, data)
      files.push({ path, size: Buffer.byteLength(data), sha256: hash(data) })
    }
    const phonehw = { schema: 3, minRuntime: 5, dataVersion: 1, permissions: [], modules: [], ui: { entry: 'index.html' } }
    const manifest = JSON.stringify({ id, version, phonehw, files })
    await writeFile(dir + '/.manifest.json', manifest)
    return await call(op, { ticket, sha256: hash(manifest) })
  } finally {
    await rm(dir, { recursive: true, force: true })
  }
}

const book = (title, version) => stage('import', version, { 'book.json': JSON.stringify({ title }) })
function publish(version, scoped) {
  const context = { key: 'reading', fields: ['chapter', 'bookmarks', 'visits'] }
  if (scoped) context.libraryFile = 'book.json'
  return stage('publish', version, {
    'assets/agent.json': JSON.stringify({ schema: 1, summary: 'Book isolation check', context }),
    'index.html': '<!doctype html><meta name="viewport" content="width=device-width"><link rel="stylesheet" href="style.css"><body>Reader check<script src="ui.js"></script>',
    'style.css': 'body{font:24px sans-serif}',
    'ui.js': `
      const title = JSON.parse(PhoneHW.readAsset('library/book.json')).title
      const raw = PhoneHW.readData('reading')
      const saved = raw ? JSON.parse(raw) : {
        chapter: title === 'A' ? 3 : 8, bookmarks: title === 'A' ? [1] : [5, 6], visits: 0, privateNote: 'not projected'
      }
      saved.visits++
      document.body.append(' ' + title + ' chapter ' + saved.chapter)
      setTimeout(() => PhoneHW.close(), 6000)
      PhoneHW.ready()
      // Candidate writes are rejected until the health gate activates this release.
      const writer = setInterval(() => {
        if (!PhoneHW.writeData('reading', JSON.stringify(saved))) return
        clearInterval(writer)
        setTimeout(() => PhoneHW.close(), 350)
      }, 80)
    `,
  })
}

async function idle() {
  const deadline = Date.now() + 10000
  do {
    const status = await call('status')
    if (!status.busy) return status
    await delay(200)
  } while (Date.now() < deadline)
  throw Error('Fixture page still open: ' + id)
}

async function verify(expected) {
  const { current, revision } = await idle()
  const context = await call('context', { version: current, expectedRevision: revision })
  assert.equal(context.id, id)
  assert.equal(context.revision, revision)
  assert.equal(context.stateVersion, expected.visits ?? 0)
  assert.deepEqual(context.result, expected)
}

async function cleanup() {
  let status = await idle()
  if (status.current) {
    await call('uninstall', { version: status.current, expectedRevision: status.revision, confirm: id })
    status = await idle()
  }
  if (status.retained)
    assert.equal((await call('clearData', { expectedRevision: status.revision, confirm: id })).cleared, true)
  const { apps, retained } = await call('list')
  assert.ok(![...apps, ...retained].some(app => app.id === id))
}

console.log('Library fixture', id)
const before = await call('status')
assert.ok(!before.current && !before.retained && !before.revision && !before.busy)
try {
  await book('unused', '1.0.0')
  assert.ok((await call('list')).retained.some(app => app.id === id))
  await cleanup()
  assert.ok(!(await call('status')).library)
  console.log('Pre-install import cleanup PASS')

  const a = { chapter: 3, bookmarks: [1], visits: 1 }
  const b = { chapter: 8, bookmarks: [5, 6], visits: 1 }
  await book('A', '1.0.0')
  assert.equal((await publish('1.0.0', false)).opened, true)
  await verify(a)
  assert.equal((await publish('2.0.0', true)).opened, true)
  await verify({ ...a, visits: 2 })
  await book('B', '2.0.0')
  await verify({})
  assert.equal((await call('open')).opened, true)
  await verify(b)
  await book('A', '2.0.0')
  await verify({ ...a, visits: 2 })
  assert.equal((await call('open')).opened, true)
  await verify({ ...a, visits: 3 })
  await book('B', '2.0.0')
  await verify(b)
  console.log('Legacy progress migration, page read/write and Agent isolation A/B/A/B PASS')
} finally {
  await cleanup()
  console.log('Library fixture uninstalled and data cleared', id)
}
