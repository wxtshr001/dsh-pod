import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtemp, mkdir, writeFile, symlink, rm, lstat, readFile } from 'node:fs/promises'
import { join } from 'node:path'
import { tmpdir } from 'node:os'
import { inventory, hubStatus, cleanLink } from '../skills/phonehw-native/scripts/library.mjs'

const id = 'dsh-go-ac-remote'
const hub = 'dsh-go-phonehw-hub'
const link = (target, path) => symlink(target, path, process.platform === 'win32' ? 'junction' : 'dir')

async function fixture(t) {
  const root = await mkdtemp(join(tmpdir(), 'library-'))
  t.after(() => rm(root, { recursive: true, force: true }))
  const paths = { profile: join(root, 'web'), hub: join(root, 'hub'), roots: [join(root, 'apps'), join(root, 'opt')] }
  const modules = join(paths.profile, 'node_modules')
  const project = join(paths.roots[1], 'ac-remote')
  for (const dir of [modules, paths.hub, paths.roots[0], project]) await mkdir(dir, { recursive: true })
  const manifest = join(project, 'package.json')
  await writeFile(manifest, JSON.stringify({ name: id, phonehw: { schema: 3 } }))
  const profile = dependencies => writeFile(join(paths.profile, 'package.json'), JSON.stringify({ dependencies }))
  await profile({})
  return { paths, modules, project, manifest, profile, entry: join(modules, id) }
}

test('Hub distinguishes absent, incomplete, wrong target and installed web registration', async t => {
  const { paths, profile, modules, project } = await fixture(t)
  assert.equal((await hubStatus(paths)).state, 'missing')
  await profile({ [hub]: 'link:' + paths.hub })
  assert.equal((await hubStatus(paths)).state, 'incomplete')
  await link(project, join(modules, hub))
  assert.equal((await hubStatus(paths)).state, 'conflict')
  await rm(join(modules, hub))
  await link(paths.hub, join(modules, hub))
  assert.equal((await hubStatus(paths)).state, 'registered')
})

test('inventory separates Android, retained data, old web registration and project bytes without following links', async t => {
  const { paths, profile, project, manifest, entry } = await fixture(t)
  await link(project, entry)
  await link(paths.profile, join(project, 'linked'))
  await writeFile(join(project, 'backend.so'), 'bin')
  const report = await inventory({ apps: [], retained: [{ id, retained: true }] }, paths)
  assert.equal(report.projects.length, 1)
  const app = report.projects[0]
  assert.equal(app.installed, false)
  assert.equal(app.retained, true)
  assert.equal(app.staleLink, true)
  assert.equal(app.bytes, (await lstat(manifest)).size + 3)
  await profile({ [id]: 'link:' + project })
  const next = (await inventory({ apps: [{ id, error: 'damaged_app' }] }, paths)).projects[0]
  assert.equal(next.installed, true)
  assert.equal(next.registered, true)
  assert.equal(next.staleLink, false)
  await assert.rejects(inventory({ error: 'offline' }, paths))
  await assert.rejects(inventory({ apps: [], ok: false }, paths))
  const interrupted = await inventory({ apps: [] }, paths, 0)
  assert.equal(interrupted.incomplete, true)
})

test('a registered standalone project and a retained project are never labeled as orphaned', async t => {
  const { paths, profile, project } = await fixture(t)
  await profile({ [id]: 'link:' + project })
  const check = async retained => (await inventory({ apps: [], retained }, paths)).projects[0].orphaned
  assert.equal(await check([]), false)
  await profile({})
  assert.equal(await check([{ id, retained: true }]), false)
  assert.equal(await check([]), true)
  await rm(join(paths.profile, 'package.json'))
  assert.equal(await check([]), false)
})

test('only unlink an explicitly confirmed, unregistered matching PhoneHW link, never its source', async t => {
  const { paths, profile, project, manifest, entry } = await fixture(t)
  await link(project, entry)
  await assert.rejects(cleanLink(id, 'other', paths))
  await assert.rejects(cleanLink('../bad', '../bad', paths))
  await profile({ [id]: 'link:' + project })
  await assert.rejects(cleanLink(id, id, paths))
  await profile({})
  await cleanLink(id, id, paths)
  await assert.rejects(lstat(entry), { code: 'ENOENT' })
  assert.equal(JSON.parse(await readFile(manifest)).name, id)
  await link(paths.hub, entry)
  await assert.rejects(cleanLink(id, id, paths))
  assert.ok((await lstat(entry)).isSymbolicLink())
})

test('a missing or malformed web manifest cannot authorize link cleanup', async t => {
  const { paths, project, entry } = await fixture(t)
  await link(project, entry)
  const pkg = join(paths.profile, 'package.json')
  await rm(pkg)
  await assert.rejects(cleanLink(id, id, paths))
  await writeFile(pkg, '{"dependencies":false}')
  await assert.rejects(cleanLink(id, id, paths))
  assert.ok((await lstat(entry)).isSymbolicLink())
})
