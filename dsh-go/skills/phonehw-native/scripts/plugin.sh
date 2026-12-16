#!/bin/sh
set -eu
base=/opt/phonehw
apps_base=${PHONEHW_APPS_DIR:-$HOME/apps}
skill=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
checker="$HOME/.dsh/skills/dsh-go-plugin/kit/bin/check.mjs"
# The optional offline kit lives in the versioned engine layer. Preserve local installations.
activate_tool() {
    bundled=/opt/dsh-go/phonehw/$1
    target=$base/$1
    if [ ! -e "$target" ] && [ ! -L "$target" ] && [ -d "$bundled" ]; then
        ln -sT "$bundled" "$target" 2>/dev/null || test -d "$target" || return 1
    fi
    if [ ! -d "$target" ]; then
        if [ "$1" = java ]; then
            echo 'DEX runtime support does not imply a compiler. Tools are missing at /opt/phonehw/java.' >&2
            echo 'After your approval and SDK license acceptance: plugin.sh setup dex --accept-android-sdk-license' >&2
        else
            echo "Missing ARM64 Android Clang/LLD toolchain at $target. Use a Pod native/full offline debug build. Do not install a desktop NDK in phone Ubuntu." >&2
        fi
        return 1
    fi
}
shared_doctor() {
    command -v node >/dev/null
    for file in "$base/libphonehw.so.3" /.phonehw-page-token; do
        test -s "$file" || { echo "Missing $file" >&2; exit 1; }
    done
    test -x "$base/page"
}
doctor_native() {
    shared_doctor || return 1
    activate_tool toolchain || return 1
    command -v sha256sum >/dev/null || return 1
    for file in "$base/toolchain/cc" "$base/phonehw_plugin.h"; do
        test -s "$file" || { echo "Missing $file" >&2; exit 1; }
    done
    # A compiler version alone does not prove the sysroot or linker works.
    (
        work=$(mktemp -d) || exit 1
        trap 'rm -rf -- "$work"' EXIT
        printf '%s\n' '#include "phonehw_plugin.h"' '#include <stdio.h>' \
            'int phonehw_call(const PhoneHost *host, const char *input, char *out, unsigned size) {' \
            '  if (host->abi != PHONEHW_PLUGIN_ABI) return 1;' \
            '  int n = snprintf(out, size, "%s", input);' \
            '  return n < 0 || (unsigned)n >= size;' '}' > "$work/probe.c" || exit 1
        sh "$base/toolchain/cc" -I"$base" -Wall -Wextra -Werror -O2 -shared -fPIC "$work/probe.c" -o "$work/probe.so" || exit 1
        node -e '
            const b = require("node:fs").readFileSync(process.argv[1])
            if (b.length < 64 || b.readUInt32BE(0) !== 0x7f454c46 ||
                b[4] !== 2 || b[5] !== 1 || b.readUInt16LE(16) !== 3 || b.readUInt16LE(18) !== 183) {
                console.error("Native compile probe did not produce an ARM64 ELF shared object")
                process.exit(1)
            }
        ' "$work/probe.so" || exit 1
        echo "Native C compilation verified: ARM64 ELF .so"
    )
}
doctor_dex() {
    shared_doctor
    activate_tool java
    python3 -I -S "$skill/scripts/setup-dex.py" --probe
}
doctor_dev() {
    for tool in git python3 node grep find; do
        if command -v "$tool" >/dev/null 2>&1; then
            echo "ok: $tool"
        else
            echo "Missing $tool" >&2
            exit 1
        fi
    done
    if command -v rg >/dev/null 2>&1; then
        echo "ok: rg"
    else
        echo "rg not found; fallback to grep"
    fi
}
project_type() {
    node -e 'const s=require("./package.json").phonehw;if(s?.schema===3){const m=s.modules||[];const native=m.some(x=>x.type==="native"||x.type==="session");const dex=m.some(x=>x.type==="dex");process.stdout.write(native&&dex?"hybrid":native?"native":dex?"dex":m.length===0?"web":"unknown")}else process.stdout.write((s&&s.backend&&s.backend.type)||"native")'
}
project_kind() {
    node -e 'const p=require("./package.json")
      const inline=p.phonehw?.schema===1 || (!("phonehw" in p) && require("fs").existsSync("index.mjs"))
      console.log(inline ? "inline" :
        p.dsh || p.dshGo || p.exports?.["./cordis.patch.yml"] || p.main==="index.mjs" ? "plugin" : "managed")'
}
release() {
    node "$skill/scripts/release.mjs" "$@"
}
hub_install() {
    node "$checker" "$skill/hub" --load || return 1
    if node "$skill/scripts/library.mjs" hub-status >/dev/null; then
        echo '我的应用已注册。若入口未更新，请重新加载插件。'
        return 0
    else
        test "$?" = 2 || { echo 'Hub registration conflict. Check hub-status.' >&2; return 1; }
    fi
    dsh plugin --profile web add "$skill/hub" || return 1
    node "$skill/scripts/library.mjs" hub-status || return 1
    echo '已注册「我的应用」，请在对话＋中核对。若未出现，请重新加载插件。'
}
limit_history() {
    test -d .git && test ! -L .git && test -f package.json || return 1
    test "$(git rev-parse --git-dir)" = .git || return 1
    node -e 'const p=require("./package.json"); if(!p.phonehw || !p.name?.startsWith("dsh-go-")) process.exit(1)' || return 1
    hook=.git/hooks/post-commit
    if git config --get core.hooksPath >/dev/null || [ -L .git/hooks ] || [ -L "$hook" ]; then return 1; fi
    if [ -e "$hook" ]; then
        cmp -s "$skill/scripts/trim-history.sh" "$hook" || return 1
    else
        mkdir -p .git/hooks || return 1
        cp "$skill/scripts/trim-history.sh" "$hook" || return 1
        chmod +x "$hook" || return 1
    fi
    sh "$hook"
}
build_native() {
    test -s backend.c || { echo 'Missing backend.c for default build' >&2; exit 1; }
    activate_tool toolchain
    if node "$skill/scripts/cache.mjs" check native backend.so >/dev/null 2>&1; then
        echo 'Build cache hit: native'
        sha256sum backend.so
        return
    fi
    temp=$(mktemp ./backend.XXXXXX)
    trap 'rm -f "$temp"' EXIT
    sh "$base/toolchain/cc" -I"$base" -Wall -Wextra -Werror -O2 -shared -fPIC backend.c -o "$temp"
    mv "$temp" backend.so
    trap - EXIT
    node "$skill/scripts/cache.mjs" mark native backend.so >/dev/null 2>&1 || :
    sha256sum backend.so
}
build_dex() {
    src=${1:-java}
    out=${2:-backend.dex}
    test -d "$src" && test ! -L "$src" || { echo "Missing or unsafe $src for default build" >&2; exit 1; }
    activate_tool java
    test -s "$base/java/build-dex.sh" || { echo "Missing $base/java/build-dex.sh" >&2; exit 1; }
    if node "$skill/scripts/cache.mjs" check dex "$out" >/dev/null 2>&1; then
        echo "Build cache hit: dex ($out)"
        return
    fi
    sh "$base/java/build-dex.sh" "$src" "$out"
    node "$skill/scripts/cache.mjs" mark dex "$out" >/dev/null 2>&1 || :
}
case "${1:-}" in
    deps) shift; python3 -I "$skill/scripts/deps.py" "$@" ;;
    capabilities) shift; node "$skill/scripts/capabilities.mjs" "$@" ;;
    limit-history) limit_history || { echo 'Cannot enable local tool history limit' >&2; exit 1; } ;;
    hub-install) test "$#" = 1 || exit 2; hub_install ;;
    hub-status|inventory|clean-link) node "$skill/scripts/library.mjs" "$@" ;;
    clean-build) shift; node "$skill/scripts/cache.mjs" clean "$@" ;;
    agent) shift; node "$skill/scripts/agent.mjs" "$@" ;;
    setup)
        if [ "$#" != 3 ] || [ "$2" != dex ] || [ "$3" != --accept-android-sdk-license ]; then
            echo 'Usage: plugin.sh setup dex --accept-android-sdk-license' >&2
            echo 'Optional download (~321 MB); review https://developer.android.com/studio/terms first.' >&2
            exit 2
        fi
        exec python3 -I -S "$skill/scripts/setup-dex.py" "$3" ;;
    doctor)
        case "${2:-native}" in
            native) doctor_native ;;
            session) doctor_native; grep -q phonehw_session "$base/phonehw_plugin.h" ;;
            dex) doctor_dex ;;
            hybrid) doctor_native && doctor_dex ;;
            web|camera|webcamera) shared_doctor ;;
            dev) doctor_dev ;;
            *) echo 'Usage: plugin.sh doctor [web|native|dex|session|hybrid|camera|dev]' >&2; exit 2 ;;
        esac ;;
    new)
        id=${2:?project-id}; title=${3:?title}; shift 3
        type=native; permission=; plugin=
        if [ "$#" -gt 0 ] && [ "$1" != --plugin ]; then type=$1; shift; fi
        if [ "$#" -gt 0 ] && [ "$1" != --plugin ]; then permission=$1; shift; fi
        if [ "${1:-}" = --plugin ]; then plugin=1; shift; fi
        test "$#" = 0 || exit 2
        node -e 'if (!/^[a-z][a-z0-9-]{0,35}$/.test(process.argv[1]) || !process.argv[2].trim() || [...process.argv[2]].length>8 || !["web","native","dex","session","hybrid","camera","webcamera"].includes(process.argv[3])) throw Error("Use a lowercase slug, a 1-8 character title, and web/native/dex/session/hybrid/camera/webcamera backend")' "$id" "$title" "$type"
        case "$type:$permission" in
            *:|session:microphone|hybrid:ir.transmit) ;;
            web:*)
                test -z "$plugin" || { echo 'Page permissions require a managed app' >&2; exit 2; }
                node -e 'const p=process.argv[1].split(","); const allowed=new Set(["camera.web","microphone.web","sensors","location","system.actions","wasm","model.files","files.pick","haptic"]); if (new Set(p).size!==p.length || p.some(v=>!allowed.has(v))) process.exit(2)' "$permission" ||
                    { echo 'Invalid web permission list' >&2; exit 2; } ;;
            *) echo 'Invalid permission' >&2; exit 2 ;;
        esac
        if [ -f "$base/$id/package.json" ]; then
            echo "Existing project: $base/$id" >&2
            exit 1
        fi
        mkdir -p "$apps_base"
        mkdir "$apps_base/$id"
        cd "$apps_base/$id"
        cp "$skill/assets/index.html" "$skill/assets/style.css" "$skill/assets/ui.js" .
        if [ -n "$plugin" ]; then cp "$skill/assets/index.mjs" .; fi
        if [ "$type" = dex ]; then
            cp -R "$skill/assets/java" .
        elif [ "$type" = native ]; then
            cp "$skill/assets/backend.c" .
        elif [ "$type" = session ]; then
            cp "$skill/assets/session/"* .
        elif [ "$type" = hybrid ]; then
            cp "$skill/assets/backend.c" .
            cp -R "$skill/assets/java" .
        fi
        mkdir -p assets tests
        if [ "$type" = camera ] || [ "$type" = webcamera ]; then
            cp -R "$skill/assets/$type/"* .
        fi
        node - "$id" "$title" "$type" "$permission" "$plugin" <<'JS'
const fs = require("fs")
const id = process.argv[2], title = process.argv[3], type = process.argv[4]
const session = type === "session"
const pageBackend = ["camera","webcamera"].includes(type) ? "web" : type
const name = "dsh-go-" + id
const entry = {dex:"local.plugin.Main", web:"index.html", native:"phonehw_call", session:"phonehw_session"}[type]
const pkg = {name, version:"0.1.0", type:"module",
  ...(process.argv[6] && {main:"index.mjs",
  engines:{dsh:">=0.2.1-rc.2 <0.3.0-0 || >=0.3.0-alpha.1 <0.4.0-0"},
  exports:{".":"./index.mjs","./cordis.patch.yml":"./cordis.patch.yml","./package.json":"./package.json"},
  dsh:{bundle:{patch:"./cordis.patch.yml"}},
  dshGo:{v:1,title:{zh:title,en:title},icon:"wrench",contributes:{
    "composer.tools":[{id:"launch",label:{zh:title,en:title},icon:"wrench"}]}}}),
  phonehw:type==="web" && process.argv[5]?{schema:3,minRuntime:5,dataVersion:1,ui:{entry:"index.html"},
    permissions:process.argv[5].split(","),title,modules:[]}:
    ["camera","webcamera"].includes(type)?{schema:3,minRuntime:5,dataVersion:1,ui:{entry:"index.html"},
    permissions:[type==="camera"?"camera":"camera.web"],title,modules:[]}:
    type==="hybrid"?{schema:3,minRuntime:4,dataVersion:1,ui:{entry:"index.html"},
    permissions:process.argv[5]?[process.argv[5]]:[],title,
    modules:[{id:"native",type:"native",entry:"phonehw_call",abi:1,mode:"oneshot"},
      {id:"dex",type:"dex",entry:"local.plugin.Main",abi:1,mode:"oneshot"}]}:
    {schema:2,minRuntime:session?3:2,dataVersion:1,ui:{entry:"index.html"},
      backend:{type:session?"native":type,entry,abi:1},mode:session?"session":"oneshot",
      permissions:process.argv[5]?[process.argv[5]]:[]}}
fs.writeFileSync("package.json", JSON.stringify(pkg,null,2))
if (pkg.dsh) fs.writeFileSync("cordis.patch.yml","- insert:\n    - id: "+name+"\n      name: "+name+"\n")
const escapeHtml = value => value.replaceAll("&","&amp;").replaceAll("<","&lt;").replaceAll(">","&gt;").replaceAll('"',"&quot;").replaceAll("'","&#39;")
fs.writeFileSync("index.html",fs.readFileSync("index.html","utf8").replace("BACKEND_TYPE",pageBackend).replaceAll("PAGE_TITLE",()=>escapeHtml(title)))
fs.writeFileSync(".gitignore", ".phonehw/\n/.venv/\n/imports/\nbackend.so\nbackend.dex\nphonehw-preview.png\n*.tmp\nnode_modules/\n")
fs.writeFileSync("SPEC.md", `# ${title} (${id})\n\n- 用途：\n- 约束：离线运行，仅声明必需权限\n- 验证：sh "$S" build && sh "$S" check\n- 限制：仅限前台运行与显式授权能力\n`)
JS
        if command -v git >/dev/null 2>&1; then
            git init -q >/dev/null 2>&1 && limit_history || echo 'Warning: local Git history limit unavailable' >&2
        fi
        pwd ;;
    build)
        type=$(project_type)
        if node -e 'const s=require("./package.json").phonehw;process.exit(s?.schema===3&&s.minRuntime===6?0:1)'; then
            ids=$(release dex-build-plan)
            case "$type" in native|hybrid) build_native ;; esac
            test ! -L modules || exit 1
            for id in $ids; do
                test ! -L "modules/$id" || exit 1
                build_dex "modules/$id/java" "modules/$id/backend.dex"
            done
            node --check ui.js
            exit
        fi
        case "$type" in
            native) build_native ;;
            dex) build_dex ;;
            hybrid) build_native; build_dex ;;
            web) node --check ui.js ;;
            *) echo "Unknown phonehw backend: $type" >&2; exit 1 ;;
        esac ;;
    grant-page) node "$skill/scripts/grant-page.mjs" ;;
    check|publish|install)
        kind=$(project_kind)
        node --check ui.js
        if [ "$kind" != managed ]; then
            test -s cordis.patch.yml || { echo 'Missing cordis.patch.yml' >&2; exit 1; }
            node --check index.mjs
            node "$checker" "$PWD" --load
        fi
        if [ "$kind" = inline ]; then
            test "$1" != publish || { echo 'Use install for inline plugins' >&2; exit 1; }
            node --input-type=module -e 'import {bundle} from "./index.mjs"; console.log("Payload bytes", Buffer.byteLength(await bundle()))'
        elif [ "$1" = check ]; then release check
        else
            # In a configured DSH profile, first managed publish also provisions the shared entry.
            # Never report a failed publication just because the separate panel is unavailable.
            release publish
            if [ "$kind" = managed ] && [ -f "$HOME/.dsh/profiles/web/package.json" ] &&
               [ -f "$checker" ] && command -v dsh >/dev/null 2>&1; then
                node "$skill/scripts/library.mjs" hub-status >/dev/null ||
                    hub_install >&2 ||
                    echo '应用已发布，DSH 入口未确认。请检查 hub-status 或使用桌面「我的应用」。' >&2
            fi
        fi
        if [ "$1" = install ] && [ "$kind" != managed ]; then dsh plugin --profile web add "$PWD"; fi ;;
    rollback|status|import|import-model|list|logs|inspect|diagnose|screenshot|gc|action|archive|restore|uninstall|clear-data) release "$@" ;;
    open)
        kind=$(project_kind)
        if [ "$kind" = inline ]; then
            node --input-type=module -e 'import {openPage} from "./index.mjs"; await openPage()'
        else
            release open >/dev/null
        fi
        echo 'Page opened' ;;
    *) echo 'plugin.sh capabilities [--bridge] [--system] [--dev] | setup dex --accept-android-sdk-license | deps --help | hub-install | hub-status | inventory | clean-build [--confirm id --preview digest] | clean-link --id id --confirm id | agent [--request-id id] [--at version revision] find|find-archived|help|context|run|receipt|handoff|open ... | doctor [web|native|dex|session|hybrid|camera|dev] | new slug title [web|native|dex|session|hybrid|camera|webcamera] [microphone|ir.transmit|web-permissions-csv] [--plugin] | limit-history | grant-page | build | check | install | open | publish | rollback version | status [--id id] | list | logs | inspect | diagnose | screenshot [path] | import dir [name] | import-model dir name | gc [--id id] [--apply] [version ...] | archive [--id id] | restore [--id id] | uninstall [--id id] version --confirm id [--clear-data] | clear-data [--id id] --confirm id | action id [input]' >&2; exit 2 ;;
esac
