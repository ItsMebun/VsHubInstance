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

  function buildWorkerEnv(optsEnv) {
    // Preserve caller-supplied env (after VS Code's removeDangerousEnvVariables deleted NODE_OPTIONS, etc.)
    // instead of merging process.env back underneath and leaking NODE_OPTIONS into pty shells.
    const workerEnv = (optsEnv && typeof optsEnv === 'object')
      ? Object.assign({}, optsEnv)
      : Object.assign({}, process.env);

    const inheritedKeys = [
      'VSCODIUM_PTY_SO',
      'VSCODIUM_NATIVE_LIB_DIR',
      'VSCODIUM_TOOLS_DIR',
      'VSCODIUM_TOOLS_BIN',
      'VSCODIUM_FALLBACK_FUNCS',
      'LD_LIBRARY_PATH',
      'PATH',
      'TERMINFO',
      'SSL_CERT_FILE',
      'OPENSSL_CONF',
      'CURL_CA_BUNDLE',
      'GIT_SSL_CAINFO',
      'GIT_EXEC_PATH',
      'GIT_TEMPLATE_DIR',
      'GIT_CONFIG_NOSYSTEM',
      'PAGER',
      'LESS',
      'LANG',
      'ENV'
    ];
    for (const key of inheritedKeys) {
      if (!workerEnv[key] && process.env[key]) {
        workerEnv[key] = process.env[key];
      }
    }
    workerEnv.SHELL = resolveAndroidShell(workerEnv.SHELL);
    return workerEnv;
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
          const envCopy = Object.assign({}, nextOptions.env);
          const resolvedEnvShell = resolveAndroidShell(envCopy.SHELL);
          if (resolvedEnvShell) {
            envCopy.SHELL = resolvedEnvShell;
          }
          nextOptions.env = envCopy;
        }

        if (resolvedArgs !== undefined) {
          return origFork.call(this, modulePath, resolvedArgs, nextOptions);
        }
        return origFork.call(this, modulePath, nextOptions);
      };

      Object.defineProperty(childProcess, '__vscodiumForkPatched', { value: true });
    }
  } catch (err) {
    if (typeof console !== 'undefined' && console.error) {
      console.error('[platform-shim] Warning: Could not patch child_process.fork:', err);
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

        const exports = origLoad.apply(this, arguments);

        if (typeof request === 'string' &&
            (request === 'node-pty' || request.endsWith('/node-pty') || request.endsWith('/node-pty/lib/index.js')) &&
            exports && typeof exports.spawn === 'function' && !exports.__vscodiumSpawnPatched) {
          const origSpawn = exports.spawn;
          const cpSync = require('child_process').execFileSync;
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
            if (safeOpt.env) {
              const envCopy = Object.assign({}, safeOpt.env);
              if (envCopy.SHELL) envCopy.SHELL = resolveAndroidShell(envCopy.SHELL);
              safeOpt.env = envCopy;
            }
            let safeFile = resolveAndroidShell(file);
            let safeArgs = Array.isArray(args) ? args.slice() : args;
            if (!probeShellExecutable(safeFile, safeOpt.env)) {
              const fallbackCandidates = [getBundledBashPath(), ANDROID_SHELL].filter(Boolean);
              let picked = false;
              for (const fb of fallbackCandidates) {
                if (fb !== safeFile && probeShellExecutable(fb, safeOpt.env)) {
                  console.warn('[platform-shim] Falling back terminal shell from ' + safeFile + ' to ' + fb);
                  safeFile = fb;
                  if (fb === ANDROID_SHELL) {
                    safeArgs = ['-i'];
                  }
                  picked = true;
                  break;
                }
              }
              if (!picked && fs.existsSync(ANDROID_SHELL)) {
                safeFile = ANDROID_SHELL;
                safeArgs = ['-i'];
              }
            }
            if (safeOpt.env) {
              safeOpt.env.SHELL = safeFile;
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
                    mobileDefaults,
                    (cfg.configurationDefaults && typeof cfg.configurationDefaults === 'object')
                      ? cfg.configurationDefaults
                      : {}
                  );
                }
                return prefix + escapeHtmlAttr(JSON.stringify(cfg)) + suffix;
              } catch (_) {
                return full;
              }
            }
          );

          const assets = getMobileAssets();
          if (assets && patched.indexOf('vscodium-mobile-css') === -1 && patched.indexOf('</head>') !== -1) {
            const nonceMatch = patched.match(/<script\s+[^>]*nonce=["']([^"']+)["']/i);
            const nonceAttr = nonceMatch ? ' nonce="' + escapeHtmlAttr(nonceMatch[1]) + '"' : '';
            const safeCss = assets.css.replace(/<\/style/gi, '<\\/style');
            const safeJs = assets.js.replace(/<\/script/gi, '<\\/script');
            const injection =
              (safeCss ? '\n<style id="vscodium-mobile-css">' + safeCss + '</style>' : '') +
              (safeJs
                ? '\n<script id="vscodium-mobile-js"' + nonceAttr + '>window.__vscodiumMobileUiHash=' +
                  JSON.stringify(assets.hash) + ';\n' + safeJs + '\n</script>'
                : '');
            patched = patched.replace('</head>', injection + '\n</head>');
          }

          return patched;
        }

        const PRE_STATIC_RE = /^\/[^/]+\/static\/out\/vs\/workbench\/contrib\/webview\/browser\/pre\/.*$/;
        const WEBVIEW_HOST_RE = /^[a-z0-9-]+(?:\.[a-z0-9-]+)*\.localhost(?::\d+)?$/i;

        function wrapRequestListener(listener) {
          if (typeof listener !== 'function') return listener;
          return function patchedHttpListener(req, res) {
            const rawUrl = (req && req.url) || '';
            const qIdx = rawUrl.indexOf('?');
            const pathname = qIdx === -1 ? rawUrl : rawUrl.slice(0, qIdx);
            const host = (req && req.headers && req.headers.host) || '';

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
              return listener.call(this, req, res);
            }

            if (!req || req.method !== 'GET' || (pathname !== '/' && pathname !== '/index.html')) {
              return listener.call(this, req, res);
            }

            const port = (req.socket && req.socket.localPort) ||
              parseInt(process.env.VSCODIUM_SERVER_PORT || '0', 10) || 0;

            const origSetHeader = res.setHeader.bind(res);
            const origWriteHead = res.writeHead.bind(res);
            const origWrite = res.write.bind(res);
            const origEnd = res.end.bind(res);

            let shouldBufferHtml = false;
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
              if (statusCode === 200 && String(ct).toLowerCase().includes('text/html') && port > 0) {
                shouldBufferHtml = true;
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
              if (shouldBufferHtml) {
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
              if (shouldBufferHtml) {
                if (chunk && typeof chunk !== 'function') {
                  chunks.push(Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk, typeof encoding === 'string' ? encoding : 'utf8'));
                }
                const html = Buffer.concat(chunks).toString('utf8');
                const patched = patchWorkbenchHtml(html, port);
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

            return listener.call(this, req, res);
          };
        }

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
    } catch (err) {
      if (typeof console !== 'undefined' && console.error) {
        console.error('[platform-shim] Warning: Could not install K2 webview HTTP patch:', err);
      }
    }
  }

  if (typeof globalThis !== 'undefined') {
    globalThis.__vscodiumPlatformShim = {
      resolveAndroidShell,
      sanitizeWorkerExecArgv,
      buildWorkerEnv,
      findPtySoPath,
      WorkerAsChildProcess,
      shimFile: __filename
    };
  }
})();
