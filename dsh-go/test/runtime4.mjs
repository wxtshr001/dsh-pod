// Run in phone Ubuntu with DSH foreground. Uses an isolated, unregistered app.
import assert from 'node:assert/strict'
import { randomUUID, createHash } from 'node:crypto'
import { mkdir, rm, writeFile } from 'node:fs/promises'
import { execFile } from 'node:child_process'
import { promisify } from 'node:util'
const id = 'dsh-go-runtime-regression'
const hash = s => createHash('sha256').update(s).digest('hex')
async function call(action) {
  const {stdout} = await promisify(execFile)('/opt/phonehw/page',
    ['request','POST','/v1/ui/open','--input-json',JSON.stringify({id,...action})],
    {env:{LD_LIBRARY_PATH:'/opt/phonehw',PHONEHW_TOKEN_FILE:'/.phonehw-page-token'}})
  return JSON.parse(stdout)
}
const spec = {schema:2,minRuntime:2,mode:'oneshot',dataVersion:1,permissions:[],
  ui:{entry:'index.html'},backend:{type:'web',entry:'index.html',abi:1}}
async function stage(version, contents, options={}, phonehw=spec) {
  const ticket = randomUUID(), dir = '/opt/phonehw/.inbox/' + ticket
  await mkdir(dir,{recursive:true})
  try {
    const files = []
    for (const [path, data] of Object.entries(contents)) {
      await writeFile(dir+'/'+path,data)
      files.push({path,size:Buffer.byteLength(data),sha256:hash(data)})
    }
    const manifest = JSON.stringify({id,version,phonehw,files})
    await writeFile(dir+'/.manifest.json',manifest)
    return await call({op:'publish',ticket,sha256:hash(manifest),...options})
  } finally { await rm(dir,{recursive:true,force:true}) }
}
const page = js => ({
  'index.html':'<!doctype html><meta name="viewport" content="width=device-width"><body>Runtime check <p id="result"></p><script src="ui.js"></script>',
  'ui.js':js,'style.css':'body{color:green}'
})
const start = () => stage('1.0.0',page(`
const saved = PhoneHW.writeData('beforeReady','yes')
document.querySelector('p').textContent = saved ? 'committed write ok' : 'trial write denied'
PhoneHW.ready()
`))
const status = () => call({op:'status'})
const before = await status()
if (!before.current) await start()
const now = Date.now()
assert.equal((await call({op:'open'})).opened,true)
console.log('open write before ready PASS', Date.now()-now,'ms')
if (process.argv[2] === 'baseline') process.exit(0)
const state = await status()
assert.ok(state.runtime >= 4 && Number.isSafeInteger(state.revision))
const rev = state.revision
const imports = await Promise.all(Array.from({length:4},(_,i) =>
  stage('1.0.0',{'item.txt':'import'+i},{op:'import'})))
assert.equal((await status()).revision,rev+imports.length)
await assert.rejects(stage('1.0.0',{'item.txt':'old'},{op:'import',expectedRevision:rev}),/revision_conflict/)
console.log('concurrent imports and stale revision PASS')
const slow = stage('1.2.0',page("setTimeout(()=>PhoneHW.ready(),1300)"))
await new Promise(resolve => setTimeout(resolve,500))
const t = Date.now()
const pending = await status()
assert.ok(Date.now()-t < 750)
assert.equal(pending.current,'1.0.0')
await stage('1.0.0',{'item.txt':'race'},{op:'import'})
await assert.rejects(slow,/revision_conflict/)
assert.equal((await status()).current,'1.0.0')
console.log('slow candidate + import + status PASS')
const stable = await status()
for (const change of [{minRuntime:6},{minRuntime:2,mode:'session'},{permissions:['microphone']},
  {permissions:['ir.transmit']},{permissions:['unknown']},{schema:3,minRuntime:4,modules:[]}]) {
  await assert.rejects(stage('2.0.0',page('PhoneHW.ready()'),{},{...spec,...change}),/unsupported_|invalid_/)
}
await assert.rejects(stage('2.0.0',page("throw Error('deliberate-startup-failure')")),/page_open_timeout/)
const after = await status()
assert.equal(after.revision,stable.revision)
assert.equal(after.current,'1.0.0')
assert.deepEqual(after.versions,stable.versions)
assert.ok(JSON.stringify(after.errors).includes('deliberate-startup-failure'))
assert.ok((await call({op:'list'})).apps.some(a=>a.id===id))
console.log('rejected manifests, failed candidate, logs and list PASS')
