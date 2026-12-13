// Phone Ubuntu only, with DSH in foreground. No registration, data imports or hardware calls.
import assert from 'node:assert/strict'
import { randomUUID, createHash } from 'node:crypto'
import { mkdir, rm, writeFile } from 'node:fs/promises'
import { execFile } from 'node:child_process'
import { promisify } from 'node:util'

const id = 'dsh-go-health-regression'
const hash = bytes => createHash('sha256').update(bytes).digest('hex')
async function call(request) {
  const {stdout} = await promisify(execFile)('/opt/phonehw/page',
    ['request','POST','/v1/ui/open','--input-json',JSON.stringify({id,...request})],
    {env:{LD_LIBRARY_PATH:'/opt/phonehw',PHONEHW_TOKEN_FILE:'/.phonehw-page-token'}})
  return JSON.parse(stdout)
}
async function publish(version, source, resource = '') {
  const ticket = randomUUID(), dir = '/opt/phonehw/.inbox/' + ticket
  await mkdir(dir, {recursive:true})
  try {
    const files = []
    for (const [path,data] of Object.entries({
      'index.html':'<!doctype html><meta name="viewport" content="width=device-width"><link rel="stylesheet" href="style.css"><body>Runtime check'+resource+'<script src="ui.js"></script>',
      'style.css':'body{width:120vw}', 'ui.js':source
    })) {
      files.push({path,size:Buffer.byteLength(data),sha256:hash(data)})
      await writeFile(dir+'/'+path,data)
    }
    const phonehw = {schema:2,minRuntime:2,mode:'oneshot',dataVersion:1,permissions:[],
      ui:{entry:'index.html'},backend:{type:'web',entry:'index.html',abi:1}}
    const manifest = JSON.stringify({id,version,phonehw,files})
    await writeFile(dir+'/.manifest.json',manifest)
    return await call({op:'publish',ticket,sha256:hash(manifest)})
  } finally { await rm(dir,{recursive:true,force:true}) }
}
assert.equal((await publish('1.0.0','window.phonehwHealthCheck=()=>{const t=Date.now();while(Date.now()-t<700){};return true};PhoneHW.ready()')).opened,true)
const before = await call({op:'status'})
const readyAfterResources = "addEventListener('load', () => PhoneHW.ready())"
for (const [source,error,resource] of [
  [readyAfterResources, /page_startup_error/, '<script src="missing.js"></script>'],
  [readyAfterResources, /page_startup_error/, '<img src="missing.png">'],
  ["document.body.replaceChildren(); PhoneHW.ready()", /page_blank/],
  ["PhoneHW.ready(); throw Error('startup')", /page_startup_error/],
  ["window.phonehwHealthCheck=()=>false; PhoneHW.ready()", /page_assertion_failed/],
  ["window.phonehwHealthCheck=()=>{const t=Date.now();while(Date.now()-t<2200){};return true};PhoneHW.ready()", /page_health_timeout/]
]) {
  await assert.rejects(publish('2.0.0',source,resource),error)
  const after = await call({op:'status'})
  assert.equal(after.current,before.current)
  assert.equal(after.revision,before.revision)
  assert.deepEqual(after.versions,before.versions)
  assert.equal((await call({op:'open'})).version,before.current)
}
console.log('candidate health and retention PASS')
