// Read-only discovery. Never activate tools, read credentials, execute project code, or expose paths.
import { execFile } from 'node:child_process'
import { lstatSync, readFileSync, realpathSync, statSync, statfsSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { promisify } from 'node:util'
import { requestPage } from './release.mjs'

const flags = ['dexSession', 'dexCamera', 'fileExport', 'shareImport', 'webCamera', 'webMicrophone',
  'cameraPermission', 'microphonePermission', 'cameraHardware', 'microphoneHardware',
  'bluetoothHardware', 'irHardware', 'assetFetch', 'wasm', 'modelFiles', 'sensorStream',
  'locationStream', 'systemActions', 'groupedSensorStart', 'independentHaptic', 'webMediaRoutes']
const SYSTEM_TOOLS = new Set(['apps', 'open', 'intent', 'calendar_list', 'notify', 'clipboard', 'screen'])
const SENSOR_UNITS = {
  accelerometer: 'm/s²', gravity: 'm/s²', linear_acceleration: 'm/s²',
  magnetic_field: 'µT', gyroscope: 'rad/s', angular_velocity: 'rad/s',
  light: 'lx', pressure: 'hPa', proximity: 'cm', relative_humidity: '%',
  ambient_temperature: '°C', temperature: '°C', step_counter: 'steps',
  heart_rate: 'bpm', significant_motion: 'event', step_detector: 'event',
  tilt_detector: 'event', wake_gesture: 'event', pickup_gesture: 'event',
  stationary_detect: 'event', motion_detect: 'event',
}
const bool = value => typeof value === 'boolean' ? value : null
const finite = value => typeof value === 'number' && Number.isFinite(value) ? value : null
const safeId = (value, pattern = /^[a-zA-Z0-9_.:-]{1,96}$/) =>
  typeof value === 'string' && pattern.test(value) ? value : null
const pick = (data, fields) => Object.fromEntries(fields.map(k => [k, bool(data?.[k])]))

async function hostInfo(request) {
  for (const op of ['capabilities', 'list']) {
    try {
      const data = JSON.parse(await request(JSON.stringify({ op })))
      if (!Number.isSafeInteger(data?.runtime) || data.runtime < 1 || Object.hasOwn(data, 'error') ||
          data.ok === false || data.success === false || (op === 'list' && !Array.isArray(data.apps))) continue
      return { source: op, runtime: data.runtime, ...pick(data, flags) }
    } catch { /* Older hosts reject unknown operations. */ }
  }
  return { source: 'unavailable', runtime: null, ...pick(null, flags) }
}

function tool(base, bundled, name, files) {
  const local = join(base, name)
  try {
    const installed = lstatSync(local, { throwIfNoEntry: false })
    const root = installed ? local : join(bundled, name)
    if (!installed && !lstatSync(root, { throwIfNoEntry: false })) return 'missing'
    for (const file of files) {
      const info = statSync(join(root, file))
      if (!info.isFile() || !info.size) return 'incomplete'
    }
    if (name === 'toolchain') {
      const header = statSync(join(base, 'phonehw_plugin.h'))
      if (!header.isFile() || !header.size) return 'incomplete'
    }
    return installed ? 'local' : 'bundled'
  } catch { return 'incomplete' }
}

function sensorInfo(value) {
  if (!Array.isArray(value)) return { count: null, items: null, truncated: false }
  const items = value.slice(0, 128).flatMap(sensor => {
    if (!sensor || typeof sensor !== 'object' || Array.isArray(sensor)) return []
    const type = safeId(sensor.type, /^[a-zA-Z0-9_.-]{1,96}$/)
    if (!type) return []
    return [{
      type,
      unit: SENSOR_UNITS[type] ?? null,
      typeId: Number.isSafeInteger(sensor.type_id) ? sensor.type_id : null,
      maximumRange: finite(sensor.maximum_range),
      resolution: finite(sensor.resolution),
      minDelayUs: Number.isSafeInteger(sensor.min_delay_us) ? sensor.min_delay_us : null,
      maxDelayUs: Number.isSafeInteger(sensor.max_delay_us) ? sensor.max_delay_us : null,
      reportingMode: Number.isSafeInteger(sensor.reporting_mode) ? sensor.reporting_mode : null,
      permissionGranted: bool(sensor.permission_granted),
    }]
  })
  return { count: value.length, items, truncated: value.length > 128 }
}

function stringList(value, allowed, limit = 32) {
  if (!Array.isArray(value)) return null
  return [...new Set(value.filter(item => typeof item === 'string' && allowed.has(item)))].slice(0, limit)
}

function boundedPairs(value, maxItems, maxValue) {
  if (!Array.isArray(value)) return { items: null, incomplete: true }
  let incomplete = value.length > maxItems
  const items = value.slice(0, maxItems).flatMap(pair => {
    if (Array.isArray(pair) && pair.length === 2 &&
        pair.every(item => Number.isSafeInteger(item) && item > 0 && item <= maxValue)) return [[pair[0], pair[1]]]
    incomplete = true
    return []
  })
  return { items, incomplete }
}

function cameraProfiles(value) {
  if (!Array.isArray(value)) return { items: null, incomplete: null }
  let incomplete = value.length > 4
  const items = value.slice(0, 4).flatMap(profile => {
    const facing = profile?.facing
    if (!['back', 'front'].includes(facing)) { incomplete = true; return [] }
    const sizes = boundedPairs(profile.yuv_sizes, 16, 16384)
    const fps = boundedPairs(profile.ae_fps, 16, 1000)
    incomplete ||= sizes.incomplete || fps.incomplete
    return [{
      facing,
      yuvSizes: sizes.items,
      aeFps: fps.items,
    }]
  })
  return { items, incomplete }
}

const PROBE_ERRORS = new Set([
  'ble_permission_probe_failed', 'ble_probe_failed', 'camera_probe_failed',
  'compute_probe_failed', 'device_probe_failed', 'device_sensors_probe_failed',
  'ir_carriers_probe_failed', 'ir_permission_probe_failed', 'ir_probe_failed',
  'location_enabled_probe_failed', 'location_permission_probe_failed', 'location_providers_probe_failed',
  'media_camera_probe_failed', 'media_codec_probe_failed', 'media_microphone_probe_failed',
  'media_probe_failed', 'microphone_probe_failed', 'nfc_probe_failed',
  'npu_probe_failed', 'peripherals_probe_failed', 'phone_sensors_probe_failed',
  'screen_consent_probe_failed', 'torch_probe_failed', 'usb_probe_failed',
  'vibration_probe_failed', 'vulkan_probe_failed', 'wifi_rtt_probe_failed',
])

function bridgeInfoResult(data) {
  const errors = stringList(data?.probe_errors, PROBE_ERRORS) ?? []
  const result = describeBridge(data)
  if (!result || !errors.length) return result
  result.probeErrors = errors
  const failed = key => errors.includes(key + '_probe_failed')
  if (failed('camera') || failed('phone_sensors')) result.cameraProfilesIncomplete = true
  if (failed('microphone') || failed('phone_sensors')) result.microphoneHardware = null
  if (failed('npu') || failed('compute')) result.npuAvailable = result.compute.npu.available = null
  if (failed('device_sensors') || failed('device')) result.sensors.incomplete = true
  for (const [group, mappings] of Object.entries({
    device: { torch: 'torch', vibration: 'vibration' },
    location: { enabled: 'location_enabled', providers: 'location_providers',
      fine_permission: 'location_permission', coarse_permission: 'location_permission' },
    peripherals: { ble: 'ble', ble_scan_permission: 'ble_permission', ble_connect_permission: 'ble_permission',
      ir: 'ir', nfc: 'nfc', usb_host: 'usb', wifi_rtt: 'wifi_rtt' },
    media: { camera_video: 'media_camera', camera_frames: 'media_camera', microphone_stream: 'media_microphone',
      microphone_blocks: 'media_microphone', hardware_avc_encoder: 'media_codec', screen_consent_ready: 'screen_consent' },
  })) {
    for (const [field, probe] of Object.entries(mappings)) if (failed(probe)) result[group][field] = null
  }
  return result
}

function describeBridge(data) {
  if (!data || data.api_version !== 1 || Object.hasOwn(data, 'error') ||
      data.ok === false || data.success === false) return null
  const sensor = sensorInfo(data.device?.sensors)
  const providers = stringList(data.device?.location?.providers, new Set(['gps', 'network', 'passive']), 3)
  const cameras = stringList(data.cameras, new Set(['back', 'front']), 2)
  const profiles = cameraProfiles(data.camera_profiles)
  if (data.camera_profiles_incomplete === true) profiles.incomplete = true
  const vulkan = data.compute?.vulkan
  const npu = data.compute?.npu
  const models = Array.isArray(data.models) ? data.models : npu?.models
  const cleanModels = Array.isArray(models)
    ? models.slice(0, 64).flatMap(model => {
      const name = typeof model === 'string' ? model : safeId(model?.name)
      return name && /^[a-zA-Z0-9_.-]{1,96}$/.test(name) ? [name] : []
    })
    : null
  return {
    state: 'connected',
    apiVersion: 1,
    pluginsEnabled: bool(data.plugins_enabled),
    device: pick(data.device, ['torch', 'vibration', 'device_status']),
    cameras,
    cameraProfiles: profiles.items,
    cameraProfilesIncomplete: profiles.incomplete,
    microphoneHardware: bool(data.microphone),
    sensors: { ...sensor, items: sensor.items?.sort((a, b) => a.type.localeCompare(b.type)) ?? null },
    sensorCount: sensor.count,
    location: {
      ...pick(data.device?.location, ['enabled', 'coarse_permission', 'fine_permission']),
      providers,
    },
    peripherals: pick(data.peripherals, ['ble', 'ble_scan_permission', 'ble_connect_permission',
      'nfc', 'usb_host', 'ir', 'wifi_rtt']),
    media: pick(data.media, ['camera_video', 'camera_frames', 'microphone_stream',
      'microphone_blocks', 'screen_video', 'screen_consent_ready', 'hardware_avc_encoder']),
    compute: {
      vulkan: {
        androidAdvertised: bool(vulkan?.android_advertised),
        androidComputeAdvertised: bool(vulkan?.android_compute_advertised),
        androidVersion: safeId(vulkan?.android_version, /^\d{1,3}\.\d{1,3}(?:\.\d{1,3})?$/),
        androidLevel: Number.isSafeInteger(vulkan?.android_level) ? vulkan.android_level : null,
        ubuntuAccess: ['requires_device_specific_driver', 'requires_kgsl_mapping_and_turnip', 'available', 'unavailable'].includes(vulkan?.ubuntu_access)
          ? vulkan.ubuntu_access : null,
        ubuntuRuntimeProbed: bool(vulkan?.ubuntu_runtime_probed),
      },
      npu: {
        available: bool(npu?.available),
        backend: safeId(npu?.backend),
        state: safeId(npu?.state),
        models: cleanModels,
      },
    },
    vulkanAdvertised: bool(vulkan?.android_advertised),
    npuAvailable: bool(npu?.available),
  }
}

function bridgeUnavailable(reason) {
  return { state: 'unavailable', reason }
}

function tokenConfigured() {
  if (process.env.PHONEHW_TOKEN || process.env.PHONE_SENSOR_TOKEN) return true
  const path = process.env.PHONEHW_TOKEN_FILE ||
    join(process.env.XDG_CONFIG_HOME || join(process.env.HOME || '/root', '.config'), 'phonehw', 'token')
  try {
    const info = lstatSync(path)
    return info.isFile() && !info.isSymbolicLink()
  } catch { return false }
}

async function phonehw(args, timeout = 5000) {
  const command = '/usr/local/bin/phonehw'
  const info = regularFile(command, 16 * 1024 * 1024)
  if (!info || !(info.mode & 0o111)) return { status: 'cli_missing' }
  try {
    const { stdout } = await promisify(execFile)(command, args,
      { timeout, maxBuffer: 256 * 1024, env: { ...process.env, PYTHONSAFEPATH: '1', PYTHONPATH: '' } })
    return { stdout }
  } catch {
    return { status: 'unreachable' }
  }
}

async function queryBridge() {
  const caps = await phonehw(['--timeout', '3', 'capabilities'])
  if (caps.status) {
    if (caps.status === 'cli_missing') return { __status: caps.status }
    return { __status: tokenConfigured() ? 'unreachable' : 'not_configured' }
  }
  try {
    const data = JSON.parse(caps.stdout)
    if (data?.api_version !== 1) return { __status: 'unsupported_protocol' }
    if (data.compute?.npu?.available === true) {
      const models = await phonehw(['--timeout', '3', 'request', 'GET', '/v1/compute/npu/models'], 5000)
      if (!models.status) {
        try { data.models = JSON.parse(models.stdout)?.models } catch { /* Keep model availability unknown. */ }
      }
    }
    return data
  } catch { return { __status: 'invalid_response' } }
}

async function bridgeInfo(bridge) {
  if (!bridge) return { state: 'not_checked' }
  try {
    const data = await bridge()
    if (data?.__status) return bridgeUnavailable(data.__status)
    return bridgeInfoResult(data) ?? bridgeUnavailable('unsupported_protocol')
  } catch { return bridgeUnavailable('unreachable') }
}

function allowedSystemTools(value) {
  const entries = Array.isArray(value) ? value : value?.tools
  if (!Array.isArray(entries)) return null
  return [...new Set(entries.flatMap(entry => {
    const name = typeof entry === 'string' ? entry : entry?.name
    return typeof name === 'string' && SYSTEM_TOOLS.has(name) ? [name] : []
  }))].sort()
}

async function systemInfo(query = async () => {
  const result = await phonehw(['--timeout', '3', 'dsh-tools'], 5000)
  if (result.status) return result
  try { return JSON.parse(result.stdout) } catch { return { __status: 'invalid_response' } }
}) {
  try {
    const result = await query()
    if (result?.__status) return { state: result.__status, tools: [] }
    if (result?.status) return { state: result.status, tools: [] }
    const names = allowedSystemTools(result)
    return names ? { state: 'available', tools: names } : { state: 'unavailable', tools: [] }
  } catch { return { state: 'unavailable', tools: [] } }
}

function regularFile(path, maxBytes) {
  try {
    const info = lstatSync(path)
    return info.isFile() && !info.isSymbolicLink() && info.size <= maxBytes ? info : null
  } catch { return null }
}

const safePackageName = value => typeof value === 'string' &&
  /^(?:@[a-z0-9][a-z0-9._-]{0,39}\/)?[a-z0-9][a-z0-9._-]{0,63}$/.test(value) ? value : null
function safeVersionSpec(value) {
  if (typeof value !== 'string' || value.length > 80) return null
  return /^(?:\^|~|>=?|<=?|=)?\d+(?:\.\d+){0,3}(?:[-+][A-Za-z0-9.-]+)?$/.test(value)
    ? value : ['latest', 'next'].includes(value) ? value : 'custom'
}

function pythonDependency(value) {
  if (typeof value !== 'string' || value.length > 192) return null
  const source = value.split(';', 1)[0].trim()
  const match = /^([A-Za-z0-9][A-Za-z0-9._-]{0,95})(?:\[[A-Za-z0-9_,.-]+\])?\s*((?:(?:===|==|~=|!=|>=|<=|>|<)\s*[A-Za-z0-9.*+!-]+(?:\s*,\s*)?)*)$/.exec(source)
  if (!match) return null
  return { name: match[1], version: match[2].trim().replace(/\s+/g, '') || null }
}

function packageDependencies(projectRoot) {
  const result = { files: [], node: [], python: [], truncated: false }
  const packagePath = join(projectRoot, 'package.json')
  const packageFile = regularFile(packagePath, 256 * 1024)
  if (packageFile) {
    try {
      const pkg = JSON.parse(readFileSync(packagePath, 'utf8'))
      result.files.push('package.json')
      const dependencies = Object.assign({}, pkg.dependencies, pkg.devDependencies, pkg.optionalDependencies)
      for (const name of Object.keys(dependencies).sort()) {
        const cleanName = safePackageName(name)
        if (!cleanName) continue
        if (result.node.length >= 64) { result.truncated = true; break }
        result.node.push({ name: cleanName, version: safeVersionSpec(dependencies[name]) })
      }
    } catch { result.files.push('package.json:invalid') }
  }
  const requirementsPath = join(projectRoot, 'requirements.txt')
  if (regularFile(requirementsPath, 256 * 1024)) {
    result.files.push('requirements.txt')
    try {
      for (const raw of readFileSync(requirementsPath, 'utf8').split(/\r?\n/)) {
        const line = raw.trim().split('#', 1)[0].trim()
        const dependency = pythonDependency(line)
        if (!dependency) continue
        if (result.python.length >= 64) { result.truncated = true; break }
        if (!result.python.some(item => item.name === dependency.name && item.version === dependency.version))
          result.python.push(dependency)
      }
    } catch { /* Do not include raw project text. */ }
  }
  const pyprojectPath = join(projectRoot, 'pyproject.toml')
  if (regularFile(pyprojectPath, 256 * 1024)) {
    result.files.push('pyproject.toml')
    try {
      const source = readFileSync(pyprojectPath, 'utf8')
      const start = /^\s*\[project\]\s*$/m.exec(source)
      const tail = start ? source.slice(start.index + start[0].length) : ''
      const nextSection = /^\s*\[[^\]]+\]\s*$/m.exec(tail)
      const section = tail.slice(0, nextSection?.index ?? tail.length)
      const list = section && /^\s*dependencies\s*=\s*\[([\s\S]*?)\]/m.exec(section)?.[1]
      if (list) {
        for (const quoted of list.matchAll(/["']([^"'\r\n]{1,192})["']\s*,?/g)) {
          const dependency = pythonDependency(quoted[1])
          if (!dependency) continue
          if (result.python.length >= 64) { result.truncated = true; break }
          if (!result.python.some(item => item.name === dependency.name && item.version === dependency.version))
            result.python.push(dependency)
        }
      }
    } catch { /* Do not include raw project text. */ }
  }
  const files = new Set(result.files)
  for (const name of ['requirements.lock', 'package-lock.json', 'pnpm-lock.yaml', 'yarn.lock']) {
    if (regularFile(join(projectRoot, name), 2 * 1024 * 1024)) files.add(name)
  }
  result.files = [...files].sort()
  return result
}

async function versionAt(paths, args) {
  for (const path of paths) {
    let resolved
    let info
    try {
      resolved = realpathSync(path)
      if (!['/usr/bin/', '/bin/', '/usr/local/bin/', '/opt/python/bin/']
        .some(root => resolved.startsWith(root))) continue
      info = statSync(resolved)
    } catch { continue }
    if (!info.isFile() || info.size > 16 * 1024 * 1024 || !(info.mode & 0o111)) continue
    try {
      const result = await promisify(execFile)(resolved, args, {
        timeout: 1500, maxBuffer: 16 * 1024,
        env: { LANG: 'C', LC_ALL: 'C', PATH: '/usr/bin:/bin' },
      })
      const line = (result.stdout || result.stderr).split(/\r?\n/).find(Boolean)
      if (line && line.length < 128 && /^[\x20-\x7e]+$/.test(line)) return line
    } catch { /* Report unavailable without leaking command diagnostics. */ }
  }
  return null
}

function directory(path) {
  try { return lstatSync(path).isDirectory() && !lstatSync(path).isSymbolicLink() } catch { return false }
}

function javaRelease(base, bundled, status) {
  const roots = status === 'local' ? [join(base, 'java')] :
    status === 'bundled' ? [join(bundled, 'java')] : []
  for (const root of roots) {
    const path = join(root, 'jdk', 'release')
    if (!regularFile(path, 16 * 1024)) continue
    try {
      const text = readFileSync(path, 'utf8')
      const match = /^JAVA_VERSION="([\d._+-]{1,48})"$/m.exec(text)
      if (match) return match[1]
    } catch { /* Keep unknown. */ }
  }
  return null
}

function clangVersion(base, bundled, status) {
  const roots = status === 'local' ? [join(base, 'toolchain')] :
    status === 'bundled' ? [join(bundled, 'toolchain')] : []
  for (const root of roots) {
    const path = join(root, 'cc')
    if (!regularFile(path, 16 * 1024)) continue
    try {
      // Read the wrapper as data. Never execute a compiler to gather inventory.
      const source = readFileSync(path, 'utf8')
      const match = /llvm-(\d{1,3})\/bin\/clang/.exec(source)
      if (match) return match[1]
    } catch { /* Keep unknown. */ }
  }
  return null
}

async function devInfo({ base, bundled, tools, root = process.cwd() }) {
  const project = directory(root)
  const runtimes = {
    node: process.version,
    python: await versionAt(['/usr/bin/python3', '/bin/python3', '/usr/local/bin/python3',
      '/opt/python/bin/python3'], ['--version']),
    git: await versionAt(['/usr/bin/git', '/bin/git', '/usr/local/bin/git'], ['--version']),
    java: javaRelease(base, bundled, tools.dex),
    clang: clangVersion(base, bundled, tools.native),
  }
  let availableBytes = null
  try {
    const fs = statfsSync(root)
    const bytes = fs.bavail * fs.bsize
    if (Number.isSafeInteger(bytes) && bytes >= 0) availableBytes = bytes
  } catch { /* Storage figures are optional. */ }
  return {
    runtimes,
    toolchains: { dex: tools.dex, native: tools.native },
    project: project ? {
      detected: true,
      dependencies: packageDependencies(root),
      nodeModulesPresent: directory(join(root, 'node_modules')),
      pythonVenvPresent: directory(join(root, '.venv')) || directory(join(root, 'venv')),
    } : { detected: false, dependencies: { files: [], node: [], python: [], truncated: false } },
    storageAvailableBytes: availableBytes,
  }
}

export async function discover({ request = input => requestPage(input, 5000), base = '/opt/phonehw',
  bundled = '/opt/dsh-go/phonehw', bridge, system, dev = false, root = process.cwd() } = {}) {
  const [host, hardware, systemTools] = await Promise.all([
    hostInfo(request), bridgeInfo(bridge),
    system ? systemInfo(typeof system === 'function' ? system : undefined) : Promise.resolve(undefined),
  ])
  const tools = {
    dex: tool(base, bundled, 'java', ['build-dex.sh', 'd8.jar', 'android.jar', 'phonehw-api.jar',
      'jdk/bin/java', 'jdk/bin/javac', 'jdk/bin/jar']),
    native: tool(base, bundled, 'toolchain', ['cc']),
  }
  const result = { host, tools, bridge: hardware }
  if (system) result.system = systemTools
  if (dev) result.dev = await devInfo({ base, bundled, tools, root })
  return result
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const args = process.argv.slice(2)
  const allowed = new Set(['--bridge', '--system', '--dev'])
  if (args.some(arg => !allowed.has(arg))) {
    console.error('Usage: capabilities [--bridge] [--system] [--dev]')
    process.exitCode = 2
  } else {
    const selected = new Set(args)
    console.log(JSON.stringify(await discover({
      bridge: selected.has('--bridge') ? queryBridge : undefined,
      system: selected.has('--system'),
      dev: selected.has('--dev'),
    })))
  }
}
