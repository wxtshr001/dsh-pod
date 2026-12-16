import { createHash, randomUUID } from 'node:crypto'
import { execFile as execFileCallback } from 'node:child_process'
import { createReadStream } from 'node:fs'
import { lstat, mkdir, readFile, readdir, realpath, rename, rm, writeFile } from 'node:fs/promises'
import { extname, isAbsolute, join, relative, resolve, sep } from 'node:path'
import { promisify } from 'node:util'
import { fileURLToPath } from 'node:url'
import { artifactPath, binaries, moduleId } from './modules.mjs'

const execFile = promisify(execFileCallback)
const SCRIPT_DIR = fileURLToPath(new URL('.', import.meta.url))
const PLUGIN_SCRIPT = join(SCRIPT_DIR, 'plugin.sh')
const CACHE_VERSION = 1
const NATIVE_SOURCE_EXTENSIONS = new Set(['.c', '.cc', '.cpp', '.cxx', '.h', '.hh', '.hpp', '.hxx', '.inc', '.inl', '.def'])

function sha256(bytes) {
  return createHash('sha256').update(bytes).digest('hex')
}

function isInside(root, path) {
  const rel = relative(root, path)
  return rel !== '' && rel !== '..' && !rel.startsWith(`..${sep}`) && !isAbsolute(rel)
}

async function fileRecord(path, label, { allowSymlink = false } = {}) {
  let actualPath = path
  const info = await lstat(path)
  if (info.isSymbolicLink()) {
    if (!allowSymlink) throw new Error('symlink input')
    actualPath = await realpath(path)
  } else if (!info.isFile()) {
    throw new Error('not a file')
  }
  const actualInfo = actualPath === path ? info : await lstat(actualPath)
  if (!actualInfo.isFile() || actualInfo.isSymbolicLink()) throw new Error('not a regular file')
  const hash = createHash('sha256')
  let size = 0
  for await (const chunk of createReadStream(actualPath)) {
    size += chunk.length
    hash.update(chunk)
  }
  if (size !== actualInfo.size) throw new Error('file changed during hashing')
  return { path: label, size, sha256: hash.digest('hex'), ...(actualPath === path ? {} : { realpath: actualPath }) }
}

async function walkFiles(root, { filter = () => true, ignoreDir = () => false, rejectSymlinks = true } = {}) {
  const rootInfo = await lstat(root)
  if (rootInfo.isSymbolicLink() || !rootInfo.isDirectory()) throw new Error('invalid input tree')
  const records = []
  async function walk(directory, prefix = '') {
    const entries = await readdir(directory, { withFileTypes: true })
    entries.sort((left, right) => left.name < right.name ? -1 : left.name > right.name ? 1 : 0)
    for (const entry of entries) {
      const path = join(directory, entry.name)
      const relativePath = prefix ? `${prefix}/${entry.name}` : entry.name
      const info = await lstat(path)
      if (info.isSymbolicLink()) {
        if (rejectSymlinks) throw new Error('symlink input')
        continue
      }
      if (info.isDirectory()) {
        if (!ignoreDir(relativePath)) await walk(path, relativePath)
      } else if (info.isFile() && filter(relativePath)) {
        records.push(await fileRecord(path, relativePath))
      } else if (!info.isFile()) {
        throw new Error('unsupported input')
      }
    }
  }
  await walk(root)
  return records
}

async function packageModule(projectDir, kind, output) {
  const pkg = JSON.parse(await readFile(join(projectDir, 'package.json'), 'utf8'))
  const spec = pkg?.phonehw
  if (spec?.schema === 3) {
    if (!Array.isArray(spec.modules)) throw new Error('invalid modules')
    const matches = spec.modules.filter(module => kind === 'native'
      ? module?.type === 'native' || module?.type === 'session'
      : module?.type === 'dex' && (spec.minRuntime !== 6 ||
        typeof module.id === 'string' && moduleId.test(module.id) && artifactPath(spec, module) === output))
    if (matches.length !== 1) throw new Error('module missing or duplicated')
    const { id, type, entry, abi, mode } = matches[0]
    return { schema: 3, id, type, entry, abi, mode, ...(type === 'dex' && spec.minRuntime === 6 ? { named: true } : {}) }
  }
  if (spec?.schema === 2) {
    const backend = spec.backend
    if (kind === 'native' && backend?.type === 'native' || kind === 'dex' && backend?.type === 'dex') {
      return { schema: 2, type: backend.type, entry: backend.entry, abi: backend.abi, mode: spec.mode }
    }
    throw new Error('module missing')
  }
  if (kind === 'native' && (!spec || spec.schema === 1)) {
    return { schema: spec?.schema ?? 0, type: 'native', abi: 1, mode: 'oneshot' }
  }
  throw new Error('unsupported module')
}

async function probe(probeTool, executable, args) {
  const result = await probeTool(executable, args)
  if (typeof result === 'string') return { executable, args, stdout: result, stderr: '' }
  if (!result || typeof result.stdout !== 'string' || typeof result.stderr !== 'string') throw new Error('invalid tool response')
  return { executable, args, stdout: result.stdout, stderr: result.stderr }
}

async function defaultProbe(executable, args) {
  return execFile(executable, args, { timeout: 15000, maxBuffer: 1024 * 1024 })
}

async function environmentIdentity() {
  const names = ['PATH', 'CC', 'CFLAGS', 'CPPFLAGS', 'LDFLAGS', 'JAVA_HOME', 'ANDROID_HOME', 'ANDROID_SDK_ROOT']
  return Object.fromEntries(names.filter(name => process.env[name] !== undefined).map(name => [name, process.env[name]]))
}

async function requiredFile(path, label, allowSymlink = true) {
  return fileRecord(path, label, { allowSymlink })
}

async function nativeInputs({ projectDir, base, module, probeTool }) {
  const sources = await walkFiles(projectDir, {
    filter: path => NATIVE_SOURCE_EXTENSIONS.has(extname(path).toLowerCase()) &&
      !path.split('/').some(part => ['.git', '.phonehw', 'node_modules'].includes(part)),
    ignoreDir: path => ['.git', '.phonehw', 'node_modules'].includes(path.split('/').at(-1)),
  })
  if (!sources.some(record => record.path === 'backend.c')) throw new Error('backend.c missing')
  const compiler = join(base, 'toolchain', 'cc')
  const records = await Promise.all([
    requiredFile(join(base, 'phonehw_plugin.h'), '/opt/phonehw/phonehw_plugin.h'),
    requiredFile(join(base, 'libphonehw.so.3'), '/opt/phonehw/libphonehw.so.3'),
    requiredFile(compiler, '/opt/phonehw/toolchain/cc'),
    requiredFile(PLUGIN_SCRIPT, 'phonehw-native/scripts/plugin.sh'),
    requiredFile(fileURLToPath(import.meta.url), 'phonehw-native/scripts/cache.mjs'),
  ])
  const toolchain = await Promise.all([
    probe(probeTool, 'sh', [compiler, '--version']),
  ])
  return { inputs: [...sources, ...records].sort((left, right) => left.path < right.path ? -1 : left.path > right.path ? 1 : 0), toolchain, module }
}

async function dexInputs({ projectDir, base, module, probeTool }) {
  const javaRoot = join(projectDir, module.named ? `modules/${module.id}/java` : 'java')
  const sources = await walkFiles(javaRoot)
  const javaBase = join(base, 'java')
  const dependencies = [
    ['build-dex.sh', 'phonehw/java/build-dex.sh'],
    ['d8.jar', 'phonehw/java/d8.jar'],
    ['android.jar', 'phonehw/java/android.jar'],
    ['phonehw-api.jar', 'phonehw/java/phonehw-api.jar'],
    ['jdk/release', 'phonehw/java/jdk/release'],
    ['jdk/bin/java', 'phonehw/java/jdk/bin/java'],
    ['jdk/bin/javac', 'phonehw/java/jdk/bin/javac'],
    ['jdk/bin/jar', 'phonehw/java/jdk/bin/jar'],
  ]
  const records = await Promise.all([
    ...dependencies.map(([path, label]) => requiredFile(join(javaBase, path), label)),
    requiredFile(PLUGIN_SCRIPT, 'phonehw-native/scripts/plugin.sh'),
    requiredFile(fileURLToPath(import.meta.url), 'phonehw-native/scripts/cache.mjs'),
  ])
  const toolchain = { jdkRelease: records.find(record => record.path === 'phonehw/java/jdk/release') }
  return { inputs: [...sources, ...records].sort((left, right) => left.path < right.path ? -1 : left.path > right.path ? 1 : 0), toolchain, module }
}

export async function buildFingerprint({ kind, output, projectDir = process.cwd(), base = '/opt/phonehw', probe: probeTool = defaultProbe }) {
  if (!['native', 'dex'].includes(kind)) throw new Error('unknown module type')
  projectDir = resolve(projectDir)
  base = resolve(base)
  const module = await packageModule(projectDir, kind, output)
  const detail = kind === 'native'
    ? await nativeInputs({ projectDir, base, module, probeTool })
    : await dexInputs({ projectDir, base, module, probeTool })
  const value = {
    cacheVersion: CACHE_VERSION,
    kind,
    projectDir,
    base,
    environment: await environmentIdentity(),
    recipe: kind === 'native'
      ? ['sh /opt/phonehw/toolchain/cc', '-I/opt/phonehw', '-Wall', '-Wextra', '-Werror', '-O2', '-shared', '-fPIC', 'backend.c']
      : ['sh /opt/phonehw/java/build-dex.sh', module.named ? `modules/${module.id}/java` : 'java',
        module.named ? output : 'backend.dex'],
    ...detail,
  }
  return sha256(JSON.stringify(value))
}

function outputPath(projectDir, output) {
  if (typeof output !== 'string' || !output || output.includes('\\')) throw new Error('invalid output')
  const absolute = resolve(projectDir, output)
  if (!isInside(resolve(projectDir), absolute)) throw new Error('output outside project')
  return absolute
}

async function realDirectory(path, create) {
  let info
  try {
    info = await lstat(path)
  } catch (error) {
    if (error?.code !== 'ENOENT' || !create) throw error
    try {
      await mkdir(path)
    } catch (mkdirError) {
      if (mkdirError?.code !== 'EEXIST') throw mkdirError
    }
    info = await lstat(path)
  }
  if (info.isSymbolicLink() || !info.isDirectory()) throw new Error('invalid cache directory')
}

async function cacheLocation(projectDir, create) {
  const phonehwDir = join(projectDir, '.phonehw')
  const cacheDir = join(phonehwDir, 'build-cache')
  await realDirectory(phonehwDir, create)
  await realDirectory(cacheDir, create)
  return cacheDir
}

function markerName(kind, output) {
  if (!['native', 'dex'].includes(kind)) throw new Error('unknown module type')
  const match = kind === 'dex' && /^modules\/([a-z][a-z0-9-]{0,31})\/backend\.dex$/.exec(output)
  return match ? `dex.${match[1]}.json` : `${kind}.json`
}

export async function isBuildCacheHit(options) {
  try {
    const projectDir = resolve(options.projectDir ?? process.cwd())
    const output = outputPath(projectDir, options.output)
    const fingerprint = await buildFingerprint({ ...options, projectDir })
    const cacheDir = await cacheLocation(projectDir, false)
    const markerPath = join(cacheDir, markerName(options.kind, options.output))
    const markerInfo = await lstat(markerPath)
    if (markerInfo.isSymbolicLink() || !markerInfo.isFile()) return false
    const marker = JSON.parse(await readFile(markerPath, 'utf8'))
    if (marker?.cacheVersion !== CACHE_VERSION || marker.kind !== options.kind ||
        marker.fingerprint !== fingerprint || marker.output?.path !== options.output ||
        !/^[0-9a-f]{64}$/.test(marker.output.sha256) ||
        (options.expectedSha256 !== undefined && marker.output.sha256 !== options.expectedSha256)) return false
    const outputRecord = await fileRecord(output, options.output)
    return outputRecord.sha256 === marker.output.sha256 && outputRecord.size === marker.output.size
  } catch {
    return false
  }
}

export async function writeBuildCache(options) {
  let temporary
  try {
    const projectDir = resolve(options.projectDir ?? process.cwd())
    const output = outputPath(projectDir, options.output)
    const fingerprint = await buildFingerprint({ ...options, projectDir })
    const outputRecord = await fileRecord(output, options.output)
    const cacheDir = await cacheLocation(projectDir, true)
    const markerPath = join(cacheDir, markerName(options.kind, options.output))
    temporary = `${markerPath}.${process.pid}.${randomUUID()}.tmp`
    const bytes = JSON.stringify({
      cacheVersion: CACHE_VERSION,
      kind: options.kind,
      fingerprint,
      output: { path: options.output, size: outputRecord.size, sha256: outputRecord.sha256 },
    })
    await writeFile(temporary, bytes, { flag: 'wx', mode: 0o600 })
    await rename(temporary, markerPath)
    temporary = undefined
    return true
  } catch {
    if (temporary) await rm(temporary, { force: true }).catch(() => {})
    return false
  }
}

// Only reproducible outputs of the default build qualify. Never recurse into a project.
export async function cleanBuild(args, options = {}) {
  const projectDir = resolve(options.projectDir ?? process.cwd())
  const pkg = join(projectDir, 'package.json')
  if (!(await lstat(pkg)).isFile()) throw Error('invalid project')
  const { name: id, phonehw } = JSON.parse(await readFile(pkg, 'utf8'))
  if (typeof id !== 'string' || !/^[a-z][a-z0-9.-]{0,63}$/.test(id) || ![2, 3].includes(phonehw?.schema))
    throw Error('invalid project')
  if (args.length && (args.length !== 4 || args[0] !== '--confirm' || args[1] !== id || args[2] !== '--preview'))
    throw Error('invalid confirmation')
  const records = []
  const paths = phonehw.schema === 3 && phonehw.minRuntime === 6
    ? binaries({ ...phonehw, modules: phonehw.modules.filter(m => moduleId.test(m?.id ?? '')) })
    : [['native', 'backend.so'], ['dex', 'backend.dex']]
  for (const [kind, output] of paths) {
    const path = join(projectDir, output)
    const record = await fileRecord(path, output).catch(() => null)
    if (record && await isBuildCacheHit({ ...options, projectDir, kind, output, expectedSha256: record.sha256 }))
      records.push(record)
  }
  const digest = sha256(JSON.stringify({ projectDir, id, records }))
  const bytes = records.reduce((total, file) => total + file.size, 0)
  const preview = { id, digest, files: records.map(file => file.path), bytes }
  if (!args.length) return preview
  if (!records.length || args[3] !== digest) throw Error('preview changed')
  for (const file of records) {
    const path = join(projectDir, file.path)
    if ((await fileRecord(path, file.path)).sha256 !== file.sha256) throw Error('output changed')
    await rm(path)
  }
  return { ...preview, removedBytes: bytes }
}

if (process.argv[1] && resolve(process.argv[1]) === resolve(fileURLToPath(import.meta.url))) {
  const [command, kind, output, ...extra] = process.argv.slice(2)
  if (command === 'clean') {
    try { console.log(JSON.stringify(await cleanBuild(process.argv.slice(3)))) }
    catch { console.error('Build cleanup not confirmed. Inspect the project and preview again.'); process.exitCode = 1 }
  } else if (extra.length || !['check', 'mark'].includes(command) || !['native', 'dex'].includes(kind) || !output) {
    process.stderr.write('usage: cache.mjs check|mark native|dex output\n')
    process.exitCode = 2
  } else if (command === 'check') {
    process.exitCode = await isBuildCacheHit({ kind, output }) ? 0 : 1
  } else {
    process.exitCode = await writeBuildCache({ kind, output }) ? 0 : 1
  }
}
