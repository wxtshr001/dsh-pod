import assert from 'node:assert/strict'
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { test } from 'node:test'
import { discover } from '../skills/phonehw-native/scripts/capabilities.mjs'

function temporary(t) {
  const root = mkdtempSync(join(tmpdir(), 'phonehw-capabilities-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  return root
}

function directory(root, path, files = []) {
  const target = join(root, path)
  mkdirSync(target, { recursive: true })
  for (const file of files) {
    const fullPath = join(target, file)
    mkdirSync(join(fullPath, '..'), { recursive: true })
    writeFileSync(fullPath, 'available')
  }
  return target
}

function requestWith(responses) {
  const calls = []
  return {
    calls,
    request: async input => {
      const { op } = JSON.parse(input)
      calls.push(op)
      const value = responses[op]
      if (value instanceof Error) throw value
      return typeof value === 'string' ? value : JSON.stringify(value)
    },
  }
}

const dexFiles = [
  'build-dex.sh', 'd8.jar', 'android.jar', 'phonehw-api.jar',
  'jdk/bin/jar', 'jdk/bin/java', 'jdk/bin/javac',
]
const nativeFiles = ['toolchain/cc', 'phonehw_plugin.h']

function installFiles(root, path, files) {
  for (const file of files) {
    const fullPath = join(root, path, file)
    mkdirSync(join(fullPath, '..'), { recursive: true })
    writeFileSync(fullPath, 'available')
  }
}

test('uses host capabilities when available and returns only the known host fields', async t => {
  const root = temporary(t)
  const { request, calls } = requestWith({
    capabilities: {
      runtime: 5,
      webCamera: true,
      dexCamera: true,
      bleRead: true,
      webMicrophone: false,
      assetFetch: true,
      wasm: true,
      modelFiles: true,
      sensorStream: true,
      groupedSensorStart: true,
      independentHaptic: true,
      webMediaRoutes: true,
      locationStream: true,
      systemActions: true,
      apps: [{ id: 'private-app' }],
      token: 'must-not-leak',
    },
    list: { runtime: 4 },
  })

  const result = await discover({ request, base: join(root, 'base'), bundled: join(root, 'bundled') })

  assert.equal(result.host.source, 'capabilities')
  assert.equal(result.host.runtime, 5)
  assert.equal(result.host.webCamera, true)
  assert.equal(result.host.dexCamera, true)
  assert.equal(result.host.bleRead, true)
  assert.equal(result.host.webMicrophone, false)
  assert.equal(result.host.wasm, true)
  assert.equal(result.host.systemActions, true)
  assert.equal(result.host.groupedSensorStart, true)
  assert.equal(result.host.independentHaptic, true)
  assert.equal(result.host.webMediaRoutes, true)
  assert.deepEqual(calls, ['capabilities'])
  assert.equal(JSON.stringify(result).includes('private-app'), false)
  assert.equal(JSON.stringify(result).includes('must-not-leak'), false)
})

test('falls back to list when the host is old or returns no usable runtime', async t => {
  const root = temporary(t)
  const { request, calls } = requestWith({
    capabilities: { webCamera: true },
    list: { runtime: 4, dexSession: true, dexCamera: false, apps: [] },
  })

  const result = await discover({ request, base: join(root, 'base'), bundled: join(root, 'bundled') })

  assert.deepEqual(calls, ['capabilities', 'list'])
  assert.equal(result.host.source, 'list')
  assert.equal(result.host.runtime, 4)
  assert.equal(result.host.groupedSensorStart, null)
  assert.equal(result.host.independentHaptic, null)
  assert.equal(result.host.webMediaRoutes, null)
  assert.equal(result.host.bleRead, null)
  assert.equal(result.host.dexCamera, false)
})

test('does not expose malformed or private fields returned by a host', async t => {
  const root = temporary(t)
  const { request } = requestWith({
    capabilities: {
      runtime: 5,
      webCamera: 'yes',
      dexCamera: 1,
      apps: [{ id: 'private-app' }],
      token: 'must-not-leak',
    },
  })

  const result = await discover({ request, base: join(root, 'base'), bundled: join(root, 'bundled') })

  assert.equal(result.host.webCamera, null)
  assert.equal(result.host.dexCamera, null)
  assert.equal(JSON.stringify(result).includes('apps'), false)
  assert.equal(JSON.stringify(result).includes('must-not-leak'), false)
})

test('reports the host unavailable if capabilities and list both fail', async t => {
  const root = temporary(t)
  const { request, calls } = requestWith({
    capabilities: new Error('unsupported'),
    list: new Error('offline'),
  })

  const result = await discover({ request, base: join(root, 'base'), bundled: join(root, 'bundled') })

  assert.deepEqual(calls, ['capabilities', 'list'])
  assert.equal(result.host.source, 'unavailable')
  assert.equal(result.host.runtime, null)
  assert.equal(result.host.webCamera, null)
})

test('reports complete local toolchains and does not require bundled copies', async t => {
  const root = temporary(t)
  const base = join(root, 'base')
  installFiles(root, 'base/java', dexFiles)
  installFiles(root, 'base/toolchain', ['cc'])
  writeFileSync(join(base, 'phonehw_plugin.h'), 'available')
  const { request } = requestWith({ capabilities: { runtime: 5 } })

  const result = await discover({ request, base, bundled: join(root, 'bundled') })

  assert.equal(result.tools.dex, 'local')
  assert.equal(result.tools.native, 'local')
})

test('reports complete bundled toolchains when local copies are absent', async t => {
  const root = temporary(t)
  installFiles(root, 'bundled/java', dexFiles)
  installFiles(root, 'bundled/toolchain', ['cc'])
  mkdirSync(join(root, 'base'), { recursive: true })
  writeFileSync(join(root, 'base/phonehw_plugin.h'), 'available')
  const { request } = requestWith({ capabilities: { runtime: 5 } })

  const result = await discover({
    request,
    base: join(root, 'base'),
    bundled: join(root, 'bundled'),
  })

  assert.equal(result.tools.dex, 'bundled')
  assert.equal(result.tools.native, 'bundled')
})

test('does not fall back around incomplete local toolchain directories', async t => {
  const root = temporary(t)
  const base = join(root, 'base')
  installFiles(root, 'bundled/java', dexFiles)
  installFiles(root, 'bundled/toolchain', ['cc'])
  directory(root, 'base/java')
  directory(root, 'base/toolchain')
  const { request } = requestWith({ capabilities: { runtime: 5 } })

  const result = await discover({ request, base, bundled: join(root, 'bundled') })

  assert.equal(result.tools.dex, 'incomplete')
  assert.equal(result.tools.native, 'incomplete')
})

test('reports missing toolchains when neither local nor bundled copies exist', async t => {
  const root = temporary(t)
  const { request } = requestWith({ capabilities: { runtime: 5 } })

  const result = await discover({ request, base: join(root, 'base'), bundled: join(root, 'bundled') })

  assert.equal(result.tools.dex, 'missing')
  assert.equal(result.tools.native, 'missing')
})

test('leaves bridge status unchecked when bridge access was not requested', async t => {
  const root = temporary(t)
  const { request } = requestWith({ capabilities: { runtime: 5 } })

  const result = await discover({ request, base: join(root, 'base'), bundled: join(root, 'bundled') })

  assert.deepEqual(result.bridge, { state: 'not_checked' })
})

test('sanitizes bridge errors instead of returning diagnostics or credentials', async t => {
  const root = temporary(t)
  const { request } = requestWith({ capabilities: { runtime: 5 } })

  const result = await discover({
    request,
    base: join(root, 'base'),
    bundled: join(root, 'bundled'),
    bridge: async () => { throw new Error('/private/path token=bridge-secret') },
  })

  assert.deepEqual(result.bridge, { state: 'unavailable', reason: 'unreachable' })
  assert.equal(JSON.stringify(result).includes('bridge-secret'), false)
  assert.equal(JSON.stringify(result).includes('/private/path'), false)
})

test('accepts PHW3 api version 1 and filters bridge fields to the safe capability summary', async t => {
  const root = temporary(t)
  const { request } = requestWith({ capabilities: { runtime: 5 } })

  const result = await discover({
    request,
    base: join(root, 'base'),
    bundled: join(root, 'bundled'),
    bridge: async () => ({
      api_version: 1,
      plugins_enabled: true,
      cameras: ['back', 'front', 'user-private-camera-id'],
      camera_profiles: [
        { facing: 'back', yuv_sizes: [[640, 480], [1280, 720], [-1, 400], [16385, 100]],
          ae_fps: [[15, 30], [30, 60], [0, 24], ['private', 30]] },
        { facing: 'front', yuv_sizes: [[320, 240]], ae_fps: [[15, 30]] },
        { facing: 'user-private-camera-id', yuv_sizes: [[640, 480]], ae_fps: [[15, 30]] },
      ],
      camera_profiles_incomplete: true,
      microphone: true,
      device: { torch: true, vibration: 'yes', device_status: false, sensors: [{
        id: 72, type: 'accelerometer', type_id: 1, name: 'private device name',
        vendor: 'private vendor', maximum_range: 39.2, resolution: 0.01, min_delay_us: 5000,
        max_delay_us: 200000, reporting_mode: 0, permission_granted: true,
      }, { type: 'gyro_private', name: '/private/path', vendor: 'secret' }],
        location: { enabled: true, coarse_permission: 'unknown', fine_permission: false,
          providers: ['gps', 'network', 'secret-provider'], path: '/private/path' },
        token: 'bridge-secret' },
      peripherals: { ble: true, ble_scan_permission: false, ble_connect_permission: 'yes', nfc: true,
        usb_host: false, ir: true, wifi_rtt: 'unknown', token: 'bridge-secret' },
      media: { camera_video: true, camera_frames: false, microphone_stream: true,
        microphone_blocks: 'unknown', screen_video: false, screen_consent_ready: true,
        hardware_avc_encoder: false },
      compute: { vulkan: { android_advertised: true, android_compute_advertised: false,
        android_version: '1.3.0', android_level: 2, ubuntu_access: 'requires_kgsl_mapping_and_turnip',
        ubuntu_runtime_probed: false }, npu: { available: true, backend: 'qnn_htp', state: 'ready' },
        path: '/private/path' },
      models: ['detector.v1', { name: 'pose-model' }, { name: '/private/path' }, { name: 'unsafe model' }],
      apps: [{ id: 'private-app' }],
      token: 'bridge-secret',
    }),
  })

  assert.deepEqual(result.bridge, {
    state: 'connected',
    apiVersion: 1,
    pluginsEnabled: true,
    device: { torch: true, vibration: null, device_status: false },
    cameras: ['back', 'front'],
    cameraProfiles: [
      { facing: 'back', yuvSizes: [[640, 480], [1280, 720]], aeFps: [[15, 30], [30, 60]] },
      { facing: 'front', yuvSizes: [[320, 240]], aeFps: [[15, 30]] },
    ],
    cameraProfilesIncomplete: true,
    microphoneHardware: true,
    sensors: {
      count: 2,
      items: [
        { type: 'accelerometer', unit: 'm/s²', typeId: 1, maximumRange: 39.2,
          resolution: 0.01, minDelayUs: 5000, maxDelayUs: 200000,
          reportingMode: 0, permissionGranted: true },
        { type: 'gyro_private', unit: null, typeId: null, maximumRange: null,
          resolution: null, minDelayUs: null, maxDelayUs: null, reportingMode: null,
          permissionGranted: null },
      ],
      truncated: false,
    },
    sensorCount: 2,
    location: { enabled: true, coarse_permission: null, fine_permission: false, providers: ['gps', 'network'] },
    peripherals: { ble: true, ble_scan_permission: false, ble_connect_permission: null,
      nfc: true, usb_host: false, ir: true, wifi_rtt: null },
    media: { camera_video: true, camera_frames: false, microphone_stream: true,
      microphone_blocks: null, screen_video: false, screen_consent_ready: true,
      hardware_avc_encoder: false },
    compute: {
      vulkan: { androidAdvertised: true, androidComputeAdvertised: false, androidVersion: '1.3.0',
        androidLevel: 2, ubuntuAccess: 'requires_kgsl_mapping_and_turnip', ubuntuRuntimeProbed: false },
      npu: { available: true, backend: 'qnn_htp', state: 'ready', models: ['detector.v1', 'pose-model'] },
    },
    vulkanAdvertised: true,
    npuAvailable: true,
  })
  assert.equal(JSON.stringify(result).includes('bridge-secret'), false)
  assert.equal(JSON.stringify(result).includes('private-app'), false)
  assert.equal(JSON.stringify(result).includes('/private/path'), false)
  assert.equal(JSON.stringify(result).includes('private device name'), false)
  assert.equal(JSON.stringify(result).includes('private vendor'), false)
})

test('reports only allowlisted DSH system tool names when system discovery is requested', async t => {
  const root = temporary(t)
  const { request } = requestWith({ capabilities: { runtime: 5 } })
  const result = await discover({
    request, base: join(root, 'base'), bundled: join(root, 'bundled'),
    system: async () => [
      { name: 'calendar_list', description: 'calendar data', inputSchema: { private: true } },
      { name: 'open' }, { name: 'unknown_tool' }, { name: 'notify' },
      { name: 'clipboard', arguments: { token: 'secret' } }, { name: 'screen' },
      { name: 'apps' }, { name: 'intent' }, { name: 'android_shell' },
    ],
  })
  assert.deepEqual(result.system, {
    state: 'available',
    tools: ['apps', 'calendar_list', 'clipboard', 'intent', 'notify', 'open', 'screen'],
  })
  assert.equal(JSON.stringify(result).includes('calendar data'), false)
  assert.equal(JSON.stringify(result).includes('secret'), false)
})

test('reports only a fixed state when DSH system discovery fails', async t => {
  const root = temporary(t)
  const { request } = requestWith({ capabilities: { runtime: 5 } })
  const result = await discover({
    request, base: join(root, 'base'), bundled: join(root, 'bundled'),
    system: async () => { throw new Error('/private/path token=secret') },
  })
  assert.deepEqual(result.system, { state: 'unavailable', tools: [] })
  assert.equal(JSON.stringify(result).includes('secret'), false)
  assert.equal(JSON.stringify(result).includes('/private/path'), false)
})

test('development discovery reads direct dependencies and environment state without exposing paths', async t => {
  const root = temporary(t)
  const project = directory(root, 'project')
  writeFileSync(join(project, 'package.json'), JSON.stringify({
    name: 'vision-tool', version: '1.2.0',
    dependencies: { '@local/image-kit': '^2.1.0', 'onnxruntime-web': 'latest',
      'private-model': 'https://user:secret@example.invalid/model.tgz' },
    devDependencies: { 'test-runner': '~3.4' },
  }))
  writeFileSync(join(project, 'requirements.txt'),
    'numpy>=1.26\nPillow==10.2.0\n-e git+https://user:secret@example.invalid/repo\n')
  writeFileSync(join(project, 'pyproject.toml'),
    '[project]\ndependencies = [\n  "scipy>=1.12,<2",\n]\n')
  writeFileSync(join(project, 'package-lock.json'), '{}')
  writeFileSync(join(project, 'requirements.lock'), 'scipy==1.12.0')
  directory(project, 'node_modules')
  directory(project, '.venv')
  const { request } = requestWith({ capabilities: { runtime: 5 } })
  const result = await discover({
    request, base: join(root, 'base'), bundled: join(root, 'bundled'), dev: true, root: project,
  })
  assert.equal(result.dev.project.detected, true)
  assert.deepEqual(result.dev.project.dependencies.node, [
    { name: '@local/image-kit', version: '^2.1.0' },
    { name: 'onnxruntime-web', version: 'latest' },
    { name: 'private-model', version: 'custom' },
    { name: 'test-runner', version: '~3.4' },
  ])
  assert.deepEqual(result.dev.project.dependencies.python, [
    { name: 'numpy', version: '>=1.26' },
    { name: 'Pillow', version: '==10.2.0' },
    { name: 'scipy', version: '>=1.12,<2' },
  ])
  assert.equal(result.dev.project.nodeModulesPresent, true)
  assert.equal(result.dev.project.pythonVenvPresent, true)
  assert.ok(result.dev.project.dependencies.files.includes('package-lock.json'))
  assert.ok(result.dev.project.dependencies.files.includes('requirements.lock'))
  assert.ok(typeof result.dev.storageAvailableBytes === 'number' || result.dev.storageAvailableBytes === null)
  assert.ok(typeof result.dev.runtimes.node === 'string')
  assert.ok(result.dev.runtimes.python === null || typeof result.dev.runtimes.python === 'string')
  assert.equal(JSON.stringify(result).includes(project), false)
  assert.equal(JSON.stringify(result).includes('user:secret'), false)
})

test('probe failures preserve unaffected features and do not report failed devices as absent', async () => {
  const result = await discover({ request: async () => '{"runtime":5}', bridge: async () => ({
    api_version: 1, probe_errors: ['camera_probe_failed', 'nfc_probe_failed', 'private detail'],
    cameras: [], peripherals: { nfc: false, ble: true },
    compute: { vulkan: { ubuntu_access: 'requires_device_specific_driver' } },
  }) })
  assert.equal(result.bridge.cameraProfilesIncomplete, true)
  assert.equal(result.bridge.peripherals.nfc, null)
  assert.equal(result.bridge.peripherals.ble, true)
  assert.equal(result.bridge.compute.vulkan.ubuntuAccess, 'requires_device_specific_driver')
  assert.deepEqual(result.bridge.probeErrors, ['camera_probe_failed', 'nfc_probe_failed'])
})
