import { readFile } from 'node:fs/promises'
import { createHash } from 'node:crypto'
import { execFile } from 'node:child_process'
import { promisify } from 'node:util'

const asset = (file, encoding) => readFile(new URL(file, import.meta.url), encoding)
const pkg = JSON.parse(await asset('package.json', 'utf8'))
export const name = pkg.name
const backend = pkg.phonehw?.backend
const backendType = backend?.type || 'native'

export async function bundle() {
  const spec = pkg.phonehw
  if (spec?.schema === 2 || spec?.schema === 3) {
    if (typeof name !== 'string' || !/^[a-z][a-z0-9.-]{0,63}$/.test(name)) {
      throw Error('Invalid phonehw app id')
    }
    return JSON.stringify({op:'open',id:name})
  }
  if (spec !== undefined && (spec?.schema !== 1 || spec.ui?.entry !== 'index.html' ||
      spec.mode !== 'oneshot' || !Array.isArray(spec.permissions) || spec.permissions.length ||
      backend?.abi !== 1 || (backend.type === 'native' ? backend.entry !== 'phonehw_call' :
      backend.type !== 'dex' || typeof backend.entry !== 'string' ||
      !/^[A-Za-z_$][\w$]*(\.[A-Za-z_$][\w$]*)*$/.test(backend.entry)))) {
    throw Error('Unsupported phonehw manifest or backend ABI')
  }
  const files = {}
  for (const file of ['index.html', 'style.css', 'ui.js']) files[file] = await asset(file, 'utf8')
  const artifact = backendType === 'dex' ? await asset('backend.dex') : await asset('backend.so')
  const hash = createHash('sha256').update(artifact).digest('hex')
  let data
  if (backendType === 'dex') {
    if (artifact.length < 112 || artifact.subarray(0, 4).toString() !== 'dex\n' ||
        artifact[7] !== 0 || artifact.readUInt32LE(32) !== artifact.length) throw Error('Expected a DEX artifact')
    data = JSON.stringify({id: name, capabilities: ['dex.call'], files,
      dex: {base64: artifact.toString('base64'), sha256: hash,
        entry: backend.entry, abi: backend.abi}})
  } else if (backendType === 'native') {
    if (artifact.length < 64 || artifact.readUInt32LE() !== 0x464c457f || artifact[4] !== 2 ||
        artifact.readUInt16LE(16) !== 3 || artifact.readUInt16LE(18) !== 183) throw Error('Expected arm64 ELF .so')
    data = JSON.stringify({id: name, capabilities: ['native.call'], files,
      native: {base64: artifact.toString('base64'), sha256: hash}})
  } else {
    throw Error(`Unsupported PhoneHW backend: ${backendType}`)
  }
  if (Buffer.byteLength(data) > 120 * 1024) throw Error('Page exceeds 120 KiB')
  return data
}

export async function openPage() {
  const env = {PATH:'/usr/bin:/bin', LD_LIBRARY_PATH:'/opt/phonehw', PHONEHW_TOKEN_FILE:'/.phonehw-page-token'}
  const { stdout } = await promisify(execFile)('/opt/phonehw/page',
    ['request','POST','/v1/ui/open','--input-json',await bundle()], {env, timeout:2700,maxBuffer:4096})
  if (JSON.parse(stdout).opened !== true) throw Error('Page not opened')
}

export function apply(ctx) {
  ctx.inject(['dshGo'], ctx => {
    ctx.dshGo.on('launch', async () => {
      try { await openPage() }
      catch (error) {
        console.warn('PhoneHW', error.code, error.stderr?.slice(0, 160))
        return {toast:'打开失败，请检查编译结果和本机会话'}
      }
    })
  })
}
