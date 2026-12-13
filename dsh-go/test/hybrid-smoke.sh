#!/bin/sh
# Run once on a DSH foreground test instance. No DSH registration or hardware actions.
set -eu
S="$HOME/.dsh/skills/phonehw-native/scripts/plugin.sh"
dir=$(sh "$S" new hybrid-check 混合自检 hybrid)
cd "$dir"
sh "$S" build
sh "$S" check
sh "$S" build
sed -i '/int phonehw_call.*{/a\    fprintf(stderr, "intentional-native-stderr\\n");' backend.c
sed -i '/public String call.*{/a\        if ("fail".equals(input)) throw new IllegalArgumentException("intentional-java-error\\nprivate-second-line");' java/local/plugin/Main.java
cat > index.html <<'HTML'
<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<link rel="stylesheet" href="style.css"></head><body>
<button id="so">Native 12²</button><button id="dex">Java OK</button>
<button id="fail">Java error</button><button id="back">Close</button>
<pre id="results"></pre><div id="clock"></div><img src="missing.png" alt="expected 404">
<div id="overflow">intentional overflow</div><div id="empty"></div>
<script src="ui.js"></script></body></html>
HTML
cat >style.css <<'CSS'
button{display:block;width:90vw;height:12vh}body{background:#f6fafc;font:16px sans-serif}
pre{white-space:pre-wrap;overflow-wrap:anywhere}#overflow{width:120vw}#empty{height:0}
CSS
cat >ui.js <<'JS'
const show = s => document.querySelector('#results').textContent += s+'\n'
const call = () => JSON.parse(PhoneHW.request('native.call','12'))
const dex = input => JSON.parse(PhoneHW.requestAsync('dex.call',input,input))
show(location.host)
show('no tap '+call().error+' '+dex('auto').error)
show('before ready write '+PhoneHW.writeData('trial','blocked'))
document.querySelector('#so').onclick = () => show(JSON.stringify(call()))
window.onPhoneHWResult = (id,msg) => show(JSON.stringify(msg))
document.querySelector('#dex').onclick = () => dex('dex')
document.querySelector('#fail').onclick = () => {
  dex('fail')
  Promise.reject(Error('intentional-rejection'))
  setTimeout(()=>{throw Error('intentional-js-error')},50)
}
document.querySelector('#back').onclick = () => PhoneHW.close()
let ticks=0
setInterval(()=>document.querySelector('#clock').textContent = 'ticks '+(++ticks),100)
let baseline
document.addEventListener('visibilitychange',()=>{
  if(document.hidden) baseline=ticks
  else if(baseline!=null) show('during background '+(ticks-baseline))
})
console.error('console-test token=do-not-persist')
PhoneHW.ready()
JS
sh "$S" build
sh "$S" publish
sleep 1
sh "$S" inspect
sh "$S" screenshot /tmp/hybrid-check.png
