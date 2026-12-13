import { execFile } from 'node:child_process'
import { promisify } from 'node:util'
import { readFile } from 'node:fs/promises'

const asset = (file, encoding = 'utf8') => readFile(new URL(file, import.meta.url), encoding)
const pkg = JSON.parse(await asset('package.json'))
export const name = pkg.name

export async function openRemote({
  execute = promisify(execFile),
  cli = process.env.PHONEHW_CLI || '/opt/phonehw/page',
} = {}) {
  const env = {
    ...process.env,
    PHONEHW_TOKEN_FILE: '/.phonehw-page-token',
    LD_LIBRARY_PATH: '/opt/phonehw',
  }
  delete env.PHONEHW_TOKEN
  delete env.PHONE_SENSOR_TOKEN

  const request = { op: 'open', id: name }
  const { stdout } = await execute(cli,
    ['request', 'POST', '/v1/ui/open', '--input-json', JSON.stringify(request)],
    { env, timeout: 2700, maxBuffer: 4096 })
  if (JSON.parse(stdout).opened !== true) throw new Error('Page did not open')
}

export { openRemote as openPage }

export function apply(ctx, { open = openRemote } = {}) {
  ctx.inject(['dshGo'], pluginContext => {
    pluginContext.dshGo.on('remote', async () => {
      try {
        await open()
        return { toast: '已打开空调遥控器' }
      } catch (error) {
        console.warn('PhoneHW page failed', error.code, error.stderr?.slice(0, 150))
        return { toast: '请检查原生插件和本机 PhoneHW 会话' }
      }
    })
  })
}
