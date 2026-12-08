import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, '..');
const shimPath = path.join(repoRoot, 'app/src/main/assets/shim/preload-platform-shim.js');

function makeTempLayout() {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'vscodium-shim-test-'));
  const nativeDir = path.join(root, 'nativeLibs');
  const toolsDir = path.join(root, 'tools');
  const glibcLibDir = path.join(toolsDir, 'glibc-lib');
  const homeDir = path.join(root, 'home');
  const ipcDir = path.join(root, 'ipc');
  const extDir = path.join(root, 'data/user/0/com.example/files/instances/inst1/extensions');
  fs.mkdirSync(nativeDir, { recursive: true });
  fs.mkdirSync(glibcLibDir, { recursive: true });
  fs.mkdirSync(homeDir, { recursive: true });
  fs.mkdirSync(ipcDir, { recursive: true });
  fs.mkdirSync(extDir, { recursive: true });

  const glibcLdPath = path.join(nativeDir, 'libg_ld.so');
  fs.writeFileSync(glibcLdPath, '#!/bin/sh\nexit 0\n', { mode: 0o755 });
  return { root, nativeDir, toolsDir, glibcLibDir, glibcLdPath, homeDir, ipcDir, extDir };
}

function buildElf64({
  machine = 183,
  eType = 3,
  interp = null,
  glibcVersions = []
} = {}) {
  const ehSize = 64;
  const phSize = 56;
  const shSize = 64;
  const interpBytes = interp ? Buffer.from(interp + '\0', 'utf8') : Buffer.alloc(0);
  const phCount = interpBytes.length > 0 ? 1 : 0;
  const phOff = phCount > 0 ? ehSize : 0;
  const interpOff = ehSize + phCount * phSize;

  const strChunks = [Buffer.from([0])];
  let strCursor = 1;
  let libcOff = 0;
  if (glibcVersions.length > 0) {
    libcOff = strCursor;
    const b = Buffer.from('libc.so.6\0', 'utf8');
    strChunks.push(b);
    strCursor += b.length;
  }
  const verNameOffs = glibcVersions.map((v) => {
    const off = strCursor;
    const b = Buffer.from('GLIBC_' + v + '\0', 'utf8');
    strChunks.push(b);
    strCursor += b.length;
    return off;
  });
  const dynstr = Buffer.concat(strChunks);

  let verneed = Buffer.alloc(0);
  if (glibcVersions.length > 0) {
    verneed = Buffer.alloc(16 + glibcVersions.length * 16);
    verneed.writeUInt16LE(1, 0);
    verneed.writeUInt16LE(glibcVersions.length, 2);
    verneed.writeUInt32LE(libcOff, 4);
    verneed.writeUInt32LE(16, 8);
    verneed.writeUInt32LE(0, 12);
    for (let i = 0; i < glibcVersions.length; i++) {
      const base = 16 + i * 16;
      verneed.writeUInt32LE(0, base);
      verneed.writeUInt16LE(0, base + 4);
      verneed.writeUInt16LE(i + 2, base + 6);
      verneed.writeUInt32LE(verNameOffs[i], base + 8);
      verneed.writeUInt32LE(i === glibcVersions.length - 1 ? 0 : 16, base + 12);
    }
  }

  const dynstrOff = interpOff + interpBytes.length;
  const verneedOff = dynstrOff + dynstr.length;
  const shOff = verneedOff + verneed.length;
  const shNum = verneed.length > 0 ? 3 : 2;
  const buf = Buffer.alloc(shOff + shNum * shSize);

  buf[0] = 0x7f; buf[1] = 0x45; buf[2] = 0x4c; buf[3] = 0x46;
  buf[4] = 2; // ELF64
  buf[5] = 1; // LE
  buf[6] = 1;
  buf.writeUInt16LE(eType, 16);
  buf.writeUInt16LE(machine, 18);
  buf.writeUInt32LE(1, 20);
  buf.writeBigUInt64LE(BigInt(phOff), 32);
  buf.writeBigUInt64LE(BigInt(shOff), 40);
  buf.writeUInt16LE(ehSize, 52);
  buf.writeUInt16LE(phSize, 54);
  buf.writeUInt16LE(phCount, 56);
  buf.writeUInt16LE(shSize, 58);
  buf.writeUInt16LE(shNum, 60);

  if (phCount > 0) {
    buf.writeUInt32LE(3, phOff); // PT_INTERP
    buf.writeBigUInt64LE(BigInt(interpOff), phOff + 8);
    buf.writeBigUInt64LE(BigInt(interpBytes.length), phOff + 32);
    interpBytes.copy(buf, interpOff);
  }
  dynstr.copy(buf, dynstrOff);
  if (verneed.length > 0) {
    verneed.copy(buf, verneedOff);
  }

  // Section 1: .dynstr
  const s1 = shOff + shSize;
  buf.writeUInt32LE(3, s1 + 4);
  buf.writeBigUInt64LE(BigInt(dynstrOff), s1 + 24);
  buf.writeBigUInt64LE(BigInt(dynstr.length), s1 + 32);

  if (verneed.length > 0) {
    // Section 2: .gnu.version_r
    const s2 = shOff + 2 * shSize;
    buf.writeUInt32LE(0x6ffffffe, s2 + 4);
    buf.writeBigUInt64LE(BigInt(verneedOff), s2 + 24);
    buf.writeBigUInt64LE(BigInt(verneed.length), s2 + 32);
    buf.writeUInt32LE(1, s2 + 40);
  }
  return buf;
}

function buildPe(machine = 0x8664) {
  const buf = Buffer.alloc(128);
  buf[0] = 0x4d; buf[1] = 0x5a;
  buf.writeUInt32LE(64, 60);
  buf[64] = 0x50; buf[65] = 0x45;
  buf.writeUInt16LE(machine, 68);
  return buf;
}

const layout = makeTempLayout();
process.env.HOME = layout.homeDir;
process.env.VSCODIUM_NATIVE_LIB_DIR = layout.nativeDir;
process.env.VSCODIUM_TOOLS_DIR = layout.toolsDir;
process.env.VSCODIUM_GLIBC_LD = layout.glibcLdPath;
process.env.VSCODIUM_GLIBC_LIB_DIR = layout.glibcLibDir;
process.env.VSCODIUM_IPC_DIR = layout.ipcDir;
process.env.VSCODIUM_BUNDLED_GLIBC_VERSION = '2.44';
process.env.VSCODIUM_EXTENSIONS_DIR = layout.extDir;

const require = createRequire(import.meta.url);
require(shimPath);
const cp = require('node:child_process');
const helpers = globalThis.__vscodiumSpawnHelpers;
assert.ok(helpers, '__vscodiumSpawnHelpers should be exposed');

test('kilo glibc binary in extensions dir rewrites serve --port 0 through libg_ld.so trampoline', () => {
  const kiloBin = path.join(layout.extDir, 'kilocode.kilo-code-7.8.40', 'bin', 'kilo');
  fs.mkdirSync(path.dirname(kiloBin), { recursive: true });
  fs.writeFileSync(kiloBin, buildElf64({
    machine: 183,
    interp: '/lib/ld-linux-aarch64.so.1',
    glibcVersions: ['2.34']
  }));

  const resolved = helpers.resolveSpawnInvocation(kiloBin, ['serve', '--port', '0'], {});
  assert.equal(resolved.file, layout.glibcLdPath);
  assert.ok(!resolved.diag.blocked, 'glibc 2.34 binary must not be blocked');
  assert.equal(resolved.diag.trampoline, 'glibc-ld');
  assert.deepEqual(resolved.args, [
    '--inhibit-cache',
    '--library-path',
    layout.glibcLibDir,
    '--argv0',
    kiloBin,
    fs.realpathSync(kiloBin),
    'serve',
    '--port',
    '0'
  ]);
});

test('musl binary is blocked pre-exec across spawn/execFile/spawnSync/execFileSync and writes native-exec-error.req', async () => {
  const muslBin = path.join(layout.extDir, 'kilocode.kilo-code-7.8.40', 'bin', 'kilo-musl');
  fs.writeFileSync(muslBin, buildElf64({
    machine: 183,
    interp: '/lib/ld-musl-aarch64.so.1'
  }));
  const reqFile = path.join(layout.ipcDir, 'native-exec-error.req');
  if (fs.existsSync(reqFile)) fs.unlinkSync(reqFile);

  const syncRes = cp.spawnSync(muslBin, ['serve', '--port', '0']);
  assert.ok(syncRes.error, 'spawnSync must return error for musl binary');
  assert.equal(syncRes.error.code, 'ENOEXEC');
  assert.match(syncRes.error.message, /kilo-musl/);
  assert.match(syncRes.error.message, /arch=aarch64/);
  assert.match(syncRes.error.message, /libc=musl/);
  assert.match(syncRes.error.message, /ld-musl-aarch64\.so\.1/);
  assert.doesNotMatch(syncRes.error.message, /missing glibc trampoline runtime/i);

  assert.ok(fs.existsSync(reqFile), 'native-exec-error.req must be written');
  const ipcPayload = JSON.parse(fs.readFileSync(reqFile, 'utf8'));
  assert.equal(ipcPayload.action, 'nativeExecError');
  assert.equal(ipcPayload.libc, 'musl');
  assert.equal(ipcPayload.arch, 'aarch64');
  assert.equal(ipcPayload.extensionId, 'kilocode.kilo-code-7.8.40');

  assert.throws(() => cp.execFileSync(muslBin, ['--version']), (err) => err.code === 'ENOEXEC');

  const asyncSpawnErr = await new Promise((resolve) => {
    const child = cp.spawn(muslBin, ['--version']);
    child.on('error', resolve);
  });
  assert.equal(asyncSpawnErr.code, 'ENOEXEC');

  const asyncExecErr = await new Promise((resolve) => {
    cp.execFile(muslBin, ['--version'], (err) => resolve(err));
  });
  assert.equal(asyncExecErr.code, 'ENOEXEC');
});

test('glibc > 2.44, x86_64 ELF, and Windows PE are blocked pre-exec with exact diagnostics', () => {
  const newerGlibcBin = path.join(layout.extDir, 'foo.bar-1.0.0', 'bin', 'too-new');
  fs.mkdirSync(path.dirname(newerGlibcBin), { recursive: true });
  fs.writeFileSync(newerGlibcBin, buildElf64({
    machine: 183,
    interp: '/lib/ld-linux-aarch64.so.1',
    glibcVersions: ['2.99']
  }));
  const resNew = cp.spawnSync(newerGlibcBin, []);
  assert.equal(resNew.error.code, 'ENOEXEC');
  assert.match(resNew.error.message, /GLIBC_2\.99/);
  assert.match(resNew.error.message, /Needs newer glibc/);

  const x64Bin = path.join(layout.extDir, 'foo.bar-1.0.0', 'bin', 'x64tool');
  fs.writeFileSync(x64Bin, buildElf64({
    machine: 62,
    interp: '/lib64/ld-linux-x86-64.so.2'
  }));
  const resX64 = cp.spawnSync(x64Bin, []);
  assert.equal(resX64.error.code, 'ENOEXEC');
  assert.match(resX64.error.message, /arch=x86_64/);

  const peBin = path.join(layout.extDir, 'foo.bar-1.0.0', 'bin', 'win.exe');
  fs.writeFileSync(peBin, buildPe(0x8664));
  const resPe = cp.spawnSync(peBin, []);
  assert.equal(resPe.error.code, 'ENOEXEC');
  assert.match(resPe.error.message, /Windows PE/);
});

test('enrichSpawnError reports musl accurately without misleading missing glibc trampoline message', () => {
  const err = new Error('spawn EACCES');
  err.code = 'EACCES';
  err.errno = -13;
  const enriched = helpers.enrichSpawnError(err, {
    kind: 'elf',
    origFile: '/data/user/0/com.example/files/extensions/foo.bar-1.0.0/bin/musl',
    hadExecBit: true,
    elf: {
      eiClass: 2,
      eiData: 1,
      eType: 3,
      machine: 183,
      arch: 'aarch64',
      interp: '/lib/ld-musl-aarch64.so.1'
    }
  }, '/data/user/0/com.example/files/extensions/foo.bar-1.0.0/bin/musl');
  assert.match(enriched.message, /musl dynamic loader/);
  assert.doesNotMatch(enriched.message, /missing glibc trampoline runtime/i);
});

test('pure JS shebang extension script executes normally without blocking', () => {
  const jsCli = path.join(layout.extDir, 'pure.js-1.0.0', 'bin', 'cli.js');
  fs.mkdirSync(path.dirname(jsCli), { recursive: true });
  fs.writeFileSync(jsCli, '#!/usr/bin/env node\nprocess.stdout.write("hello-pure-js");\n', { mode: 0o755 });

  const resolved = helpers.resolveSpawnInvocation(jsCli, [], {});
  assert.ok(!resolved.diag || !resolved.diag.blocked);
  const run = cp.spawnSync(jsCli, [], { encoding: 'utf8' });
  assert.equal(run.error, undefined);
  assert.equal(run.status, 0);
  assert.equal(run.stdout, 'hello-pure-js');
});

test.after(() => {
  fs.rmSync(layout.root, { recursive: true, force: true });
});
