import { createHash, randomUUID } from 'node:crypto'
import { constants as fsConstants, createReadStream } from 'node:fs'
import { copyFile, lstat, mkdir, open, readFile, readdir, rename, rm, writeFile } from 'node:fs/promises'
import { execFile as execFileCallback } from 'node:child_process'
import { promisify } from 'node:util'
import { basename, isAbsolute, join, relative, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'
import { isBuildCacheHit } from './cache.mjs'
import { binaries, moduleId as MODULE_ID } from './modules.mjs'

const execFile = promisify(execFileCallback)
const INBOX_ROOT = '/opt/phonehw/.inbox'
const PAGE_COMMAND = '/opt/phonehw/page'
const CHUNK_BYTES = 64 * 1024
const FILE_LIMIT = 32 * 1024 * 1024
const MODEL_LIMIT = 512 * 1024 * 1024
const TOTAL_LIMIT = 64 * 1024 * 1024
const DEX_LIMIT = 96 * 1024
const SO_LIMIT = 8 * 1024 * 1024
const FILE_COUNT_LIMIT = 256
const SEGMENT = /^[A-Za-z0-9_-][A-Za-z0-9_.-]{0,95}$/
const APP_ID = /^[a-z][a-z0-9.-]{0,63}$/
const READ_FLAGS = fsConstants.O_RDONLY | (fsConstants.O_NOFOLLOW ?? 0)

class ReleaseError extends Error {
  constructor(message, { publicCode } = {}) {
    super(message)
    this.publicCode = publicCode
  }
}

function invalid() {
  throw new ReleaseError('invalid input')
}

function safeSegment(value) {
  return typeof value === 'string' && SEGMENT.test(value)
}

function validVersion(value) {
  return typeof value === 'string' && /^\d{1,9}\.\d{1,9}\.\d{1,9}$/.test(value)
}

function exactKeys(value, keys) {
  return value && typeof value === 'object' && !Array.isArray(value) &&
    Object.keys(value).length === keys.length && keys.every(key => Object.hasOwn(value, key))
}

function validPermissions(permissions, allowed) {
  return Array.isArray(permissions) && permissions.every(permission => allowed.has(permission)) &&
    new Set(permissions).size === permissions.length
}

function validateSchema2(spec) {
  if (!exactKeys(spec, ['schema', 'minRuntime', 'ui', 'mode', 'dataVersion', 'permissions', 'backend']) ||
      spec.schema !== 2 || !Number.isInteger(spec.minRuntime) || spec.minRuntime < 2 || spec.minRuntime > 5 ||
      spec.dataVersion !== 1 || !['oneshot', 'session'].includes(spec.mode) ||
      !exactKeys(spec.ui, ['entry']) || spec.ui.entry !== 'index.html' ||
      !exactKeys(spec.backend, ['type', 'entry', 'abi']) || spec.backend.abi !== 1) return false

  const { mode, backend, permissions } = spec
  if (mode === 'session') {
    return spec.minRuntime >= 3 && backend.type === 'native' && backend.entry === 'phonehw_session' &&
      validPermissions(permissions, new Set(['microphone']))
  }
  if (!validPermissions(permissions, new Set()) ||
      !Object.hasOwn({ web: true, native: true, dex: true }, backend.type)) return false
  const allowedEntry = { web: 'index.html', native: 'phonehw_call', dex: 'local.plugin.Main' }
  return backend.entry === allowedEntry[backend.type]
}

export function validateSchema3(spec) {
  const required = ['schema', 'minRuntime', 'ui', 'dataVersion', 'permissions', 'modules']
  const optional = ['title', 'description', 'runtime', 'actions', 'shareMimeTypes']
  if (!spec || typeof spec !== 'object' || Array.isArray(spec) ||
      required.some(key => !Object.hasOwn(spec, key)) ||
      Object.keys(spec).some(key => !required.includes(key) && !optional.includes(key)) ||
      spec.schema !== 3 || ![4, 5, 6].includes(spec.minRuntime) || spec.dataVersion !== 1 ||
      !exactKeys(spec.ui, ['entry']) || spec.ui.entry !== 'index.html' ||
      !Array.isArray(spec.modules) || spec.modules.length > (spec.minRuntime === 6 ? 3 : 2)) return false

  if ((Object.hasOwn(spec, 'title') && (typeof spec.title !== 'string' || !spec.title.trim() || spec.title.length > 80)) ||
      (Object.hasOwn(spec, 'description') && (typeof spec.description !== 'string' || !spec.description.trim() || spec.description.length > 512)) ||
      (Object.hasOwn(spec, 'runtime') && spec.runtime !== 'phonehw')) return false

  if (Object.hasOwn(spec, 'shareMimeTypes')) {
    const types = spec.shareMimeTypes
    if (spec.minRuntime < 6 || !Array.isArray(types) || types.length < 1 || types.length > 16 ||
        types.some(type => typeof type !== 'string' ||
          !/^(?:\*\/\*|[a-z0-9.+-]{1,64}\/(?:\*|[a-z0-9.+-]{1,96}))$/.test(type) ||
          /[\r\n]/.test(type)) || new Set(types).size !== types.length) return false
  }

  const moduleIds = new Set()
  const moduleTypes = new Set()
  const modulesById = new Map()
  let nativeSessionAvailable = false
  let dexSessionAvailable = false
  let dexCount = 0
  for (const module of spec.modules) {
    const keys = ['id', 'type', 'mode', 'entry', 'abi']
    if (module?.actionProtocol === 'json-v1' && spec.minRuntime >= 5 && module.mode === 'oneshot')
      keys.push('actionProtocol')
    if (!exactKeys(module, keys) ||
        typeof module.id !== 'string' || !MODULE_ID.test(module.id) || moduleIds.has(module.id) || module.abi !== 1) return false
    moduleIds.add(module.id)
    modulesById.set(module.id, module)
    if (moduleTypes.has(module.type) && !(spec.minRuntime === 6 && module.type === 'dex')) return false
    moduleTypes.add(module.type)
    if (module.type === 'native') {
      if (module.mode === 'oneshot' && module.entry === 'phonehw_call') continue
      if (module.mode === 'session' && module.entry === 'phonehw_session') {
        nativeSessionAvailable = true
        continue
      }
      return false
    }
    if (module.type !== 'dex' || module.entry !== 'local.plugin.Main') return false
    if (++dexCount > 2) return false
    if (module.mode === 'session' && spec.minRuntime >= 5 && !dexSessionAvailable) dexSessionAvailable = true
    else if (module.mode !== 'oneshot') return false
  }
  if (Object.hasOwn(spec, 'actions')) {
    if (spec.minRuntime < 5 || !Array.isArray(spec.actions) || spec.actions.length > 16) return false
    const actionIds = new Set()
    const actionModules = new Set()
    for (const action of spec.actions) {
      const infrared = action?.effect === 'native.ir'
      const keys = ['id', 'module', 'description']
      if (infrared) keys.push('effect', 'stateKey')
      if (!exactKeys(action, keys) ||
          typeof action.id !== 'string' || !MODULE_ID.test(action.id) || actionIds.has(action.id) ||
          typeof action.module !== 'string' ||
          typeof action.description !== 'string' || !action.description.trim() || action.description.length > 120) return false
      const module = modulesById.get(action.module)
      if (!module || module.mode !== 'oneshot') return false
      if (!module.actionProtocol && actionModules.has(action.module)) return false
      if (infrared && (module.actionProtocol || module.type !== 'native' || !Array.isArray(spec.permissions) ||
          !spec.permissions.includes('ir.transmit') || typeof action.stateKey !== 'string' ||
          !/^[a-zA-Z0-9_-]{1,64}$/.test(action.stateKey))) return false
      actionIds.add(action.id)
      actionModules.add(action.module)
    }
  }
  const allowedPermissions = new Set(['ir.transmit'])
  if (spec.minRuntime >= 5) {
    for (const permission of ['camera', 'camera.web', 'microphone.web', 'files.pick', 'haptic',
      'wasm', 'model.files', 'sensors', 'location', 'system.actions']) allowedPermissions.add(permission)
  }
  if (nativeSessionAvailable) allowedPermissions.add('microphone')
  if (dexSessionAvailable) allowedPermissions.add('bluetooth')
  return validPermissions(spec.permissions, allowedPermissions)
}

async function readProject(projectDir, referenceOnly) {
  let pkg
  try {
    pkg = JSON.parse(await readFile(join(projectDir, 'package.json'), 'utf8'))
  } catch {
    invalid()
  }
  if (typeof pkg?.name !== 'string' || !/^[a-z][a-z0-9.-]{0,63}$/.test(pkg.name)) invalid()
  if (referenceOnly) return { id: pkg.name }
  if (!validVersion(pkg.version)) invalid()

  const spec = pkg.phonehw
  if (!((spec?.schema === 2 && validateSchema2(spec)) || (spec?.schema === 3 && validateSchema3(spec)))) invalid()
  return { id: pkg.name, version: pkg.version, phonehw: spec }
}

function resourceLimit(path) {
  const name = basename(path).toLowerCase()
  if (name.endsWith('.dex')) return DEX_LIMIT
  if (name.endsWith('.so')) return SO_LIMIT
  return FILE_LIMIT
}

function validatePath(path) {
  const segments = path.split('/')
  if (segments.length > 8 || segments.some(segment => !safeSegment(segment))) invalid()
}

async function addFile(files, source, relativePath) {
  validatePath(relativePath)
  let stat
  try {
    stat = await lstat(source)
  } catch {
    invalid()
  }
  if (stat.isSymbolicLink() || !stat.isFile() || stat.size > Math.min(FILE_LIMIT, resourceLimit(relativePath))) invalid()
  files.push({ path: relativePath, source, scannedSize: stat.size })
  if (files.length > FILE_COUNT_LIMIT) invalid()
}

async function walkDirectory(directory, prefix, files) {
  let entries
  try {
    entries = await readdir(directory, { withFileTypes: true })
  } catch {
    invalid()
  }
  entries.sort((left, right) => left.name < right.name ? -1 : left.name > right.name ? 1 : 0)
  for (const entry of entries) {
    if (!safeSegment(entry.name)) invalid()
    const source = join(directory, entry.name)
    const relativePath = prefix ? `${prefix}/${entry.name}` : entry.name
    validatePath(relativePath)
    let stat
    try {
      stat = await lstat(source)
    } catch {
      invalid()
    }
    if (stat.isSymbolicLink()) invalid()
    if (stat.isDirectory()) {
      await walkDirectory(source, relativePath, files)
    } else if (stat.isFile()) {
      await addFile(files, source, relativePath)
    } else {
      invalid()
    }
  }
}

async function collectPublishFiles(projectDir, phonehw) {
  const files = []
  for (const name of ['index.html', 'style.css', 'ui.js']) {
    await addFile(files, join(projectDir, name), name)
  }

  const assetsDir = join(projectDir, 'assets')
  try {
    const stat = await lstat(assetsDir)
    if (stat.isSymbolicLink() || !stat.isDirectory()) invalid()
    await walkDirectory(assetsDir, 'assets', files)
  } catch (error) {
    if (error instanceof ReleaseError) throw error
    if (error?.code !== 'ENOENT') invalid()
  }

  for (const [type, name] of binaries(phonehw)) {
    let directory = projectDir
    for (const segment of name.split('/').slice(0, -1)) {
      directory = join(directory, segment)
      const stat = await lstat(directory)
      if (stat.isSymbolicLink() || !stat.isDirectory()) invalid()
    }
    await addFile(files, join(projectDir, name), name)
    files.at(-1).backend = type
  }
  if (phonehw.schema === 3 && phonehw.permissions.includes('camera')) {
    const shader = files.find(file => file.path === 'assets/filter.glsl')
    if (shader ? shader.scannedSize === 0 || shader.scannedSize > 65536 :
        !phonehw.modules.some(m => m.type === 'dex' && m.mode === 'session')) invalid()
  }
  return sortFiles(files)
}

async function collectImportFiles(projectDir, importDir, model) {
  const sourceRoot = resolve(projectDir, importDir)
  const projectRoot = resolve(projectDir)
  const relativeProject = relative(projectRoot, sourceRoot)
  if (relativeProject === '' || relativeProject === '..' || relativeProject.startsWith(`..${sep}`) || isAbsolute(relativeProject)) invalid()

  let parent = projectRoot
  for (const part of relativeProject.split(sep)) {
    parent = join(parent, part)
    if (!(await lstat(parent)).isDirectory()) invalid()
  }
  const files = []
  if (model) {
    const entries = await readdir(sourceRoot, { withFileTypes: true })
    const entry = entries[0]
    if (entries.length !== 1 || !entry.isFile() || !safeSegment(entry.name) ||
        !/^[a-zA-Z0-9_-]{1,64}\.(onnx|tflite|bin|gguf|task|safetensors|weights|model)$/.test(entry.name)) invalid()
    const source = join(sourceRoot, entry.name)
    const stat = await lstat(source)
    if (!stat.isFile() || !stat.size || stat.size > MODEL_LIMIT) invalid()
    files.push({ path: entry.name, source, scannedSize: stat.size })
  } else {
    await walkDirectory(sourceRoot, '', files)
  }
  return sortFiles(files)
}

function sortFiles(files) {
  files.sort((left, right) => left.path < right.path ? -1 : left.path > right.path ? 1 : 0)
  if (!files.length || files.length > FILE_COUNT_LIMIT) invalid()
  return files
}

function checkTotals(files) {
  let total = 0
  for (const file of files) {
    if (file.scannedSize > Math.min(FILE_LIMIT, resourceLimit(file.path))) invalid()
    total += file.scannedSize
    if (total > TOTAL_LIMIT) invalid()
  }
}

// Match the host's format checks on the same bytes we hash and optionally stage.
function checkBackend(type, header, size) {
  if (type === 'native') {
    if (size < 64 || header.readUInt32LE() !== 0x464c457f || header[4] !== 2 || header[5] !== 1 ||
        header.readUInt16LE(16) !== 3 || header.readUInt16LE(18) !== 183) invalid()
  } else if (size < 112 || header.toString('latin1', 0, 4) !== 'dex\n' ||
      header[7] !== 0 || header.readUInt32LE(32) !== size) invalid()
}

async function hashFile(file, destination) {
  const hash = createHash('sha256')
  const header = file.backend && Buffer.alloc(36)
  let size = 0
  const output = destination && await open(destination, 'wx')
  try {
    for await (const chunk of createReadStream(file.source, { flags: READ_FLAGS, highWaterMark: CHUNK_BYTES })) {
      if (header && size < header.length) chunk.copy(header, size)
      size += chunk.length
      if (size > file.scannedSize) invalid()
      hash.update(chunk)
      if (output) await output.writeFile(chunk)
    }
  } finally {
    await output?.close()
  }
  if (size !== file.scannedSize) invalid()
  if (header) checkBackend(file.backend, header, size)
  return { path: file.path, size, sha256: hash.digest('hex') }
}

async function buildManifest(project, files, ticketDir) {
  if (project.model) {
    if (files.length !== 1 || !files[0].scannedSize || files[0].scannedSize > MODEL_LIMIT) invalid()
  } else checkTotals(files)
  const manifestFiles = []
  for (const file of files) {
    const destination = ticketDir && join(ticketDir, file.path)
    if (destination) await mkdir(join(destination, '..'), { recursive: true })
    manifestFiles.push(await hashFile(file, destination))
  }
  return { id: project.id, version: project.version, phonehw: project.phonehw, files: manifestFiles,
    ...(project.model ? { model: true } : {}) }
}

function manifestBytes(manifest) {
  return Buffer.from(JSON.stringify(manifest), 'utf8')
}

async function stageTicket(project, files, inboxRoot) {
  const ticket = randomUUID()
  let ticketDir
  try {
    await mkdir(inboxRoot, { recursive: true })
    ticketDir = join(inboxRoot, ticket)
    await mkdir(ticketDir)
    const manifest = await buildManifest(project, files, ticketDir)
    const bytes = manifestBytes(manifest)
    const sha256 = createHash('sha256').update(bytes).digest('hex')
    await writeFile(join(ticketDir, '.manifest.json'), bytes, { flag: 'wx' })
    return { ticket, ticketDir, manifest, sha256 }
  } catch (error) {
    if (ticketDir) await rm(ticketDir, { recursive: true, force: true }).catch(() => {})
    if (error instanceof ReleaseError) throw error
    invalid()
  }
}

async function collectGitSource(projectDir) {
  try {
    const { stdout: inside } = await execFile('git', ['rev-parse', '--is-inside-work-tree'], {
      cwd: projectDir,
      timeout: 5000,
      maxBuffer: 64 * 1024,
    })
    if (inside.trim() !== 'true') return undefined

    let commit = null
    try {
      const { stdout: head } = await execFile('git', ['rev-parse', '--verify', 'HEAD'], {
        cwd: projectDir,
        timeout: 5000,
        maxBuffer: 64 * 1024,
      })
      const trimmed = head.trim()
      if (/^[0-9a-f]{40}$/i.test(trimmed)) commit = trimmed.toLowerCase()
    } catch {
      // Unborn HEAD (no commits yet) keeps commit: null.
    }

    const { stdout: statusOut } = await execFile(
      'git',
      ['-c', 'core.quotePath=false', 'status', '--porcelain', '-z', '--', '.'],
      {
        cwd: projectDir,
        timeout: 5000,
        maxBuffer: 1024 * 1024,
      },
    )
    const dirtyFiles = []
    const tokens = statusOut.split('\0')
    for (let i = 0; i < tokens.length; i++) {
      const entry = tokens[i]
      if (!entry) continue
      const x = entry[0]
      const y = entry[1]
      const filePath = entry.slice(3)
      if (x === 'R' || x === 'C' || y === 'R' || y === 'C') i++
      if (!filePath || filePath === '.phonehw' || filePath === '.phonehw/' ||
          filePath.startsWith('.phonehw/') || filePath.includes('/.phonehw/') ||
          filePath.endsWith('/.phonehw')) {
        continue
      }
      dirtyFiles.push(filePath)
    }
    const clean = dirtyFiles.length === 0
    return clean ? { commit, clean: true } : { commit, clean: false, dirtyFiles: dirtyFiles.slice(0, 50) }
  } catch {
    return undefined
  }
}

async function stagedSource(projectDir, before, manifest) {
  if (!before) return undefined
  // The default build records both its inputs and output. Custom artifacts can
  // still be published, but a clean checkout alone cannot attest to their origin.
  const artifacts = new Map(binaries(manifest.phonehw).map(([kind, path]) => [path, kind]))
  const matches = await Promise.all(manifest.files.filter(f => artifacts.has(f.path)).map(f => isBuildCacheHit({
    projectDir, kind: artifacts.get(f.path), output: f.path, expectedSha256: f.sha256,
  })))
  const after = await collectGitSource(projectDir)
  if (!after || before.commit !== after.commit || before.clean !== after.clean)
    return { commit: null, clean: false, changedDuringStaging: true }
  return matches.length ? { ...before, buildVerified: matches.every(Boolean) } : before
}

async function saveHistory(projectDir, manifest, sha256, source) {
  const historyDir = join(projectDir, '.phonehw', 'history')
  const destination = join(historyDir, `${manifest.version}.json`)
  const temporary = join(historyDir, `.${manifest.version}.${randomUUID()}.tmp`)
  const record = { ...manifest, sha256, ...(source ? { source } : {}) }
  const bytes = manifestBytes(record)
  try {
    await mkdir(historyDir, { recursive: true })
    await writeFile(temporary, bytes, { flag: 'wx' })
    await rename(temporary, destination)
  } catch {
    await rm(temporary, { force: true }).catch(() => {})
    invalid()
  }
}

function safePageErrorCode(stderr) {
  if (typeof stderr !== 'string') return undefined
  const prefixes = '(?:page|resource|manifest|invalid|incompatible|immutable|unsupported|tap|dex|version|missing|damaged|revision|screenshot|app|activation|action|gc|import|ir|request_id|state|host)'
  return stderr.match(new RegExp(`\\b(${prefixes}_[a-z0-9_]{1,80})\\b`, 'i'))?.[1].toLowerCase()
}

function isHostTimeoutError(error) {
  return error?.killed === true || error?.code === 'ETIMEDOUT' ||
    // Older native page clients exit before the Node timeout, with strerror(ETIMEDOUT).
    /^status=-1 (?:Connection timed out|Operation timed out)\s*$/.test(error?.stderr ?? '')
}

export async function requestPage(input, timeout = 120000) {
  try {
    const { stdout } = await execFile(PAGE_COMMAND, [
      'request', 'POST', '/v1/ui/open', '--input-json', input,
    ], {
      env: { PATH: '/usr/bin:/bin', LD_LIBRARY_PATH: '/opt/phonehw', PHONEHW_TOKEN_FILE: '/.phonehw-page-token' },
      timeout,
      maxBuffer: 1024 * 1024,
    })
    return stdout
  } catch (error) {
    // Distinguish host_timeout so callers inspect `status` instead of blindly retrying.
    const publicCode = safePageErrorCode(error?.stderr) ?? (isHostTimeoutError(error) ? 'host_timeout' : undefined)
    throw new ReleaseError('host request failed', { publicCode })
  }
}

function parseHostResponse(stdout) {
  let response
  try {
    response = JSON.parse(stdout)
  } catch {
    throw new ReleaseError('host response failed')
  }
  if (!response || typeof response !== 'object' || Array.isArray(response) ||
      Object.hasOwn(response, 'error') || response.ok === false || response.success === false) {
    const publicCode = typeof response?.error === 'string' ? safePageErrorCode(response.error) : undefined
    throw new ReleaseError('host response failed', { publicCode })
  }
  return response
}

function validReceipt(response, id, expectedRevision, changed) {
  return (response.id === undefined || response.id === id) &&
    Number.isSafeInteger(response.revision) && response.revision >= 0 &&
    (expectedRevision === undefined || response.revision === expectedRevision + Number(changed))
}

async function uninstall(request, id, version, expectedRevision, clearData) {
  const status = async () => parseHostResponse(await request(JSON.stringify({ op: 'status', id })))
  const before = await status()
  if (before.id !== id || before.current !== version || before.revision !== expectedRevision)
    throw new ReleaseError('target changed', { publicCode: 'revision_conflict' })
  if (before.retainsDataOnUninstall !== true)
    throw new ReleaseError('unsafe legacy host', { publicCode: 'unsupported_uninstall' })
  if (clearData && before.supportsClearDataOnUninstall !== true)
    throw new ReleaseError('unsupported wipe', { publicCode: 'unsupported_clear_data' })
  if (before.busy) throw new ReleaseError('busy', { publicCode: 'app_busy' })

  try {
    const raw = await request(JSON.stringify({
      op: 'uninstall', id, version, confirm: id, ...(clearData ? { clearData: true } : {}), expectedRevision,
    }))
    const result = parseHostResponse(raw)
    const { cleared = false } = result
    if ((before.supportsClearDataOnUninstall === true && result.id !== id) ||
        !validReceipt(result, id, expectedRevision, true) || result.uninstalled !== true ||
        result.retained !== !clearData || cleared !== clearData) invalid()
    return raw
  } catch (error) {
    // A timeout or malformed receipt can follow an already committed uninstall. Never retry a deletion.
    const after = await status().catch(() => null)
    if (after?.id === id && after.revision === expectedRevision + 1 && !Object.hasOwn(after, 'current') &&
        after.retained === true)
      throw new ReleaseError('retained', { publicCode: 'uninstalled_data_retained' })
    throw error
  }
}

async function screenshot(project, destination, cwd, inboxRoot, request) {
  const ticket = randomUUID()
  const ticketDir = join(inboxRoot, ticket)
  let ticketCreated = false
  try {
    await mkdir(inboxRoot, { recursive: true, mode: 0o700 })
    await mkdir(ticketDir, { mode: 0o700 })
    ticketCreated = true
    const responseText = await request(JSON.stringify({ op: 'screenshot', id: project.id, ticket }))
    const response = parseHostResponse(responseText)
    if (response.exported !== true) invalid()

    const source = join(ticketDir, 'page.png')
    const stat = await lstat(source)
    if (stat.isSymbolicLink() || !stat.isFile()) invalid()
    const outputPath = resolve(cwd, destination)
    try {
      const existing = await lstat(outputPath)
      if (existing.isSymbolicLink() || !existing.isFile()) invalid()
    } catch (error) {
      if (error instanceof ReleaseError) throw error
      if (error?.code !== 'ENOENT') invalid()
    }
    await copyFile(source, outputPath)
    return destination
  } catch (error) {
    if (error instanceof ReleaseError) throw error
    invalid()
  } finally {
    if (ticketCreated) await rm(ticketDir, { recursive: true, force: true }).catch(() => { throw new ReleaseError('cleanup failed') })
  }
}

function writeRaw(stream, value) {
  stream.write(value)
}

async function cleanupTicket(ticketDir, confirmed, stderr) {
  try {
    await rm(ticketDir, { recursive: true, force: true })
  } catch {
    if (confirmed) writeRaw(stderr, 'release: warning: cleanup_failed\n')
    else throw new ReleaseError('cleanup failed')
  }
}

export async function runCli(argv = process.argv.slice(2), dependencies = {}) {
  const cwd = resolve(dependencies.cwd ?? process.cwd())
  const stdout = dependencies.stdout ?? process.stdout
  const stderr = dependencies.stderr ?? process.stderr
  const inboxRoot = dependencies.inboxRoot ?? INBOX_ROOT
  const request = dependencies.requestHost ?? requestPage

  try {
    const [command, ...rawArgs] = argv
    if (command === 'dex-build-plan') {
      if (rawArgs.length) invalid()
      const { phonehw } = await readProject(cwd, false)
      if (phonehw.schema !== 3 || phonehw.minRuntime !== 6) invalid()
      for (const module of phonehw.modules)
        if (module.type === 'dex') stdout.write(module.id + '\n')
      return 0
    }
    const guard = {}
    const lifecycle = ['archive', 'restore', 'uninstall', 'clear-data'].includes(command)
    const idCapable = lifecycle || ['status', 'gc'].includes(command)
    let explicitId
    let args = rawArgs
    if (idCapable && args[0] === '--id') {
      if (args.length < 2 || !APP_ID.test(args[1])) invalid()
      explicitId = args[1]
      args = args.slice(2)
    }
    if ((['publish', 'import', 'import-model', 'rollback'].includes(command) || lifecycle || command === 'gc' && args[0] === '--apply') &&
        process.env.PHONEHW_EXPECTED_REVISION !== undefined) {
      const expected = process.env.PHONEHW_EXPECTED_REVISION
      if (!/^(0|[1-9][0-9]*)$/.test(expected) || !Number.isSafeInteger(Number(expected))) invalid()
      guard.expectedRevision = Number(expected)
    }
    if (!['check', 'publish', 'import', 'import-model', 'rollback', 'status', 'open', 'list', 'logs', 'inspect', 'diagnose', 'screenshot', 'gc', 'action', 'archive', 'restore', 'uninstall', 'clear-data'].includes(command)) invalid()
    if (command === 'list') {
      if (args.length !== 0) invalid()
      const responseText = await request(JSON.stringify({ op: 'list' }))
      const response = parseHostResponse(responseText)
      if (!Array.isArray(response.apps)) invalid()
      writeRaw(stdout, responseText)
      return 0
    }
    const source = command === 'publish' ? await collectGitSource(cwd) : undefined
    const project = explicitId
      ? { id: explicitId }
      : await readProject(cwd, ['open', 'status', 'rollback', 'logs', 'inspect', 'diagnose', 'screenshot', 'gc', 'action', 'archive', 'restore', 'uninstall', 'clear-data'].includes(command))

    if (command === 'check' || command === 'publish') {
      if (args.length !== 0) invalid()
      const files = await collectPublishFiles(cwd, project.phonehw)
      if (command === 'check') {
        const manifest = await buildManifest(project, files)
        const bytes = manifestBytes(manifest)
        const result = { ...manifest, sha256: createHash('sha256').update(bytes).digest('hex') }
        writeRaw(stdout, JSON.stringify(result))
        return 0
      }
      const staged = await stageTicket(project, files, inboxRoot)
      let confirmed = false
      try {
        // Freeze the source identity before the host can activate or wait for the user.
        const recorded = await stagedSource(cwd, source, staged.manifest)
        const responseText = await request(JSON.stringify({
          op: 'publish', id: project.id, ticket: staged.ticket, sha256: staged.sha256, ...guard,
        }))
        const response = parseHostResponse(responseText)
        if ((response.opened !== true && response.published !== true) ||
            (response.version !== undefined && response.version !== project.version)) invalid()
        confirmed = true
        writeRaw(stdout, responseText)
        try {
          await saveHistory(cwd, staged.manifest, staged.sha256, recorded)
        } catch {
          writeRaw(stderr, 'release: warning: history_save_failed\n')
        }
      } finally {
        await cleanupTicket(staged.ticketDir, confirmed, stderr)
      }
      return 0
    }

    if (command === 'import' || command === 'import-model') {
      const model = command === 'import-model'
      if (args.length < 1 || args.length > 2 || args.length === 2 && !MODULE_ID.test(args[1])) invalid()
      const name = args[1]
      if (model && (!name || !project.phonehw.permissions.includes('model.files'))) invalid()
      const files = await collectImportFiles(cwd, args[0], model)
      if (model) {
        const host = parseHostResponse(await request(JSON.stringify({ op: 'capabilities' })))
        if (host.modelFiles !== true) invalid()
        project.model = true
      }
      const staged = await stageTicket(project, files, inboxRoot)
      let confirmed = false
      try {
        const responseText = await request(JSON.stringify({
          op: 'import', id: project.id, ...(model ? { model: true } : {}), ...(name === undefined ? {} : { name }),
          ticket: staged.ticket, sha256: staged.sha256, ...guard,
        }))
        const response = parseHostResponse(responseText)
        if (response.imported !== true ||
            (model && (response.model !== true || response.name !== name || response.sha256 !== staged.sha256 ||
              !validReceipt(response, project.id, guard.expectedRevision, true))) ||
            (response.sha256 !== undefined && response.sha256 !== staged.sha256)) invalid()
        confirmed = true
        writeRaw(stdout, responseText)
      } finally {
        await cleanupTicket(staged.ticketDir, confirmed, stderr)
      }
      return 0
    }

    if (command === 'rollback') {
      if (args.length !== 1 || !validVersion(args[0])) invalid()
      const responseText = await request(JSON.stringify({ op: 'rollback', id: project.id, version: args[0], ...guard }))
      const response = parseHostResponse(responseText)
      if (response.opened !== true ||
          (response.version !== undefined && response.version !== args[0])) invalid()
      writeRaw(stdout, responseText)
      return 0
    }

    if (command === 'gc') {
      const apply = args[0] === '--apply'
      const keep = apply ? args.slice(1) : args
      if ((apply && guard.expectedRevision === undefined) || keep.some(version => !validVersion(version))) invalid()
      const responseText = await request(JSON.stringify({ op: 'gc', id: project.id, apply, keep, ...guard }))
      const response = parseHostResponse(responseText)
      if (response.apply !== apply || !Array.isArray(response.versions) || !Array.isArray(response.imports) ||
          !response.versions.every(validVersion) ||
          !response.imports.every(digest => typeof digest === 'string' && /^[a-f0-9]{64}$/.test(digest)) ||
          !validReceipt(response, project.id, guard.expectedRevision, response.versions.length + response.imports.length > 0)) invalid()
      writeRaw(stdout, responseText)
      return 0
    }

    if (command === 'archive' || command === 'restore') {
      if (args.length !== 0 || guard.expectedRevision === undefined) invalid()
      const archived = command === 'archive'
      const responseText = await request(JSON.stringify({
        op: 'archive', id: project.id, archived, ...guard,
      }))
      const response = parseHostResponse(responseText)
      // Already in the requested state is a successful no-op.
      if (response.archived !== archived ||
          !validReceipt(response, project.id, guard.expectedRevision, response.revision !== guard.expectedRevision)) invalid()
      writeRaw(stdout, responseText)
      return 0
    }

    if (command === 'uninstall') {
      if (guard.expectedRevision === undefined || args.length < 3 || args.length > 4) invalid()
      const version = args[0]
      if (!validVersion(version)) invalid()
      let confirm
      let clearData = false
      for (let i = 1; i < args.length; i++) {
        if (args[i] === '--confirm' && confirm === undefined && i + 1 < args.length) {
          confirm = args[++i]
        } else if (args[i] === '--clear-data' && !clearData) {
          clearData = true
        } else invalid()
      }
      if (confirm !== project.id) invalid()
      writeRaw(stdout, await uninstall(request, project.id, version, guard.expectedRevision, clearData))
      return 0
    }

    if (command === 'clear-data') {
      if (guard.expectedRevision === undefined || args.length !== 2 || args[0] !== '--confirm' || args[1] !== project.id) invalid()
      const responseText = await request(JSON.stringify({
        op: 'clearData', id: project.id, confirm: project.id, ...guard,
      }))
      const response = parseHostResponse(responseText)
      if (response.cleared !== true || (response.retained !== undefined && response.retained !== false) ||
          !validReceipt(response, project.id, guard.expectedRevision, true)) invalid()
      writeRaw(stdout, responseText)
      return 0
    }

    if (command === 'action') {
      if (args.length < 1 || args.length > 2 || !MODULE_ID.test(args[0])) invalid()
      const input = args[1] ?? ''
      if (Buffer.byteLength(input, 'utf8') > 8192) invalid()
      const responseText = await request(JSON.stringify({ op: 'action', id: project.id, action: args[0], input }))
      const response = parseHostResponse(responseText)
      if (typeof response.output !== 'string') invalid()
      writeRaw(stdout, responseText)
      return 0
    }

    if (command === 'screenshot') {
      if (args.length > 1 || (args.length === 1 && !args[0])) invalid()
      const destination = args[0] ?? 'phonehw-preview.png'
      const savedTo = await screenshot(project, destination, cwd, inboxRoot, request)
      writeRaw(stdout, `${savedTo}\n`)
      return 0
    }

    if (args.length !== 0) invalid()
    const operation = ['logs', 'inspect', 'diagnose'].includes(command) ? 'status' : command
    const responseText = await request(JSON.stringify({ op: operation, id: project.id }))
    const response = parseHostResponse(responseText)
    if (operation === 'open' && response.opened !== true) invalid()
    if (operation === 'status' && response.id !== project.id &&
        (response.id !== undefined || !(Array.isArray(response.errors) || response.inspection))) invalid()
    if (command === 'logs' || command === 'inspect') {
      const field = command === 'logs' ? 'errors' : 'inspection'
      const value = response[field]
      writeRaw(stdout, JSON.stringify(value ?? (field === 'errors' ? [] : {})))
    } else {
      writeRaw(stdout, responseText)
    }
    return 0
  } catch (error) {
    const code = error instanceof ReleaseError
      ? error.publicCode
      : (safePageErrorCode(error?.stderr) ?? (isHostTimeoutError(error) ? 'host_timeout' : undefined))
    writeRaw(stderr, `release: ${code ?? 'operation failed'}\n`)
    return 1
  }
}

if (process.argv[1] && resolve(process.argv[1]) === resolve(fileURLToPath(import.meta.url))) {
  process.exitCode = await runCli()
}
