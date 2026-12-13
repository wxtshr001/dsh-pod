// Phone-only negative tests. Run inside an installed schema-2 project with DSH foreground.
import assert from 'node:assert/strict'
import { randomUUID, createHash } from 'node:crypto'
import { mkdir, readFile, rm, writeFile } from 'node:fs/promises'
import { spawnSync } from 'node:child_process'

const {name:id, phonehw} = JSON.parse(await readFile('package.json'))
const digest = value => createHash('sha256').update(value).digest('hex')
const call = req => spawnSync('/opt/phonehw/page', ['request','POST','/v1/ui/open','--input-json',
  JSON.stringify({id,...req})], {encoding:'utf8',env:{LD_LIBRARY_PATH:'/opt/phonehw',PHONEHW_TOKEN_FILE:'/.phonehw-page-token'}})
const status = () => JSON.parse(call({op:'status'}).stdout)
const before = status()
assert.ok(before.current && !before.versions['3.0.0'])
for (const [fault,expected] of Object.entries({
  truncated:'resource_size_mismatch',digest:'resource_digest_mismatch',
  manifest:'manifest_digest_mismatch',escape:'invalid_resource',
  format:'incompatible_data_version',immutable:'immutable_version',startup:'page_open_timeout'
})) {
  const ticket = randomUUID()
  const dir = '/opt/phonehw/.inbox/' + ticket
  await mkdir(dir, {recursive:true})
  try {
    const files = []
    const content = {
      'index.html':'<script src="ui.js" defer></script><body>Invalid release test</body>',
      'style.css':'body{}',
      'ui.js':"PhoneHW.writeData('reading','corrupt'); throw Error('startup test')"
    }
    for (const [path,data] of Object.entries(content)) {
      files.push({path,size:Buffer.byteLength(data),sha256:digest(data)})
      await writeFile(dir+'/'+path,data)
    }
    if (fault==='truncated') await writeFile(dir+'/ui.js','')
    if (fault==='digest') files.at(-1).sha256 = '0'.repeat(64)
    if (fault==='escape') files.at(-1).path = '../ui.js'
    const manifest = JSON.stringify({id, version:fault==='immutable'?before.current:'3.0.0',
      phonehw:fault==='format'?{...phonehw,dataVersion:999}:phonehw, files})
    await writeFile(dir+'/.manifest.json',manifest)
    const result = call({op:'publish',ticket,sha256:fault==='manifest'?'0'.repeat(64):digest(manifest)})
    assert.notEqual(result.status,0,fault)
    assert.ok(result.stderr.includes(expected),fault+' '+result.stderr)
    // The failed candidate must leave committed data intact. Diagnostics may advance.
    const committed = ({errors,inspection,...state}) => state
    assert.deepEqual(committed(status()),committed(before))
    console.log(fault,expected,'PASS')
  } finally {
    await rm(dir,{recursive:true,force:true})
  }
}
