import { createHash } from 'node:crypto'
import { lstatSync, readFileSync, writeFileSync } from 'node:fs'
import { validateSchema3 } from './release.mjs'

const asset = file => readFileSync(new URL('../assets/' + file, import.meta.url), 'utf8')
const escape = text => text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;')
const stamp = html => html + '<!-- grant-page ' + createHash('sha256').update(html).digest('hex') + ' -->\n'

function originalPage(html) {
  const title = html.match(/<title>([^<]*)<\/title>/)?.[1]
  const backend = html.match(/data-backend="(native|web|dex|hybrid)"/)?.[1]
  return (backend && html === asset('index.html').replace('BACKEND_TYPE', backend).replaceAll('PAGE_TITLE', () => title)) ||
    html === stamp(html.slice(0, html.lastIndexOf('<!-- grant-page ')))
}

const { name, phonehw } = JSON.parse(readFileSync('package.json', 'utf8'))
if (!validateSchema3(phonehw) || !phonehw.actions?.length)
  throw Error('grant-page requires a schema 3 manifest with actions')

const title = escape(phonehw.title ?? name)
const buttons = phonehw.actions.map(({ id, description }) =>
  `<button data-action="${id}" type="button">${escape(description)}<br>管理授权 · ${id}</button>`).join('\n')
const files = {
  'index.html': stamp(`<!doctype html>
<html lang="zh-CN">
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>${title}</title>
<link rel="stylesheet" href="style.css">
<header><button id="back" type="button">‹ 返回</button><strong>${title}</strong></header>
<main>
<small>点按后由系统确认授权或撤销。更新或回滚后需要重新授权。</small>
${buttons}
<p id="status" role="status"></p>
</main>
<script src="ui.js"></script>
</html>
`),
  'style.css': asset('style.css'),
  'ui.js': asset('grant.js'),
}

// Check all three files before changing any. Publish never runs this generator.
for (const [file, generated] of Object.entries(files)) {
  const stat = lstatSync(file, { throwIfNoEntry: false })
  if (!stat) continue
  if (!stat.isFile()) throw Error('Expected regular file: ' + file)
  const current = readFileSync(file, 'utf8')
  if (current === generated || (file === 'index.html' ? originalPage(current) : current === asset(file))) continue
  throw Error('Refusing to overwrite custom page: ' + file)
}
for (const [file, contents] of Object.entries(files)) writeFileSync(file, contents)
