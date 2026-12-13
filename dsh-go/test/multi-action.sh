#!/bin/sh
# Phone Ubuntu fixture. Writes only a new project and publishes its two harmless text actions.
set -eu
S=${PHONEHW_PLUGIN:-"$HOME/.dsh/skills/phonehw-native/scripts/plugin.sh"}
slug=${1:-multi-action-check}
dir=$(sh "$S" new "$slug" 双动作测试 dex)
cd "$dir"
node --input-type=commonjs <<'JS'
const fs = require('node:fs')
const pkg = require('./package.json')
pkg.phonehw = {
  schema: 3, minRuntime: 5, dataVersion: 1, permissions: [], title: '双动作测试', ui: { entry: 'index.html' },
  modules: [{ id: 'text', type: 'dex', mode: 'oneshot', entry: 'local.plugin.Main', abi: 1, actionProtocol: 'json-v1' }],
  actions: [
    { id: 'count', module: 'text', description: '计算输入文字的 Unicode 码点数' },
    { id: 'upper', module: 'text', description: '把输入的英文转成大写' },
  ],
}
fs.writeFileSync('package.json', JSON.stringify(pkg, null, 2))
JS
cat > java/local/plugin/Main.java <<'JAVA'
package local.plugin;

import android.content.Context;
import io.github.localsensorbridge.DexPlugin;
import java.util.Locale;
import org.json.JSONObject;

public final class Main implements DexPlugin {
    @Override public String call(Context context, String input) throws Exception {
        JSONObject request = new JSONObject(input);
        String action = request.getString("action"), text = request.getString("input");
        JSONObject result = new JSONObject().put("action", action);
        switch (action) {
            case "count": return result.put("value", text.codePointCount(0, text.length())).toString();
            case "upper": return result.put("value", text.toUpperCase(Locale.ROOT)).toString();
            default: throw new IllegalArgumentException("unknown action");
        }
    }
}
JAVA
sh "$S" grant-page
sh "$S" build
sh "$S" publish
sh "$S" agent help "dsh-go-$slug"
