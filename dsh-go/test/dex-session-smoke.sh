#!/bin/sh
# Deferred device fixture. No Bluetooth, registration or pre-existing app required.
# Start, echo and stop should deliver running/event/sent/stopped for the current id.
# Stop immediately after "late", then restart: no old event may reach the new run.
# Stall must time out, including when stopped or backgrounded while blocked.
set -eu
S=${PHONEHW_PLUGIN:-"$HOME/.dsh/skills/phonehw-native/scripts/plugin.sh"}
slug=${1:-dex-session-check}
dir=$(sh "$S" new "$slug" 会话测试 dex)
cd "$dir"
node --input-type=commonjs <<'JS'
const fs = require('fs')
const pkg = require('./package.json')
pkg.phonehw = {
  schema: 3, minRuntime: 5, dataVersion: 1, ui: {entry:'index.html'}, permissions: [],
  modules: [{id:'echo',type:'dex',entry:'local.plugin.Main',mode:'session',abi:1}],
}
fs.writeFileSync('package.json', JSON.stringify(pkg,null,2))
JS
cat >java/local/plugin/Main.java <<'JAVA'
package local.plugin;
import android.content.Context;
import java.util.function.Consumer;
import io.github.localsensorbridge.DexSession;

public final class Main implements DexSession {
    private Consumer<String> emit;
    public void start(Context context, String input, Consumer<String> events) { emit = events; }
    public void send(String input) throws Exception {
        if (input.equals("stall")) Thread.sleep(30000);
        if (input.equals("late")) {
            new Thread(new Runnable() { public void run() {
                try { Thread.sleep(2000); } catch (InterruptedException ignored) { return; }
                emit.accept("late");
            }}).start();
        } else emit.accept(input);
    }
    public void stop() { emit.accept("must not arrive"); }
}
JAVA
cat >index.html <<'HTML'
<!doctype html><meta name="viewport" content="width=device-width">
<link rel="stylesheet" href="style.css">
<button>start</button><button>echo</button><button>late</button>
<button>stall</button><button>stop</button><pre></pre><script src="ui.js"></script>
HTML
cat >ui.js <<'JS'
let id
const log = text => document.querySelector('pre').textContent += text + '\n'
window.onPhoneHWDexSession = event => {
  if (event.id !== id || event.output === 'must not arrive') log('FAIL stale callback')
  log(event.state + ' ' + (event.error || event.output || ''))
}
for (const button of document.querySelectorAll('button')) button.onclick = () => {
  const name = button.textContent
  const op = ['start','stop'].includes(name) ? name : 'send'
  const answer = JSON.parse(PhoneHW.dexSession(op, name))
  if (answer.accepted) id = answer.id
  log(JSON.stringify(answer))
}
PhoneHW.ready()
JS
sh "$S" build
sh "$S" publish
