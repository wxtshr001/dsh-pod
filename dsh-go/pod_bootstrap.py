"""Stage the Android-only first-launch hook in an exported pinned source tree."""
from pathlib import Path
import hashlib
import json

_RUN = '''#!/bin/sh
set -eu
rm -f /var/lib/dsh-app/phonehw-ready
sh /phonehw-install.sh /phonehw-bootstrap.tgz
node /phonehw-register.mjs
mkdir -p /var/lib/dsh-app
: > /var/lib/dsh-app/phonehw-ready
'''

_REGISTER = r'''import { lstat, readFile, realpath } from 'node:fs/promises'
import { join } from 'node:path'
import { spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
const home = process.env.HOME
if (!home) throw Error('HOME is missing')
const hub = join(home, '.dsh/skills/phonehw-native/hub')
const profile = join(home, '.dsh/profiles/web')
const name = 'dsh-go-phonehw-hub'
const hashes = __HUB_HASHES__
for (const [file, expected] of Object.entries(hashes)) {
  const path = join(hub, file)
  const info = await lstat(path)
  if (!info.isFile() || createHash('sha256').update(await readFile(path)).digest('hex') !== expected)
    throw Error('bundled Hub validation failed')
}
async function stat(path) {
  try { return await lstat(path) } catch (e) { if (e.code !== 'ENOENT') throw e }
}
const manifest = join(profile, 'package.json')
const meta = await stat(manifest)
let present = false
if (meta) {
  if (!meta.isFile() || meta.size > 1024 * 1024) throw Error('invalid profile')
  const pkg = JSON.parse(await readFile(manifest, 'utf8'))
  if (!pkg || typeof pkg !== 'object' || Array.isArray(pkg)) throw Error('invalid profile')
  for (const key of ['dependencies', 'devDependencies', 'optionalDependencies', 'peerDependencies']) {
    if (!(key in pkg)) continue
    const deps = pkg[key]
    if (!deps || typeof deps !== 'object' || Array.isArray(deps)) throw Error('invalid dependencies')
    present ||= Object.hasOwn(deps, name)
  }
}
const modules = join(profile, 'node_modules')
const modulesStat = await stat(modules)
if (modulesStat && !modulesStat.isDirectory()) throw Error('invalid node_modules')
const link = join(modules, name)
const target = await stat(link)
if (present && target?.isSymbolicLink()) {
  if (await realpath(link) === await realpath(hub)) process.exit(0)
}
// A partial registration may belong to somebody else. Do not repair or replace it.
if (present || target) throw Error('Hub registration conflict or incomplete registration')
const result = spawnSync('dsh', ['plugin', '--profile', 'web', 'add', hub], { stdio: 'inherit' })
if (result.error) throw result.error
if (result.status !== 0) process.exit(result.status || 1)
const installed = JSON.parse(await readFile(manifest, 'utf8'))
const registered = ['dependencies', 'devDependencies', 'optionalDependencies', 'peerDependencies']
  .some(key => installed[key] && Object.hasOwn(installed[key], name))
const installedLink = await stat(link)
if (!registered || !installedLink?.isSymbolicLink() || await realpath(link) !== await realpath(hub))
  throw Error('Hub registration not verified')
'''

_KOTLIN = r'''package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Copies trusted APK assets before the normal guest command; failure leaves DSH usable. */
internal object PodBootstrap {
    private val names = listOf("phonehw-install.sh", "phonehw-bootstrap.tgz", "phonehw-run.sh", "phonehw-register.mjs")
    private fun digest(file: File): ByteArray = file.inputStream().use { input ->
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        while (true) { val n = input.read(buffer); if (n < 0) break; hash.update(buffer, 0, n) }
        hash.digest()
    }
    private const val DEX_REQUEST = "install_dex_tools_once"

    fun requestDexTools(context: Context): Boolean =
        context.getSharedPreferences("pod_bootstrap", Context.MODE_PRIVATE).edit()
            .putBoolean(DEX_REQUEST, true).commit()

    fun prepare(context: Context, root: File): Boolean {
        val state = File(root, "var/lib/dsh-app")
        check(state.isDirectory && !Files.isSymbolicLink(state.toPath()))
        val ready = File(state, "phonehw-ready")
        for (name in names) {
            val dest = File(root, name)
            check(!Files.isSymbolicLink(dest.toPath()))
            val temp = File.createTempFile(".phonehw-", ".tmp", root)
            try {
                context.assets.open(name).use { src -> temp.outputStream().use { src.copyTo(it) } }
                if (!dest.isFile || !digest(dest).contentEquals(digest(temp))) {
                    // Invalidate first, even if a later copy fails.
                    ready.delete()
                    Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally { temp.delete() }
        }
        val settings = context.getSharedPreferences("pod_bootstrap", Context.MODE_PRIVATE)
        if (settings.getBoolean(DEX_REQUEST, false)) {
            val request = File(state, "phonehw-dex-request")
            check(!Files.isSymbolicLink(request.toPath()))
            request.createNewFile()
            settings.edit().remove(DEX_REQUEST).apply()
        }
        return true
    }
    /** Alternate a pending direct start with a compatible attempt: a failure never pins Direct off. */
    fun needsCompatible(root: File): Boolean {
        val state = File(root, "var/lib/dsh-app")
        if (File(state, "phonehw-ready").isFile && !File(state, "phonehw-dex-request").isFile) return false
        val attempted = File(state, "phonehw-direct-attempted")
        if (attempted.exists()) { attempted.delete(); return false }
        attempted.writeText("pending\n")
        return true
    }
    fun command(arg: String): String {
        val prefix = "echo \$\$ > /tmp/dsh-web.pid; exec /usr/local/bin/dsh "
        if (!arg.startsWith(prefix)) return arg
        return "timeout 12s sh /phonehw-run.sh || echo '[dsh-pod] PhoneHW setup deferred'; " +
            "if [ -f /var/lib/dsh-app/phonehw-dex-request ] && " +
            "[ -s ~/.dsh/skills/phonehw-native/scripts/setup-dex.py ] && " +
            "mv -T /var/lib/dsh-app/phonehw-dex-request /var/lib/dsh-app/phonehw-dex-request.started; then " +
            "nohup sh ~/.dsh/skills/phonehw-native/scripts/plugin.sh setup dex --accept-android-sdk-license " +
            "</dev/null >/var/lib/dsh-app/phonehw-dex-setup.log 2>&1 & fi; " + arg
    }
}
'''


def stage_bootstrap(root: Path):
    root = Path(root).resolve()
    if (root / '.git').exists():
        raise ValueError('refusing to rewrite a live checkout')
    runtime = root / 'app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime'
    process = runtime / 'DshProcess.kt'
    helper = runtime / 'PodBootstrap.kt'
    assets = root / 'app/android/app/src/main/assets'
    hub = Path(__file__).resolve().parent / 'skills/phonehw-native/hub'
    hashes = {name: hashlib.sha256((hub / name).read_bytes().replace(b'\r\n', b'\n')).hexdigest()
              for name in ('package.json', 'cordis.patch.yml', 'index.mjs')}
    register = _REGISTER.replace('__HUB_HASHES__', json.dumps(hashes, sort_keys=True))
    files = {helper: _KOTLIN, assets / 'phonehw-run.sh': _RUN, assets / 'phonehw-register.mjs': register}
    if any(path.exists() for path in files):
        raise ValueError('bootstrap already staged')
    content = process.read_text(encoding='utf8')
    changes = [
        ('        // tawcroot wins over Direct', '''        // A missing or failed bootstrap must not prevent the engine from starting.
        val podPrepared = !safe && runCatching { PodBootstrap.prepare(context, rootfs) }
            .onFailure { listener.onLog("[dsh-pod] PhoneHW assets unavailable; will retry", "system") }
            .getOrDefault(false)
        // tawcroot wins over Direct'''),
        ('        var selection = if (tawcReady)', '''        val podCompatible = podPrepared && directEngine && !tawcReady &&
            runCatching { PodBootstrap.needsCompatible(rootfs) }.getOrDefault(false)
        var selection = if (tawcReady)'''),
        ('else DirectLaunch.select(rootfs, directEngine, safe, directFailed)',
         'else DirectLaunch.select(rootfs, directEngine && !podCompatible, safe, directFailed)'),
        ('                argv += expand(withSpeech ?: withAuth ?: withSearch ?: withPhone ?: selected ?: arg)',
         '''                val command = withSpeech ?: withAuth ?: withSearch ?: withPhone ?: selected ?: arg
                argv += expand(if (direct) command else if (!safe && podPrepared) PodBootstrap.command(command) else command)'''),
    ]
    for old, new in changes:
        if content.count(old) != 1:
            raise ValueError('unexpected upstream launch template')
        content = content.replace(old, new)
    for path, text in files.items():
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding='utf8', newline='\n')
    process.write_text(content, encoding='utf8', newline='\n')
