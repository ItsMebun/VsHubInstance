// preload-platform-shim.js
// Shipped in app and preloaded via CLI `--require=...` and child_process.fork execArgv injection.
// 1. Overrides process.platform and os.platform() to report 'linux' instead of 'android'
//    so VS Code's TargetPlatform resolves to linux-arm64 and ptyHostMain does not throw
//    "Platform not supported" after server-main.js strips NODE_OPTIONS on fork.
// 2. Hooks child_process.fork() so all forked child processes (ptyHost, extensionHost, fileWatcher)
//    inherit --require=<this shim> via execArgv regardless of stripped NODE_OPTIONS.
// 3. Normalizes SHELL to /system/bin/sh and falls back /bin/sh -> /system/bin/sh in node-pty.
// 4. Loads preload-network-dns.js for cached Android system DNS and keep-alive routing.

'use strict';

(function() {
  const path = require('path');
  const fs = require('fs');
  const workerThreads = (function() {
    try { return require('worker_threads'); } catch (_) { return null; }
  })();

  const ANDROID_SHELL = '/system/bin/sh';

  function getBundledBashPath() {
    const nativeDir = process.env.VSCODIUM_NATIVE_LIB_DIR;
    if (!nativeDir) return null;
    const candidate = path.join(nativeDir, 'libt_bash.so');
    return fs.existsSync(candidate) ? candidate : null;
  }

  function getBundledToolsShPath() {
    if (process.env.VSCODIUM_FALLBACK_FUNCS) return null;
    const toolsBin = process.env.VSCODIUM_TOOLS_BIN;
    if (!toolsBin) return null;
    const candidate = path.join(toolsBin, 'sh');
    return fs.existsSync(candidate) ? candidate : null;
  }

  function isUsableExecutable(filePath) {
    if (!filePath) return false;
    try {
      if (!fs.existsSync(filePath)) return false;
      fs.accessSync(filePath, fs.constants.X_OK);
      const st = fs.lstatSync(filePath);
      if (st.isFile() && st.size > 0 && st.size < 256) {
        const snippet = fs.readFileSync(filePath, 'utf8');
        if (snippet.includes('exec -a ')) return false;
      }
      return true;
    } catch (_) {
      return false;
    }
  }

  function resolveAndroidShell(candidate) {
    if (!candidate) {
      const bashPath = getBundledBashPath();
      if (isUsableExecutable(bashPath)) return bashPath;
      const toolsSh = getBundledToolsShPath();
      if (isUsableExecutable(toolsSh)) return toolsSh;
      return fs.existsSync(ANDROID_SHELL) ? ANDROID_SHELL : candidate;
    }
    if (candidate === 'bash' || candidate === '/bin/bash' || candidate.endsWith('/tools/bin/bash')) {
      if (candidate.endsWith('/tools/bin/bash') && isUsableExecutable(candidate)) {
        return candidate;
      }
      const bashPath = getBundledBashPath();
      if (isUsableExecutable(bashPath)) return bashPath;
      const toolsSh = getBundledToolsShPath();
      if (isUsableExecutable(toolsSh)) return toolsSh;
      return fs.existsSync(ANDROID_SHELL) ? ANDROID_SHELL : candidate;
    }
    if (candidate === 'sh' || candidate === '/bin/sh') {
      const toolsSh = getBundledToolsShPath();
      if (isUsableExecutable(toolsSh)) return toolsSh;
      if (!fs.existsSync(candidate) && fs.existsSync(ANDROID_SHELL)) {
        return ANDROID_SHELL;
      }
    }
    if (!isUsableExecutable(candidate)) {
      const bashPath = getBundledBashPath();
      if (isUsableExecutable(bashPath)) return bashPath;
      if (fs.existsSync(ANDROID_SHELL)) return ANDROID_SHELL;
    }
    return candidate;
  }

  // 1. Platform shim: 'android' -> 'linux' (in both main process and Worker threads)
  try {
    if (process.platform === 'android') {
      Object.defineProperty(process, 'platform', {
        value: 'linux',
        configurable: true,
        enumerable: true,
        writable: false
      });
    }

    const os = require('os');
    if (!os.__vscodiumPlatformPatched) {
      const origPlatform = os.platform.bind(os);
      os.platform = function() {
        const p = origPlatform();
        return p === 'android' ? 'linux' : p;
      };
      Object.defineProperty(os, '__vscodiumPlatformPatched', { value: true });
    }
    if (!os.__vscodiumNetIfPatched && typeof os.networkInterfaces === 'function') {
      const origNetworkInterfaces = os.networkInterfaces.bind(os);
      os.networkInterfaces = function patchedNetworkInterfaces() {
        try {
          const ifaces = origNetworkInterfaces();
          if (ifaces && typeof ifaces === 'object' && Object.keys(ifaces).length > 0) {
            return ifaces;
          }
        } catch (_) {}
        return {
          lo: [{
            address: '127.0.0.1',
            netmask: '255.0.0.0',
            family: 'IPv4',
            mac: '00:00:00:00:00:00',
            internal: true,
            cidr: '127.0.0.1/8'
          }]
        };
      };
      Object.defineProperty(os, '__vscodiumNetIfPatched', { value: true });
    }
  } catch (err) {
    if (typeof console !== 'undefined' && console.error) {
      console.error('[platform-shim] Warning: Could not patch platform descriptor:', err);
    }
  }

  // 2. Ensure default SHELL points to bundled bash or real Android /system/bin/sh
  try {
    const currentShell = process.env.SHELL;
    if (!currentShell || !fs.existsSync(currentShell)) {
      const resolved = resolveAndroidShell(currentShell);
      if (resolved && fs.existsSync(resolved)) {
        process.env.SHELL = resolved;
      }
    }
  } catch (_) {}

  // 3. Worker thread IPC bridge (VSCodroid 0003 clean-room implementation)
  // When running inside a worker_threads Worker, bootstrap-fork and ptyHostMain
  // expect process.send / process.emit('message') IPC channel semantics.
  if (workerThreads && !workerThreads.isMainThread && workerThreads.parentPort) {
    try {
      const port = workerThreads.parentPort;
      const proc = process;
      proc.send = function(msg) {
        try {
          port.postMessage(msg);
          return true;
        } catch (e) {
          proc.emit('error', e);
          return false;
        }
      };
      proc.connected = true;
      proc.disconnect = function() {
        proc.connected = false;
        proc.emit('disconnect');
      };
      port.on('message', function(msg) {
        if (msg && typeof msg === 'object' && msg.__vsc_disconnect) {
          proc.connected = false;
          proc.emit('disconnect');
          return;
        }
        proc.emit('message', msg);
      });
      if (typeof console !== 'undefined' && console.log) {
        console.log('[platform-shim] Installed Worker IPC bridge over parentPort');
      }
    } catch (err) {
      if (typeof console !== 'undefined' && console.error) {
        console.error('[platform-shim] Failed to install Worker IPC bridge:', err);
      }
    }
  }

  const shimArg = `--require=${__filename}`;

  function hasShimRequire(argv) {
    if (!Array.isArray(argv)) return false;
    for (let i = 0; i < argv.length; i++) {
      const a = argv[i];
      if (typeof a !== 'string') continue;
      if (a === shimArg || a === `-r=${__filename}` ||
          (a.startsWith('--require=') && a.endsWith('preload-platform-shim.js'))) {
        return true;
      }
      if ((a === '-r' || a === '--require') && i + 1 < argv.length &&
          String(argv[i + 1]).endsWith('preload-platform-shim.js')) {
        return true;
      }
    }
    return false;
  }

  function sanitizeWorkerExecArgv(rawExecArgv) {
    const sanitized = [];
    let maxOldGenerationSizeMb;
    const list = Array.isArray(rawExecArgv) ? rawExecArgv : process.execArgv;

    for (let i = 0; i < list.length; i++) {
      const arg = list[i];
      if (typeof arg !== 'string') continue;

      const eqMatch = /^--max[-_]old[-_]space[-_]size=(\d+)$/.exec(arg);
      if (eqMatch) {
        const parsed = parseInt(eqMatch[1], 10);
        if (!Number.isNaN(parsed) && parsed > 0) {
          maxOldGenerationSizeMb = parsed;
        }
        continue;
      }

      if (/^--max[-_]old[-_]space[-_]size$/.test(arg)) {
        if (i + 1 < list.length) {
          const parsed = parseInt(String(list[i + 1]), 10);
          if (!Number.isNaN(parsed) && parsed > 0) {
            maxOldGenerationSizeMb = parsed;
          }
          i++;
        }
        continue;
      }

      // Disallowed flags that trigger ERR_WORKER_INVALID_EXEC_ARGV inside worker_threads.Worker
      if (arg === '--nolazy' ||
          arg.startsWith('--inspect') ||
          arg.startsWith('--debug')) {
        continue;
      }

      sanitized.push(arg);
    }

    if (!hasShimRequire(sanitized)) {
      sanitized.unshift(shimArg);
    }

    return { execArgv: sanitized, maxOldGenerationSizeMb };
  }

  const RUNTIME_INHERITED_ENV_KEYS = [
    'HOME',
    'CURL_HOME',
    'VSCODIUM_PTY_SO',
    'VSCODIUM_NATIVE_LIB_DIR',
    'VSCODIUM_TOOLS_DIR',
    'VSCODIUM_TOOLS_BIN',
    'VSCODIUM_DEPS_DIR',
    'NODE_PATH',
    'PYTHONPATH',
    'VSCODIUM_GLIBC_LIB_DIR',
    'VSCODIUM_GLIBC_LD',
    'VSCODIUM_FALLBACK_FUNCS',
    'VSCODIUM_DEBUG_TIMING',
    'VSCODIUM_DNS_SERVERS',
    'VSCODIUM_PYTHONHOME',
    'PYTHONHOME',
    'UV_PYTHON',
    'UV_NATIVE_TLS',
    'UV_CACHE_DIR',
    'PIP_CACHE_DIR',
    'VSCODIUM_EXTENSIONS_DIR',
    'VSCODIUM_SERVER_NODE',
    'VSCODE_NODE',
    'LD_LIBRARY_PATH',
    'PATH',
    'TERMINFO',
    'SSL_CERT_FILE',
    'OPENSSL_CONF',
    'CURL_CA_BUNDLE',
    'GIT_SSL_CAINFO',
    'REQUESTS_CA_BUNDLE',
    'PIP_CERT',
    'NODE_EXTRA_CA_CERTS',
    'GIT_EXEC_PATH',
    'GIT_TEMPLATE_DIR',
    'GIT_CONFIG_NOSYSTEM',
    'RES_OPTIONS',
    'PAGER',
    'LESS',
    'LANG',
    'VSCODIUM_APP_WORKSPACE_DIR',
    'VSCODIUM_IPC_DIR',
    'VSCODIUM_FOLDER_EPOCH',
    'BASH_ENV',
    'ENV'
  ];

  function prependEnvPathEntries(existingValue, extraEntries) {
    const currentParts = String(existingValue || '').split(path.delimiter).filter(Boolean);
    const missing = extraEntries.filter((p) => p && !currentParts.includes(p));
    if (missing.length === 0) return existingValue || '';
    return missing.concat(currentParts).join(path.delimiter);
  }

  function enrichChildEnv(optsEnv) {
    // Preserve caller-supplied env (never re-injecting stripped NODE_OPTIONS into children/pty shells),
    // while ensuring Android runtime PATH, TLS, DNS, glibc, deps, and Python/uv environment variables survive.
    const nextEnv = (optsEnv && typeof optsEnv === 'object')
      ? Object.assign({}, optsEnv)
      : Object.assign({}, process.env);

    for (const key of RUNTIME_INHERITED_ENV_KEYS) {
      if (!nextEnv[key] && process.env[key]) {
        nextEnv[key] = process.env[key];
      }
    }

    const homeDir = nextEnv.HOME || process.env.HOME;
    const toolsBin = nextEnv.VSCODIUM_TOOLS_BIN || process.env.VSCODIUM_TOOLS_BIN;
    const prefixEntries = [];
    if (homeDir) prefixEntries.push(path.join(homeDir, '.local', 'bin'));
    if (toolsBin) prefixEntries.push(toolsBin);
    if (prefixEntries.length > 0) {
      nextEnv.PATH = prependEnvPathEntries(nextEnv.PATH, prefixEntries);
    }

    const depsRoot = nextEnv.VSCODIUM_DEPS_DIR ||
      (homeDir ? path.join(homeDir, '.local', 'share', 'vscodium-deps') : '');
    if (depsRoot) {
      const nodeDepsDir = path.join(depsRoot, 'node', 'node_modules');
      const pyDepsDir = path.join(depsRoot, 'python');
      try {
        if (fs.existsSync(nodeDepsDir)) {
          nextEnv.NODE_PATH = prependEnvPathEntries(nextEnv.NODE_PATH, [nodeDepsDir]);
        }
      } catch (_) {}
      try {
        if (fs.existsSync(pyDepsDir)) {
          nextEnv.PYTHONPATH = prependEnvPathEntries(nextEnv.PYTHONPATH, [pyDepsDir]);
        }
      } catch (_) {}
    }

    const resolvedShell = resolveAndroidShell(nextEnv.SHELL);
    if (resolvedShell) {
      nextEnv.SHELL = resolvedShell;
    }
    return nextEnv;
  }

  function buildWorkerEnv(optsEnv) {
    return enrichChildEnv(optsEnv);
  }

  // 4. WorkerAsChildProcess: runs Pty Host in a worker_threads Worker to keep it
  // off Android's 32 phantom process budget and avoid background child-process kills.
  const EventEmitter = require('events');
  class WorkerAsChildProcess extends EventEmitter {
    constructor(modulePath, args, options) {
      super();
      const opts = options || {};
      const { execArgv, maxOldGenerationSizeMb } = sanitizeWorkerExecArgv(opts.execArgv);
      const workerEnv = buildWorkerEnv(opts.env);

      this._connected = true;
      this._killed = false;
      this._killSignal = 'SIGTERM';

      const workerOptions = {
        argv: Array.isArray(args) ? args : [],
        env: workerEnv,
        execArgv: execArgv,
        resourceLimits: maxOldGenerationSizeMb ? { maxOldGenerationSizeMb } : undefined,
        stdout: true,
        stderr: true
      };

      this._worker = new workerThreads.Worker(modulePath, workerOptions);

      this._worker.on('message', msg => this.emit('message', msg));
      this._worker.on('error', err => {
        this._connected = false;
        this.emit('error', err);
      });
      this._worker.on('exit', code => {
        this._connected = false;
        this.emit('exit', this._killed ? 0 : code, this._killed ? this._killSignal : null);
      });
    }

    get pid() {
      return this._worker ? this._worker.threadId : -1;
    }

    get connected() {
      return this._connected;
    }

    get stdout() {
      return this._worker.stdout;
    }

    get stderr() {
      return this._worker.stderr;
    }

    send(message) {
      if (!this._connected) return false;
      try {
        this._worker.postMessage(message);
        return true;
      } catch (err) {
        this.emit('error', err);
        return false;
      }
    }

    kill(signal) {
      if (this._killed) return;
      this._killed = true;
      this._connected = false;
      this._killSignal = signal || 'SIGTERM';

      if (signal === 'SIGKILL' || signal === 9) {
        this._worker.terminate();
        return;
      }

      try {
        this._worker.postMessage({ __vsc_disconnect: true });
      } catch (_) {}

      const WORKER_EXIT_GRACE_MS = 3000;
      const deadline = setTimeout(() => {
        try { this._worker.terminate(); } catch (_) {}
      }, WORKER_EXIT_GRACE_MS);
      this._worker.once('exit', () => clearTimeout(deadline));
    }
  }

  // 5. Preserve --require=<shim> across child_process.fork() and route Pty Host to Worker
  try {
    const childProcess = require('child_process');
    if (!childProcess.__vscodiumForkPatched) {
      const origFork = childProcess.fork;

      function isPtyHostLaunch(modulePath, args, options) {
        if (options && options.env) {
          const entry = options.env.VSCODE_ESM_ENTRYPOINT;
          if (typeof entry === 'string' && entry.includes('ptyHostMain')) return true;
        }
        if (Array.isArray(args)) {
          if (args.includes('--type=ptyHost')) return true;
        }
        return false;
      }

      childProcess.fork = function patchedFork(modulePath, args, options) {
        let resolvedArgs = args;
        let resolvedOptions = options;
        if (!Array.isArray(args)) {
          resolvedOptions = args;
          resolvedArgs = undefined;
        }

        const nextOptions = Object.assign({}, resolvedOptions || {});

        // Route Pty Host to Worker thread
        if (workerThreads && isPtyHostLaunch(modulePath, resolvedArgs, nextOptions)) {
          if (typeof console !== 'undefined' && console.log) {
            console.log('[platform-shim] Spawning Pty Host as worker_threads.Worker');
          }
          const workerChild = new WorkerAsChildProcess(modulePath, resolvedArgs, nextOptions);
          // Pipe worker stdout and stderr to server console for diagnostics
          workerChild.stdout?.on('data', d => {
            if (typeof console !== 'undefined' && console.log) {
              console.log('[PtyHost stdout]', d.toString().trim());
            }
          });
          workerChild.stderr?.on('data', d => {
            if (typeof console !== 'undefined' && console.error) {
              console.error('[PtyHost stderr]', d.toString().trim());
            }
          });
          return workerChild;
        }

        const baseExecArgv = Array.isArray(nextOptions.execArgv)
          ? nextOptions.execArgv.slice()
          : process.execArgv.slice();

        if (!hasShimRequire(baseExecArgv)) {
          baseExecArgv.unshift(shimArg);
        }
        nextOptions.execArgv = baseExecArgv;

        if (nextOptions.env && typeof nextOptions.env === 'object') {
          nextOptions.env = enrichChildEnv(nextOptions.env);
        }

        if (resolvedArgs !== undefined) {
          return origFork.call(this, modulePath, resolvedArgs, nextOptions);
        }
        return origFork.call(this, modulePath, nextOptions);
      };

      Object.defineProperty(childProcess, '__vscodiumForkPatched', { value: true });
    }

    // 5b. Wrap child_process spawn/execFile/exec/sync with H1/H2 Android ELF trampoline:
    //  - Map bundled Bionic CLI tools (bash, sh, rg, git, curl, ssh, node) from VSCODIUM_NATIVE_LIB_DIR
    //  - Default shell:true to bundled bash / /system/bin/sh (since /bin/sh does not exist on Android)
    //  - Safely ensure 0755 execute bits (never 0777) & recursively resolve #! shebangs
    //  - H1: Rewrite app-data Bionic/static ELFs -> /system/bin/linker64 <absPath> <args>
    //  - H2: Rewrite app-data Glibc ELFs (PT_INTERP *ld-linux-aarch64.so*) ->
    //        <VSCODIUM_GLIBC_LD> --inhibit-cache --library-path <VSCODIUM_GLIBC_LIB_DIR> --argv0 <orig> <absPath> <args>
    //  - Preserve real errors/exit codes while enriching W^X / PT_INTERP / static-ELF diagnostics
    const elfInspectCache = new Map();
    const ELF_CACHE_MAX = 512;
    const loggedTrampolines = new Set();

    const BUNDLED_GLIBC_VERSION = process.env.VSCODIUM_BUNDLED_GLIBC_VERSION || '2.44';
    const SUPPORTED_NATIVES_SUMMARY =
      'arm64 (aarch64) glibc (<= ' + BUNDLED_GLIBC_VERSION + '), Android Bionic (/system/bin/linker64), static PIE ELF, or shebang scripts';
    const recentNativeBlockIpc = new Map();

    function compareDottedVersions(a, b) {
      const pa = String(a || '').trim().split('.').map(n => parseInt(n, 10) || 0);
      const pb = String(b || '').trim().split('.').map(n => parseInt(n, 10) || 0);
      const len = Math.max(pa.length, pb.length);
      for (let i = 0; i < len; i++) {
        const av = pa[i] || 0;
        const bv = pb[i] || 0;
        if (av !== bv) return av < bv ? -1 : 1;
      }
      return 0;
    }

    function elfMachineName(machine, eiClass) {
      switch (machine) {
        case 183: return 'aarch64';
        case 62: return 'x86_64';
        case 40: return 'arm32';
        case 3: return 'x86';
        case 243: return eiClass === 2 ? 'riscv64' : 'riscv32';
        case 8: return 'mips';
        case 20:
        case 21: return 'powerpc';
        default: return 'machine-' + machine;
      }
    }

    function readCString(buf, off) {
      if (!buf || off < 0 || off >= buf.length) return '';
      let end = off;
      while (end < buf.length && buf[end] !== 0) end++;
      return buf.slice(off, end).toString('utf8');
    }

    function parseElfDiagnostic(filePath) {
      let fd = -1;
      try {
        const st = fs.statSync(filePath);
        const fileSize = st.size;
        fd = fs.openSync(filePath, 'r');
        const buf = Buffer.alloc(4096);
        const bytesRead = fs.readSync(fd, buf, 0, buf.length, 0);
        if (bytesRead < 52) return null;
        if (buf[0] !== 0x7f || buf[1] !== 0x45 || buf[2] !== 0x4c || buf[3] !== 0x46) return null;
        const eiClass = buf[4];
        const eiData = buf[5];
        const be = eiData === 2;
        const eType = bytesRead >= 20 ? (be ? buf.readUInt16BE(16) : buf.readUInt16LE(16)) : 0;
        const machine = bytesRead >= 20 ? (be ? buf.readUInt16BE(18) : buf.readUInt16LE(18)) : 0;
        const arch = elfMachineName(machine, eiClass);
        if (eiData !== 1 || eiClass !== 2 || bytesRead < 64) {
          return {
            isElf: true,
            eiClass,
            eiData,
            eType,
            machine,
            arch,
            interp: null,
            maxGlibcVersion: null
          };
        }
        const phoff = Number(buf.readBigUInt64LE(32));
        const shoff = Number(buf.readBigUInt64LE(40));
        const phentsize = buf.readUInt16LE(54);
        const phnum = buf.readUInt16LE(56);
        const shentsize = buf.readUInt16LE(58);
        const shnum = buf.readUInt16LE(60);

        let interp = null;
        if (phoff > 0 && phentsize >= 56 && phnum > 0 && phnum <= 128) {
          const phTableLen = phnum * phentsize;
          let phBuf = null;
          let phBase = 0;
          if (phoff + phTableLen <= bytesRead) {
            phBuf = buf;
            phBase = phoff;
          } else if (phoff + phTableLen <= fileSize) {
            phBuf = Buffer.alloc(phTableLen);
            fs.readSync(fd, phBuf, 0, phTableLen, phoff);
            phBase = 0;
          }
          if (phBuf) {
            for (let i = 0; i < phnum; i++) {
              const off = phBase + i * phentsize;
              if (off + phentsize > phBuf.length) break;
              const pType = phBuf.readUInt32LE(off);
              if (pType === 3) {
                const pOffset = Number(phBuf.readBigUInt64LE(off + 8));
                const pFilesz = Number(phBuf.readBigUInt64LE(off + 32));
                if (pFilesz > 0 && pFilesz <= 512 && pOffset + pFilesz <= fileSize) {
                  if (pOffset + pFilesz <= bytesRead) {
                    interp = buf.slice(pOffset, pOffset + pFilesz).toString('utf8').replace(/\0.*$/, '');
                  } else {
                    const ibuf = Buffer.alloc(pFilesz);
                    const r = fs.readSync(fd, ibuf, 0, pFilesz, pOffset);
                    interp = ibuf.slice(0, r).toString('utf8').replace(/\0.*$/, '');
                  }
                }
                break;
              }
            }
          }
        }

        let maxGlibcVersion = null;
        if (shoff > 0 && shentsize >= 64 && shnum > 0 && shnum <= 512 && shoff + shnum * shentsize <= fileSize) {
          const shTableLen = shnum * shentsize;
          if (shTableLen <= 512 * 1024) {
            const shBuf = Buffer.alloc(shTableLen);
            fs.readSync(fd, shBuf, 0, shTableLen, shoff);
            const readSec = function(idx) {
              if (idx < 0 || idx >= shnum) return null;
              const b = idx * shentsize;
              const shType = shBuf.readUInt32LE(b + 4);
              const shOffset = Number(shBuf.readBigUInt64LE(b + 24));
              const shSize = Number(shBuf.readBigUInt64LE(b + 32));
              const shLink = shBuf.readUInt32LE(b + 40);
              return { shType, shOffset, shSize, shLink };
            };
            for (let i = 0; i < shnum; i++) {
              const sec = readSec(i);
              // SHT_GNU_verneed == 0x6ffffffe
              if (!sec || sec.shType !== 0x6ffffffe) continue;
              const strSec = readSec(sec.shLink);
              if (!strSec || sec.shSize <= 0 || sec.shSize > 512 * 1024 || strSec.shSize <= 0 || strSec.shSize > 2 * 1024 * 1024) {
                continue;
              }
              if (sec.shOffset + sec.shSize > fileSize || strSec.shOffset + strSec.shSize > fileSize) {
                continue;
              }
              const verBuf = Buffer.alloc(sec.shSize);
              const strBuf = Buffer.alloc(strSec.shSize);
              fs.readSync(fd, verBuf, 0, sec.shSize, sec.shOffset);
              fs.readSync(fd, strBuf, 0, strSec.shSize, strSec.shOffset);
              let vnOff = 0;
              let guard = 0;
              while (vnOff >= 0 && vnOff + 16 <= verBuf.length && guard++ < 4096) {
                const vnCnt = verBuf.readUInt16LE(vnOff + 2);
                const vnAux = verBuf.readUInt32LE(vnOff + 8);
                const vnNext = verBuf.readUInt32LE(vnOff + 12);
                let auxOff = vnAux > 0 ? vnOff + vnAux : -1;
                for (let j = 0; j < vnCnt; j++) {
                  if (auxOff < 0 || auxOff + 16 > verBuf.length) break;
                  const vnaName = verBuf.readUInt32LE(auxOff + 8);
                  const vnaNext = verBuf.readUInt32LE(auxOff + 12);
                  const verName = readCString(strBuf, vnaName);
                  if (verName && verName.startsWith('GLIBC_')) {
                    const verNum = verName.slice(6).trim();
                    if (/^\d/.test(verNum)) {
                      if (!maxGlibcVersion || compareDottedVersions(verNum, maxGlibcVersion) > 0) {
                        maxGlibcVersion = verNum;
                      }
                    }
                  }
                  if (vnaNext <= 0) break;
                  auxOff += vnaNext;
                }
                if (vnNext <= 0) break;
                vnOff += vnNext;
              }
            }
          }
        }

        return { isElf: true, eiClass, eiData, eType, machine, arch, interp, maxGlibcVersion };
      } catch (_) {
        return null;
      } finally {
        if (fd !== -1) {
          try { fs.closeSync(fd); } catch (_) {}
        }
      }
    }

    function detectPeHeader(realPath, head, n, fileSize) {
      if (n < 64 || head[0] !== 0x4d || head[1] !== 0x5a) return null;
      const peOffset = head.readUInt32LE(60);
      if (peOffset < 0 || peOffset + 6 > fileSize) return null;
      let fd = -1;
      try {
        fd = fs.openSync(realPath, 'r');
        const sig = Buffer.alloc(6);
        const r = fs.readSync(fd, sig, 0, 6, peOffset);
        if (r < 6 || sig[0] !== 0x50 || sig[1] !== 0x45 || sig[2] !== 0 || sig[3] !== 0) return null;
        const m = sig.readUInt16LE(4);
        const arch = m === 0x8664 ? 'x86_64' : m === 0x014c ? 'x86' : m === 0xaa64 ? 'aarch64' : (m === 0x01c0 || m === 0x01c4) ? 'arm32' : ('pe-0x' + m.toString(16));
        return { arch };
      } catch (_) {
        return null;
      } finally {
        if (fd !== -1) try { fs.closeSync(fd); } catch (_) {}
      }
    }

    function detectMachOHeader(head, n) {
      if (n < 8) return null;
      const magicBE = head.readUInt32BE(0);
      const isSingle = magicBE === 0xfeedface || magicBE === 0xcefaedfe || magicBE === 0xfeedfacf || magicBE === 0xcffaedfe;
      if (isSingle) {
        const little = magicBE === 0xcefaedfe || magicBE === 0xcffaedfe;
        const cpu = little ? head.readInt32LE(4) : head.readInt32BE(4);
        const arch = cpu === 0x0100000c ? 'arm64' : cpu === 0x01000007 ? 'x86_64' : cpu === 0x00000007 ? 'x86' : cpu === 0x0000000c ? 'arm32' : ('macho-0x' + cpu.toString(16));
        return { arch };
      }
      if (magicBE === 0xcafebabe && n >= 16) {
        const nfat = head.readInt32BE(4);
        if (nfat >= 1 && nfat <= 16 && n >= 8 + nfat * 20) {
          const cpu = head.readInt32BE(8);
          const arch = cpu === 0x0100000c ? 'universal (arm64)' : cpu === 0x01000007 ? 'universal (x86_64)' : 'universal';
          return { arch };
        }
      }
      return null;
    }

    function inspectBinaryFile(filePath) {
      let fd = -1;
      try {
        const st = fs.statSync(filePath);
        if (!st.isFile()) return null;
        let realPath = filePath;
        try {
          realPath = fs.realpathSync(filePath);
        } catch (_) {}
        const cacheKey = realPath + ':' + st.mtimeMs + ':' + st.size;
        const cached = elfInspectCache.get(cacheKey);
        if (cached) {
          return Object.assign({}, cached, { mode: st.mode, realPath });
        }

        fd = fs.openSync(realPath, 'r');
        const head = Buffer.alloc(512);
        const n = fs.readSync(fd, head, 0, head.length, 0);
        fs.closeSync(fd);
        fd = -1;
        let result = null;
        if (n >= 4 && head[0] === 0x7f && head[1] === 0x45 && head[2] === 0x4c && head[3] === 0x46) {
          result = { kind: 'elf', mode: st.mode, realPath, elf: parseElfDiagnostic(realPath) };
        } else if (n >= 2 && head[0] === 0x23 && head[1] === 0x21) {
          const line = head.slice(0, n).toString('utf8').split(/\r?\n/)[0].slice(2).trim();
          const parts = line.split(/\s+/).filter(Boolean);
          let interp = parts[0] || '';
          let interpArgs = parts.length > 1 ? parts.slice(1) : [];
          if ((interp === '/usr/bin/env' || interp === '/bin/env' || interp === 'env') && parts.length > 1) {
            let idx = 1;
            if (parts[idx] === '-S' && idx + 1 < parts.length) idx++;
            interp = parts[idx];
            interpArgs = parts.slice(idx + 1);
          }
          result = {
            kind: 'shebang',
            mode: st.mode,
            realPath,
            interp,
            interpArgs,
            interpArg: interpArgs.join(' ')
          };
        } else {
          const peInfo = detectPeHeader(realPath, head, n, st.size);
          if (peInfo) {
            result = { kind: 'pe', mode: st.mode, realPath, arch: peInfo.arch };
          } else {
            const machoInfo = detectMachOHeader(head, n);
            if (machoInfo) {
              result = { kind: 'macho', mode: st.mode, realPath, arch: machoInfo.arch };
            } else {
              result = { kind: 'other', mode: st.mode, realPath };
            }
          }
        }
        if (elfInspectCache.size >= ELF_CACHE_MAX) {
          elfInspectCache.clear();
        }
        elfInspectCache.set(cacheKey, result);
        return result;
      } catch (_) {
        return null;
      } finally {
        if (fd !== -1) {
          try { fs.closeSync(fd); } catch (_) {}
        }
      }
    }

    function ensureSafeExecutableMode(filePath, mode) {
      try {
        const curMode = typeof mode === 'number' ? mode : fs.statSync(filePath).mode;
        if ((curMode & 0o111) === 0o111) return false;
        const safeMode = ((curMode & 0o777) | 0o111) & 0o755;
        fs.chmodSync(filePath, safeMode);
        return true;
      } catch (_) {
        return false;
      }
    }

    function isAppDataPath(p, envObj) {
      if (typeof p !== 'string' || !p) return false;
      const envMap = envObj || process.env;
      const nativeDir = envMap.VSCODIUM_NATIVE_LIB_DIR || process.env.VSCODIUM_NATIVE_LIB_DIR || '';
      if (nativeDir && (p === nativeDir || p.startsWith(nativeDir + '/'))) {
        return false;
      }
      if (p.startsWith('/system/') || p.startsWith('/vendor/') || p.startsWith('/apex/') || p.startsWith('/odm/')) {
        return false;
      }
      if (p.includes('/data/user/') || p.includes('/data/data/') || p.includes('/extensions/')) {
        return true;
      }
      const home = envMap.HOME || process.env.HOME;
      if (home) {
        const parentDir = path.dirname(home);
        if (p === home || p.startsWith(home + '/') || (parentDir && parentDir !== '/' && p.startsWith(parentDir + '/'))) {
          return true;
        }
      }
      const extDir = envMap.VSCODIUM_EXTENSIONS_DIR || process.env.VSCODIUM_EXTENSIONS_DIR;
      if (extDir && (p === extDir || p.startsWith(extDir + '/'))) {
        return true;
      }
      return false;
    }

    function resolveGlibcTrampolinePaths(envObj) {
      const envMap = envObj || process.env;
      const nativeDir = envMap.VSCODIUM_NATIVE_LIB_DIR || process.env.VSCODIUM_NATIVE_LIB_DIR || '';
      const toolsDir = envMap.VSCODIUM_TOOLS_DIR || process.env.VSCODIUM_TOOLS_DIR || '';
      const ldCandidates = [
        envMap.VSCODIUM_GLIBC_LD,
        process.env.VSCODIUM_GLIBC_LD,
        nativeDir ? path.join(nativeDir, 'libg_ld.so') : ''
      ].filter(Boolean);
      let glibcLd = null;
      for (const cand of ldCandidates) {
        if (fs.existsSync(cand)) {
          glibcLd = cand;
          break;
        }
      }
      const libDirCandidates = [
        envMap.VSCODIUM_GLIBC_LIB_DIR,
        process.env.VSCODIUM_GLIBC_LIB_DIR,
        toolsDir ? path.join(toolsDir, 'glibc-lib') : ''
      ].filter(Boolean);
      let glibcLibDir = null;
      for (const cand of libDirCandidates) {
        if (fs.existsSync(cand)) {
          glibcLibDir = cand;
          break;
        }
      }
      return { glibcLd, glibcLibDir };
    }

    function resolveLinker64Path(envObj) {
      const envMap = envObj || process.env;
      const custom = envMap.VSCODIUM_LINKER64 || process.env.VSCODIUM_LINKER64;
      if (custom && fs.existsSync(custom)) return custom;
      const sysLinker = '/system/bin/linker64';
      return fs.existsSync(sysLinker) ? sysLinker : null;
    }

    function isGlibcInterp(interp) {
      return typeof interp === 'string' && /(?:^|\/)ld-linux-aarch64\.so(?:\.\d+)?$/.test(interp);
    }

    function isMuslInterp(interp) {
      return typeof interp === 'string' && /(?:^|\/)ld-musl-[a-zA-Z0-9_]+\.so(?:\.\d+)?$/.test(interp);
    }

    function extractExtensionIdFromPath(filePath) {
      if (typeof filePath !== 'string') return null;
      const m = filePath.replace(/\\/g, '/').match(/\/extensions\/([^/]+)\//);
      return m ? m[1] : null;
    }

    function classifyNativeBinaryCompat(info, origFile, envObj) {
      if (!info) return null;
      const targetFile = origFile || info.realPath || '';
      const realTarget = info.realPath || targetFile;
      if (info.kind === 'pe') {
        return {
          blocked: true,
          file: targetFile,
          arch: info.arch || 'unknown',
          osFormat: 'Windows PE',
          libc: 'none',
          interp: null,
          requiredGlibcVersion: null,
          reason: 'Wrong OS: Windows PE (' + (info.arch || 'unknown') + ') binaries cannot run on Android arm64.',
          supported: SUPPORTED_NATIVES_SUMMARY,
          extensionId: extractExtensionIdFromPath(targetFile)
        };
      }
      if (info.kind === 'macho') {
        return {
          blocked: true,
          file: targetFile,
          arch: info.arch || 'unknown',
          osFormat: 'macOS Mach-O',
          libc: 'none',
          interp: null,
          requiredGlibcVersion: null,
          reason: 'Wrong OS: macOS Mach-O (' + (info.arch || 'unknown') + ') binaries cannot run on Android arm64.',
          supported: SUPPORTED_NATIVES_SUMMARY,
          extensionId: extractExtensionIdFromPath(targetFile)
        };
      }
      if (info.kind !== 'elf' || !info.elf) return null;
      const elf = info.elf;
      const osFormat = elf.eiClass === 1 ? 'ELF32' : 'ELF64';
      const arch = elf.arch || elfMachineName(elf.machine, elf.eiClass);
      if (elf.eiData !== 1 || elf.eiClass !== 2 || elf.machine !== 183) {
        return {
          blocked: true,
          file: targetFile,
          arch,
          osFormat,
          libc: isMuslInterp(elf.interp) ? 'musl' : isGlibcInterp(elf.interp) ? 'glibc' : 'unknown',
          interp: elf.interp || null,
          requiredGlibcVersion: elf.maxGlibcVersion || null,
          reason: 'Wrong architecture: ' + arch + ' (' + osFormat + ') cannot run on aarch64 (arm64-v8a).',
          supported: SUPPORTED_NATIVES_SUMMARY,
          extensionId: extractExtensionIdFromPath(targetFile)
        };
      }
      if (isMuslInterp(elf.interp)) {
        return {
          blocked: true,
          file: targetFile,
          arch,
          osFormat: 'Linux ELF64',
          libc: 'musl',
          interp: elf.interp,
          requiredGlibcVersion: null,
          reason: 'Requires musl dynamic loader (' + elf.interp + '), which is not available on Android.',
          supported: SUPPORTED_NATIVES_SUMMARY,
          extensionId: extractExtensionIdFromPath(targetFile)
        };
      }
      if (isGlibcInterp(elf.interp)) {
        const bundledVer = (envObj && envObj.VSCODIUM_BUNDLED_GLIBC_VERSION) || BUNDLED_GLIBC_VERSION;
        if (elf.maxGlibcVersion && compareDottedVersions(elf.maxGlibcVersion, bundledVer) > 0) {
          return {
            blocked: true,
            file: targetFile,
            arch,
            osFormat: 'Linux ELF64',
            libc: 'glibc',
            interp: elf.interp,
            requiredGlibcVersion: elf.maxGlibcVersion,
            reason: 'Needs newer glibc (requires GLIBC_' + elf.maxGlibcVersion + ' > bundled ' + bundledVer + ').',
            supported: SUPPORTED_NATIVES_SUMMARY,
            extensionId: extractExtensionIdFromPath(targetFile)
          };
        }
        const { glibcLd } = resolveGlibcTrampolinePaths(envObj);
        if (!glibcLd && isAppDataPath(realTarget, envObj)) {
          return {
            blocked: true,
            file: targetFile,
            arch,
            osFormat: 'Linux ELF64',
            libc: 'glibc',
            interp: elf.interp,
            requiredGlibcVersion: elf.maxGlibcVersion || null,
            reason: 'Bundled glibc trampoline runtime (libg_ld.so) was not found.',
            supported: SUPPORTED_NATIVES_SUMMARY,
            extensionId: extractExtensionIdFromPath(targetFile)
          };
        }
        return null;
      }
      if (elf.interp && elf.interp !== '/system/bin/linker64') {
        return {
          blocked: true,
          file: targetFile,
          arch,
          osFormat,
          libc: 'unknown',
          interp: elf.interp,
          requiredGlibcVersion: null,
          reason: 'Requires unsupported dynamic loader (' + elf.interp + ').',
          supported: SUPPORTED_NATIVES_SUMMARY,
          extensionId: extractExtensionIdFromPath(targetFile)
        };
      }
      if (!elf.interp && elf.eType === 2 && isAppDataPath(realTarget, envObj)) {
        return {
          blocked: true,
          file: targetFile,
          arch,
          osFormat,
          libc: 'static-exec',
          interp: null,
          requiredGlibcVersion: null,
          reason: 'Static non-PIE (ET_EXEC) ELF cannot execute from app data on Android targetSdk 34 SELinux W^X.',
          supported: SUPPORTED_NATIVES_SUMMARY,
          extensionId: extractExtensionIdFromPath(targetFile)
        };
      }
      return null;
    }

    function buildNativeBlockError(blockInfo) {
      const msg =
        'Cannot execute native binary ' + blockInfo.file +
        ' (arch=' + blockInfo.arch +
        ', format=' + blockInfo.osFormat +
        ', libc=' + blockInfo.libc +
        (blockInfo.interp ? ', interp=' + blockInfo.interp : '') +
        (blockInfo.requiredGlibcVersion ? ', requires GLIBC_' + blockInfo.requiredGlibcVersion : '') +
        '): ' + blockInfo.reason +
        ' Supported binaries: ' + (blockInfo.supported || SUPPORTED_NATIVES_SUMMARY) + '.';
      const err = new Error(msg);
      err.code = 'ENOEXEC';
      err.errno = -8;
      err.path = blockInfo.file;
      err.syscall = 'spawn';
      return err;
    }

    function emitNativeExecErrorIpc(blockInfo, envObj) {
      if (!blockInfo || !blockInfo.file) return false;
      const ipcDir = (envObj && envObj.VSCODIUM_IPC_DIR) || process.env.VSCODIUM_IPC_DIR;
      if (!ipcDir) return false;
      const dedupeKey = blockInfo.file + '|' + (blockInfo.reason || '');
      const now = Date.now();
      const prevAt = recentNativeBlockIpc.get(dedupeKey) || 0;
      if (now - prevAt < 10000) return false;
      recentNativeBlockIpc.set(dedupeKey, now);
      if (recentNativeBlockIpc.size > 64) {
        recentNativeBlockIpc.clear();
        recentNativeBlockIpc.set(dedupeKey, now);
      }
      try {
        if (!fs.existsSync(ipcDir)) fs.mkdirSync(ipcDir, { recursive: true });
        const reqPath = path.join(ipcDir, 'native-exec-error.req');
        const tmpPath = path.join(ipcDir, 'native-exec-error.req.tmp');
        const errMsg = buildNativeBlockError(blockInfo).message;
        const payload = JSON.stringify({
          id: now + '_' + Math.random().toString(16).slice(2, 10),
          action: 'nativeExecError',
          file: blockInfo.file,
          arch: blockInfo.arch || 'unknown',
          osFormat: blockInfo.osFormat || 'unknown',
          libc: blockInfo.libc || 'unknown',
          interp: blockInfo.interp || '',
          reason: blockInfo.reason || '',
          supported: blockInfo.supported || SUPPORTED_NATIVES_SUMMARY,
          extensionId: blockInfo.extensionId || '',
          message: errMsg
        });
        fs.writeFileSync(tmpPath, payload, 'utf8');
        fs.renameSync(tmpPath, reqPath);
        return true;
      } catch (_) {
        return false;
      }
    }

    const recentMissingDepIpc = new Map();
    const KNOWN_PURE_CLI_TOOLS = new Set([
      'eslint', 'prettier', 'tsc', 'typescript', 'pyright', 'ruff', 'black',
      'isort', 'flake8', 'pylint', 'autopep8', 'mypy', 'live-server',
      'http-server', 'nodemon', 'tsx', 'ts-node', 'yaml-language-server',
      'bash-language-server', 'vscode-json-languageserver', 'stylelint', 'svgo'
    ]);

    function normalizeNodePackageName(rawSpec) {
      if (typeof rawSpec !== 'string') return null;
      const spec = rawSpec.trim();
      if (!spec || spec === '.' || spec === '..' || spec.startsWith('./') || spec.startsWith('../') ||
          spec.startsWith('/') || spec.startsWith('node:') || spec === 'vscode' || spec.includes('\0')) {
        return null;
      }
      if (spec.startsWith('@')) {
        const parts = spec.split('/');
        return (parts.length >= 2 && parts[1]) ? (parts[0] + '/' + parts[1]) : null;
      }
      return spec.split('/')[0] || null;
    }

    function emitMissingDepIpc(kind, moduleName, extra, envObj) {
      if (!moduleName || typeof moduleName !== 'string') return false;
      const cleanName = moduleName.trim();
      if (!cleanName) return false;
      const ipcDir = (envObj && envObj.VSCODIUM_IPC_DIR) || process.env.VSCODIUM_IPC_DIR;
      if (!ipcDir) return false;
      const cleanKind = String(kind || 'node').trim().toLowerCase();
      const dedupeKey = cleanKind + ':' + cleanName.toLowerCase();
      const now = Date.now();
      const prevAt = recentMissingDepIpc.get(dedupeKey) || 0;
      if (now - prevAt < 15000) return false;
      recentMissingDepIpc.set(dedupeKey, now);
      if (recentMissingDepIpc.size > 64) {
        recentMissingDepIpc.clear();
        recentMissingDepIpc.set(dedupeKey, now);
      }
      try {
        if (!fs.existsSync(ipcDir)) fs.mkdirSync(ipcDir, { recursive: true });
        const reqPath = path.join(ipcDir, 'missing-dep.req');
        const tmpPath = path.join(ipcDir, 'missing-dep.req.tmp');
        const payload = JSON.stringify({
          id: now + '_' + Math.random().toString(16).slice(2, 10),
          action: 'missingDep',
          kind: cleanKind,
          module: cleanName,
          extensionId: (extra && extra.extensionId) || '',
          command: (extra && extra.command) || '',
          detail: (extra && extra.detail) || ''
        });
        fs.writeFileSync(tmpPath, payload, 'utf8');
        fs.renameSync(tmpPath, reqPath);
        return true;
      } catch (_) {
        return false;
      }
    }

    function inspectCommandMissingDep(err, file, args, stderrStr, envObj) {
      const cmdStr = typeof file === 'string' ? file : '';
      const base = path.basename(cmdStr);
      if (err && err.code === 'ENOENT' && cmdStr && !cmdStr.includes('/') && KNOWN_PURE_CLI_TOOLS.has(base)) {
        emitMissingDepIpc('cli', base, { command: cmdStr, detail: String(err.message || '') }, envObj);
      }
      if (typeof stderrStr === 'string' && stderrStr) {
        const pyMatch = stderrStr.match(/No module named ['"]([A-Za-z0-9_.\-]+)['"]/);
        if (pyMatch && pyMatch[1]) {
          emitMissingDepIpc('python', pyMatch[1].split('.')[0], { command: cmdStr, detail: stderrStr.slice(0, 200) }, envObj);
        }
        const jsMatch = stderrStr.match(/Cannot find module ['"]([^'"]+)['"]/);
        if (jsMatch && jsMatch[1]) {
          const pkg = normalizeNodePackageName(jsMatch[1]);
          if (pkg) {
            emitMissingDepIpc('node', pkg, { command: cmdStr, detail: stderrStr.slice(0, 200) }, envObj);
          }
        }
      }
    }

    function logTrampolineOnce(origFile, mode, nextFile, nextArgs) {
      const key = mode + ':' + origFile;
      if (loggedTrampolines.has(key)) return;
      loggedTrampolines.add(key);
      if (typeof console !== 'undefined' && console.log) {
        console.log('[platform-shim] Trampoline[' + mode + '] ' + origFile + ' -> ' + nextFile + ' ' + JSON.stringify(nextArgs.slice(0, 5)));
      }
    }

    function mapBundledBinary(file, envObj) {
      if (typeof file !== 'string' || !file) return null;
      const envMap = envObj || process.env;
      const nativeDir = envMap.VSCODIUM_NATIVE_LIB_DIR || process.env.VSCODIUM_NATIVE_LIB_DIR || '';
      const toolsBin = envMap.VSCODIUM_TOOLS_BIN || process.env.VSCODIUM_TOOLS_BIN || '';
      const homeDir = envMap.HOME || process.env.HOME || '';
      const base = path.basename(file);
      if (file === 'bash' || file === '/bin/bash' || file.endsWith('/tools/bin/bash')) {
        return resolveAndroidShell(file);
      }
      if (file === 'sh' || file === '/bin/sh' || file.endsWith('/tools/bin/sh')) {
        return resolveAndroidShell(file);
      }
      if (file === 'node' && process.execPath && fs.existsSync(process.execPath)) {
        return process.execPath;
      }
      if (!nativeDir) return null;
      const candidateMap = {
        rg: 'librg.so',
        git: 'libt_git.so',
        curl: 'libt_curl.so',
        ssh: 'libt_ssh.so',
        scp: 'libt_scp.so',
        sftp: 'libt_sftp.so',
        'ssh-keygen': 'libt_sshkeygen.so',
        'ssh-agent': 'libt_sshagent.so',
        'ssh-add': 'libt_sshadd.so',
        'ssh-keyscan': 'libt_sshkeyscan.so',
        less: 'libt_less.so',
        python: 'libt_python3.so',
        python3: 'libt_python3.so',
        'python3.14': 'libt_python3.so',
        uv: 'libt_uv.so',
        uvx: 'libt_uvx.so'
      };
      const isStandardOrBare =
        file === base ||
        file.startsWith('/bin/') ||
        file.startsWith('/usr/bin/') ||
        file.startsWith('/usr/local/bin/') ||
        (toolsBin && file.startsWith(toolsBin + '/')) ||
        (homeDir && file.startsWith(path.join(homeDir, '.local', 'bin') + '/')) ||
        (base === 'rg' && file.includes('ripgrep'));

      if ((base === 'pip' || base === 'pip3') && isStandardOrBare) {
        const pySo = path.join(nativeDir, 'libt_python3.so');
        if (fs.existsSync(pySo)) {
          return { file: pySo, prefixArgs: ['-m', 'pip'] };
        }
      }

      const mappedName = candidateMap[base];
      if (!mappedName) return null;
      if (isStandardOrBare) {
        const full = path.join(nativeDir, mappedName);
        if (fs.existsSync(full)) return full;
      }
      return null;
    }

    function detectVenvRootFromExecutable(execPath) {
      if (typeof execPath !== 'string' || !execPath) return null;
      try {
        const binDir = path.dirname(execPath);
        if (path.basename(binDir) !== 'bin') return null;
        const candRoot = path.dirname(binDir);
        if (fs.existsSync(path.join(candRoot, 'pyvenv.cfg'))) {
          return candRoot;
        }
      } catch (_) {}
      return null;
    }

    function injectShellEnvForDashC(args, envObj) {
      if (!Array.isArray(args)) return args;
      const envMap = envObj || process.env;
      const home = envMap.HOME || process.env.HOME;
      if (!home) return args;
      const envScript = path.join(home, '.vscodium-env.sh');
      if (!fs.existsSync(envScript)) return args;
      const out = args.slice();
      for (let i = 0; i < out.length - 1; i++) {
        if (out[i] === '-c' && typeof out[i + 1] === 'string' && !out[i + 1].includes('.vscodium-env.sh')) {
          out[i + 1] = '. "$HOME/.vscodium-env.sh" 2>/dev/null; ' + out[i + 1];
          break;
        }
      }
      return out;
    }

    function resolveShebangInterpreter(interp, currentScriptPath, envObj) {
      const interpBase = path.basename(interp);
      if (interpBase === 'node' || interpBase === 'nodejs') {
        return { file: process.execPath, prefixArgs: [] };
      }
      if (interpBase === 'sh' || interpBase === 'bash' || interpBase === 'ash' || interpBase === 'dash') {
        return { file: resolveAndroidShell(interpBase), prefixArgs: [] };
      }
      const mapped = mapBundledBinary(interp, envObj) || mapBundledBinary(interpBase, envObj);
      if (mapped && typeof mapped === 'object' && mapped.file && fs.existsSync(mapped.file)) {
        return mapped;
      }
      if (typeof mapped === 'string' && fs.existsSync(mapped)) {
        return { file: mapped, prefixArgs: [] };
      }
      if (path.isAbsolute(interp) && fs.existsSync(interp)) {
        return { file: interp, prefixArgs: [] };
      }
      const rel = path.resolve(path.dirname(currentScriptPath), interp);
      if (fs.existsSync(rel)) {
        return { file: rel, prefixArgs: [] };
      }
      const pathStr = (envObj && envObj.PATH) || process.env.PATH || '';
      for (const dir of pathStr.split(path.delimiter)) {
        if (!dir) continue;
        const cand = path.join(dir, interpBase);
        if (fs.existsSync(cand)) {
          return { file: cand, prefixArgs: [] };
        }
      }
      return null;
    }

    const PET_SHIM_SCRIPT = [
      "'use strict';",
      "const fs = require('fs');",
      "const path = require('path');",
      "const cp = require('child_process');",
      "const args = process.argv.slice(1);",
      "let configuredWorkspaces = [];",
      "let configuredEnvDirs = [];",
      "const versionCache = new Map();",
      "function readPyvenvCfg(venvRoot) {",
      "  try {",
      "    const cfgPath = path.join(venvRoot, 'pyvenv.cfg');",
      "    if (!fs.existsSync(cfgPath)) return null;",
      "    const out = {};",
      "    for (const line of fs.readFileSync(cfgPath, 'utf8').split(/\\r?\\n/)) {",
      "      const idx = line.indexOf('=');",
      "      if (idx > 0) out[line.slice(0, idx).trim().toLowerCase()] = line.slice(idx + 1).trim();",
      "    }",
      "    return out;",
      "  } catch (_) { return null; }",
      "}",
      "function queryPythonMeta(exePath) {",
      "  const key = exePath;",
      "  if (versionCache.has(key)) return versionCache.get(key);",
      "  let version = '3.14.10';",
      "  let prefix = path.dirname(path.dirname(exePath));",
      "  const cfg = readPyvenvCfg(prefix);",
      "  if (cfg && (cfg.version_info || cfg.version)) {",
      "    const m = String(cfg.version_info || cfg.version).match(/(\\d+\\.\\d+\\.\\d+)/);",
      "    if (m) version = m[1];",
      "    const res = { version, prefix };",
      "    versionCache.set(key, res);",
      "    return res;",
      "  }",
      "  try {",
      "    const raw = cp.execFileSync(exePath, ['-c', 'import sys;print(f\"{sys.version_info[0]}.{sys.version_info[1]}.{sys.version_info[2]}|{sys.prefix}\")'], { timeout: 2500, encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] }).trim();",
      "    const parts = raw.split('|');",
      "    if (parts[0] && /^\\d+\\.\\d+\\.\\d+/.test(parts[0])) version = parts[0];",
      "    if (parts[1]) prefix = parts[1];",
      "  } catch (_) {",
      "    if (process.env.VSCODIUM_TOOLS_DIR && (exePath.includes('libt_python3.so') || exePath.startsWith(process.env.VSCODIUM_TOOLS_BIN || '\\0'))) {",
      "      prefix = process.env.VSCODIUM_TOOLS_DIR;",
      "    }",
      "  }",
      "  const res = { version, prefix };",
      "  versionCache.set(key, res);",
      "  return res;",
      "}",
      "function makeEnvEntry(exePath, isVenv, projectDir) {",
      "  const meta = queryPythonMeta(exePath);",
      "  const prefix = isVenv ? path.dirname(path.dirname(exePath)) : meta.prefix;",
      "  const symlinks = [exePath];",
      "  try {",
      "    const dir = path.dirname(exePath);",
      "    for (const alias of ['python', 'python3', 'python3.14']) {",
      "      const cand = path.join(dir, alias);",
      "      if (cand !== exePath && fs.existsSync(cand)) symlinks.push(cand);",
      "    }",
      "  } catch (_) {}",
      "  const name = isVenv ? path.basename(prefix) : ('Python ' + meta.version);",
      "  const entry = {",
      "    executable: exePath,",
      "    kind: isVenv ? 'Venv' : 'LinuxGlobal',",
      "    prefix: prefix,",
      "    version: meta.version,",
      "    arch: 'x64',",
      "    name: name,",
      "    displayName: isVenv ? (name + ' (' + meta.version + ')') : ('Python ' + meta.version),",
      "    symlinks: symlinks",
      "  };",
      "  if (isVenv && projectDir) entry.project = projectDir;",
      "  return entry;",
      "}",
      "function discoverEnvs(extraSearchPaths) {",
      "  const envs = [];",
      "  const seenKeys = new Set();",
      "  function addCandidate(exePath, projectDir) {",
      "    if (!exePath || typeof exePath !== 'string') return;",
      "    try { if (!fs.existsSync(exePath)) return; } catch (_) { return; }",
      "    const venvRoot = path.basename(path.dirname(exePath)) === 'bin' ? path.dirname(path.dirname(exePath)) : null;",
      "    const isVenv = !!(venvRoot && fs.existsSync(path.join(venvRoot, 'pyvenv.cfg')));",
      "    let realKey = exePath;",
      "    try { realKey = isVenv ? ('venv:' + path.resolve(venvRoot)) : ('global:' + fs.realpathSync(exePath)); } catch (_) {}",
      "    if (seenKeys.has(realKey)) return;",
      "    seenKeys.add(realKey);",
      "    envs.push(makeEnvEntry(exePath, isVenv, projectDir || (isVenv ? path.dirname(venvRoot) : null)));",
      "  }",
      "  function scanVenvParent(parentDir, isProject) {",
      "    if (!parentDir) return;",
      "    for (const sub of ['.venv', 'venv', 'env', '.env']) {",
      "      const root = path.join(parentDir, sub);",
      "      if (!fs.existsSync(path.join(root, 'pyvenv.cfg'))) continue;",
      "      for (const pyName of ['python3', 'python', 'python3.14']) {",
      "        const cand = path.join(root, 'bin', pyName);",
      "        if (fs.existsSync(cand)) { addCandidate(cand, isProject ? parentDir : null); break; }",
      "      }",
      "    }",
      "  }",
      "  if (process.env.VIRTUAL_ENV) {",
      "    for (const pyName of ['python3', 'python', 'python3.14']) {",
      "      addCandidate(path.join(process.env.VIRTUAL_ENV, 'bin', pyName), null);",
      "    }",
      "  }",
      "  const wsDirs = [].concat(configuredWorkspaces, extraSearchPaths || [], process.env.VSCODIUM_APP_WORKSPACE_DIR ? [process.env.VSCODIUM_APP_WORKSPACE_DIR] : []);",
      "  for (const ws of wsDirs) scanVenvParent(ws, true);",
      "  for (const ed of configuredEnvDirs) {",
      "    if (ed && fs.existsSync(path.join(ed, 'pyvenv.cfg'))) {",
      "      for (const pyName of ['python3', 'python']) addCandidate(path.join(ed, 'bin', pyName), null);",
      "    } else { scanVenvParent(ed, false); }",
      "  }",
      "  if (process.env.HOME) scanVenvParent(process.env.HOME, false);",
      "  if (process.env.UV_PYTHON) addCandidate(process.env.UV_PYTHON, null);",
      "  if (process.env.VSCODIUM_TOOLS_BIN) {",
      "    for (const pyName of ['python3', 'python3.14', 'python']) addCandidate(path.join(process.env.VSCODIUM_TOOLS_BIN, pyName), null);",
      "  }",
      "  if (process.env.VSCODIUM_NATIVE_LIB_DIR) addCandidate(path.join(process.env.VSCODIUM_NATIVE_LIB_DIR, 'libt_python3.so'), null);",
      "  return envs;",
      "}",
      "if (args.includes('--version') || args.includes('-V')) {",
      "  process.stdout.write('pet 0.1.0\\n');",
      "  process.exit(0);",
      "}",
      "if (args[0] === 'find') {",
      "  const envs = discoverEnvs(args.slice(1).filter((a) => !a.startsWith('-')));",
      "  process.stdout.write((args.includes('--json') ? JSON.stringify(envs) : envs.map((e) => e.executable).join('\\n')) + '\\n');",
      "  process.exit(0);",
      "}",
      "function writeRpc(obj) {",
      "  const json = JSON.stringify(obj);",
      "  const byteLen = Buffer.byteLength(json, 'utf8');",
      "  process.stdout.write('Content-Length: ' + byteLen + '\\r\\n\\r\\n' + json);",
      "}",
      "let inBuf = Buffer.alloc(0);",
      "function handleRpc(msg) {",
      "  if (!msg || typeof msg !== 'object') return;",
      "  const id = msg.id;",
      "  const method = msg.method;",
      "  const params = msg.params || {};",
      "  if (method === 'configure') {",
      "    if (Array.isArray(params.workspaceDirectories)) configuredWorkspaces = params.workspaceDirectories.filter((s) => typeof s === 'string');",
      "    if (Array.isArray(params.environmentDirectories)) configuredEnvDirs = params.environmentDirectories.filter((s) => typeof s === 'string');",
      "    if (id !== undefined) writeRpc({ jsonrpc: '2.0', id, result: {} });",
      "    return;",
      "  }",
      "  if (method === 'refresh') {",
      "    const t0 = Date.now();",
      "    const extra = Array.isArray(params.searchPaths) ? params.searchPaths : [];",
      "    const envs = discoverEnvs(extra);",
      "    for (const env of envs) writeRpc({ jsonrpc: '2.0', method: 'environment', params: env });",
      "    if (id !== undefined) writeRpc({ jsonrpc: '2.0', id, result: { duration: Date.now() - t0 } });",
      "    return;",
      "  }",
      "  if (method === 'resolve') {",
      "    const target = typeof params.executable === 'string' ? params.executable : '';",
      "    const envs = discoverEnvs([]);",
      "    let found = envs.find((e) => e.executable === target || (Array.isArray(e.symlinks) && e.symlinks.includes(target))) || null;",
      "    if (!found && target && fs.existsSync(target)) {",
      "      const vr = path.basename(path.dirname(target)) === 'bin' ? path.dirname(path.dirname(target)) : null;",
      "      found = makeEnvEntry(target, !!(vr && fs.existsSync(path.join(vr, 'pyvenv.cfg'))), null);",
      "    }",
      "    if (id !== undefined) writeRpc({ jsonrpc: '2.0', id, result: found });",
      "    return;",
      "  }",
      "  if (method === 'clear') {",
      "    versionCache.clear();",
      "    if (id !== undefined) writeRpc({ jsonrpc: '2.0', id, result: {} });",
      "    return;",
      "  }",
      "  if (id !== undefined) writeRpc({ jsonrpc: '2.0', id, result: {} });",
      "}",
      "process.stdin.on('data', function(chunk) {",
      "  inBuf = Buffer.concat([inBuf, Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk)]);",
      "  while (true) {",
      "    let sepIdx = inBuf.indexOf('\\r\\n\\r\\n');",
      "    let sepLen = 4;",
      "    if (sepIdx === -1) { sepIdx = inBuf.indexOf('\\n\\n'); sepLen = 2; }",
      "    if (sepIdx === -1) break;",
      "    const hdr = inBuf.slice(0, sepIdx).toString('ascii');",
      "    const m = hdr.match(/Content-Length:\\s*(\\d+)/i);",
      "    if (!m) { inBuf = inBuf.slice(sepIdx + sepLen); continue; }",
      "    const contentLen = parseInt(m[1], 10);",
      "    const bodyStart = sepIdx + sepLen;",
      "    if (inBuf.length < bodyStart + contentLen) break;",
      "    const bodyStr = inBuf.slice(bodyStart, bodyStart + contentLen).toString('utf8');",
      "    inBuf = inBuf.slice(bodyStart + contentLen);",
      "    try { handleRpc(JSON.parse(bodyStr)); } catch (_) {}",
      "  }",
      "});",
      "process.stdin.resume();"
    ].join('\n');

    function shouldInterceptPet(origFile, envObj) {
      if (!origFile || typeof origFile !== 'string') return false;
      if (path.basename(origFile) !== 'pet') return false;
      return origFile.includes('python-env-tools') || isAppDataPath(origFile, envObj) || !isUsableExecutable(origFile);
    }

    function buildPetShimInvocation(origFile, origArgs, envObj) {
      if (!shouldInterceptPet(origFile, envObj)) return null;
      return {
        file: process.execPath,
        args: ['-e', PET_SHIM_SCRIPT, '--'].concat(Array.isArray(origArgs) ? origArgs : [])
      };
    }

    const BROWSER_OPENERS = new Set(['xdg-open', 'x-www-browser', 'sensible-browser', 'gnome-open', 'kde-open', 'gio']);

    function resolveXdgOpenUrl(file, args) {
      if (!file || typeof file !== 'string') return null;
      if (!BROWSER_OPENERS.has(path.basename(file))) return null;
      const list = Array.isArray(args) ? args : [];
      for (const a of list) {
        if (typeof a !== 'string') continue;
        const trimmed = a.trim();
        if (!trimmed || trimmed.startsWith('-') || trimmed === 'open') continue;
        try {
          const u = new URL(trimmed);
          if (u.protocol === 'http:' || u.protocol === 'https:') {
            return u.toString();
          }
        } catch (_) {}
      }
      return null;
    }

    function emitOpenUrlIpc(url, envObj) {
      const ipcDir = (envObj && envObj.VSCODIUM_IPC_DIR) || process.env.VSCODIUM_IPC_DIR;
      if (!ipcDir || !url) return false;
      try {
        if (!fs.existsSync(ipcDir)) fs.mkdirSync(ipcDir, { recursive: true });
        const reqPath = path.join(ipcDir, 'open-url.req');
        const tmpPath = path.join(ipcDir, 'open-url.req.tmp');
        const payload = JSON.stringify({
          id: Date.now() + '_' + Math.random().toString(16).slice(2, 10),
          action: 'openUrl',
          url: url
        });
        fs.writeFileSync(tmpPath, payload, 'utf8');
        fs.renameSync(tmpPath, reqPath);
        return true;
      } catch (_) {
        return false;
      }
    }

    function resolveSpawnInvocation(file, args, options) {
      const origFile = typeof file === 'string' ? file : '';
      let nextFile = origFile;
      let nextArgs = Array.isArray(args) ? args.slice() : [];
      const nextOpts = options && typeof options === 'object' ? Object.assign({}, options) : {};
      nextOpts.env = enrichChildEnv(nextOpts.env);
      let diag = null;

      // Unwrap `/usr/bin/env` invocations so child command gets tool mapping, venv env, and H1/H2 trampolines
      if ((origFile === '/usr/bin/env' || origFile === '/bin/env' || (origFile === 'env' && !fs.existsSync(origFile))) &&
          nextArgs.length > 0) {
        let idx = 0;
        if (nextArgs[idx] === '-S') idx++;
        while (idx < nextArgs.length && /^[A-Za-z_][A-Za-z0-9_]*=/.test(nextArgs[idx])) {
          const eq = nextArgs[idx].indexOf('=');
          nextOpts.env[nextArgs[idx].slice(0, eq)] = nextArgs[idx].slice(eq + 1);
          idx++;
        }
        if (idx < nextArgs.length) {
          return resolveSpawnInvocation(nextArgs[idx], nextArgs.slice(idx + 1), nextOpts);
        }
      }

      if (nextOpts.shell === true) {
        nextOpts.shell = resolveAndroidShell('sh');
      } else if (typeof nextOpts.shell === 'string') {
        nextOpts.shell = resolveAndroidShell(nextOpts.shell);
      }

      const petShim = buildPetShimInvocation(origFile, nextArgs, nextOpts.env);
      if (petShim) {
        return { file: petShim.file, args: petShim.args, options: nextOpts, diag: null };
      }

      const openUrlTarget = resolveXdgOpenUrl(origFile, nextArgs);
      if (openUrlTarget) {
        emitOpenUrlIpc(openUrlTarget, nextOpts.env);
        return { file: process.execPath, args: ['-e', ''], options: nextOpts, diag: null };
      }

      if (!nextOpts.shell && origFile) {
        const mapped = mapBundledBinary(origFile, nextOpts.env);
        if (mapped && typeof mapped === 'object' && mapped.file) {
          nextFile = mapped.file;
          if (Array.isArray(mapped.prefixArgs) && mapped.prefixArgs.length > 0) {
            nextArgs = mapped.prefixArgs.concat(nextArgs);
          }
        } else if (typeof mapped === 'string' && mapped) {
          nextFile = mapped;
          if (mapped.endsWith('libt_curl.so') && nextOpts.env.VSCODIUM_DNS_SERVERS && !nextArgs.includes('--dns-servers')) {
            nextArgs = ['--dns-servers', nextOpts.env.VSCODIUM_DNS_SERVERS, '--connect-timeout', '15'].concat(nextArgs);
          }
        } else if (origFile.includes('/') || path.isAbsolute(origFile)) {
          let curFile = path.isAbsolute(origFile)
            ? origFile
            : path.resolve(nextOpts.cwd || process.cwd(), origFile);
          const venvRoot = detectVenvRootFromExecutable(curFile);
          if (venvRoot && !nextOpts.env.VIRTUAL_ENV) {
            nextOpts.env.VIRTUAL_ENV = venvRoot;
          }
          let hadExecBit = true;
          for (let depth = 0; depth < 4; depth++) {
            const info = inspectBinaryFile(curFile);
            if (!info) break;
            if (depth === 0) hadExecBit = (info.mode & 0o111) !== 0;
            ensureSafeExecutableMode(info.realPath || curFile, info.mode);
            if (info.kind === 'shebang' && info.interp) {
              const resolvedInterp = resolveShebangInterpreter(info.interp, curFile, nextOpts.env);
              if (!resolvedInterp || !resolvedInterp.file) break;
              const extra = Array.isArray(info.interpArgs) ? info.interpArgs : (info.interpArg ? [info.interpArg] : []);
              const prefix = Array.isArray(resolvedInterp.prefixArgs) ? resolvedInterp.prefixArgs : [];
              nextArgs = prefix.concat(extra, [curFile], nextArgs);
              nextFile = resolvedInterp.file;
              curFile = resolvedInterp.file;
              if (curFile === process.execPath) {
                break;
              }
              continue;
            }
            if (info.kind === 'pe' || info.kind === 'macho') {
              const blockInfo = classifyNativeBinaryCompat(info, curFile, nextOpts.env);
              diag = {
                kind: info.kind,
                origFile: curFile,
                hadExecBit,
                blocked: !!blockInfo,
                blockInfo: blockInfo || null,
                trampoline: null,
                trampolineTarget: null
              };
              break;
            }
            if (info.kind === 'elf' && info.elf) {
              const realTarget = info.realPath || curFile;
              if (realTarget !== curFile && !isAppDataPath(realTarget, nextOpts.env)) {
                nextFile = realTarget;
                if (nextOpts.env.VIRTUAL_ENV && !nextOpts.argv0 && /[\/\\]python(?:\d+(?:\.\d+)*)?$/.test(curFile)) {
                  nextOpts.argv0 = curFile;
                }
              }
              const blockInfo = classifyNativeBinaryCompat(info, curFile, nextOpts.env);
              diag = {
                kind: 'elf',
                origFile: curFile,
                hadExecBit,
                elf: info.elf,
                blocked: !!blockInfo,
                blockInfo: blockInfo || null,
                trampoline: null,
                trampolineTarget: null
              };
              if (!blockInfo && isAppDataPath(realTarget, nextOpts.env)) {
                if (isGlibcInterp(info.elf.interp)) {
                  const { glibcLd, glibcLibDir } = resolveGlibcTrampolinePaths(nextOpts.env);
                  if (glibcLd) {
                    const ldArgs = ['--inhibit-cache'];
                    if (glibcLibDir) {
                      ldArgs.push('--library-path', glibcLibDir);
                    }
                    ldArgs.push('--argv0', curFile, realTarget);
                    nextFile = glibcLd;
                    nextArgs = ldArgs.concat(nextArgs);
                    diag.trampoline = 'glibc-ld';
                    diag.trampolineTarget = glibcLd;
                    diag.glibcLibDir = glibcLibDir;
                    logTrampolineOnce(curFile, 'glibc-ld', nextFile, nextArgs);
                  }
                } else if (info.elf.interp === '/system/bin/linker64' || info.elf.interp === null) {
                  const linker64 = resolveLinker64Path(nextOpts.env);
                  if (linker64) {
                    nextFile = linker64;
                    nextArgs = [realTarget].concat(nextArgs);
                    diag.trampoline = info.elf.interp ? 'bionic-linker64' : 'static-linker64';
                    diag.trampolineTarget = linker64;
                    logTrampolineOnce(curFile, diag.trampoline, nextFile, nextArgs);
                  }
                }
              }
            }
            break;
          }
        }
      }

      const fileBase = path.basename(nextFile);
      if (fileBase === 'sh' || fileBase === 'bash' || fileBase === 'libt_bash.so' || nextFile === ANDROID_SHELL) {
        nextArgs = injectShellEnvForDashC(nextArgs, nextOpts.env);
      }

      return { file: nextFile, args: nextArgs, options: nextOpts, diag };
    }

    function enrichSpawnError(err, diag, origFile) {
      if (!err || typeof err !== 'object') return err;
      const code = err.code;
      const errno = err.errno;
      if (code !== 'EACCES' && errno !== -13 && code !== 'ENOENT' && code !== 'ENOEXEC') return err;
      const targetPath = (diag && diag.origFile) || err.path || origFile || '';
      if (diag && diag.blocked && diag.blockInfo) {
        return err;
      }
      if (!diag || diag.kind !== 'elf') return err;

      const reasons = [];
      if (diag.trampoline) {
        reasons.push('trampoline=' + diag.trampoline + ' via ' + diag.trampolineTarget + ' failed with ' + (code || errno));
      }
      if ((code === 'EACCES' || errno === -13) && isAppDataPath(targetPath)) {
        reasons.push('Android (targetSdk 34) SELinux app_data_file W^X restricts execve/mmap(PROT_EXEC) on writable app data');
      }
      if (diag.elf) {
        const archLabel = diag.elf.arch || elfMachineName(diag.elf.machine, diag.elf.eiClass);
        if (diag.elf.eiData !== 1 || diag.elf.eiClass !== 2 || diag.elf.machine !== 183) {
          reasons.push('wrong binary architecture ' + archLabel + ' (device requires aarch64)');
        } else if (diag.elf.interp === null && diag.elf.eType === 2) {
          reasons.push('static ET_EXEC ELF cannot be relocated by Bionic linker64 when direct app_data_file execve is blocked');
        } else if (isMuslInterp(diag.elf.interp)) {
          reasons.push('binary uses musl dynamic loader ' + diag.elf.interp + ' (libc=musl, arch=' + archLabel + '), which is not supported on Android');
        } else if (isGlibcInterp(diag.elf.interp) && !diag.trampoline) {
          reasons.push('glibc binary (arch=' + archLabel + ', PT_INTERP=' + diag.elf.interp + ') lacked libg_ld.so trampoline');
        } else if (diag.elf.interp && diag.elf.interp !== '/system/bin/linker64' && !diag.trampoline) {
          reasons.push('binary requires unsupported dynamic loader ' + diag.elf.interp + ' (arch=' + archLabel + ')');
        }
      }
      if (!diag.hadExecBit) {
        reasons.push('extracted file lacked +x mode (repaired to 0755)');
      }
      if (reasons.length > 0 && !String(err.message || '').includes('SELinux')) {
        err.message = String(err.message || (code + ' ' + targetPath)) +
          ' — Root cause: ' + reasons.join('; ') + '. Supported binaries: ' + SUPPORTED_NATIVES_SUMMARY + '.';
        if (typeof console !== 'undefined' && console.error) {
          console.error('[platform-shim] Native spawn failed (' + code + '): ' + targetPath + ' | ' + reasons.join('; '));
        }
      }
      return err;
    }

    function attachTrampolineDiagnostics(child, diag, origFile) {
      if (!child || !diag) return child;
      if (typeof child.emit === 'function') {
        const origEmit = child.emit;
        child.emit = function patchedEmit(evName, arg0) {
          if (evName === 'error' && arg0) {
            arg0 = enrichSpawnError(arg0, diag, origFile);
          } else if (evName === 'exit' && typeof arg0 === 'number' && arg0 !== 0 && diag.trampoline) {
            if (typeof console !== 'undefined' && console.error) {
              console.error(
                '[platform-shim] Trampoline[' + diag.trampoline + '] exited with code ' + arg0 +
                ' for ' + diag.origFile + ' (interp=' + (diag.elf && diag.elf.interp) + ', eType=' + (diag.elf && diag.elf.eType) + ')'
              );
            }
          }
          return origEmit.apply(this, arguments);
        };
      }
      return child;
    }

    function createBlockedChildEmitter(blockErr, invokeCallback) {
      const EventEmitter = require('events').EventEmitter;
      const emitter = new EventEmitter();
      emitter.pid = undefined;
      emitter.killed = false;
      emitter.exitCode = null;
      emitter.signalCode = null;
      emitter.stdin = null;
      emitter.stdout = null;
      emitter.stderr = null;
      emitter.kill = function() { return false; };
      emitter.ref = function() { return emitter; };
      emitter.unref = function() { return emitter; };
      process.nextTick(function() {
        if (typeof invokeCallback === 'function') {
          invokeCallback(blockErr, '', '');
          if (emitter.listenerCount('error') > 0) {
            emitter.emit('error', blockErr);
          }
        } else {
          emitter.emit('error', blockErr);
        }
      });
      return emitter;
    }

    function translateShellCommandString(command, options) {
      if (typeof command !== 'string') return command;
      const trimmed = command.trim();
      if (!trimmed) return command;
      const quoteSh = function(s) {
        return "'" + String(s).replace(/'/g, "'\"'\"'") + "'";
      };

      const envObj = (options && options.env) || process.env;
      const xdgShellMatch = trimmed.match(/^(?:nohup\s+)?(?:\/usr\/(?:local\/)?bin\/)?(?:xdg-open|x-www-browser|sensible-browser|gnome-open|kde-open|gio\s+open)\s+(?:--?[^\s]+\s+)*(['"]?)(https?:\/\/[^\s'"]+)\1(?:\s*&|\s*>.*)*$/);
      if (xdgShellMatch) {
        emitOpenUrlIpc(xdgShellMatch[2], envObj);
        return ':';
      }
      const generalOpenMatch = trimmed.match(/(?:xdg-open|x-www-browser|sensible-browser|gnome-open|kde-open|gio\s+open)\s+(?:--?[^\s]+\s+)*(['"]?)(https?:\/\/[^\s'"]+)\1/);
      if (generalOpenMatch) {
        emitOpenUrlIpc(generalOpenMatch[2], envObj);
        return ':';
      }

      // Case 1: simple single binary invocation (no shell metacharacters) requiring H1/H2 trampoline
      if (!/[|;&><$`"'\\()\n\r]/.test(trimmed)) {
        const parts = trimmed.split(/\s+/);
        if (parts[0] && (parts[0].startsWith('/') || parts[0].includes('/'))) {
          const res = resolveSpawnInvocation(parts[0], parts.slice(1), Object.assign({}, options || {}, { shell: false }));
          if (res.diag && res.diag.trampoline) {
            return [res.file].concat(res.args).map(quoteSh).join(' ');
          }
        }
      }

      // Case 2: translate unquoted standard FHS paths (/bin/sh, /bin/bash, /usr/bin/python*, /usr/bin/env, etc.)
      let out = '';
      let inSingle = false;
      let inDouble = false;
      let escaped = false;
      const resolvedSh = resolveAndroidShell('sh');
      const resolvedBash = resolveAndroidShell('bash');
      const replacementTable = [
        ['/usr/bin/bash', resolvedBash],
        ['/bin/bash', resolvedBash],
        ['/usr/bin/sh', resolvedSh],
        ['/bin/sh', resolvedSh]
      ];
      for (const tool of ['python3.14', 'python3', 'python', 'pip3', 'pip', 'curl', 'git', 'uv', 'uvx']) {
        const mapped = mapBundledBinary('/usr/bin/' + tool, envObj);
        if (typeof mapped === 'string' && mapped) {
          replacementTable.push(['/usr/bin/' + tool, mapped]);
          replacementTable.push(['/usr/local/bin/' + tool, mapped]);
        } else if (mapped && typeof mapped === 'object' && mapped.file) {
          const cmd = quoteSh(mapped.file) + (Array.isArray(mapped.prefixArgs) && mapped.prefixArgs.length
            ? ' ' + mapped.prefixArgs.map(quoteSh).join(' ')
            : '');
          replacementTable.push(['/usr/bin/' + tool, cmd, true]);
          replacementTable.push(['/usr/local/bin/' + tool, cmd, true]);
        }
      }

      let i = 0;
      while (i < command.length) {
        const ch = command[i];
        if (escaped) {
          out += ch;
          escaped = false;
          i++;
          continue;
        }
        if (ch === '\\' && !inSingle) {
          out += ch;
          escaped = true;
          i++;
          continue;
        }
        if (ch === "'" && !inDouble) {
          inSingle = !inSingle;
          out += ch;
          i++;
          continue;
        }
        if (ch === '"' && !inSingle) {
          inDouble = !inDouble;
          out += ch;
          i++;
          continue;
        }
        if (!inSingle && !inDouble && (i === 0 || /[\s;|&(]/.test(command[i - 1]))) {
          if (command.startsWith('/usr/bin/env ', i) || command.startsWith('/bin/env ', i)) {
            const skipLen = command.startsWith('/usr/bin/env ', i) ? 13 : 9;
            i += skipLen;
            continue;
          }
          let matched = false;
          for (const entry of replacementTable) {
            const srcPath = entry[0];
            if (command.startsWith(srcPath, i)) {
              const after = command[i + srcPath.length];
              if (after === undefined || /[\s;|&)]/.test(after)) {
                out += entry[2] ? entry[1] : quoteSh(entry[1]);
                i += srcPath.length;
                matched = true;
                break;
              }
            }
          }
          if (matched) continue;
        }
        out += ch;
        i++;
      }

      const home = envObj.HOME || process.env.HOME;
      if (home && !out.includes('.vscodium-env.sh') && fs.existsSync(path.join(home, '.vscodium-env.sh'))) {
        out = '. "$HOME/.vscodium-env.sh" 2>/dev/null; ' + out;
      }
      return out;
    }

    if (!childProcess.__vscodiumSpawnPatched) {
      const origSpawn = childProcess.spawn;
      const origExecFile = childProcess.execFile;
      const origSpawnSync = childProcess.spawnSync;
      const origExecFileSync = childProcess.execFileSync;
      const origExec = childProcess.exec;
      const origExecSync = childProcess.execSync;

      childProcess.spawn = function patchedSpawn(file, args, options) {
        let resolvedArgs = args;
        let resolvedOptions = options;
        if (!Array.isArray(args)) {
          resolvedOptions = args;
          resolvedArgs = [];
        }
        const res = resolveSpawnInvocation(file, resolvedArgs, resolvedOptions);
        if (res.diag && res.diag.blocked && res.diag.blockInfo) {
          const blockErr = buildNativeBlockError(res.diag.blockInfo);
          emitNativeExecErrorIpc(res.diag.blockInfo, res.options && res.options.env);
          if (typeof console !== 'undefined' && console.error) {
            console.error('[platform-shim] Blocked incompatible native spawn: ' + blockErr.message);
          }
          return createBlockedChildEmitter(blockErr, null);
        }
        const child = origSpawn.call(this, res.file, res.args, res.options);
        if (child && typeof child.on === 'function') {
          child.on('error', function(err) {
            inspectCommandMissingDep(err, file, resolvedArgs, '', res.options && res.options.env);
          });
          if (child.stderr && typeof child.stderr.on === 'function') {
            child.stderr.on('data', function(chunk) {
              const s = chunk ? chunk.toString('utf8') : '';
              if (s.includes('No module named') || s.includes('Cannot find module')) {
                inspectCommandMissingDep(null, file, resolvedArgs, s, res.options && res.options.env);
              }
            });
          }
        }
        return attachTrampolineDiagnostics(child, res.diag, file);
      };

      childProcess.execFile = function patchedExecFile(file, args, options, callback) {
        let a = args;
        let o = options;
        let cb = callback;
        if (typeof a === 'function') {
          cb = a;
          o = undefined;
          a = [];
        } else if (!Array.isArray(a)) {
          cb = typeof o === 'function' ? o : undefined;
          o = a;
          a = [];
        } else if (typeof o === 'function') {
          cb = o;
          o = undefined;
        }
        const res = resolveSpawnInvocation(file, a, o);
        if (res.diag && res.diag.blocked && res.diag.blockInfo) {
          const blockErr = buildNativeBlockError(res.diag.blockInfo);
          emitNativeExecErrorIpc(res.diag.blockInfo, res.options && res.options.env);
          if (typeof console !== 'undefined' && console.error) {
            console.error('[platform-shim] Blocked incompatible native execFile: ' + blockErr.message);
          }
          return createBlockedChildEmitter(blockErr, typeof cb === 'function' ? cb : null);
        }
        const wrappedCb = typeof cb === 'function'
          ? function(err, stdout, stderr) {
              if (err && res.diag) err = enrichSpawnError(err, res.diag, file);
              if (err || stderr) {
                inspectCommandMissingDep(err, file, a, stderr ? String(stderr) : '', res.options && res.options.env);
              }
              return cb.call(this, err, stdout, stderr);
            }
          : undefined;
        const child = wrappedCb
          ? origExecFile.call(this, res.file, res.args, res.options, wrappedCb)
          : origExecFile.call(this, res.file, res.args, res.options);
        return attachTrampolineDiagnostics(child, res.diag, file);
      };

      childProcess.spawnSync = function patchedSpawnSync(file, args, options) {
        let a = args;
        let o = options;
        if (!Array.isArray(a)) {
          o = a;
          a = [];
        }
        const res = resolveSpawnInvocation(file, a, o);
        if (res.diag && res.diag.blocked && res.diag.blockInfo) {
          const blockErr = buildNativeBlockError(res.diag.blockInfo);
          emitNativeExecErrorIpc(res.diag.blockInfo, res.options && res.options.env);
          if (typeof console !== 'undefined' && console.error) {
            console.error('[platform-shim] Blocked incompatible native spawnSync: ' + blockErr.message);
          }
          return {
            status: null,
            signal: null,
            output: [null, null, null],
            pid: 0,
            stdout: Buffer.alloc(0),
            stderr: Buffer.alloc(0),
            error: blockErr
          };
        }
        const out = origSpawnSync.call(this, res.file, res.args, res.options);
        if (out && out.error && res.diag) {
          out.error = enrichSpawnError(out.error, res.diag, file);
        }
        if (out && (out.error || (out.stderr && out.stderr.length > 0))) {
          inspectCommandMissingDep(
            out.error,
            file,
            a,
            out.stderr ? out.stderr.toString('utf8') : '',
            res.options && res.options.env
          );
        }
        return out;
      };

      childProcess.execFileSync = function patchedExecFileSync(file, args, options) {
        let a = args;
        let o = options;
        if (!Array.isArray(a)) {
          o = a;
          a = [];
        }
        const res = resolveSpawnInvocation(file, a, o);
        if (res.diag && res.diag.blocked && res.diag.blockInfo) {
          const blockErr = buildNativeBlockError(res.diag.blockInfo);
          emitNativeExecErrorIpc(res.diag.blockInfo, res.options && res.options.env);
          if (typeof console !== 'undefined' && console.error) {
            console.error('[platform-shim] Blocked incompatible native execFileSync: ' + blockErr.message);
          }
          throw blockErr;
        }
        try {
          return origExecFileSync.call(this, res.file, res.args, res.options);
        } catch (err) {
          if (res.diag) enrichSpawnError(err, res.diag, file);
          inspectCommandMissingDep(
            err,
            file,
            a,
            err && err.stderr ? err.stderr.toString('utf8') : '',
            res.options && res.options.env
          );
          throw err;
        }
      };

      childProcess.exec = function patchedExec(command, options, callback) {
        let opts = options;
        let cb = callback;
        if (typeof opts === 'function') {
          cb = opts;
          opts = {};
        }
        const nextOpts = Object.assign({}, opts || {});
        nextOpts.env = enrichChildEnv(nextOpts.env);
        nextOpts.shell = nextOpts.shell ? resolveAndroidShell(String(nextOpts.shell)) : resolveAndroidShell('sh');
        const nextCmd = translateShellCommandString(command, nextOpts);
        return cb ? origExec.call(this, nextCmd, nextOpts, cb) : origExec.call(this, nextCmd, nextOpts);
      };

      childProcess.execSync = function patchedExecSync(command, options) {
        const nextOpts = Object.assign({}, options || {});
        nextOpts.env = enrichChildEnv(nextOpts.env);
        nextOpts.shell = nextOpts.shell ? resolveAndroidShell(String(nextOpts.shell)) : resolveAndroidShell('sh');
        const nextCmd = translateShellCommandString(command, nextOpts);
        return origExecSync.call(this, nextCmd, nextOpts);
      };

      Object.defineProperty(childProcess, '__vscodiumSpawnPatched', { value: true });
      Object.defineProperty(childProcess, '__vscodiumOrigExecFileSync', { value: origExecFileSync });
      if (typeof globalThis !== 'undefined') {
        globalThis.__vscodiumSpawnHelpers = {
          inspectBinaryFile,
          parseElfDiagnostic,
          classifyNativeBinaryCompat,
          buildNativeBlockError,
          emitNativeExecErrorIpc,
          emitMissingDepIpc,
          inspectCommandMissingDep,
          normalizeNodePackageName,
          compareDottedVersions,
          resolveSpawnInvocation,
          enrichSpawnError,
          enrichChildEnv,
          mapBundledBinary,
          isAppDataPath,
          isGlibcInterp,
          isMuslInterp,
          resolveGlibcTrampolinePaths,
          translateShellCommandString,
          rewriteSimpleExecCommand: translateShellCommandString,
          buildPetShimInvocation,
          resolveXdgOpenUrl,
          emitOpenUrlIpc
        };
      }
    }
  } catch (err) {
    if (typeof console !== 'undefined' && console.error) {
      console.error('[platform-shim] Warning: Could not patch child_process:', err);
    }
  }

  // 6. Intercept node-pty and native pty.node loader
  function findPtySoPath() {
    const explicit = process.env.VSCODIUM_PTY_SO;
    if (explicit && fs.existsSync(explicit)) {
      return explicit;
    }
    const ldPath = process.env.LD_LIBRARY_PATH || '';
    for (const dir of ldPath.split(path.delimiter)) {
      if (!dir) continue;
      const candidate = path.join(dir, 'libpty.so');
      if (fs.existsSync(candidate)) {
        return candidate;
      }
    }
    return null;
  }

  let cachedPtyExports = null;
  let loggedMissingPty = false;

  try {
    const Module = require('module');
    if (!Module.__vscodiumPtyLoadPatched) {
      const origLoad = Module._load;
      Module._load = function patchedModuleLoad(request, parent, isMain) {
        // Intercept native pty.node if requested
        if (typeof request === 'string' &&
            (request === 'pty.node' ||
             request.endsWith('/pty.node') ||
             request.endsWith('\\pty.node') ||
             request.includes('node-pty/build/Release/pty.node'))) {
          if (cachedPtyExports) {
            return cachedPtyExports;
          }
          const ptySoPath = findPtySoPath();
          if (ptySoPath) {
            try {
              const targetModule = { exports: {} };
              process.dlopen(targetModule, ptySoPath);
              cachedPtyExports = targetModule.exports;
              return cachedPtyExports;
            } catch (dlErr) {
              if (typeof console !== 'undefined' && console.error) {
                console.error('[platform-shim] Direct dlopen of libpty.so failed (' + ptySoPath + '):', dlErr);
              }
            }
          } else if (!loggedMissingPty) {
            loggedMissingPty = true;
            if (typeof console !== 'undefined' && console.error) {
              console.error('[platform-shim] libpty.so not found via VSCODIUM_PTY_SO or LD_LIBRARY_PATH; pty.node will likely fail to load.');
            }
          }
        }

        let exports;
        try {
          exports = origLoad.apply(this, arguments);
        } catch (loadErr) {
          if (loadErr && (loadErr.code === 'MODULE_NOT_FOUND' || loadErr.code === 'ERR_MODULE_NOT_FOUND') &&
              parent && typeof parent.filename === 'string' && isAppDataPath(parent.filename)) {
            const extId = extractExtensionIdFromPath(parent.filename);
            const pkgName = normalizeNodePackageName(request);
            if (extId && pkgName && !(Module.builtinModules && Module.builtinModules.includes(pkgName))) {
              emitMissingDepIpc('node', pkgName, { extensionId: extId, detail: String(loadErr.message || '') });
            }
          }
          throw loadErr;
        }

        if (typeof request === 'string' &&
            (request === 'node-pty' || request.endsWith('/node-pty') || request.endsWith('/node-pty/lib/index.js')) &&
            exports && typeof exports.spawn === 'function' && !exports.__vscodiumSpawnPatched) {
          const origSpawn = exports.spawn;
          const cpMod = require('child_process');
          const cpSync = cpMod.__vscodiumOrigExecFileSync || cpMod.execFileSync;
          const verifiedShellCache = new Map();

          function probeShellExecutable(shellPath, env) {
            if (verifiedShellCache.has(shellPath)) return verifiedShellCache.get(shellPath);
            let ok = false;
            try {
              const probeArgs = shellPath.endsWith('bash') || shellPath.endsWith('libt_bash.so')
                ? ['--noprofile', '--norc', '-c', 'exit 0']
                : ['-c', 'exit 0'];
              cpSync(shellPath, probeArgs, {
                env: env || process.env,
                timeout: 2000,
                stdio: ['ignore', 'ignore', 'pipe']
              });
              ok = true;
            } catch (probeErr) {
              const stderrMsg = probeErr && probeErr.stderr ? probeErr.stderr.toString().trim() : '';
              console.error('[platform-shim] Shell probe failed for ' + shellPath + ': ' + (probeErr && probeErr.message || probeErr) + (stderrMsg ? ' stderr=' + stderrMsg : ''));
            }
            verifiedShellCache.set(shellPath, ok);
            return ok;
          }

          exports.spawn = function patchedPtySpawn(file, args, opt) {
            const safeOpt = Object.assign({}, opt || {});
            safeOpt.env = enrichChildEnv(safeOpt.env);
            let safeFile = resolveAndroidShell(file);
            let safeArgs = Array.isArray(args) ? args.slice() : args;
            const hasCommandFlag = Array.isArray(safeArgs) && safeArgs.includes('-c');
            if (!probeShellExecutable(safeFile, safeOpt.env)) {
              const fallbackCandidates = [getBundledBashPath(), ANDROID_SHELL].filter(Boolean);
              let picked = false;
              for (const fb of fallbackCandidates) {
                if (fb !== safeFile && probeShellExecutable(fb, safeOpt.env)) {
                  console.warn('[platform-shim] Falling back terminal shell from ' + safeFile + ' to ' + fb);
                  safeFile = fb;
                  if (fb === ANDROID_SHELL && !hasCommandFlag) {
                    safeArgs = ['-i'];
                  }
                  picked = true;
                  break;
                }
              }
              if (!picked && fs.existsSync(ANDROID_SHELL)) {
                safeFile = ANDROID_SHELL;
                if (!hasCommandFlag) {
                  safeArgs = ['-i'];
                }
              }
            }
            if (safeOpt.env) {
              safeOpt.env.SHELL = safeFile;
              if (!safeOpt.env.CURL_HOME && (safeOpt.env.HOME || process.env.HOME)) {
                safeOpt.env.CURL_HOME = safeOpt.env.HOME || process.env.HOME;
              }
              if (!safeOpt.env.VSCODIUM_DNS_SERVERS && process.env.VSCODIUM_DNS_SERVERS) {
                safeOpt.env.VSCODIUM_DNS_SERVERS = process.env.VSCODIUM_DNS_SERVERS;
              }
            }
            if (hasCommandFlag) {
              try {
                const envMap = safeOpt.env || process.env;
                const home = envMap.HOME || process.env.HOME;
                if (home && fs.existsSync(path.join(home, '.vscodium-env.sh'))) {
                  const nextArgs = safeArgs.slice();
                  for (let i = 0; i < nextArgs.length - 1; i++) {
                    if (nextArgs[i] === '-c' && typeof nextArgs[i + 1] === 'string' && !nextArgs[i + 1].includes('.vscodium-env.sh')) {
                      nextArgs[i + 1] = '. "$HOME/.vscodium-env.sh" 2>/dev/null; ' + nextArgs[i + 1];
                      break;
                    }
                  }
                  safeArgs = nextArgs;
                }
              } catch (_) {}
            }
            const ptyProc = origSpawn.call(this, safeFile, safeArgs, safeOpt);
            if (ptyProc && typeof ptyProc.onExit === 'function') {
              ptyProc.onExit(function(ev) {
                if (ev && typeof ev.exitCode === 'number' && ev.exitCode !== 0) {
                  console.error('[platform-shim] Terminal PTY exited non-zero shell=' + safeFile + ' args=' + JSON.stringify(safeArgs || []) + ' exitCode=' + ev.exitCode + ' signal=' + ev.signal);
                }
              });
            }
            return ptyProc;
          };
          try {
            Object.defineProperty(exports, '__vscodiumSpawnPatched', { value: true });
          } catch (_) {}
        }
        return exports;
      };
      Object.defineProperty(Module, '__vscodiumPtyLoadPatched', { value: true });
    }
  } catch (err) {
    if (typeof console !== 'undefined' && console.error) {
      console.error('[platform-shim] Warning: Could not patch node-pty loader:', err);
    }
  }

  // 7. Load system DNS & keep-alive optimization preload
  try {
    require(path.join(__dirname, 'preload-network-dns.js'));
  } catch (err) {
    if (typeof console !== 'undefined' && console.error) {
      console.error('[platform-shim] Warning: Could not load preload-network-dns.js:', err);
    }
  }

  // 8. Local Extension Webview Endpoint & CSP Patch (fixes blank Extension DETAILS README / K2)
  // Serves webview pre/index.html over http://{{uuid}}.localhost:<port> locally instead of remote
  // vscode-cdn.net (which returns 404 for VSCodium builds and fails offline).
  if (!workerThreads || workerThreads.isMainThread) {
    try {
      const http = require('http');
      if (!http.__vscodiumWebviewPatched) {
        let cachedServerToken;
        function getExpectedServerToken() {
          if (cachedServerToken !== undefined) return cachedServerToken;
          for (let i = 0; i < process.argv.length; i++) {
            const arg = process.argv[i];
            if (typeof arg !== 'string') continue;
            if (arg.startsWith('--connection-token=')) {
              cachedServerToken = arg.slice('--connection-token='.length).trim();
              return cachedServerToken;
            }
            if (arg.startsWith('--connection-token-file=')) {
              const tokenFile = arg.slice('--connection-token-file='.length).trim();
              try {
                cachedServerToken = fs.readFileSync(tokenFile, 'utf8').trim();
                return cachedServerToken;
              } catch (_) {}
            }
          }
          cachedServerToken = null;
          return cachedServerToken;
        }

        function unescapeHtmlAttr(s) {
          return String(s)
            .replace(/&quot;/g, '"')
            .replace(/&#39;/g, "'")
            .replace(/&#x27;/g, "'")
            .replace(/&lt;/g, '<')
            .replace(/&gt;/g, '>')
            .replace(/&amp;/g, '&');
        }

        function escapeHtmlAttr(s) {
          return String(s)
            .replace(/&/g, '&amp;')
            .replace(/</g, '&lt;')
            .replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;')
            .replace(/'/g, '&#39;');
        }

        function patchCspHeaderValue(val) {
          if (typeof val !== 'string' || !val.includes('frame-src')) return val;
          if (val.includes('http://*.localhost:*')) return val;
          return val.replace(/frame-src\s+([^;]*)/i, function(_m, src) {
            return 'frame-src ' + src.trim() + ' http://*.localhost:*';
          });
        }

        let cachedMobileDefaults;
        function getMobileDefaults() {
          if (cachedMobileDefaults !== undefined) return cachedMobileDefaults;
          const candidates = [
            process.env.VSCODIUM_MOBILE_DEFAULTS_JSON,
            path.join(__dirname, 'mobile-defaults.json')
          ].filter(Boolean);
          for (const candidate of candidates) {
            try {
              if (fs.existsSync(candidate)) {
                const parsed = JSON.parse(fs.readFileSync(candidate, 'utf8'));
                if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
                  cachedMobileDefaults = parsed;
                  return cachedMobileDefaults;
                }
              }
            } catch (_) {}
          }
          cachedMobileDefaults = null;
          return cachedMobileDefaults;
        }

        let cachedMobileAssets;
        function getMobileAssets() {
          if (cachedMobileAssets !== undefined) return cachedMobileAssets;
          try {
            const crypto = require('crypto');
            const cssPath = path.join(__dirname, 'workbench-mobile.css');
            const jsPath = path.join(__dirname, 'workbench-mobile.js');
            const css = fs.existsSync(cssPath) ? fs.readFileSync(cssPath, 'utf8') : '';
            const js = fs.existsSync(jsPath) ? fs.readFileSync(jsPath, 'utf8') : '';
            if (css || js) {
              const hash = crypto
                .createHash('sha256')
                .update(css)
                .update('\n')
                .update(js)
                .digest('hex')
                .slice(0, 12);
              cachedMobileAssets = { css, js, hash };
              return cachedMobileAssets;
            }
          } catch (_) {}
          cachedMobileAssets = null;
          return cachedMobileAssets;
        }

        function patchWorkbenchHtml(html, port) {
          if (!port || !html || html.indexOf('vscode-workbench-web-configuration') === -1) {
            return html;
          }
          const baseMatch = html.match(/<meta\s+id=["']vscode-workbench-web-base-url["']\s+data-settings=["']([^"']*)["']/i);
          if (!baseMatch) return html;
          const basePath = unescapeHtmlAttr(baseMatch[1]).replace(/\/+$/, '');
          if (!basePath) return html;

          const endpoint = 'http://{{uuid}}.localhost:' + port + basePath + '/out/vs/workbench/contrib/webview/browser/pre';
          const mobileDefaults = getMobileDefaults();
          let patched = html.replace(
            /(<meta\s+id=["']vscode-workbench-web-configuration["']\s+data-settings=["'])([^"']*)(["'])/i,
            function(full, prefix, encodedCfg, suffix) {
              try {
                const cfg = JSON.parse(unescapeHtmlAttr(encodedCfg));
                if (!cfg.webviewEndpoint) {
                  cfg.webviewEndpoint = endpoint;
                }
                if (mobileDefaults) {
                  cfg.configurationDefaults = Object.assign(
                    {},
                    (cfg.configurationDefaults && typeof cfg.configurationDefaults === 'object')
                      ? cfg.configurationDefaults
                      : {},
                    mobileDefaults
                  );
                }
                return prefix + escapeHtmlAttr(JSON.stringify(cfg)) + suffix;
              } catch (_) {
                return full;
              }
            }
          );

          const assets = getMobileAssets();
          if (assets && patched.indexOf('vscodium-mobile-css') === -1 && /<\/head>/i.test(patched)) {
            const nonceMatch = patched.match(/<script\s+[^>]*nonce=["']([^"']+)["']/i);
            const nonceAttr = nonceMatch ? ' nonce="' + escapeHtmlAttr(nonceMatch[1]) + '"' : '';
            const safeCss = assets.css.replace(/<\/style/gi, function() { return '<\\/style'; });
            const safeJs = assets.js.replace(/<\/script/gi, function() { return '<\\/script'; });
            const injection =
              (safeCss ? '\n<style id="vscodium-mobile-css">' + safeCss + '</style>' : '') +
              (safeJs
                ? '\n<script id="vscodium-mobile-js"' + nonceAttr + '>window.__vscodiumMobileUiHash=' +
                  JSON.stringify(assets.hash) + ';\n' + safeJs + '\n</script>'
                : '');
            patched = patched.replace(/<\/head>/i, function() {
              return injection + '\n</head>';
            });
          }

          return patched;
        }

        const WEBVIEW_MOBILE_CSS = [
          '/* VSCodium mobile responsive extension webview styles (D2, D3, D10) */',
          'html, body { max-width: 100%; overflow-x: hidden; overflow-x: clip; box-sizing: border-box; }',
          'html, body, div, span, p, pre, code, textarea, input { -webkit-text-size-adjust: 100% !important; text-size-adjust: 100% !important; }',
          'textarea, input { font-family: inherit; }',
          'pre, code, kbd, samp { max-width: 100%; }',
          'pre { white-space: pre-wrap; overflow-wrap: anywhere; word-break: break-word; max-height: 45vh; overflow-y: auto; }',
          'details pre, [class*="diff" i] pre, [data-diff] pre, [data-diffs] pre { max-height: none !important; overflow-y: visible !important; }',
          '[data-radix-collapsible-content] pre, [data-state="open"] pre, [class*="accordion" i] pre, [class*="collapsible" i] pre { max-height: none !important; overflow-y: visible !important; }',
          'diffs-container, [data-diff], [data-diffs], [class*="diff" i] { max-width: 100% !important; min-width: 0 !important; }',
          '[data-component="diff"], [data-component="file"], [data-component="write-content"], [data-component="edit-content"], [data-component="apply-patch-file-diff"], diffs-container {',
          '  content-visibility: visible !important;',
          '  contain-intrinsic-size: auto !important;',
          '  max-width: 100% !important;',
          '  min-width: 0 !important;',
          '}',
          '[data-component="write-content"], [data-component="edit-content"], [data-component="apply-patch-file-diff"] {',
          '  display: block !important;',
          '  width: 100% !important;',
          '  overflow-x: auto !important;',
          '  overflow-y: visible !important;',
          '}',
          'diffs-container {',
          '  display: block !important;',
          '  width: 100% !important;',
          '  overflow-x: auto !important;',
          '  -webkit-overflow-scrolling: touch !important;',
          '}',
          '[data-slot="accordion-content"][data-expanded],',
          '[data-slot="accordion-content"][data-state="open"],',
          '[data-slot="collapsible-content"][data-expanded],',
          '[data-slot="collapsible-content"][data-state="open"],',
          '[data-scope="apply-patch"] [data-slot="accordion-content"][data-expanded],',
          '[data-scope="apply-patch"] [data-slot="accordion-content"][data-state="open"],',
          '[data-component="accordion"] [data-slot="accordion-content"][data-expanded],',
          '[data-component="accordion"] [data-slot="accordion-content"][data-state="open"] {',
          '  display: block !important;',
          '  height: auto !important;',
          '  max-height: none !important;',
          '  overflow: visible !important;',
          '  opacity: 1 !important;',
          '  visibility: visible !important;',
          '}',
          '@media (pointer: coarse), (hover: none) {',
          '  [data-slot="tool-trigger-actions"],',
          '  [data-component="write-trigger"] [data-slot="tool-trigger-actions"],',
          '  [data-component="edit-trigger"] [data-slot="tool-trigger-actions"],',
          '  [data-slot="assistant-copy-wrapper"] {',
          '    opacity: 1 !important;',
          '    pointer-events: auto !important;',
          '  }',
          '}',
          '[data-radix-collapsible-content], [data-radix-accordion-item], [class*="accordion" i], [class*="collapsible" i] { max-width: 100% !important; min-width: 0 !important; }',
          'details[data-diff], details[data-diffs], [class*="diff" i] details { max-width: 100% !important; }',
          '[role="alert"], .error, [class*="error" i], [data-vsc-error-box="true"] {',
          '  max-width: 100% !important;',
          '  box-sizing: border-box !important;',
          '  overflow-wrap: anywhere !important;',
          '  word-break: break-word !important;',
          '}',
          '[data-vsc-copy-err-btn="true"] {',
          '  display: inline-flex; align-items: center; justify-content: center;',
          '  min-height: 32px; min-width: 64px; margin-top: 8px; padding: 4px 10px;',
          '  border-radius: 6px; border: 1px solid var(--vscode-button-border, var(--vscode-widget-border, rgba(128,128,128,0.4)));',
          '  background: var(--vscode-button-secondaryBackground, rgba(128,128,128,0.22));',
          '  color: var(--vscode-button-secondaryForeground, var(--vscode-editor-foreground));',
          '  font-size: 12px; font-weight: 500; cursor: pointer;',
          '}',
          '#scroll-to-top {',
          '  right: 8px !important; bottom: 8px !important;',
          '  width: 28px !important; height: 28px !important;',
          '  opacity: 0.72 !important;',
          '}',
          '[data-vsc-webview-wrap-bar="true"] {',
          '  flex-wrap: wrap !important;',
          '  height: auto !important;',
          '  min-height: 0 !important;',
          '  max-height: none !important;',
          '  overflow: visible !important;',
          '  row-gap: 4px !important;',
          '  column-gap: 6px !important;',
          '  max-width: 100% !important;',
          '  min-width: 0 !important;',
          '}',
          '@media (max-width: 640px) {',
          '  body { padding-left: 12px !important; padding-right: 12px !important; }',
          '  html[data-vsc-has-stack="true"] body { padding-left: 4px !important; padding-right: 4px !important; }',
          '  input, select, textarea, button { max-width: 100%; box-sizing: border-box; }',
          '  [data-vsc-webview-split="true"] {',
          '    display: flex !important; flex-direction: column !important;',
          '    width: 100% !important; max-width: 100% !important;',
          '    min-width: 0 !important; height: 100% !important; min-height: 0 !important;',
          '    align-items: stretch !important; justify-content: flex-start !important;',
          '  }',
          '  [data-vsc-webview-nav="true"] {',
          '    display: flex !important; flex-direction: row !important; flex-wrap: nowrap !important;',
          '    overflow-x: auto !important; overflow-y: hidden !important;',
          '    width: 100% !important; max-width: 100% !important; min-width: 0 !important;',
          '    height: auto !important; min-height: 0 !important; max-height: max-content !important;',
          '    flex: 0 0 auto !important; gap: 6px !important;',
          '    padding: 6px 4px !important; border-right: none !important;',
          '    border-bottom: 1px solid var(--vscode-panel-border, rgba(128,128,128,0.25)) !important;',
          '    align-items: center !important; justify-content: flex-start !important;',
          '  }',
          '  [data-vsc-webview-nav="true"] > * { flex: 0 0 auto !important; width: auto !important; white-space: nowrap !important; }',
          '  [data-vsc-webview-main="true"] {',
          '    width: 100% !important; max-width: 100% !important;',
          '    min-width: 0 !important; flex: 1 1 auto !important;',
          '    overflow-y: auto !important; overflow-x: hidden !important;',
          '    height: auto !important; min-height: 0 !important;',
          '  }',
          '  [data-vsc-webview-stack="true"] {',
          '    display: flex !important; flex-direction: column !important;',
          '    width: 100% !important; max-width: 100% !important;',
          '    min-width: 0 !important; min-height: 0 !important;',
          '    align-items: stretch !important; justify-content: flex-start !important;',
          '    overflow-y: auto !important; overflow-x: hidden !important;',
          '  }',
          '  [data-vsc-webview-splitter="true"] {',
          '    display: none !important; width: 0 !important; height: 0 !important; flex: 0 0 0 !important;',
          '  }',
          '  [data-vsc-webview-sidepane="true"] {',
          '    width: 100% !important; max-width: 100% !important; min-width: 0 !important;',
          '    flex: 0 0 auto !important; height: auto !important; max-height: 36vh !important;',
          '    overflow-y: auto !important; overflow-x: hidden !important;',
          '    border-right: none !important;',
          '    border-bottom: 1px solid var(--vscode-panel-border, rgba(128,128,128,0.25)) !important;',
          '  }',
          '  [data-vsc-webview-mainpane="true"] {',
          '    width: 100% !important; max-width: 100% !important; min-width: 0 !important;',
          '    flex: 1 1 auto !important; height: auto !important; min-height: 200px !important;',
          '    overflow-y: auto !important; overflow-x: hidden !important;',
          '  }',
          '  html[data-vsc-has-stack="true"] [data-vsc-webview-mainpane="true"] p,',
          '  html[data-vsc-has-stack="true"] [data-vsc-webview-mainpane="true"] li,',
          '  html[data-vsc-has-stack="true"] [data-vsc-webview-mainpane="true"] blockquote {',
          '    min-width: 0 !important; max-width: 100% !important;',
          '    overflow-wrap: anywhere !important; word-break: break-word !important;',
          '  }',
          '  html[data-vsc-has-stack="true"] [data-vsc-webview-mainpane="true"] textarea {',
          '    width: 100% !important; min-width: 0 !important;',
          '  }',
          '  [data-vsc-compact-btn="true"] { white-space: nowrap !important; flex-shrink: 0 !important; }',
          '}',
          '@media (pointer: coarse) and (max-width: 640px) {',
          '  input ~ kbd, label kbd, button kbd, [class*="shortcut" i] kbd, [class*="keybind" i] kbd { display: none !important; }',
          '}'
        ].join('\n');

        const WEBVIEW_MOBILE_HELPER_FN = `
function __vscodiumAdaptMobileWebview(doc, win) {
  try {
    if (!doc || !doc.documentElement) return;
    if (!doc.getElementById('_vscodiumMobileWebview')) {
      var st = doc.createElement('style');
      st.id = '_vscodiumMobileWebview';
      var nonceEl = doc.querySelector('style[nonce], script[nonce]');
      var nonceVal = nonceEl && nonceEl.getAttribute('nonce');
      if (!nonceVal) {
        var cspMeta = doc.querySelector('meta[http-equiv="Content-Security-Policy"]');
        var cspStr = cspMeta ? (cspMeta.getAttribute('content') || '') : '';
        var nm = cspStr.match(/nonce-([^'\\s;]+)/);
        if (nm) nonceVal = nm[1];
      }
      if (nonceVal) st.setAttribute('nonce', nonceVal);
      st.textContent = ${JSON.stringify(WEBVIEW_MOBILE_CSS)};
      if (doc.head) doc.head.appendChild(st);
    }
    var isColorTransparent = function(c) {
      if (!c) return false;
      var s = String(c).replace(/\\s+/g, '').toLowerCase();
      if (s === 'transparent') return true;
      var m = s.match(/^rgba?\\(\\d+,\\d+,\\d+,([0-9.]+)\\)$/);
      return !!(m && parseFloat(m[1]) <= 0.05);
    };
    var isDiffOrCollapsibleEl = function(el) {
      var cur = el;
      if (cur && cur.nodeType === 3) {
        cur = cur.parentElement || cur.parentNode;
      }
      if (!cur) return false;
      if (typeof cur.closest === 'function') {
        return !!cur.closest(
          'details, summary, diffs-container, [aria-expanded], [data-expanded], [data-closed], [data-state="open"], [data-state="closed"], [data-radix-collapsible-content], [data-radix-accordion-item], [data-scope="apply-patch"], [data-component="accordion"], [data-component="basic-tool"], [data-component="write-tool"], [data-component="edit-tool"], [data-component="apply-patch-tool"], [data-component="write-content"], [data-component="edit-content"], [data-component="apply-patch-file-diff"], [data-component="diff"], [data-component="file"], [class*="diff" i], [class*="accordion" i], [class*="collapsible" i], [class*="file-change" i], [data-diff], [data-diffs], .diffs-container'
        );
      }
      return false;
    };
    var adaptPierreDiffShadows = function() {
      try {
        var hosts = doc.querySelectorAll('diffs-container');
        for (var dIdx = 0; dIdx < hosts.length; dIdx++) {
          var host = hosts[dIdx];
          var root = host && host.shadowRoot;
          if (!root || root.querySelector('[data-vsc-diff-shadow="true"]')) continue;
          var sEl = doc.createElement('style');
          sEl.setAttribute('data-vsc-diff-shadow', 'true');
          sEl.textContent = ':host { display: block; width: 100%; max-width: 100%; overflow-x: auto; -webkit-overflow-scrolling: touch; content-visibility: visible !important; contain-intrinsic-size: auto !important; } [data-diffs], [data-diff] { min-width: 0; max-width: 100%; content-visibility: visible !important; contain-intrinsic-size: auto !important; }';
          root.appendChild(sEl);
        }
      } catch (_) {}
    };
    var syncOneTextareaOverlay = function(ta) {
      if (!win || typeof win.getComputedStyle !== 'function' || !ta || !ta.isConnected) return;
      var csTa = win.getComputedStyle(ta);
      if (!csTa || csTa.display === 'none' || csTa.visibility === 'hidden') return;
      var taTransparent = isColorTransparent(csTa.color) || isColorTransparent(csTa.webkitTextFillColor);
      if (!taTransparent) return;
      var tRect = ta.getBoundingClientRect ? ta.getBoundingClientRect() : null;
      if (!tRect || tRect.width < 20 || tRect.height < 12) return;

      var searchRoots = [];
      if (ta.parentElement) searchRoots.push(ta.parentElement);
      if (ta.parentElement && ta.parentElement.parentElement) searchRoots.push(ta.parentElement.parentElement);

      var bestLayer = null;
      var bestLayerCs = null;
      var bestLayerRect = null;
      var bestScore = -1;
      var taVal = String(ta.value || '');
      var taFirstWord = taVal.trim().split(/\\s+/)[0] || '';

      for (var rIdx = 0; rIdx < searchRoots.length; rIdx++) {
        var root = searchRoots[rIdx];
        if (!root || !root.children) continue;
        for (var cIdx = 0; cIdx < root.children.length; cIdx++) {
          var cand = root.children[cIdx];
          if (!cand || cand === ta || (cand.contains && cand.contains(ta)) || (ta.contains && ta.contains(cand))) continue;
          var cTag = cand.tagName ? cand.tagName.toUpperCase() : '';
          if (cTag !== 'DIV' && cTag !== 'PRE' && cTag !== 'P' && cTag !== 'SPAN') continue;
          var csCand = win.getComputedStyle(cand);
          if (!csCand || csCand.display === 'none' || csCand.visibility === 'hidden') continue;
          if (isColorTransparent(csCand.color)) continue;
          var clsLower = String(cand.className || '').toLowerCase();
          if (taVal.length > 0 && clsLower.indexOf('placeholder') !== -1) continue;
          var bRect = cand.getBoundingClientRect ? cand.getBoundingClientRect() : null;
          if (!bRect || bRect.width < 20 || bRect.height < 12) continue;
          if (Math.abs(bRect.left - tRect.left) > 24 || Math.abs(bRect.top - tRect.top) > 24 || Math.abs(bRect.width - tRect.width) > 36) continue;

          var score = 100 - Math.abs(bRect.left - tRect.left) - Math.abs(bRect.top - tRect.top);
          if (cand.getAttribute && cand.getAttribute('aria-hidden') === 'true') score += 15;
          if (csCand.pointerEvents === 'none') score += 15;
          var cText = String(cand.textContent || '');
          if (taFirstWord && cText.indexOf(taFirstWord) !== -1) score += 25;
          if (score > bestScore) {
            bestScore = score;
            bestLayer = cand;
            bestLayerCs = csCand;
            bestLayerRect = bRect;
          }
        }
      }
      if (!bestLayer || !bestLayerCs || !bestLayerRect) return;

      var typographyProps = [
        'font-family', 'font-size', 'font-weight', 'font-style', 'font-variant',
        'font-kerning', 'font-feature-settings', 'font-variant-ligatures',
        'letter-spacing', 'word-spacing', 'line-height', 'text-indent',
        'text-transform', 'tab-size', 'white-space', 'overflow-wrap', 'word-break',
        'text-align', 'direction', 'box-sizing'
      ];
      for (var pIdx = 0; pIdx < typographyProps.length; pIdx++) {
        var prop = typographyProps[pIdx];
        var val = bestLayerCs.getPropertyValue ? bestLayerCs.getPropertyValue(prop) : '';
        if (val) ta.style.setProperty(prop, val, 'important');
      }
      ta.style.setProperty('-webkit-text-size-adjust', '100%', 'important');
      ta.style.setProperty('text-size-adjust', '100%', 'important');
      bestLayer.style.setProperty('-webkit-text-size-adjust', '100%', 'important');
      bestLayer.style.setProperty('text-size-adjust', '100%', 'important');

      var pFloat = function(v) { var n = parseFloat(v); return isFinite(n) ? n : 0; };
      var bPadL = pFloat(bestLayerCs.paddingLeft);
      var bPadT = pFloat(bestLayerCs.paddingTop);
      var bPadR = pFloat(bestLayerCs.paddingRight);
      var bPadB = pFloat(bestLayerCs.paddingBottom);
      var bBrdL = pFloat(bestLayerCs.borderLeftWidth);
      var bBrdT = pFloat(bestLayerCs.borderTopWidth);
      var bBrdR = pFloat(bestLayerCs.borderRightWidth);
      var tBrdL = pFloat(csTa.borderLeftWidth);
      var tBrdT = pFloat(csTa.borderTopWidth);
      var tBrdR = pFloat(csTa.borderRightWidth);

      var alignedPadL = Math.max(0, Math.round(((bestLayerRect.left + bBrdL + bPadL) - (tRect.left + tBrdL)) * 100) / 100);
      var alignedPadT = Math.max(0, Math.round(((bestLayerRect.top + bBrdT + bPadT) - (tRect.top + tBrdT)) * 100) / 100);
      var alignedPadR = Math.max(0, Math.round(((tRect.right - tBrdR) - (bestLayerRect.right - bBrdR - bPadR)) * 100) / 100);
      ta.style.setProperty('padding-left', alignedPadL + 'px', 'important');
      ta.style.setProperty('padding-top', alignedPadT + 'px', 'important');
      ta.style.setProperty('padding-right', alignedPadR + 'px', 'important');
      ta.style.setProperty('padding-bottom', Math.max(0, Math.round(bPadB * 100) / 100) + 'px', 'important');

      try {
        bestLayer.scrollTop = ta.scrollTop;
        bestLayer.scrollLeft = ta.scrollLeft;
      } catch (_) {}

      if (!ta.__vscOverlayWired) {
        ta.__vscOverlayWired = true;
        ta.__vscBackdropEl = bestLayer;
        var reSyncTa = function() {
          try {
            if (ta.__vscBackdropEl) {
              ta.__vscBackdropEl.scrollTop = ta.scrollTop;
              ta.__vscBackdropEl.scrollLeft = ta.scrollLeft;
            }
            syncOneTextareaOverlay(ta);
          } catch (_) {}
        };
        ta.addEventListener('input', reSyncTa, { passive: true });
        ta.addEventListener('scroll', reSyncTa, { passive: true });
        ta.addEventListener('focus', reSyncTa, { passive: true });
        ta.addEventListener('keyup', reSyncTa, { passive: true });
        ta.addEventListener('click', reSyncTa, { passive: true });
      } else {
        ta.__vscBackdropEl = bestLayer;
      }
    };
    var syncTransparentTextareaOverlays = function() {
      try {
        if (!win || typeof win.getComputedStyle !== 'function' || !doc.body) return;
        var textareas = doc.querySelectorAll('textarea');
        for (var i = 0; i < textareas.length; i++) {
          syncOneTextareaOverlay(textareas[i]);
        }
      } catch (_) {}
    };
    var isSplitterChild = function(el, rect) {
      if (!el || !rect) return false;
      var role = el.getAttribute ? (el.getAttribute('role') || '') : '';
      var cls = String(el.className || '');
      if (role === 'separator' && rect.width <= 24) return true;
      if (rect.width > 0 && rect.width <= 16 && rect.height >= 40) return true;
      if (/resiz|sash|divider|splitter/i.test(cls) && rect.width <= 20 && rect.height >= 24) return true;
      return false;
    };
    var scorePrimaryPane = function(el) {
      if (!el || !el.querySelectorAll) return 0;
      var s = 0;
      if (el.querySelector('textarea')) s += 80;
      if (el.querySelector('[contenteditable="true"]')) s += 40;
      var inputs = el.querySelectorAll('input[type="text"], input:not([type])');
      if (inputs.length > 0) s += 15;
      var txt = (el.textContent || '').trim();
      if (el.tagName === 'ASIDE' || el.tagName === 'NAV') s -= 30;
      if (/^PROJECTS\\b/i.test(txt)) s -= 25;
      if (el.querySelector('diffs-container, [data-diffs], [data-diff]')) s -= 10;
      var r = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
      if (r && r.height > 200) s += Math.min(20, Math.round(r.height / 40));
      return s;
    };
    var isPureCompactNavPane = function(el) {
      if (!el || !el.querySelectorAll) return false;
      if (el.querySelector('textarea, pre, diffs-container, [data-diff]')) return false;
      var navControls = el.querySelectorAll('[role="tab"], [role="tablist"], nav, a, [class*="nav" i], [class*="tab" i]');
      if (navControls.length < 2) return false;
      var r = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
      if (r && r.height > 320 && el.querySelectorAll('button, a, div').length > 24) return false;
      return true;
    };
    var runLayoutAdapt = function() {
      try {
        var vw = (win && win.innerWidth) || (doc.documentElement && doc.documentElement.clientWidth) || 0;
        var prevNav = doc.querySelectorAll('[data-vsc-webview-split],[data-vsc-webview-nav],[data-vsc-webview-main],[data-vsc-webview-stack],[data-vsc-webview-sidepane],[data-vsc-webview-mainpane],[data-vsc-webview-splitter],[data-vsc-webview-wrap-bar],[data-vsc-compact-btn]');
        for (var k = 0; k < prevNav.length; k++) {
          prevNav[k].removeAttribute('data-vsc-webview-split');
          prevNav[k].removeAttribute('data-vsc-webview-nav');
          prevNav[k].removeAttribute('data-vsc-webview-main');
          prevNav[k].removeAttribute('data-vsc-webview-stack');
          prevNav[k].removeAttribute('data-vsc-webview-sidepane');
          prevNav[k].removeAttribute('data-vsc-webview-mainpane');
          prevNav[k].removeAttribute('data-vsc-webview-splitter');
          prevNav[k].removeAttribute('data-vsc-webview-wrap-bar');
          prevNav[k].removeAttribute('data-vsc-compact-btn');
        }
        doc.documentElement.removeAttribute('data-vsc-has-stack');
        if (vw > 0 && vw <= 640 && doc.body) {
          var candidates = doc.querySelectorAll('div, section, main, article');
          var bestNavSplit = null;
          var bestNavScore = -1;
          var stackedCount = 0;

          for (var i = 0; i < candidates.length; i++) {
            var parent = candidates[i];
            if (isDiffOrCollapsibleEl(parent)) continue;
            if (!parent.children || parent.children.length < 2 || parent.children.length > 6) continue;
            var cs = win ? win.getComputedStyle(parent) : null;
            if (!cs || (cs.display !== 'flex' && cs.display !== 'inline-flex' && cs.display !== 'grid' && cs.display !== 'inline-grid')) continue;
            if ((cs.display === 'flex' || cs.display === 'inline-flex') && cs.flexDirection && cs.flexDirection.indexOf('column') === 0) continue;

            var panes = [];
            var splitters = [];
            for (var cIdx = 0; cIdx < parent.children.length; cIdx++) {
              var ch = parent.children[cIdx];
              var cCs = win ? win.getComputedStyle(ch) : null;
              if (cCs && (cCs.display === 'none' || cCs.visibility === 'hidden')) continue;
              var chRect = ch.getBoundingClientRect ? ch.getBoundingClientRect() : null;
              if (!chRect || chRect.width <= 0 || chRect.height <= 0) continue;
              if (isSplitterChild(ch, chRect)) {
                splitters.push(ch);
              } else if (chRect.width >= 32 && chRect.height >= 90) {
                panes.push({ el: ch, rect: chRect });
              }
            }
            if (panes.length < 2 || panes.length > 4) continue;
            var p0 = panes[0].rect;
            var p1 = panes[1].rect;
            if (Math.abs(p0.top - p1.top) >= 80 || p1.left < p0.right - 20) continue;
            if (Math.max(p0.height, p1.height) < 130) continue;
            if (p0.width >= vw * 0.88 && p1.width < 32) continue;

            // Distinguish compact horizontal nav strip vs full multi-pane workspace/session/diff split
            if (panes.length === 2 && !bestNavSplit && isPureCompactNavPane(panes[0].el) && !panes[1].el.querySelector('[data-vsc-webview-stack]')) {
              var navControls = panes[0].el.querySelectorAll('[role="tab"], [role="tablist"], button, a, nav');
              var depth = 0;
              for (var p = parent; p && p !== doc.body; p = p.parentElement) depth++;
              var navScore = (navControls.length >= 2 ? 20 : 0) + (p1.width >= p0.width * 0.6 ? 10 : 0) + depth;
              if (navScore > bestNavScore) {
                bestNavScore = navScore;
                bestNavSplit = { parent: parent, nav: panes[0].el, main: panes[1].el, splitters: splitters };
              }
            }

            parent.setAttribute('data-vsc-webview-stack', 'true');
            stackedCount++;
            for (var spIdx = 0; spIdx < splitters.length; spIdx++) {
              splitters[spIdx].setAttribute('data-vsc-webview-splitter', 'true');
            }
            var primaryPaneIdx = 0;
            var bestPaneScore = -999;
            for (var pIdx = 0; pIdx < panes.length; pIdx++) {
              var sc = scorePrimaryPane(panes[pIdx].el);
              if (sc > bestPaneScore) {
                bestPaneScore = sc;
                primaryPaneIdx = pIdx;
              }
            }
            for (var aIdx = 0; aIdx < panes.length; aIdx++) {
              panes[aIdx].el.setAttribute(
                aIdx === primaryPaneIdx ? 'data-vsc-webview-mainpane' : 'data-vsc-webview-sidepane',
                'true'
              );
            }
          }

          if (stackedCount > 0) {
            doc.documentElement.setAttribute('data-vsc-has-stack', 'true');
          } else if (bestNavSplit) {
            bestNavSplit.parent.setAttribute('data-vsc-webview-split', 'true');
            bestNavSplit.nav.setAttribute('data-vsc-webview-nav', 'true');
            bestNavSplit.main.setAttribute('data-vsc-webview-main', 'true');
            for (var nspIdx = 0; nspIdx < bestNavSplit.splitters.length; nspIdx++) {
              bestNavSplit.splitters[nspIdx].setAttribute('data-vsc-webview-splitter', 'true');
            }
          }

          var barCandidates = doc.querySelectorAll('div, header, nav, section, footer, [role="toolbar"]');
          for (var tbIdx = 0; tbIdx < barCandidates.length; tbIdx++) {
            var barEl = barCandidates[tbIdx];
            if (isDiffOrCollapsibleEl(barEl)) continue;
            if (barEl.hasAttribute('data-vsc-webview-nav') ||
                barEl.hasAttribute('data-vsc-webview-split') ||
                barEl.hasAttribute('data-vsc-webview-stack')) continue;
            var barCs = win ? win.getComputedStyle(barEl) : null;
            if (!barCs || (barCs.display !== 'flex' && barCs.display !== 'inline-flex')) continue;
            if (barCs.flexDirection && barCs.flexDirection.indexOf('row') !== 0) continue;
            var barRect = barEl.getBoundingClientRect ? barEl.getBoundingClientRect() : null;
            if (!barRect || barRect.height < 16 || barRect.height > 88) continue;
            if (barEl.scrollWidth <= barEl.clientWidth + 2) continue;
            var barControls = barEl.querySelectorAll('button, [role="button"], [role="tab"], a, select');
            if (barControls.length >= 2) {
              barEl.setAttribute('data-vsc-webview-wrap-bar', 'true');
            }
          }
          var btns = doc.querySelectorAll('button');
          for (var b = 0; b < btns.length; b++) {
            var txt = (btns[b].textContent || '').trim();
            if (txt.length > 0 && txt.length <= 16) {
              btns[b].setAttribute('data-vsc-compact-btn', 'true');
            }
          }
        }
        syncTransparentTextareaOverlays();
        adaptPierreDiffShadows();
        // Sanitize "null" error headers/details (E5)
        var errTitles = doc.querySelectorAll('.startup-error-firstline, .startup-error-title, [class*="error-title" i]');
        for (var tIdx = 0; tIdx < errTitles.length; tIdx++) {
          var titleEl = errTitles[tIdx];
          var rawTitle = (titleEl.textContent || '').trim();
          if (rawTitle === 'null' || rawTitle === 'Server connection failed: null') {
            titleEl.textContent = 'Server connection failed: Unable to connect to background CLI service.';
          }
        }
        var preElements = doc.querySelectorAll('pre');
        for (var pIdx = 0; pIdx < preElements.length; pIdx++) {
          var preEl = preElements[pIdx];
          if ((preEl.textContent || '').trim() === 'null') {
            preEl.textContent = 'CLI service is starting or unavailable. Check output logs for details.';
          }
        }
        // Single copy button injection on the outermost error container (E5)
        var errCards = doc.querySelectorAll('.startup-error-banner, [role="alert"], [class*="error-banner" i], [class*="error-card" i]');
        if (errCards.length === 0) {
          errCards = doc.querySelectorAll('[class*="error" i]');
        }
        for (var e = 0; e < errCards.length; e++) {
          var blk = errCards[e];
          if (blk.tagName === 'PRE' || blk.tagName === 'CODE' || blk.tagName === 'BUTTON' || blk.tagName === 'SPAN' || blk.tagName === 'A') continue;
          if (blk.querySelector('[data-vsc-copy-err-btn="true"]') || blk.getAttribute('data-vsc-err-wired') === 'true') continue;
          var parentWired = blk.parentElement ? blk.parentElement.closest('[data-vsc-err-wired="true"]') : null;
          if (parentWired) continue;

          var text = (blk.innerText || blk.textContent || '').trim();
          if (text.length < 24 || (!text.includes('EACCES') && !text.includes('spawn ') && !text.includes('Server connection failed') && !text.includes('errno -13') && !text.includes('DNS lookup failed'))) continue;

          blk.setAttribute('data-vsc-err-wired', 'true');
          blk.setAttribute('data-vsc-error-box', 'true');
          var copyBtn = doc.createElement('button');
          copyBtn.type = 'button';
          copyBtn.setAttribute('data-vsc-copy-err-btn', 'true');
          copyBtn.textContent = 'Copy error';
          (function(capturedText, btn) {
            btn.addEventListener('click', function() {
              try {
                if (win.navigator && win.navigator.clipboard && win.navigator.clipboard.writeText) {
                  win.navigator.clipboard.writeText(capturedText);
                }
                btn.textContent = 'Copied';
                setTimeout(function() { btn.textContent = 'Copy error'; }, 1500);
              } catch (_) {}
            });
          })(text, copyBtn);
          blk.appendChild(copyBtn);
          break;
        }
      } catch (_) {}
    };
    var syncFrameActiveCaret = function() {
      try {
        syncTransparentTextareaOverlays();
        var el = doc.activeElement;
        if (!el || !el.tagName) return;
        var tag = el.tagName.toUpperCase();
        if ((tag === 'TEXTAREA' || (tag === 'INPUT' && (!el.type || /^(text|search|url|email|tel|password|number)$/i.test(el.type)))) &&
            typeof el.setSelectionRange === 'function') {
          var sStart = el.selectionStart;
          var sEnd = el.selectionEnd;
          var sTop = el.scrollTop;
          if (typeof sStart === 'number' && typeof sEnd === 'number') {
            el.setSelectionRange(sStart, sEnd);
          }
          if (typeof sTop === 'number') {
            el.scrollTop = sTop + 1;
            el.scrollTop = sTop;
          }
        }
      } catch (_) {}
    };
    runLayoutAdapt();
    setTimeout(runLayoutAdapt, 180);
    setTimeout(runLayoutAdapt, 600);
    setTimeout(runLayoutAdapt, 1400);
    if (win && !win.__vscodiumWebviewResizeWired) {
      win.__vscodiumWebviewResizeWired = true;
      var handleResizeSync = function() {
        runLayoutAdapt();
        setTimeout(function() {
          runLayoutAdapt();
          syncFrameActiveCaret();
        }, 60);
      };
      win.addEventListener('resize', handleResizeSync, { passive: true });
      if (win.visualViewport && typeof win.visualViewport.addEventListener === 'function') {
        win.visualViewport.addEventListener('resize', handleResizeSync, { passive: true });
      }
      win.addEventListener('message', function(ev) {
        if (ev && ev.data && ev.data.type === 'vscodium-resize-sync') {
          handleResizeSync();
        }
      });
      var reAdapt = function(ev) {
        if (ev && ev.target && isDiffOrCollapsibleEl(ev.target)) {
          setTimeout(adaptPierreDiffShadows, 80);
          setTimeout(adaptPierreDiffShadows, 300);
          return;
        }
        setTimeout(runLayoutAdapt, 80);
        setTimeout(runLayoutAdapt, 280);
      };
      doc.addEventListener('focusin', syncTransparentTextareaOverlays, { passive: true });
      doc.addEventListener('input', syncTransparentTextareaOverlays, { passive: true });
      doc.addEventListener('click', reAdapt, { passive: true });
      doc.addEventListener('pointerup', reAdapt, { passive: true });
      if (typeof win.MutationObserver === 'function' && doc.body) {
        var diffShadowTimer = null;
        var mo = new win.MutationObserver(function() {
          if (diffShadowTimer) return;
          diffShadowTimer = setTimeout(function() {
            diffShadowTimer = null;
            adaptPierreDiffShadows();
          }, 120);
        });
        mo.observe(doc.body, { childList: true, subtree: true });
      }
    }
  } catch (_) {}
}
`;

        function patchWebviewPreIndexHtml(html) {
          if (!html || !html.includes('toContentHtml(data)') || html.includes('__vscodiumAdaptMobileWebview')) {
            return html;
          }
          const scriptMatch = html.match(/(<script\s+async\s+type="module">)([\s\S]*?)(<\/script>)/i);
          if (!scriptMatch) return html;
          let scriptBody = scriptMatch[2];
          const toContentTarget = "return '<!DOCTYPE html>\\n' + newDocument.documentElement.outerHTML;";
          const onLoadHookTarget = 'unloadMonitor.onIframeLoaded(newFrame);';
          if (!scriptBody.includes(toContentTarget) || !scriptBody.includes(onLoadHookTarget)) {
            return html;
          }
          scriptBody = scriptBody
            .replace(toContentTarget, 'try { __vscodiumAdaptMobileWebview(newDocument, null); } catch (_) {}\n\t\t\t' + toContentTarget)
            .replace(onLoadHookTarget, onLoadHookTarget + '\n\t\t\t\t\ttry { __vscodiumAdaptMobileWebview(newFrame.contentDocument, contentWindow); } catch (_) {}')
            + '\n' + WEBVIEW_MOBILE_HELPER_FN;

          const crypto = require('crypto');
          const nextHash = crypto.createHash('sha256').update(scriptBody, 'utf8').digest('base64');
          let nextHtml = html.replace(
            /(<script\s+async\s+type="module">)([\s\S]*?)(<\/script>)/i,
            function(_m, openTag, _oldBody, closeTag) {
              return openTag + scriptBody + closeTag;
            }
          );
          nextHtml = nextHtml.replace(
            /(<meta\s+http-equiv="Content-Security-Policy"[^>]*script-src\s+['"])sha256-[A-Za-z0-9+/=]+(['"])/i,
            '$1sha256-' + nextHash + '$2'
          );
          return nextHtml;
        }

        function patchWebviewServiceWorkerJs(js) {
          if (!js || js.includes('getAnyOuterIframeClient')) {
            return js;
          }
          const clientLookupTarget = 'let e=await sw.clients.get(t.clientId);if(!e&&(e=await getWorkerClientForId(t.clientId),!e))return console.error("Could not find inner client for request"),notFound();const s=getWebviewIdForClient(e);if(!s&&e.type!=="worker"&&e.type!=="sharedworker")return console.error("Could not resolve webview id"),notFound();';
          const outerTarget = 'let h;if(s&&(h=await getOuterIframeClient(s),!h.length))return console.log("Could not find parent client for request"),notFound();';
          const semTarget = 'const p=shouldLimitHostResourceResponseBodies&&s?await hostResourceResponseBodySemaphore.acquire():()=>{},';
          const localhostLookupTarget = 'const e=await sw.clients.get(t.clientId);if(!e)return fetch(t.request);const s=getWebviewIdForClient(e);if(!s&&e.type!=="worker"&&e.type!=="sharedworker")return console.error("Could not resolve webview id"),fetch(t.request);';
          const localhostTarget = 'if(s){const d=await getOuterIframeClient(s);';
          const fnAnchor = 'async function getWorkerClientForId(t){';
          const workerClientsMatchTarget = 'const r=await sw.clients.matchAll({type:"worker"}),e=await sw.clients.matchAll({type:"sharedworker"});';
          if (!js.includes(clientLookupTarget) || !js.includes(outerTarget) || !js.includes(fnAnchor)) {
            return js;
          }
          let patched = js
            .replace(
              clientLookupTarget,
              'let e=await sw.clients.get(t.clientId);if(!e&&(e=await getWorkerClientForId(t.clientId),!e))e=null;const s=e?getWebviewIdForClient(e):null;'
            )
            .replace(
              outerTarget,
              'let h;if(s){if(h=await getOuterIframeClient(s),!h.length)return console.log("Could not find parent client for request"),notFound()}else if(!e||e.type==="worker"||e.type==="sharedworker"){if(h=await getAnyOuterIframeClient(),!h.length)return console.log("Could not find parent client for worker request"),notFound()}else return console.error("Could not resolve webview id"),notFound();'
            )
            .replace(
              semTarget,
              'const p=shouldLimitHostResourceResponseBodies&&(s||(h&&h.length))?await hostResourceResponseBodySemaphore.acquire():()=>{},'
            )
            .replace(
              localhostLookupTarget,
              'const e=await sw.clients.get(t.clientId)||await getWorkerClientForId(t.clientId);const s=e?getWebviewIdForClient(e):null;if(!s&&e&&e.type!=="worker"&&e.type!=="sharedworker")return console.error("Could not resolve webview id"),fetch(t.request);'
            )
            .replace(
              localhostTarget,
              'if(s||!e||e.type==="worker"||e.type==="sharedworker"){const d=s?await getOuterIframeClient(s):await getAnyOuterIframeClient();'
            )
            .replace(
              fnAnchor,
              'async function getAnyOuterIframeClient(){return(await sw.clients.matchAll({includeUncontrolled:!0})).filter(e=>{const s=new URL(e.url);return(s.pathname===`${rootPath}/`||s.pathname===`${rootPath}/index.html`||s.pathname===`${rootPath}/index-no-csp.html`)&&!!s.searchParams.get("id")})}' + fnAnchor
            )
            .replace(
              workerClientsMatchTarget,
              'const r=await sw.clients.matchAll({includeUncontrolled:!0,type:"worker"}),e=await sw.clients.matchAll({includeUncontrolled:!0,type:"sharedworker"});'
            );
          return patched;
        }

        const PRE_STATIC_RE = /^\/[^/]+\/static\/out\/vs\/workbench\/contrib\/webview\/browser\/pre\/.*$/;
        const WEBVIEW_HOST_RE = /^[a-z0-9-]+(?:\.[a-z0-9-]+)*\.localhost(?::\d+)?$/i;

        function patchWorkbenchJsStreamResponse(res) {
          const origSetHeader = res.setHeader.bind(res);
          const origWriteHead = res.writeHead.bind(res);
          const origWrite = res.write.bind(res);
          const origEnd = res.end.bind(res);

          const target = 'i=this.contentDimension.width-e-t;';
          const replacement = 'i=(this.partId==="workbench.parts.sidebar"&&this.contentDimension.width<=1024)?4096:(this.contentDimension.width-e-t);';
          const TAIL_LEN = 512;

          let found = false;
          let tail = '';
          let intercepted = false;

          res.setHeader = function(name, value) {
            if (typeof name === 'string' && name.toLowerCase() === 'content-length') {
              return;
            }
            return origSetHeader(name, value);
          };

          res.writeHead = function(statusCode, statusMessage, headersObj) {
            let msg = statusMessage;
            let hdrs = headersObj;
            if (typeof statusMessage === 'object' && statusMessage !== null) {
              hdrs = statusMessage;
              msg = undefined;
            }
            if (statusCode === 200) {
              intercepted = true;
              if (hdrs) {
                delete hdrs['Content-Length'];
                delete hdrs['content-length'];
              }
              res.removeHeader('content-length');
            }
            if (msg !== undefined) {
              return origWriteHead.call(res, statusCode, msg, hdrs);
            }
            return hdrs ? origWriteHead.call(res, statusCode, hdrs) : origWriteHead.call(res, statusCode);
          };

          res.write = function(chunk, encoding, cb) {
            if (!intercepted || !chunk) {
              return origWrite.apply(res, arguments);
            }
            const chunkStr = Buffer.isBuffer(chunk) ? chunk.toString('utf8') : String(chunk);
            let str = tail + chunkStr;
            if (!found && str.includes(target)) {
              str = str.replace(target, replacement);
              found = true;
            }
            if (str.length > TAIL_LEN) {
              const emit = str.slice(0, str.length - TAIL_LEN);
              tail = str.slice(str.length - TAIL_LEN);
              return origWrite.call(res, Buffer.from(emit, 'utf8'), typeof encoding === 'function' ? encoding : cb);
            } else {
              tail = str;
              if (typeof encoding === 'function') encoding();
              else if (typeof cb === 'function') cb();
              return true;
            }
          };

          res.end = function(chunk, encoding, cb) {
            if (!intercepted) {
              return origEnd.apply(res, arguments);
            }
            let str = tail;
            if (chunk && typeof chunk !== 'function') {
              const chunkStr = Buffer.isBuffer(chunk) ? chunk.toString('utf8') : String(chunk);
              str += chunkStr;
            }
            if (!found && str.includes(target)) {
              str = str.replace(target, replacement);
              found = true;
            }
            const buf = Buffer.from(str, 'utf8');
            if (typeof chunk === 'function') return origEnd.call(res, buf, chunk);
            if (typeof encoding === 'function') return origEnd.call(res, buf, encoding);
            return origEnd.call(res, buf, cb);
          };
        }

        function bufferAndPatchTextResponse(res, matchContentTypeFn, transformFn) {
          const origSetHeader = res.setHeader.bind(res);
          const origWriteHead = res.writeHead.bind(res);
          const origWrite = res.write.bind(res);
          const origEnd = res.end.bind(res);
          let shouldBuffer = false;
          let pendingWriteHeadArgs = null;
          const chunks = [];

          res.setHeader = function(name, value) {
            if (typeof name === 'string' && name.toLowerCase() === 'content-security-policy') {
              value = patchCspHeaderValue(value);
            }
            return origSetHeader(name, value);
          };

          res.writeHead = function(statusCode, statusMessage, headersObj) {
            let msg = statusMessage;
            let hdrs = headersObj;
            if (typeof statusMessage === 'object' && statusMessage !== null) {
              hdrs = statusMessage;
              msg = undefined;
            }
            if (hdrs) {
              for (const key of Object.keys(hdrs)) {
                if (key.toLowerCase() === 'content-security-policy') {
                  hdrs[key] = patchCspHeaderValue(hdrs[key]);
                }
              }
            }
            const ct = (hdrs && (hdrs['Content-Type'] || hdrs['content-type'])) ||
              res.getHeader('content-type') || '';
            if (statusCode === 200 && matchContentTypeFn(String(ct).toLowerCase())) {
              shouldBuffer = true;
              if (hdrs) {
                delete hdrs['Content-Length'];
                delete hdrs['content-length'];
              }
              res.removeHeader('content-length');
              pendingWriteHeadArgs = msg !== undefined
                ? [statusCode, msg, hdrs]
                : (hdrs ? [statusCode, hdrs] : [statusCode]);
              return res;
            }
            return origWriteHead.apply(res, arguments);
          };

          res.write = function(chunk, encoding, cb) {
            if (shouldBuffer) {
              if (chunk) {
                chunks.push(Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk, typeof encoding === 'string' ? encoding : 'utf8'));
              }
              if (typeof encoding === 'function') encoding();
              else if (typeof cb === 'function') cb();
              return true;
            }
            return origWrite(chunk, encoding, cb);
          };

          res.end = function(chunk, encoding, cb) {
            if (shouldBuffer) {
              if (chunk && typeof chunk !== 'function') {
                chunks.push(Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk, typeof encoding === 'string' ? encoding : 'utf8'));
              }
              const body = Buffer.concat(chunks).toString('utf8');
              const patched = transformFn(body);
              const buf = Buffer.from(patched, 'utf8');
              if (pendingWriteHeadArgs) {
                origWriteHead.apply(res, pendingWriteHeadArgs);
                pendingWriteHeadArgs = null;
              }
              if (typeof chunk === 'function') return origEnd(buf, chunk);
              if (typeof encoding === 'function') return origEnd(buf, encoding);
              return origEnd(buf, cb);
            }
            return origEnd(chunk, encoding, cb);
          };
        }

        function bufferAndPatchHtmlResponse(res, transformFn) {
          return bufferAndPatchTextResponse(res, function(ct) {
            return ct.includes('text/html');
          }, transformFn);
        }

        function bufferAndPatchJsResponse(res, transformFn) {
          return bufferAndPatchTextResponse(res, function(ct) {
            return ct.includes('javascript') || ct.includes('ecmascript') || ct === '';
          }, transformFn);
        }

        function parseCookieMap(cookieHeader) {
          const out = Object.create(null);
          if (typeof cookieHeader !== 'string' || !cookieHeader) return out;
          const parts = cookieHeader.split(';');
          for (let i = 0; i < parts.length; i++) {
            const p = parts[i];
            const eq = p.indexOf('=');
            if (eq === -1) continue;
            const k = p.slice(0, eq).trim();
            const v = p.slice(eq + 1).trim();
            if (k) {
              try {
                out[k] = decodeURIComponent(v);
              } catch (_) {
                out[k] = v;
              }
            }
          }
          return out;
        }

        function extractRequestToken(req) {
          if (!req) return '';
          const hdrs = req.headers || {};
          const hdrTok = hdrs['x-vscode-token'] || hdrs['vscode-tkn'];
          if (typeof hdrTok === 'string' && hdrTok.trim()) {
            return hdrTok.trim();
          }
          const rawUrl = req.url || '';
          const qIdx = rawUrl.indexOf('?');
          if (qIdx !== -1) {
            try {
              const qs = new URLSearchParams(rawUrl.slice(qIdx + 1));
              const qTok = qs.get('tkn');
              if (qTok && qTok.trim()) return qTok.trim();
            } catch (_) {}
          }
          const cookies = parseCookieMap(hdrs.cookie || '');
          if (cookies['vscode-tkn']) return String(cookies['vscode-tkn']).trim();
          return '';
        }

        function constantTimeTokenEquals(a, b) {
          if (typeof a !== 'string' || typeof b !== 'string' || !a || a.length !== b.length) return false;
          try {
            const crypto = require('crypto');
            return crypto.timingSafeEqual(Buffer.from(a, 'utf8'), Buffer.from(b, 'utf8'));
          } catch (_) {
            let diff = 0;
            for (let i = 0; i < a.length; i++) {
              diff |= (a.charCodeAt(i) ^ b.charCodeAt(i));
            }
            return diff === 0;
          }
        }

        function isLoopbackRemoteAddress(addr) {
          if (!addr) return true;
          const s = String(addr).trim();
          return s === '127.0.0.1' || s === '::1' || s === '::ffff:127.0.0.1';
        }

        function resolveActiveWorkspaceRoot(options) {
          const opts = options || {};
          if (opts.workspaceRoot && fs.existsSync(opts.workspaceRoot)) {
            return fs.realpathSync(opts.workspaceRoot);
          }
          const ipcDir = opts.ipcDir || process.env.VSCODIUM_IPC_DIR || '';
          if (ipcDir) {
            try {
              const reportPath = path.join(ipcDir, 'active-folder.json');
              if (fs.existsSync(reportPath)) {
                const parsed = JSON.parse(fs.readFileSync(reportPath, 'utf8'));
                if (parsed && typeof parsed.path === 'string' && parsed.path.startsWith('/')) {
                  if (parsed.kind === 'folder' && fs.existsSync(parsed.path) && fs.statSync(parsed.path).isDirectory()) {
                    return fs.realpathSync(parsed.path);
                  }
                  if (parsed.kind === 'workspaceFile') {
                    const wsDir = path.dirname(parsed.path);
                    if (fs.existsSync(wsDir) && fs.statSync(wsDir).isDirectory()) {
                      return fs.realpathSync(wsDir);
                    }
                  }
                }
              }
            } catch (_) {}
          }
          const candidates = [
            process.env.VSCODIUM_APP_WORKSPACE_DIR,
            process.env.HOME ? path.join(process.env.HOME, 'workspace') : null
          ].filter(Boolean);
          for (const dir of candidates) {
            try {
              if (fs.existsSync(dir) && fs.statSync(dir).isDirectory()) {
                return fs.realpathSync(dir);
              }
            } catch (_) {}
          }
          return null;
        }

        function sanitizeImportRelativePath(rawRel) {
          if (typeof rawRel !== 'string') return null;
          const trimmed = rawRel.trim();
          if (!trimmed || trimmed.includes('\0') || trimmed.includes('\\')) return null;
          if (trimmed.startsWith('/') || /^[A-Za-z]:/.test(trimmed)) return null;
          const parts = trimmed.split('/');
          const clean = [];
          for (let i = 0; i < parts.length; i++) {
            const seg = parts[i].trim();
            if (!seg || seg === '.' || seg === '..') return null;
            clean.push(seg);
          }
          if (clean.length === 0) return null;
          return clean.join(path.sep);
        }

        function writeImportedFilesToWorkspace(workspaceRoot, files) {
          if (!workspaceRoot || !fs.existsSync(workspaceRoot)) {
            throw new Error('Active workspace directory is unavailable.');
          }
          if (!Array.isArray(files) || files.length === 0) {
            throw new Error('No files supplied for import.');
          }
          if (files.length > 2000) {
            throw new Error('Too many files in single import request.');
          }
          const realRoot = fs.realpathSync(workspaceRoot);
          const rootPrefix = realRoot.endsWith(path.sep) ? realRoot : (realRoot + path.sep);
          const writtenPaths = [];

          for (let i = 0; i < files.length; i++) {
            const item = files[i];
            if (!item || typeof item !== 'object') {
              throw new Error('Invalid file entry.');
            }
            const cleanRel = sanitizeImportRelativePath(item.relativePath || item.name);
            if (!cleanRel) {
              throw new Error('Rejected unsafe relative path.');
            }
            const destPath = path.resolve(realRoot, cleanRel);
            if (!destPath.startsWith(rootPrefix)) {
              throw new Error('Path traversal outside workspace root rejected.');
            }
            // Verify deepest existing ancestor is contained inside realRoot (blocks symlink escapes).
            let probe = path.dirname(destPath);
            while (probe && probe.length >= realRoot.length) {
              if (fs.existsSync(probe)) {
                const realProbe = fs.realpathSync(probe);
                if (realProbe !== realRoot && !realProbe.startsWith(rootPrefix)) {
                  throw new Error('Symlink ancestor outside workspace root rejected.');
                }
                break;
              }
              const parentProbe = path.dirname(probe);
              if (parentProbe === probe) break;
              probe = parentProbe;
            }
            if (fs.existsSync(destPath) && fs.lstatSync(destPath).isSymbolicLink()) {
              throw new Error('Refusing to overwrite symlink during import.');
            }
            const b64 = typeof item.contentBase64 === 'string' ? item.contentBase64 : '';
            const buf = Buffer.from(b64, 'base64');
            if (buf.length > 25 * 1024 * 1024) {
              throw new Error('Imported file exceeds 25 MB limit.');
            }
            fs.mkdirSync(path.dirname(destPath), { recursive: true });
            fs.writeFileSync(destPath, buf);
            writtenPaths.push(cleanRel.split(path.sep).join('/'));
          }

          return {
            ok: true,
            workspaceDir: realRoot,
            importedCount: writtenPaths.length,
            paths: writtenPaths
          };
        }

        function sendJsonResponse(res, statusCode, payload) {
          const body = JSON.stringify(payload);
          res.writeHead(statusCode, {
            'Content-Type': 'application/json; charset=utf-8',
            'Content-Length': Buffer.byteLength(body, 'utf8'),
            'Cache-Control': 'no-store'
          });
          res.end(body);
        }

        function handleWorkspaceImportRequest(req, res, options) {
          if (!req || req.method !== 'POST') {
            sendJsonResponse(res, 405, { ok: false, error: 'Method Not Allowed' });
            return;
          }
          const remoteAddr = req.socket && req.socket.remoteAddress;
          if (!isLoopbackRemoteAddress(remoteAddr)) {
            sendJsonResponse(res, 403, { ok: false, error: 'Forbidden' });
            return;
          }
          const expectedToken = (options && options.expectedToken !== undefined)
            ? options.expectedToken
            : getExpectedServerToken();
          if (expectedToken) {
            const supplied = extractRequestToken(req);
            if (!constantTimeTokenEquals(supplied, expectedToken)) {
              sendJsonResponse(res, 403, { ok: false, error: 'Unauthorized import token' });
              return;
            }
          }

          const MAX_BODY_BYTES = 32 * 1024 * 1024;
          const chunks = [];
          let totalBytes = 0;
          let aborted = false;

          req.on('data', function(chunk) {
            if (aborted) return;
            const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(String(chunk), 'utf8');
            totalBytes += buf.length;
            if (totalBytes > MAX_BODY_BYTES) {
              aborted = true;
              sendJsonResponse(res, 413, { ok: false, error: 'Import payload too large' });
              return;
            }
            chunks.push(buf);
          });

          req.on('end', function() {
            if (aborted) return;
            try {
              const raw = Buffer.concat(chunks).toString('utf8');
              const body = JSON.parse(raw || '{}');
              const workspaceRoot = resolveActiveWorkspaceRoot(options);
              if (!workspaceRoot) {
                sendJsonResponse(res, 400, { ok: false, error: 'No active workspace directory found' });
                return;
              }
              const result = writeImportedFilesToWorkspace(workspaceRoot, body.files);
              sendJsonResponse(res, 200, result);
            } catch (err) {
              sendJsonResponse(res, 400, {
                ok: false,
                error: (err && err.message) ? err.message : 'Import failed'
              });
            }
          });

          req.on('error', function() {
            if (!aborted) {
              aborted = true;
              sendJsonResponse(res, 400, { ok: false, error: 'Request stream error' });
            }
          });
        }

        function getExpectedServerPort() {
          try {
            if (process.env.VSCODIUM_SERVER_PORT) {
              const envPort = parseInt(process.env.VSCODIUM_SERVER_PORT, 10);
              if (envPort > 0) return envPort;
            }
            for (let i = 0; i < process.argv.length; i++) {
              const arg = process.argv[i];
              if (typeof arg !== 'string') continue;
              if (arg.startsWith('--port=')) {
                const p = parseInt(arg.slice('--port='.length), 10);
                if (p > 0) return p;
              }
              if (arg === '--port' && i + 1 < process.argv.length) {
                const p = parseInt(String(process.argv[i + 1]), 10);
                if (p > 0) return p;
              }
            }
          } catch (_) {}
          return 0;
        }

        function isWorkbenchMainProcess(argv, envObj) {
          try {
            const env = envObj || process.env;
            if (env && env.VSCODIUM_SKIP_HTTP_PATCH === '1') return false;
            const entry = String((env && env.VSCODE_ESM_ENTRYPOINT) || '');
            if (entry.includes('extensionHost') || entry.includes('ptyHost') || entry.includes('fileWatcher')) {
              return false;
            }
            const argsArr = Array.isArray(argv) ? argv : process.argv;
            const argsStr = Array.isArray(argsArr) ? argsArr.join(' ') : '';
            if (argsStr.includes('bootstrap-fork') || argsStr.includes('extensionHost')) {
              return false;
            }
            return !entry || argsStr.includes('server-main') || entry.includes('server-main');
          } catch (_) {
            return false;
          }
        }

        function wrapRequestListener(listener) {
          if (typeof listener !== 'function') return listener;
          return function patchedHttpListener(req, res) {
            const rawUrl = (req && req.url) || '';
            const qIdx = rawUrl.indexOf('?');
            const pathname = qIdx === -1 ? rawUrl : rawUrl.slice(0, qIdx);
            const host = (req && req.headers && req.headers.host) || '';

            const expectedPort = getExpectedServerPort();
            const socketPort = (req && req.socket && req.socket.localPort) || 0;
            // Never intercept extension/user HTTP servers (e.g., Live Server on port 5500)
            if (expectedPort > 0 && socketPort > 0 && socketPort !== expectedPort) {
              return listener.call(this, req, res);
            }

            if (pathname === '/__vscodium_import' || pathname.endsWith('/__vscodium_import')) {
              return handleWorkspaceImportRequest(req, res);
            }

            // Supply connection token cookie ONLY for isolated *.localhost subdomain requests to
            // the public static webview harness assets (cookies on 127.0.0.1 do not span *.localhost).
            if (WEBVIEW_HOST_RE.test(host) && PRE_STATIC_RE.test(pathname)) {
              const tok = getExpectedServerToken();
              if (tok) {
                const existing = req.headers.cookie || '';
                if (!existing.includes('vscode-tkn=')) {
                  req.headers.cookie = existing ? existing + '; vscode-tkn=' + tok : 'vscode-tkn=' + tok;
                }
              }
              if (req.method === 'GET' && pathname.endsWith('/pre/index.html')) {
                if (req.headers) delete req.headers['accept-encoding'];
                bufferAndPatchHtmlResponse(res, patchWebviewPreIndexHtml);
              } else if (req.method === 'GET' && pathname.endsWith('/pre/service-worker.js')) {
                if (req.headers) delete req.headers['accept-encoding'];
                bufferAndPatchJsResponse(res, patchWebviewServiceWorkerJs);
              }
              return listener.call(this, req, res);
            }

            if (req && req.method === 'GET' && pathname.endsWith('/out/vs/code/browser/workbench/workbench.js')) {
              if (req.headers) delete req.headers['accept-encoding'];
              patchWorkbenchJsStreamResponse(res);
              return listener.call(this, req, res);
            }

            if (!req || req.method !== 'GET' || (pathname !== '/' && pathname !== '/index.html')) {
              return listener.call(this, req, res);
            }

            // Defense-in-depth: if neither expectedPort nor server-main process applies, never rewrite non-workbench HTML
            if (!isWorkbenchMainProcess()) {
              return listener.call(this, req, res);
            }

            if (req.headers) delete req.headers['accept-encoding'];
            const port = socketPort || expectedPort || 0;
            if (port > 0) {
              bufferAndPatchHtmlResponse(res, function(html) {
                return patchWorkbenchHtml(html, port);
              });
            } else {
              const origSetHeader = res.setHeader.bind(res);
              const origWriteHead = res.writeHead.bind(res);
              res.setHeader = function(name, value) {
                if (typeof name === 'string' && name.toLowerCase() === 'content-security-policy') {
                  value = patchCspHeaderValue(value);
                }
                return origSetHeader(name, value);
              };
              res.writeHead = function(statusCode, statusMessage, headersObj) {
                const hdrs = (typeof statusMessage === 'object' && statusMessage !== null) ? statusMessage : headersObj;
                if (hdrs) {
                  for (const key of Object.keys(hdrs)) {
                    if (key.toLowerCase() === 'content-security-policy') {
                      hdrs[key] = patchCspHeaderValue(hdrs[key]);
                    }
                  }
                }
                return origWriteHead.apply(res, arguments);
              };
            }

            return listener.call(this, req, res);
          };
        }

        if (isWorkbenchMainProcess()) {
          const origCreateServer = http.createServer;
          http.createServer = function patchedCreateServer(options, requestListener) {
            if (typeof options === 'function') {
              return origCreateServer.call(this, wrapRequestListener(options));
            }
            if (typeof requestListener === 'function') {
              return origCreateServer.call(this, options, wrapRequestListener(requestListener));
            }
            const server = origCreateServer.apply(this, arguments);
            const origOn = server.on.bind(server);
            server.on = function(ev, fn) {
              if (ev === 'request' && typeof fn === 'function') {
                return origOn(ev, wrapRequestListener(fn));
              }
              return origOn(ev, fn);
            };
            return server;
          };
          Object.defineProperty(http, '__vscodiumWebviewPatched', { value: true });
        }
        if (typeof globalThis !== 'undefined') {
          globalThis.__vscodiumPatchWebviewPreIndexHtml = patchWebviewPreIndexHtml;
          globalThis.__vscodiumPatchWebviewServiceWorkerJs = patchWebviewServiceWorkerJs;
          globalThis.__vscodiumPatchWorkbenchJsStreamResponse = patchWorkbenchJsStreamResponse;
          globalThis.__vscodiumHandleWorkspaceImportRequest = handleWorkspaceImportRequest;
          globalThis.__vscodiumResolveActiveWorkspaceRoot = resolveActiveWorkspaceRoot;
          globalThis.__vscodiumWriteImportedFilesToWorkspace = writeImportedFilesToWorkspace;
          globalThis.__vscodiumWrapRequestListener = wrapRequestListener;
          globalThis.__vscodiumIsWorkbenchMainProcess = isWorkbenchMainProcess;
          globalThis.__vscodiumGetExpectedServerPort = getExpectedServerPort;
        }
      }
    } catch (err) {
      if (typeof console !== 'undefined' && console.error) {
        console.error('[platform-shim] Warning: Could not install K2 webview HTTP patch:', err);
      }
    }
  }

  if (typeof globalThis !== 'undefined') {
    globalThis.__vscodiumPlatformShim = Object.assign({
      resolveAndroidShell,
      sanitizeWorkerExecArgv,
      buildWorkerEnv,
      findPtySoPath,
      WorkerAsChildProcess,
      patchWebviewPreIndexHtml: globalThis.__vscodiumPatchWebviewPreIndexHtml || null,
      patchWebviewServiceWorkerJs: globalThis.__vscodiumPatchWebviewServiceWorkerJs || null,
      patchWorkbenchJsStreamResponse: globalThis.__vscodiumPatchWorkbenchJsStreamResponse || null,
      handleWorkspaceImportRequest: globalThis.__vscodiumHandleWorkspaceImportRequest || null,
      resolveActiveWorkspaceRoot: globalThis.__vscodiumResolveActiveWorkspaceRoot || null,
      writeImportedFilesToWorkspace: globalThis.__vscodiumWriteImportedFilesToWorkspace || null,
      wrapRequestListener: globalThis.__vscodiumWrapRequestListener || null,
      shimFile: __filename
    }, globalThis.__vscodiumSpawnHelpers || {});
  }
})();
