#!/bin/sh
# Phone Ubuntu only. Requires the Runtime 5 host and matching publisher.
set -eu
S="$HOME/.dsh/skills/phonehw-native/scripts/plugin.sh"
src=$(CDPATH= cd -- "$(dirname "$0")/../display-modes" && pwd)
sh "$S" agent find | node -e 'if (!(JSON.parse(require("fs").readFileSync(0)).runtime >= 5)) throw Error("Runtime 5 required")'
dir=$(sh "$S" new display-agent 屏幕助手 dex)
cd "$dir"
cp "$src/index.html" "$src/ui.js" "$src/style.css" .
cp "$src/java/local/plugin/Main.java" java/local/plugin/Main.java
node --input-type=commonjs <<'JS'
const fs = require('node:fs')
const pkg = require('./package.json')
pkg.phonehw = {
  schema:3, minRuntime:5, dataVersion:1, ui:{entry:'index.html'}, permissions:[],
  title:'屏幕助手', description:'查询屏幕分辨率和系统报告的刷新率，不是实时帧率',
  modules:[{id:'display', type:'dex', entry:'local.plugin.Main', mode:'oneshot', abi:1}],
  actions:[{id:'read-display', module:'display', description:'读取主显示屏当前模式和支持的模式列表，输入 {}'}]
}
fs.writeFileSync('package.json',JSON.stringify(pkg,null,2))
JS
cat >> ui.js <<'JS'

const grant = document.createElement('button')
grant.className = 'read-button'
grant.textContent = '管理助手查询授权'
grant.onclick = () => {
  const response = JSON.parse(PhoneHW.grantAction('read-display'))
  if (!response.accepted) setStatus(response.error || '授权不可用', true)
}
window.onPhoneHWGrant = ({action, allowed}) => {
  if (action === 'read-display') setStatus(allowed ? '已允许助手查询' : '已撤销助手查询', false)
}
button.after(grant)
JS
sh "$S" build
sh "$S" publish
sh "$S" agent help dsh-go-display-agent
sh "$S" agent run dsh-go-display-agent read-display '{}'
