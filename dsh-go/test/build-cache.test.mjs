import assert from 'node:assert/strict'
import { mkdir, mkdtemp, readFile, readdir, rm, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { test } from 'node:test'
import { isBuildCacheHit, writeBuildCache, cleanBuild } from '../skills/phonehw-native/scripts/cache.mjs'

async function fixture() {
  const root = await mkdtemp(join(tmpdir(), 'phonehw-build-cache-'))
  const project = join(root, 'project')
  const base = join(root, 'opt-phonehw')
  await mkdir(join(project, 'java', 'local', 'plugin'), { recursive: true })
  await mkdir(join(project, 'include'), { recursive: true })
  await mkdir(join(base, 'toolchain'), { recursive: true })
  await mkdir(join(base, 'java', 'jdk', 'bin'), { recursive: true })
  await writeFile(join(project, 'package.json'), JSON.stringify({
    name: 'dsh-go-sample', phonehw: { schema: 3, modules: [
      { id: 'fast-call', type: 'native', entry: 'phonehw_call', abi: 1, mode: 'oneshot' },
      { id: 'remote-call', type: 'dex', entry: 'local.plugin.Main', abi: 1, mode: 'oneshot' },
    ] },
  }))
  await writeFile(join(project, 'backend.c'), 'int phonehw_call(void) { return 1; }\n')
  await writeFile(join(project, 'include', 'local.h'), '#define LOCAL_VALUE 1\n')
  await writeFile(join(project, 'java', 'local', 'plugin', 'Main.java'), 'package local.plugin; class Main {}\n')
  for (const [path, value] of [
    ['phonehw_plugin.h', 'host header v1'],
    ['libphonehw.so.3', 'host library v1'],
    ['toolchain/cc', 'compiler wrapper v1'],
    ['java/build-dex.sh', 'dex build script v1'],
    ['java/d8.jar', 'd8 dependency v1'],
    ['java/android.jar', 'android dependency v1'],
    ['java/phonehw-api.jar', 'phonehw api v1'],
    ['java/jdk/release', 'JAVA_VERSION="17.0.1"\nIMPLEMENTOR="OpenJDK"\n'],
    ['java/jdk/bin/javac', 'javac executable v1'],
    ['java/jdk/bin/java', 'java executable v1'],
    ['java/jdk/bin/jar', 'jar executable v1'],
  ]) {
    await writeFile(join(base, path), value)
  }
  const probeState = { version: 'toolchain-v1' }
  const probe = async (executable, args) => ({
    stdout: `${probeState.version} ${executable} ${args.join(' ')}\n`,
    stderr: '',
  })
  return { root, project, base, probe, probeState }
}

test('build cleanup previews exact outputs and refuses changed or custom binaries and wrong projects', async t => {
  const f = await fixture()
  t.after(() => rm(f.root, { recursive: true, force: true }))
  const options = { projectDir: f.project, base: f.base, probe: f.probe }
  const native = join(f.project, 'backend.so')
  const custom = join(f.project, 'backend.dex')
  await writeFile(native, 'built')
  await writeFile(custom, 'custom')
  await writeBuildCache({ ...options, kind: 'native', output: 'backend.so' })
  const preview = await cleanBuild([], options)
  assert.deepEqual(preview.files, ['backend.so'])
  assert.equal(preview.bytes, 5)
  const args = ['--confirm', 'dsh-go-sample', '--preview', preview.digest]
  await assert.rejects(cleanBuild(['--confirm', 'wrong', '--preview', preview.digest], options))
  await assert.rejects(cleanBuild(args.slice(0, 2), options))
  await writeFile(native, 'draft')
  await assert.rejects(cleanBuild(args, options))
  assert.equal(await readFile(native, 'utf8'), 'draft')
  await writeFile(native, 'built')
  assert.equal((await cleanBuild(args, options)).removedBytes, 5)
  await assert.rejects(readFile(native), { code: 'ENOENT' })
  assert.equal(await readFile(custom, 'utf8'), 'custom')
  assert.ok(await readFile(join(f.project, 'backend.c')))
})

test('native cache keys cover source, local headers, host ABI header, ABI and toolchain identity', async () => {
  const f = await fixture()
  const options = { kind: 'native', output: 'backend.so', projectDir: f.project, base: f.base, probe: f.probe }
  try {
    await writeFile(join(f.project, 'backend.so'), 'native artifact v1')
    assert.equal(await isBuildCacheHit(options), false)
    await writeBuildCache(options)
    assert.equal(await isBuildCacheHit(options), true)

    await writeFile(join(f.project, 'include', 'local.h'), '#define LOCAL_VALUE 2\n')
    assert.equal(await isBuildCacheHit(options), false)
    await writeBuildCache(options)
    await writeFile(join(f.project, 'backend.c'), 'int phonehw_call(void) { return 2; }\n')
    assert.equal(await isBuildCacheHit(options), false)
    await writeBuildCache(options)
    await writeFile(join(f.base, 'phonehw_plugin.h'), 'host header v2')
    assert.equal(await isBuildCacheHit(options), false)
    await writeBuildCache(options)
    f.probeState.version = 'toolchain-v2'
    assert.equal(await isBuildCacheHit(options), false)
    await writeBuildCache(options)

    const pkgPath = join(f.project, 'package.json')
    const pkg = JSON.parse(await readFile(pkgPath, 'utf8'))
    pkg.phonehw.modules[0].abi = 2
    await writeFile(pkgPath, JSON.stringify(pkg))
    assert.equal(await isBuildCacheHit(options), false)
  } finally {
    await rm(f.root, { recursive: true, force: true })
  }
})

test('dex cache keys cover the Java tree, build dependencies and compiler versions', async () => {
  const f = await fixture()
  const options = { kind: 'dex', output: 'backend.dex', projectDir: f.project, base: f.base, probe: f.probe }
  try {
    await writeFile(join(f.project, 'backend.dex'), 'dex artifact v1')
    assert.equal(await isBuildCacheHit(options), false)
    await writeBuildCache(options)
    assert.equal(await isBuildCacheHit(options), true)

    await writeFile(join(f.project, 'java', 'local', 'plugin', 'Main.java'), 'package local.plugin; class Main { int x; }\n')
    assert.equal(await isBuildCacheHit(options), false)
    await writeBuildCache(options)
    await writeFile(join(f.base, 'java', 'build-dex.sh'), 'dex build script v2')
    assert.equal(await isBuildCacheHit(options), false)
    await writeBuildCache(options)
    await writeFile(join(f.base, 'java', 'phonehw-api.jar'), 'phonehw api v2')
    assert.equal(await isBuildCacheHit(options), false)
    await writeBuildCache(options)
    await writeFile(join(f.base, 'java', 'jdk', 'release'), 'JAVA_VERSION="17.0.2"\nIMPLEMENTOR="OpenJDK"\n')
    assert.equal(await isBuildCacheHit(options), false)
  } finally {
    await rm(f.root, { recursive: true, force: true })
  }
})

test('cache rechecks the output hash and uses an atomic marker outside published assets', async () => {
  const f = await fixture()
  const options = { kind: 'native', output: 'backend.so', projectDir: f.project, base: f.base, probe: f.probe }
  try {
    await writeFile(join(f.project, 'backend.so'), 'native artifact v1')
    await mkdir(join(f.project, 'assets'))
    await writeBuildCache(options)
    assert.equal(await isBuildCacheHit(options), true)
    const cacheDir = join(f.project, '.phonehw', 'build-cache')
    const markerPath = join(cacheDir, 'native.json')
    const marker = JSON.parse(await readFile(markerPath, 'utf8'))
    assert.equal(marker.output.sha256.length, 64)
    assert.equal(await isBuildCacheHit({...options, expectedSha256: '0'.repeat(64)}), false)
    assert.equal(await isBuildCacheHit({...options, expectedSha256: marker.output.sha256}), true)
    assert.deepEqual((await readdir(cacheDir)).sort(), ['native.json'])
    assert.deepEqual(await readdir(join(f.project, 'assets')), [])

    await writeFile(join(f.project, 'backend.so'), 'tampered artifact')
    assert.equal(await isBuildCacheHit(options), false)
    await writeFile(markerPath, '{incomplete')
    assert.equal(await isBuildCacheHit(options), false)
  } finally {
    await rm(f.root, { recursive: true, force: true })
  }
})

test('missing inputs and toolchain probe errors are cache misses', async () => {
  const f = await fixture()
  const options = { kind: 'native', output: 'backend.so', projectDir: f.project, base: f.base, probe: async () => { throw Error('unavailable') } }
  try {
    await writeFile(join(f.project, 'backend.so'), 'native artifact v1')
    assert.equal(await isBuildCacheHit(options), false)
    await rm(join(f.base, 'phonehw_plugin.h'))
    await assert.doesNotReject(writeBuildCache(options))
    assert.equal(await isBuildCacheHit(options), false)
  } finally {
    await rm(f.root, { recursive: true, force: true })
  }
})

test('runtime 6 fingerprints and cleanup are per DEX module', async t => {
  const f = await fixture()
  t.after(() => rm(f.root, { recursive: true, force: true }))
  const options = { kind: 'dex', projectDir: f.project, base: f.base, probe: f.probe }
  const manifest = join(f.project, 'package.json')
  const spec = JSON.parse(await readFile(manifest, 'utf8'))
  spec.phonehw.minRuntime = 6
  const module = spec.phonehw.modules[1]
  spec.phonehw.modules = [{ ...module, id: 'a' }, { ...module, id: 'b' }]
  await writeFile(manifest, JSON.stringify(spec))
  for (const id of ['a','b']) {
    const dir = join(f.project, 'modules', id)
    await mkdir(join(dir, 'java'), { recursive: true })
    await writeFile(join(dir, 'java/Main.java'), `// ${id}`)
    await writeFile(join(dir, 'backend.dex'), `dex ${id}`)
    assert.equal(await writeBuildCache({ ...options, output: `modules/${id}/backend.dex` }), true)
  }
  const hit = id => isBuildCacheHit({ ...options, output: `modules/${id}/backend.dex` })
  assert.equal(await hit('a'), true)
  assert.equal(await hit('b'), true)
  await writeFile(join(f.project, 'modules/b/java/Main.java'), '// changed b')
  assert.equal(await hit('a'), true)
  assert.equal(await hit('b'), false)
  assert.deepEqual((await cleanBuild([], options)).files, ['modules/a/backend.dex'])
})
