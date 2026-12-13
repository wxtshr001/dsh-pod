'use strict';

const assert = require('node:assert/strict');
const { spawnSync } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { after, before, test } = require('node:test');

const compiler = process.env.CC || (process.platform === 'win32'
  ? 'C:\\MinGW\\bin\\gcc.exe'
  : 'gcc');
const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'midea-native-'));
const executables = new Map();

function compile(version) {
  const executable = path.join(tempDir,
    process.platform === 'win32' ? `midea-v${version}.exe` : `midea-v${version}`);
  const result = spawnSync(compiler, [
    '-std=c11', '-Wall', '-Wextra', '-Werror',
    '-DMIDEA_STANDALONE', ...(version === 1 ? [] : [`-DVERSION=${version}`]),
    '-I', path.resolve(__dirname, '..', '..', 'ubuntu', 'native'),
    path.join(__dirname, 'backend.c'), '-o', executable
  ], { cwd: __dirname, encoding: 'utf8' });
  assert.equal(result.status, 0,
    `MinGW/host compiler failed (${result.status}):\n${result.stdout}${result.stderr}`);
  executables.set(version, executable);
}

before(() => {
  compile(1);
  compile(2);
});

after(() => {
  fs.rmSync(tempDir, { recursive: true, force: true });
});

function reverseBits(byte) {
  let value = 0;
  for (let bit = 0; bit < 8; bit++) value = (value << 1) | ((byte >> bit) & 1);
  return value;
}

function checksum(bytes) {
  let sum = 0;
  for (const byte of bytes.slice(0, 5)) sum = (sum + reverseBits(byte)) & 0xFF;
  return reverseBits((-sum) & 0xFF);
}

function statePayload(input) {
  const [power, requestedTemp, mode, fan] = input;
  const modeBits = [2, 0, 1, 4, 3][mode];
  const temp = Math.max(17, requestedTemp);
  const bytes = [
    0xA1,
    (power ? 0x80 : 0) | (fan << 3) | modeBits,
    0x40 | (temp - 17),
    0xFF,
    0xFF,
    0
  ];
  bytes[5] = checksum(bytes);
  return bytes.reduce((value, byte) => (value << 8n) | BigInt(byte), 0n);
}

function frame(payload, gap) {
  const pulses = [4480, 4480];
  for (let bit = 47n; bit >= 0n; bit--) {
    pulses.push(560, ((payload >> bit) & 1n) ? 1680 : 560);
  }
  pulses.push(560, gap);
  return pulses;
}

function message(payload) {
  const mask = (1n << 48n) - 1n;
  return [
    ...frame(payload, 5600),
    ...frame((~payload) & mask, 105600)
  ];
}

function jsReference(values, version = 1) {
  const main = statePayload(values);
  const pattern = message(main);
  if (values[4]) pattern.push(...message(0xA201FFFFFF7Cn));
  return { frequency: 38000, pattern, version };
}

function run(input, version = 1) {
  const result = spawnSync(executables.get(version), [], {
    input,
    encoding: 'utf8'
  });
  assert.equal(result.status, 0,
    `native plugin returned ${result.status}: ${result.stderr}`);
  assert.match(result.stderr, /^(coolix|agent )/.test(input)
    ? /COOLIX 24-bit pattern encoded/
    : /Midea 48-bit pattern encoded/,
  'the PhoneHost.log callback should receive a success message');
  return JSON.parse(result.stdout);
}

function coolixPayload(values) {
  const [power, requestedTemp, mode, requestedFan, swing] = values;
  if (swing) return 0xB26BE0;
  if (!power) return 0xB27BE0;
  const modeCode = [2, 0, 1, 1, 3][mode];
  const fanCode = [5, 4, 2, 1][requestedFan];
  const fan = requestedFan === 0 && (mode === 0 || mode === 2) ? 0 : fanCode;
  const tempCode = [0, 1, 3, 2, 6, 7, 5, 4, 12, 13, 9, 8, 10, 11];
  const temp = mode === 3 ? 14 : tempCode[Math.max(17, requestedTemp) - 17];
  return 0xB21F00 | (fan << 13) | (temp << 4) | (modeCode << 2);
}

function coolixPattern(message) {
  const pattern = [];
  for (let frameIndex = 0; frameIndex < 2; frameIndex++) {
    pattern.push(4692, 4416);
    for (let shift = 16; shift >= 0; shift -= 8) {
      const byte = (message >> shift) & 0xFF;
      const pair = (byte << 8) | (byte ^ 0xFF);
      for (let bit = 15; bit >= 0; bit--) {
        pattern.push(552, (pair & (1 << bit)) ? 1656 : 552);
      }
    }
    pattern.push(552, frameIndex === 0 ? 5244 : 105244);
  }
  return pattern;
}

function coolixReference(values, version = 1) {
  return {
    frequency: 38000,
    pattern: coolixPattern(coolixPayload(values)),
    ...(!values[4] && { state: {
      power: Boolean(values[0]), temp: Math.max(17, values[1]),
      mode: ['auto','cool','dry','fan','heat'][values[2]], fan: values[3],
    } }),
    version,
  };
}

test('JavaScript reference uses IRremoteESP8266 checksum vectors', () => {
  assert.equal(checksum([0xA1, 0x82, 0x6F, 0xFF, 0xFF, 0]), 0x62);
  assert.equal(checksum([0xA1, 0x81, 0x77, 0xFF, 0xFF, 0]), 0x70);
});

test('native output matches the JavaScript state and pulse reference', () => {
  const cases = [
    [1, 25, 0, 0, 0],
    [1, 23, 1, 1, 0],
    [0, 16, 2, 3, 1],
    [0, 30, 4, 2, 0]
  ];

  for (const values of cases) {
    const actual = run(values.join(' '));
    assert.deepEqual(actual, jsReference(values));
    assert.ok(actual.pattern.every((duration) =>
      Number.isInteger(duration) && duration > 0));
  }
});

test('swing is a separate inverted 48-bit toggle message', () => {
  const values = [0, 24, 1, 2, 1];
  const result = run(values.join(' '));
  const swing = message(0xA201FFFFFF7Cn);

  assert.equal(result.pattern.length, 400);
  assert.deepEqual(result.pattern.slice(200), swing);
});

test('VERSION can be overridden at compile time', () => {
  const values = [1, 25, 0, 0, 0];
  assert.deepEqual(run(values.join(' '), 2), jsReference(values, 2));
});

test('Coolix state and standalone toggle use the current COOLIX pulse layout', () => {
  for (const values of [
    [1, 25, 1, 0, 0],
    [1, 23, 2, 3, 0],
    [1, 22, 3, 2, 0],
    [0, 24, 1, 1, 0],
    [1, 24, 1, 2, 1],
  ]) {
    assert.deepEqual(run(`coolix ${values.join(' ')}`), coolixReference(values));
  }

  assert.deepEqual(run('coolix-test'), {
    frequency: 38000,
    pattern: coolixPattern(0xB2BFD0),
    version: 1,
  });
  assert.deepEqual(run('coolix 1 25 1 0 0', 2), coolixReference([1, 25, 1, 0, 0], 2));
});

test('rejects malformed or out-of-range input', () => {
  const result = spawnSync(executables.get(1), [], {
    input: '1 23 7 2 0',
    encoding: 'utf8'
  });
  assert.equal(result.status, 2);
  assert.match(result.stderr, /Midea input must be/);
});

test('authorized set-temp uses the exact same COOLIX command and target as a tap', () => {
  for (let temp = 17; temp <= 30; temp++) {
    assert.deepEqual(run('agent ' + temp), coolixReference([1, temp, 1, 0, 0]));
  }
  for (const bad of ['', '16', '31', '+24', '024', '24.0', '24 ', ' 24', '24x', 'coolix-test', '1 22 1 0 0']) {
    const result = spawnSync(executables.get(1), [], { input: 'agent ' + bad, encoding: 'utf8' });
    assert.equal(result.status, 2, bad);
    assert.equal(result.stdout, '');
  }
});
