// Run inside the trusted Ubuntu test environment with the DSH activity in foreground.
import { readFile } from 'node:fs/promises'
import { createHash } from 'node:crypto'
import { execFileSync } from 'node:child_process'

const code = await readFile('backend.dex')
const mode = process.argv[2] ?? 'normal'
const dex = {
  base64: code.toString('base64'), abi: 1,
  entry: mode === 'missing' ? 'local.plugin.Missing' : 'local.plugin.Main',
  sha256: mode === 'digest' ? '0'.repeat(64) : createHash('sha256').update(code).digest('hex')
}
const files = {
  'index.html': '<meta name="viewport" content="width=device-width"><button id="run">Run</button><p id="state"></p><script src="ui.js"></script>',
  'ui.js': `
    const state = document.getElementById('state')
    const send = (value) => JSON.parse(PhoneHW.requestAsync('dex.call', value, 'test'))
    state.textContent = send('no-tap').error
    window.onPhoneHWResult = (id, result) => {
      state.textContent = id + ' ' + JSON.stringify(result)
    }
    const run = document.getElementById('run')
    run.style.width = '100%'
    run.style.height = '35vh'
    run.onclick = () => {
      const result = send(${JSON.stringify(mode)})
      state.textContent = JSON.stringify(result)
    }
  `
}
const spec = {id:'dex-check', capabilities:['dex.call'], files, dex}
execFileSync('/opt/phonehw/page', ['request','POST','/v1/ui/open','--input-json',JSON.stringify(spec)], {
  stdio: 'inherit', env: {LD_LIBRARY_PATH:'/opt/phonehw',PHONEHW_TOKEN_FILE:'/.phonehw-page-token'}
})
