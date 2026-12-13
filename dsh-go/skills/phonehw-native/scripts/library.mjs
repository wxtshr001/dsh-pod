import { lstat, opendir, readFile, realpath, unlink } from 'node:fs/promises'
import { homedir } from 'node:os'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const hub = 'dsh-go-phonehw-hub'
const appId = /^[a-z][a-z0-9.-]{0,63}$/
const defaults = {
  profile: join(process.env.HOME || homedir(), '.dsh/profiles/web'),
  roots: [resolve(process.env.PHONEHW_APPS_DIR || join(process.env.HOME || homedir(), 'apps')), '/opt/phonehw'],
  hub: fileURLToPath(new URL('../hub', import.meta.url)),
}

async function info(path) {
  try { return await lstat(path) }
  catch (error) { if (error.code !== 'ENOENT') throw error }
}

async function manifest(dir) {
  const file = join(dir, 'package.json')
  const stat = await info(file)
  if (!stat) return
  if (!stat.isFile() || stat.size > 1024 * 1024) throw Error('invalid package.json')
  return JSON.parse(await readFile(file, 'utf8'))
}

async function registrations({ profile }) {
  const pkg = await manifest(profile)
  if (pkg === undefined) return
  if (!pkg || typeof pkg !== 'object' || Array.isArray(pkg)) throw Error('invalid web profile')
  const ids = new Set()
  for (const key of ['dependencies', 'devDependencies', 'optionalDependencies', 'peerDependencies']) {
    if (!Object.hasOwn(pkg, key)) continue
    const entries = pkg[key]
    if (!entries || typeof entries !== 'object' || Array.isArray(entries)) throw Error('invalid web dependencies')
    for (const id of Object.keys(entries)) ids.add(id)
  }
  return ids
}

async function linkTarget({ profile }, id) {
  const modules = join(profile, 'node_modules')
  const dir = await info(modules)
  if (!dir) return
  if (!dir.isDirectory()) throw Error('unexpected node_modules link')
  const path = join(modules, id)
  const entry = await info(path)
  if (!entry) return
  if (!entry.isSymbolicLink()) return null
  try { return await realpath(path) }
  catch (error) { if (error.code !== 'ENOENT') throw error }
}

export async function hubStatus(paths = defaults) {
  const registered = (await registrations(paths))?.has(hub) === true
  const target = await linkTarget(paths, hub)
  const state = target !== undefined && target !== await realpath(paths.hub) ? 'conflict'
    : !registered ? 'missing' : target ? 'registered' : 'incomplete'
  return { state, hubRegistered: state === 'registered', label: '我的应用', profile: 'web' }
}

// Count logical bytes, never follow links into shared toolchains or other projects.
async function measure(path, budget) {
  let bytes = 0
  const dirs = [path]
  while (dirs.length) {
    const dir = dirs.pop()
    for await (const entry of await opendir(dir)) {
      if (Date.now() >= budget.until || --budget.left < 0) return null
      const child = join(dir, entry.name)
      if (entry.isDirectory()) dirs.push(child)
      else if (entry.isFile()) bytes += (await lstat(child)).size
    }
  }
  return bytes
}

export async function inventory(catalog, paths = defaults, timeoutMs = 1200) {
  if (!catalog || Object.hasOwn(catalog, 'error') || catalog.ok === false || catalog.success === false ||
      !Array.isArray(catalog.apps) || (catalog.retained !== undefined && !Array.isArray(catalog.retained)) ||
      [...catalog.apps, ...(catalog.retained ?? [])].some(a => typeof a?.id !== 'string' || !appId.test(a.id)))
    throw Error('invalid Android catalog')
  const installed = new Set(catalog.apps.map(a => a.id))
  const retained = new Set((catalog.retained ?? []).map(a => a.id))
  const budget = { until: Date.now() + timeoutMs, left: 50000 }
  const registered = await registrations(paths)
  const report = { ...await hubStatus(paths), incomplete: !registered, projects: [] }
  for (const root of new Set(paths.roots)) {
    const dir = await info(root)
    if (!dir) continue
    if (!dir.isDirectory()) { report.incomplete = true; continue }
    for await (const entry of await opendir(root)) {
      if (Date.now() >= budget.until || --budget.left < 0) { report.incomplete = true; break }
      if (!entry.isDirectory()) continue
      const path = join(root, entry.name)
      try {
        const pkg = await manifest(path)
        if (!pkg?.phonehw) continue
        const id = pkg.name
        if (typeof id !== 'string' || !appId.test(id) || id === hub) { report.incomplete = true; continue }
        const staleLink = !!registered && !registered.has(id) && await linkTarget(paths, id) === await realpath(path)
        const bytes = await measure(path, budget)
        if (bytes === null) report.incomplete = true
        report.projects.push({ id, path, bytes, installed: installed.has(id), retained: retained.has(id),
          registered: registered?.has(id) ?? null, staleLink,
          orphaned: !installed.has(id) && !retained.has(id) && registered?.has(id) === false })
      } catch { report.incomplete = true }
    }
  }
  return report
}

// Only unlink the old package manager entry. Never recurse or remove the destination.
export async function cleanLink(id, confirm, paths = defaults) {
  if (typeof id !== 'string' || !appId.test(id) || id !== confirm || id === hub) throw Error('invalid confirmation')
  const target = await linkTarget(paths, id)
  if (!target || !paths.roots.some(root => resolve(root) === dirname(target)))
    throw Error('unverified project path')
  const pkg = await manifest(target)
  if (pkg?.name !== id || ![2, 3].includes(pkg.phonehw?.schema)) throw Error('unverified PhoneHW project')
  if (await realpath(paths.profile) !== resolve(paths.profile) || (await registrations(paths))?.has(id) !== false ||
      await linkTarget(paths, id) !== target) throw Error('web registration changed or unavailable')
  await unlink(join(paths.profile, 'node_modules', id))
  return { id, linkRemoved: true, projectPreserved: true, reloadRequired: true }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const [command, ...args] = process.argv.slice(2)
  try {
    let result
    if (command === 'inventory' && !args.length) {
      const { requestPage } = await import('./release.mjs')
      const catalog = JSON.parse(await requestPage('{"op":"list"}'))
      result = { ...await inventory(catalog, defaults, 15000), apps: catalog.apps, retained: catalog.retained ?? [] }
    } else if (command === 'clean-link' && args.length === 4 && args[0] === '--id' && args[2] === '--confirm') {
      result = await cleanLink(args[1], args[3])
    } else if (command === 'hub-status' && !args.length) {
      result = await hubStatus()
      if (!result.hubRegistered) process.exitCode = result.state === 'conflict' ? 1 : 2
    } else throw Error('invalid arguments')
    console.log(JSON.stringify(result))
  } catch (error) {
    console.error('PhoneHW:', error.message)
    process.exitCode = 1
  }
}
