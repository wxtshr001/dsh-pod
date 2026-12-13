import assert from 'node:assert/strict'
import { execFileSync, spawnSync } from 'node:child_process'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, utimesSync, writeFileSync } from 'node:fs'
import { cp } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { dirname, isAbsolute, join } from 'node:path'
import { test } from 'node:test'

const sh = process.platform === 'win32'
  ? join(dirname(execFileSync('where.exe', ['git'], {encoding:'utf8'}).split(/\r?\n/)[0]), '../bin/sh.exe')
  : '/bin/sh'

async function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), 'phonehw-shell-'))
  t.after(() => rmSync(root, {recursive:true, force:true}))
  await cp(new URL('../skills/phonehw-native/', import.meta.url), root, {recursive:true})
  const appsDir = join(root, 'apps')
  const script = join(root, 'scripts/plugin.sh')
  const release = join(root, 'scripts/release.mjs')
  // Keep the CLI, staging and shell branches real. Isolate phone paths and the host transport.
  writeFileSync(script, readFileSync(script, 'utf8')
    .replaceAll('/opt/phonehw', '$FIXTURE').replace('/.phonehw-page-token', '$FIXTURE/token')
    .replace('$HOME/.dsh/skills/dsh-go-plugin/kit/bin/check.mjs', '$FIXTURE/check.mjs'))
  writeFileSync(release, readFileSync(release, 'utf8')
    .replace("'/opt/phonehw/.inbox'", "join(process.env.FIXTURE, '.inbox')")
    .replace('export async function requestPage(input, timeout = 120000) {', `export async function requestPage(input) {
      const {op,id,archived,clearData,expectedRevision,apply} = JSON.parse(input)
      const revision = expectedRevision + 1
      return JSON.stringify(op === 'capabilities' ? {runtime:5,webCamera:true} :
        op === 'list' ? {apps:[{id:'dsh-go-demo',current:'0.1.0'}]} :
        op === 'status' ? {op,id,current:'0.1.0',revision:3,retainsDataOnUninstall:!process.env.LEGACY_HOST,
          supportsClearDataOnUninstall:!process.env.KEEP_ONLY} :
        op === 'archive' ? {op,id,archived,revision} :
        op === 'uninstall' ? {op,id,uninstalled:true,retained:!clearData,revision,...(clearData?{cleared:true}:{})} :
        op === 'clearData' ? {op,id,cleared:true,revision} :
        op === 'gc' ? {op,id,apply,versions:[],imports:[],revision:3} :
        {op,id,opened:op === 'open',published:op === 'publish'})
    }
    async function unused(input) {`))
  for (const name of ['token','libphonehw.so.3','page','dsh','python3'])
    writeFileSync(join(root,name), '#!/bin/sh\necho dsh-called\n', {mode:0o755})
  function run(dir, args, success = true, extraEnv = {}) {
    const cwd = isAbsolute(dir) ? dir : join(root, dir)
    const result = spawnSync(sh, [script, ...args], { cwd, encoding:'utf8',
      env:{...process.env, FIXTURE:root.replaceAll('\\','/'), HOME:root.replaceAll('\\','/'),
        PHONEHW_APPS_DIR:appsDir.replaceAll('\\','/'),
        PATH:root + (process.platform === 'win32' ? ';' : ':') + process.env.PATH,
        ...extraEnv} })
    assert.ifError(result.error)
    assert.equal(result.status === 0, success, args.join(' ') + '\n' + result.stdout + result.stderr)
    return result.stdout + result.stderr
  }
  return {root, appsDir, run}
}

test('web permission scaffolding is opt-in and rejects unsupported or duplicate permissions', async t => {
  const { appsDir, run } = await fixture(t)
  for (const permissions of ['location,location', 'microphone', 'camera', 'system.actions,', 'unknown']) {
    run('', ['new', 'bad', 'bad', 'web', permissions], false)
    assert.equal(existsSync(join(appsDir, 'bad')), false)
  }
  run('', ['new', 'reader', '朗读器', 'web', 'files.pick,system.actions'])
  const app = JSON.parse(run(join(appsDir, 'reader'), ['check']))
  assert.deepEqual(app.phonehw.permissions, ['files.pick', 'system.actions'])
  assert.equal(app.phonehw.minRuntime, 5)
  assert.deepEqual(app.phonehw.modules, [])
})

test('capabilities is read-only and webcamera scaffolds a video-only managed app', async t => {
  const {root, appsDir, run} = await fixture(t)
  const info = JSON.parse(run('', ['capabilities']))
  assert.equal(info.host.source, 'capabilities')
  assert.equal(info.host.webCamera, true)
  assert.equal(info.bridge.state, 'not_checked')
  assert.equal(existsSync(join(root, 'java')), false)
  assert.equal(existsSync(appsDir), false)
  run('', ['capabilities', '--bridge', 'extra'], false)
  run('', ['new', 'vision', '视觉助手', 'webcamera'])
  const dir = join(appsDir, 'vision')
  run(dir, ['build'])
  const spec = JSON.parse(run(dir, ['check']))
  assert.deepEqual(spec.phonehw.permissions, ['camera.web'])
  assert.deepEqual(spec.phonehw.modules, [])
  assert.equal(spec.phonehw.minRuntime, 5)
  assert.equal(spec.files.some(f => f.path === 'assets/filter.glsl'), false)
  assert.match(readFileSync(join(dir, 'ui.js'), 'utf8'), /getUserMedia/)
})

test('new rejects legacy projects and the hybrid smoke test stays in the returned directory', async t => {
  const {root, appsDir, run} = await fixture(t)
  mkdirSync(join(root, 'legacy'))
  writeFileSync(join(root, 'legacy', 'package.json'), '{"name":"dsh-go-legacy"}')
  run('', ['new','legacy','Demo','web'], false)
  assert.equal(existsSync(join(appsDir, 'legacy')), false)
  const smoke = readFileSync(new URL('./hybrid-smoke.sh', import.meta.url), 'utf8')
  assert.doesNotMatch(smoke, /cd \/opt\/phonehw\//)
})

test('generated tool ignores imports and keeps ten original commits without changing drafts', async t => {
  const {appsDir, run} = await fixture(t)
  run('', ['new','history','Demo','web'])
  const cwd = join(appsDir,'history')
  const git = (...args) => execFileSync('git', args, {cwd, encoding:'utf8'}).trim()
  git('config','user.name','Test')
  git('config','user.email','test@example.com')
  mkdirSync(join(cwd,'imports'))
  writeFileSync(join(cwd,'imports','private.txt'),'personal')
  git('add','.')
  assert.equal(git('ls-files','imports'), '')
  writeFileSync(join(cwd,'ui.js'),'unsaved draft')
  const ids = []
  for (let i = 0; i < 12; i++) {
    writeFileSync(join(cwd,'SPEC.md'), String(i))
    git('add','SPEC.md')
    git('commit','-qm','Check history limit ' + i)
    ids.unshift(git('rev-parse','HEAD'))
    if (i === 0) {
      const first = join(cwd,'.git','objects',ids[0].slice(0,2),ids[0].slice(2))
      const old = new Date(Date.now() - 86400000)
      utimesSync(first, old, old)
    }
  }
  assert.deepEqual(git('rev-list','HEAD').split(/\r?\n/), ids.slice(0,10))
  assert.equal(git('show','HEAD~9:SPEC.md'),'2')
  assert.equal(readFileSync(join(cwd,'ui.js'),'utf8'),'unsaved draft')
  assert.equal(git('rev-list','--all','--reflog','--count'),'10')
  assert.notEqual(spawnSync('git',['cat-file','-e',ids.at(-1)],{cwd}).status, 0)
  git('fsck','--no-dangling')
  git('branch','keep')
  git('commit','--allow-empty','-qm','Retain other references')
  assert.equal(git('rev-list','--count','HEAD'),'11')
  assert.equal(git('rev-parse','keep'), ids[0])
})

test('limit-history leaves an existing project hook alone', async t => {
  const {appsDir, run} = await fixture(t)
  run('', ['new','existing','Demo','web'])
  const cwd = join(appsDir,'existing')
  const hook = join(cwd,'.git','hooks','post-commit')
  writeFileSync(hook, '#!/bin/sh\necho personal\n')
  run(cwd,['limit-history'],false)
  assert.equal(readFileSync(hook,'utf8'),'#!/bin/sh\necho personal\n')
})

test('managed projects work without the kit or Cordis and open the published id even with a broken draft', async t => {
  const {root, appsDir, run} = await fixture(t)
  run('', ['doctor','web'])
  const devOutput = run('', ['doctor','dev'])
  assert.match(devOutput, /ok: git/)
  assert.match(devOutput, /ok: node/)
  for (const type of ['web','camera']) {
    const created = run('', ['new',type,'Demo',type]).trim()
    const appDir = join(appsDir, type)
    assert.equal(created.toLowerCase().endsWith(`/apps/${type}`), true, created)
    assert.equal(existsSync(join(appDir, '.gitignore')), true)
    assert.equal(existsSync(join(appDir, 'SPEC.md')), true)
    assert.equal(existsSync(join(appDir, '.git')), true)
    assert.ok(readFileSync(join(appDir, 'SPEC.md'), 'utf8').split(/\r?\n/).length <= 10)
    run('', ['new',type,'Demo',type], false)
    const pkg = JSON.parse(readFileSync(join(appDir,'package.json')))
    for (const key of ['main','engines','exports','dsh','dshGo']) assert.ok(!(key in pkg))
    for (const file of ['index.mjs','cordis.patch.yml']) assert.ok(!existsSync(join(appDir,file)))
    const checked = JSON.parse(run(appDir, ['check']))
    assert.equal(checked.files.some(f => f.path === '.gitignore' || f.path === 'SPEC.md' || f.path.startsWith('.git')), false)
    for (const cmd of ['publish','install']) {
      const reply = JSON.parse(run(appDir, [cmd]))
      assert.equal(reply.published,true)
      assert.equal(reply.id,pkg.name)
    }
    writeFileSync(join(appDir,'index.mjs'), 'broken {')
    writeFileSync(join(appDir,'package.json'), JSON.stringify({name:pkg.name, phonehw:{schema:pkg.phonehw.schema}}))
    assert.match(run(appDir,['open']), /Page opened/)
  }
  assert.match(run('', ['agent','find','demo']), /dsh-go-demo/)
  assert.match(run('', ['agent','open','dsh-go-demo']), /completed/)
  writeFileSync(join(root,'package.json'), '{"name":"dsh-go-demo"}')
  assert.match(run('', ['open']), /Page opened/)
})

function mockDsh(root) {
  writeFileSync(join(root,'check.mjs'), 'console.log("kit-loaded")')
  writeFileSync(join(root,'dsh'), `#!/bin/sh
set -eu
echo dsh-called
if [ "$4" = add ] && [ "$(basename "$5")" = hub ]; then
  node - <<'NODE'
const fs = require('node:fs')
const root = process.env.FIXTURE
const web = root + '/.dsh/profiles/web'
const name = 'dsh-go-phonehw-hub'
fs.mkdirSync(web + '/node_modules', {recursive:true})
fs.writeFileSync(web + '/package.json', JSON.stringify({dependencies:{[name]:'link:' + root + '/hub'}}))
fs.symlinkSync(root + '/hub', web + '/node_modules/' + name, 'junction')
NODE
fi
`, {mode:0o755})
}

test('managed publish registers a shared Hub once and still reports publication if DSH is unavailable', async t => {
  const {root, appsDir, run} = await fixture(t)
  run('', ['new','shared','Demo','web'])
  const appDir = join(appsDir, 'shared')
  const web = join(root,'.dsh','profiles','web')
  mkdirSync(web, {recursive:true})
  writeFileSync(join(web,'package.json'), '{}')
  writeFileSync(join(root,'check.mjs'), 'process.exitCode = 1')
  const failed = run(appDir, ['publish'])
  assert.match(failed, /"published":true/)
  assert.match(failed, /hub-status/)
  assert.equal(JSON.parse(run('', ['hub-status'], false)).hubRegistered, false)
  mockDsh(root)
  assert.match(run(appDir,['publish']), /dsh-called/)
  assert.equal(JSON.parse(run('', ['hub-status'])).hubRegistered, true)
  assert.equal(JSON.parse(run(appDir,['publish'])).published, true)
})

test('explicit plugins and Hub use the checker, incomplete registration cannot publish', async t => {
  const {root, appsDir, run} = await fixture(t)
  run('', ['new','demo','Demo','web','--plugin'])
  const appDir = join(appsDir, 'demo')
  run(appDir,['check'],false)
  mockDsh(root)
  for (const output of [run(appDir,['install']), run('', ['hub-install'])]) {
    assert.match(output,/kit-loaded/)
    assert.match(output,/dsh-called/)
  }
  assert.doesNotMatch(run('', ['hub-install']), /dsh-called/)
  rmSync(join(appDir,'cordis.patch.yml'))
  run(appDir,['publish'],false)
  writeFileSync(join(appDir,'index.mjs'), 'bad syntax {')
  assert.match(run(appDir,['open']), /Page opened/)
})

test('custom builds can publish their output but the default build still requires source', async t => {
  const {appsDir, run} = await fixture(t)
  run('', ['new','calc','Demo','native'])
  const appDir = join(appsDir, 'calc')
  rmSync(join(appDir,'backend.c'))
  const so = Buffer.alloc(64)
  so.set([127,69,76,70,2,1])
  so.set([3,0,183,0],16)
  writeFileSync(join(appDir,'backend.so'),so)
  assert.match(run(appDir,['build'],false), /backend\.c/)
  run(appDir,['check'])
  assert.equal(JSON.parse(run(appDir,['publish'])).published,true)
  const history = JSON.parse(readFileSync(join(appDir,'.phonehw','history','0.1.0.json')))
  assert.equal(history.source.buildVerified, false)
  writeFileSync(join(appDir,'ui.js'), 'broken {')
  run(appDir,['publish'],false)
})

test('doctor dev checks required tools and degrades gracefully when rg is absent', async t => {
  const { root, run } = await fixture(t)
  const devBin = join(root, 'dev-bin')
  mkdirSync(devBin, { recursive: true })
  for (const tool of ['git', 'python3', 'node', 'grep', 'find']) {
    writeFileSync(join(devBin, tool), '#!/bin/sh\nexit 0\n', { mode: 0o755 })
  }
  if (process.platform !== 'win32')
    writeFileSync(join(devBin, 'dirname'), '#!/bin/sh\nexec /usr/bin/dirname "$@"\n', { mode: 0o755 })
  const fallback = run('', ['doctor', 'dev'], true, { PATH: devBin.replaceAll('\\', '/') })
  assert.match(fallback, /rg not found; fallback to grep/)

  rmSync(join(devBin, 'python3'))
  const missing = run('', ['doctor', 'dev'], false, { PATH: devBin.replaceAll('\\', '/') })
  assert.match(missing, /Missing python3/)
})

test('legacy projects keep their inline open entry', async t => {
  const {root, run} = await fixture(t)
  writeFileSync(join(root,'index.mjs'), 'export function openPage(){ console.log("inline") }')
  for (const phonehw of [undefined, {schema:1}]) {
    writeFileSync(join(root,'package.json'), JSON.stringify({name:'old', phonehw}))
    assert.match(run('', ['open']), /inline/)
  }
})

test('plugin.sh dispatches archive, restore, uninstall, and clear-data with --id outside a project', async t => {
  const { run } = await fixture(t)
  const env = { PHONEHW_EXPECTED_REVISION: '3' }
  const uninstall = ['uninstall', '--id', 'dsh-go-demo', '0.1.0', '--confirm', 'dsh-go-demo']
  run('', uninstall, false, { PHONEHW_EXPECTED_REVISION: '' })
  run('', [...uninstall, '--clear-data', '--clear-data'], false, env)
  assert.match(run('', uninstall, false, { ...env, LEGACY_HOST: '1' }), /unsupported_uninstall/)
  assert.match(run('', [...uninstall, '--clear-data'], false, { ...env, KEEP_ONLY: '1' }), /unsupported_clear_data/)
  run('', ['gc', '--id', 'dsh-go-demo', '--apply'], false, { PHONEHW_EXPECTED_REVISION: '' })
  assert.equal(JSON.parse(run('', ['gc', '--id', 'dsh-go-demo', '--apply'], true, env)).apply, true)
  assert.equal(JSON.parse(run('', ['archive', '--id', 'dsh-go-demo'], true, env)).archived, true)
  assert.equal(JSON.parse(run('', ['restore', '--id', 'dsh-go-demo'], true, env)).archived, false)
  const kept = JSON.parse(run('', ['uninstall', '--id', 'dsh-go-demo', '0.1.0', '--confirm', 'dsh-go-demo'], true, env))
  assert.equal(kept.uninstalled, true)
  assert.equal(kept.retained, true)
  const wiped = JSON.parse(run('', ['uninstall', '--id', 'dsh-go-demo', '0.1.0', '--confirm', 'dsh-go-demo', '--clear-data'], true, env))
  assert.equal(wiped.uninstalled, true)
  assert.equal(wiped.cleared, true)
  assert.equal(JSON.parse(run('', ['clear-data', '--id', 'dsh-go-demo', '--confirm', 'dsh-go-demo'], true, env)).cleared, true)
})

test('Hub, IR and generated plugins cover the pinned DSH 0.3.0-rc.1 runtime', () => {
  const range = '>=0.2.1-rc.2 <0.3.0-0 || >=0.3.0-alpha.1 <0.4.0-0'
  const read = path => readFileSync(new URL(path, import.meta.url), 'utf8')
  for (const path of ['../skills/phonehw-native/hub/package.json', '../ac-remote/package.json'])
    assert.equal(JSON.parse(read(path)).engines.dsh, range)
  assert.ok(read('../skills/phonehw-native/scripts/plugin.sh').includes('engines:{dsh:"' + range + '"}'))
})
