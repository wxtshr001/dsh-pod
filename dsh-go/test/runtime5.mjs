// Run in phone Ubuntu with DSH foreground. Uses an isolated, unregistered app.
import assert from 'node:assert/strict'
import { randomUUID, createHash } from 'node:crypto'
import { readFile, mkdir, rm, writeFile } from 'node:fs/promises'
import { execFile } from 'node:child_process'
import { promisify } from 'node:util'
const id = 'dsh-go-runtime5-check'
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

const status = () => call({op:'status'})
const module = {id:'math', type:'native', abi:1, mode:'oneshot', entry:'phonehw_call'}
const action = {id:'square', module:'math', description:'仅本地整数平方测试'}
const config = {schema:3,minRuntime:5,dataVersion:1,ui:spec.ui,permissions:['haptic','files.pick'],
  modules:[module,{id:'screen',type:'dex',entry:'local.plugin.Main',abi:1,mode:'oneshot'}],
  actions:[action,{id:'display',module:'screen',description:'只读屏幕模式测试'}],title:'本地测试'}
const run = () => call({op:'action',action:'square',input:'12'})
const release = async version => stage(version,{
  ...page(`
const valid = PhoneHW.readAsset('imports/one/item.txt')==='a' &&
  PhoneHW.readAsset('imports/two/item.txt')==='b' && PhoneHW.readAsset('library/item.txt')==='original'
if (!valid) throw Error('wrong named snapshot')
for (const reply of [PhoneHW.haptic(20),PhoneHW.pickFile('text/plain'),PhoneHW.grantAction('square')])
  if (!['tap_required','inactive'].includes(JSON.parse(reply).error)) throw Error(reply)
const p=document.querySelector('p')
for(const [title,fn] of [['平方授权',()=>PhoneHW.grantAction('square')],['屏幕授权',()=>PhoneHW.grantAction('display')],['振动',()=>PhoneHW.haptic(20)],['文件',()=>PhoneHW.pickFile('text/plain')]]) {
 const b=document.createElement('button');b.textContent=title;document.body.append(b)
 b.onclick=()=>p.textContent=fn()
}
window.onPhoneHWFile=x=>p.textContent=JSON.stringify(x)
PhoneHW.ready()
`), 'backend.so':await readFile('/opt/phonehw/p02-native/backend.so'),
  'backend.dex':await readFile('/opt/phonehw/display-runtime/backend.dex')
},{},config)
const step = process.argv[2]
if (step==='setup') {
  const info=await status()
  assert.ok(info.runtime>=5 && !info.current, 'Use a clean isolated runtime5 fixture')
  const put=(name,item)=>stage('1.0.0',{'item.txt':item},{op:'import',name})
  await assert.rejects(put('../','bad'),/invalid_import_name/)
  await put(undefined,'original')
  await put('one','old')
  await put('one','a')
  await put('two','b')
  await assert.rejects(stage('1.0.0',page('PhoneHW.ready()'),{},
    {...config,actions:[{...action,module:'missing'}]}),/invalid_action/)
  await assert.rejects(stage('1.0.0',page('PhoneHW.ready()'),{},
    {...config,permissions:['camera']}),/missing_shader/)
  for (const v of ['1.0.0','1.1.0','1.2.0']) await release(v)
  await new Promise(resolve=>setTimeout(resolve,800))
  const plan=await call({op:'gc'})
  assert.deepEqual(plan.versions,['1.0.0'])
  assert.equal(plan.imports.length,1)
  assert.deepEqual((await call({op:'gc',keep:['1.0.0']})).versions,[])
  assert.equal(Object.keys((await status()).versions).length,3)
  await call({op:'gc',apply:true})
  assert.equal((await call({op:'gc'})).imports.length,0)
  assert.deepEqual(Object.keys((await status()).versions).sort(),['1.1.0','1.2.0'])
  const pinned = (await status()).libraries.one
  await put('one','replacement')
  assert.ok(!(await call({op:'gc',apply:true})).imports.includes(pinned))
  await put('one','a')
  await assert.rejects(call({op:'gc',apply:true,expectedRevision:plan.revision}),/revision_conflict/)
  await assert.rejects(run(),/action_denied/)
  await assert.rejects(call({op:'action',action:'display'}),/action_denied/)
  console.log('named + default imports, gesture gates, malformed manifests, GC, denied action PASS')
} else if (step==='allowed') {
  assert.equal((await run()).output,'144')
  const display = JSON.parse((await call({op:'action',action:'display'})).output)
  assert.ok(display.currentMode.refreshRateHz>0)
  console.log('headless native + dex actions PASS',display.currentMode)
} else if (step==='reset') {
  await release('1.3.0')
  await assert.rejects(run(),/action_denied/)
  await assert.rejects(call({op:'action',action:'display'}),/action_denied/)
  await call({op:'rollback',version:'1.2.0'})
  await assert.rejects(run(),/action_denied/)
  await assert.rejects(call({op:'action',action:'display'}),/action_denied/)
  const info=await status()
  assert.ok(info.audit.some(x=>x.event==='success'))
  assert.deepEqual(info.grants,[])
  console.log('update and rollback revoke grants, audit PASS')
} else throw Error('Choose setup | allowed | reset')
