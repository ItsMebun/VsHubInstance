// preload-network-dns.js
// Clean-room Node.js network routing & DNS cache preload for Android arm64 (Bionic libnode.so).
// Preloaded via preload-platform-shim.js inside VSCodium's local Node.js server process.
//
// Design invariants:
// - Uses strictly the Android system DNS resolver (libc getaddrinfo / netd via Node's orig dns.lookup,
//   plus Android ConnectivityManager-discovered DNS servers via VSCODIUM_DNS_SERVERS / runtime resolv.conf).
// - Never hardcodes IPs, never uses third-party DoH resolvers, mirrors, or proxies.
// - Never disables or relaxes TLS certificate verification.
// - Orders dual-stack results IPv4-first (respecting explicit family: 6) and sets fast Happy Eyeballs
//   failover timeout so unreachable mobile IPv6 routes do not stall extension marketplace requests.

'use strict';

(function installNetworkRouting() {
  const fs = require('fs');
  const path = require('path');
  const dns = require('dns');
  const net = require('net');
  const http = require('http');
  const https = require('https');

  if (globalThis.__vscodiumNetworkRoutingInstalled) {
    return;
  }
  globalThis.__vscodiumNetworkRoutingInstalled = true;

  const CACHE_TTL_MS = 60_000;
  const STALE_FALLBACK_MAX_MS = 300_000;
  const MAX_CACHE_ENTRIES = 128;
  const AUTO_SELECT_FAMILY_TIMEOUT_MS = 500;
  const KEEP_ALIVE_MSECS = 15_000;

  const debugTiming = () => process.env.VSCODIUM_DEBUG_TIMING === '1';

  function isValidSystemDnsIp(rawIp) {
    if (typeof rawIp !== 'string') return false;
    const ip = rawIp.trim();
    if (!ip || net.isIP(ip) === 0) return false;
    const lower = ip.toLowerCase();
    if (lower === '0.0.0.0' || lower === '::' || lower === '127.0.0.1' || lower === '::1') return false;
    if (lower.startsWith('fe80:')) return false;
    return true;
  }

  function resolveRuntimeResolvConfPath() {
    const toolsDir = process.env.VSCODIUM_TOOLS_DIR;
    if (toolsDir) {
      return path.resolve(toolsDir, '..', 'e', 'resolv.conf');
    }
    const homeDir = process.env.HOME;
    if (homeDir) {
      const cand = path.resolve(homeDir, '..', '..', 'e', 'resolv.conf');
      if (fs.existsSync(cand)) return cand;
    }
    return null;
  }

  function readConfiguredDnsServers() {
    const servers = [];
    const seen = new Set();
    const pushIp = (candidate) => {
      if (!isValidSystemDnsIp(candidate)) return;
      const clean = candidate.trim();
      if (!seen.has(clean)) {
        seen.add(clean);
        servers.push(clean);
      }
    };

    const resolvPath = resolveRuntimeResolvConfPath();
    if (resolvPath && fs.existsSync(resolvPath)) {
      try {
        const lines = fs.readFileSync(resolvPath, 'utf8').split(/\r?\n/);
        for (const line of lines) {
          const m = /^\s*nameserver\s+([^\s#]+)/i.exec(line);
          if (m) pushIp(m[1]);
        }
      } catch (_) {}
    }

    const envDns = process.env.VSCODIUM_DNS_SERVERS || '';
    if (envDns) {
      for (const part of envDns.split(',')) {
        pushIp(part);
      }
    }

    servers.sort((a, b) => {
      const fa = net.isIP(a);
      const fb = net.isIP(b);
      if (fa === fb) return 0;
      return fa === 4 ? -1 : 1;
    });
    return servers;
  }

  let lastResolvMtimeMs = -1;

  function applyConfiguredDnsServers() {
    const servers = readConfiguredDnsServers();
    if (servers.length === 0 || typeof dns.setServers !== 'function') {
      return servers;
    }
    try {
      const current = typeof dns.getServers === 'function' ? dns.getServers() : [];
      if (current.join(',') !== servers.join(',')) {
        dns.setServers(servers);
        if (debugTiming()) {
          console.error(`[Timing][DNS] setServers=[${servers.join(',')}]`);
        }
      }
    } catch (_) {}
    return servers;
  }

  function syncResolvConfIfChanged() {
    try {
      const resolvPath = resolveRuntimeResolvConfPath();
      if (!resolvPath || !fs.existsSync(resolvPath)) return false;
      const st = fs.statSync(resolvPath);
      if (st && typeof st.mtimeMs === 'number' && st.mtimeMs !== lastResolvMtimeMs) {
        const hadPrev = lastResolvMtimeMs !== -1;
        lastResolvMtimeMs = st.mtimeMs;
        applyConfiguredDnsServers();
        if (hadPrev) {
          return true;
        }
      }
    } catch (_) {}
    return false;
  }

  syncResolvConfIfChanged();
  applyConfiguredDnsServers();

  // 1. Prefer IPv4 ordering & fast Happy Eyeballs attempt fallback
  try {
    if (typeof dns.setDefaultResultOrder === 'function') {
      dns.setDefaultResultOrder('ipv4first');
    }
  } catch (_) {}

  try {
    if (typeof net.setDefaultAutoSelectFamilyAttemptTimeout === 'function') {
      net.setDefaultAutoSelectFamilyAttemptTimeout(AUTO_SELECT_FAMILY_TIMEOUT_MS);
    }
  } catch (_) {}

  // 2. Enable socket keep-alive reuse on standard global HTTP/HTTPS agents
  function configureAgentKeepAlive(agent) {
    if (!agent) return;
    agent.keepAlive = true;
    if (typeof agent.keepAliveMsecs === 'number') {
      agent.keepAliveMsecs = KEEP_ALIVE_MSECS;
    }
    if (!Number.isFinite(agent.maxSockets) || agent.maxSockets > 32) {
      agent.maxSockets = 24;
    }
    if (!Number.isFinite(agent.maxFreeSockets) || agent.maxFreeSockets < 6) {
      agent.maxFreeSockets = 8;
    }
  }

  try {
    configureAgentKeepAlive(http.globalAgent);
    configureAgentKeepAlive(https.globalAgent);
  } catch (_) {}

  // 3. Smart routing metrics (per host|ip|port RTT EWMA + cooldown + background TCP probes)
  const ipMetrics = new Map();
  const inFlightProbes = new Set();
  const MAX_ROUTE_METRICS = 256;
  const ROUTE_PROBE_TTL_MS = 90_000;
  const ROUTE_PROBE_TIMEOUT_MS = 1_200;

  function routeMetricKey(host, ip, port) {
    return `${String(host || '').toLowerCase()}|${ip}|${port || 0}`;
  }

  function touchRouteMetric(key, entry) {
    if (ipMetrics.has(key)) {
      ipMetrics.delete(key);
    }
    while (ipMetrics.size >= MAX_ROUTE_METRICS) {
      const oldest = ipMetrics.keys().next().value;
      if (oldest === undefined) break;
      ipMetrics.delete(oldest);
    }
    ipMetrics.set(key, entry);
  }

  function recordRouteOutcome(host, ip, port, rttMs, ok) {
    if (!host || !ip || net.isIP(ip) === 0) return;
    const key = routeMetricKey(host, ip, port);
    const now = Date.now();
    const prev = ipMetrics.get(key) || { rttEwmaMs: null, failures: 0, cooldownUntil: 0, lastUpdated: 0 };
    if (ok) {
      const sample = Math.max(1, Number(rttMs) || 1);
      const nextRtt = prev.rttEwmaMs == null ? sample : (prev.rttEwmaMs * 0.65 + sample * 0.35);
      touchRouteMetric(key, {
        rttEwmaMs: nextRtt,
        failures: 0,
        cooldownUntil: 0,
        lastUpdated: now
      });
    } else {
      const failures = prev.failures + 1;
      const backoffMs = Math.min(60_000, 3_000 * Math.pow(2, Math.min(4, failures - 1)));
      touchRouteMetric(key, {
        rttEwmaMs: prev.rttEwmaMs,
        failures,
        cooldownUntil: now + backoffMs,
        lastUpdated: now
      });
    }
  }

  function selectOptimalRecords(host, port, records, requestedFamily) {
    if (!Array.isArray(records) || records.length <= 1) return records;
    const now = Date.now();
    const normalizedHost = String(host || '').trim().toLowerCase();
    const scored = records.map((r, idx) => {
      const m = ipMetrics.get(routeMetricKey(normalizedHost, r.address, port));
      const inCooldown = Boolean(m && m.cooldownUntil > now);
      const rtt = m && typeof m.rttEwmaMs === 'number' ? m.rttEwmaMs : Number.POSITIVE_INFINITY;
      const failures = m ? m.failures : 0;
      return { address: r.address, family: r.family, inCooldown, rtt, failures, idx };
    });

    const healthy = scored.filter((item) => !item.inCooldown);
    const pool = healthy.length > 0 ? scored : scored;

    pool.sort((a, b) => {
      if (a.inCooldown !== b.inCooldown) return a.inCooldown ? 1 : -1;
      if (requestedFamily !== 4 && requestedFamily !== 6 && a.family !== b.family) {
        return a.family === 4 ? -1 : 1;
      }
      if (a.failures !== b.failures) return a.failures - b.failures;
      if (a.rtt !== b.rtt) return a.rtt - b.rtt;
      return a.idx - b.idx;
    });

    return pool.map((item) => ({ address: item.address, family: item.family }));
  }

  function probeCandidateIps(host, port, records) {
    if (!host || !port || !Array.isArray(records) || records.length <= 1) return;
    if (isLoopbackOrIp(host)) return;
    const normalizedHost = String(host).trim().toLowerCase();
    const probeGroupKey = `${normalizedHost}:${port}`;
    if (inFlightProbes.has(probeGroupKey)) return;

    const now = Date.now();
    const candidates = records.slice(0, 3).filter((r) => {
      const m = ipMetrics.get(routeMetricKey(normalizedHost, r.address, port));
      return !m || (now - m.lastUpdated) > ROUTE_PROBE_TTL_MS;
    });
    if (candidates.length === 0) return;

    inFlightProbes.add(probeGroupKey);
    let remaining = candidates.length;
    const finishOne = () => {
      remaining--;
      if (remaining <= 0) {
        inFlightProbes.delete(probeGroupKey);
      }
    };

    for (const rec of candidates) {
      const t0 = Date.now();
      let settled = false;
      try {
        const sock = net.connect({ host: rec.address, port, family: rec.family });
        sock.setTimeout(ROUTE_PROBE_TIMEOUT_MS);
        const done = (ok) => {
          if (settled) return;
          settled = true;
          recordRouteOutcome(normalizedHost, rec.address, port, Date.now() - t0, ok);
          try { sock.destroy(); } catch (_) {}
          finishOne();
        };
        sock.once('connect', () => done(true));
        sock.once('timeout', () => done(false));
        sock.once('error', () => done(false));
      } catch (_) {
        finishOne();
      }
    }
  }

  // 4. Bounded-TTL, bounded-size in-memory DNS lookup cache + in-flight deduplication
  const cache = new Map();
  const inFlight = new Map();
  const stats = {
    hits: 0,
    misses: 0,
    deduped: 0,
    errors: 0,
    caresFallbacks: 0,
    staleFallbacks: 0,
    smartRoutes: 0,
    chunkedDownloads: 0,
    chunkedBytes: 0,
    chunkRetries: 0,
    singleStreamFallbacks: 0
  };

  function isLoopbackOrIp(hostname) {
    if (!hostname || typeof hostname !== 'string') return true;
    const lower = hostname.trim().toLowerCase();
    if (lower === 'localhost' || lower === 'localhost.localdomain' || lower.endsWith('.localhost')) {
      return true;
    }
    return net.isIP(lower) !== 0;
  }

  function normalizeOptions(optionsOrCb, maybeCb) {
    let options = {};
    let callback = maybeCb;

    if (typeof optionsOrCb === 'function') {
      callback = optionsOrCb;
    } else if (typeof optionsOrCb === 'number') {
      options = { family: optionsOrCb };
    } else if (optionsOrCb && typeof optionsOrCb === 'object') {
      options = Object.assign({}, optionsOrCb);
    }

    return { options, callback };
  }

  function sortAddresses(records, requestedFamily) {
    if (!Array.isArray(records) || records.length <= 1) return records;
    const copy = records.map((r) => ({ address: r.address, family: r.family }));
    if (requestedFamily === 4 || requestedFamily === 6) {
      return copy;
    }
    copy.sort((a, b) => {
      if (a.family === b.family) return 0;
      return a.family === 4 ? -1 : 1;
    });
    return copy;
  }

  function deliverCached(records, wantsAll, callback) {
    if (wantsAll) {
      const cloned = records.map((r) => ({ address: r.address, family: r.family }));
      queueMicrotask(() => callback(null, cloned));
    } else {
      const first = records[0];
      queueMicrotask(() => callback(null, first.address, first.family));
    }
  }

  function setCacheEntry(key, records, now) {
    if (cache.has(key)) {
      cache.delete(key);
    }
    while (cache.size >= MAX_CACHE_ENTRIES) {
      const oldestKey = cache.keys().next().value;
      if (oldestKey === undefined) break;
      cache.delete(oldestKey);
    }
    cache.set(key, {
      records,
      cachedAt: now,
      expiresAt: now + CACHE_TTL_MS
    });
  }

  function resolveViaSystemCaresServers(hostname, requestedFamily, cb) {
    const servers = applyConfiguredDnsServers();
    const validActive = (typeof dns.getServers === 'function' ? dns.getServers() : servers).filter(isValidSystemDnsIp);
    if (validActive.length === 0) {
      cb(null, []);
      return;
    }

    const tryV4 = requestedFamily === 0 || requestedFamily === 4;
    const tryV6 = requestedFamily === 0 || requestedFamily === 6;
    const records = [];
    let pending = (tryV4 ? 1 : 0) + (tryV6 ? 1 : 0);
    if (pending === 0) {
      cb(null, []);
      return;
    }

    const done = () => {
      pending--;
      if (pending === 0) {
        cb(null, sortAddresses(records, requestedFamily));
      }
    };

    if (tryV4 && typeof dns.resolve4 === 'function') {
      dns.resolve4(hostname, (err4, addrs4) => {
        if (!err4 && Array.isArray(addrs4)) {
          for (const a of addrs4) {
            if (net.isIP(a) === 4) records.push({ address: a, family: 4 });
          }
        }
        done();
      });
    } else if (tryV4) {
      done();
    }

    if (tryV6 && typeof dns.resolve6 === 'function') {
      dns.resolve6(hostname, (err6, addrs6) => {
        if (!err6 && Array.isArray(addrs6)) {
          for (const a of addrs6) {
            if (net.isIP(a) === 6) records.push({ address: a, family: 6 });
          }
        }
        done();
      });
    } else if (tryV6) {
      done();
    }
  }

  function createCachedLookup(origLookup) {
    return function cachedDnsLookup(hostname, optionsOrCb, maybeCb) {
      const { options, callback } = normalizeOptions(optionsOrCb, maybeCb);
      if (typeof callback !== 'function') {
        return origLookup(hostname, optionsOrCb, maybeCb);
      }

      if (isLoopbackOrIp(hostname)) {
        return origLookup(hostname, optionsOrCb, callback);
      }

      if (syncResolvConfIfChanged()) {
        cache.clear();
      }

      const requestedFamily = options.family === 4 || options.family === 6 ? options.family : 0;
      const hints = typeof options.hints === 'number' ? options.hints : 0;
      const wantsAll = Boolean(options.all);
      const normalizedHost = String(hostname).trim().toLowerCase();
      const smartPort = options && options.__vscRoutePort ? options.__vscRoutePort : 443;
      const cacheKey = `${normalizedHost}|f=${requestedFamily}|h=${hints}`;
      const now = Date.now();

      let staleRecords = null;
      const cached = cache.get(cacheKey);
      if (cached) {
        if (cached.expiresAt > now && cached.records.length > 0) {
          stats.hits++;
          cache.delete(cacheKey);
          cache.set(cacheKey, cached);
          const orderedCached = selectOptimalRecords(normalizedHost, smartPort, cached.records, requestedFamily);
          if (orderedCached.length > 1) {
            probeCandidateIps(normalizedHost, smartPort, orderedCached);
          }
          if (debugTiming()) {
            console.error(`[Timing][DNS] hit host=${normalizedHost} family=${requestedFamily} entries=${orderedCached.length}`);
          }
          deliverCached(orderedCached, wantsAll, callback);
          return;
        }
        if (cached.records.length > 0 && cached.cachedAt && (now - cached.cachedAt) <= STALE_FALLBACK_MAX_MS) {
          staleRecords = cached.records;
        }
        cache.delete(cacheKey);
      }

      const existingFlight = inFlight.get(cacheKey);
      if (existingFlight) {
        stats.deduped++;
        existingFlight.push({ wantsAll, callback });
        return;
      }

      stats.misses++;
      const waiters = [{ wantsAll, callback }];
      inFlight.set(cacheKey, waiters);

      const t0 = Date.now();
      const lookupOpts = Object.assign({}, options, { all: true });
      delete lookupOpts.__vscRoutePort;
      if (requestedFamily === 0 && !('order' in lookupOpts)) {
        lookupOpts.order = 'ipv4first';
      }

      const finishSuccess = (ordered, elapsedMs) => {
        inFlight.delete(cacheKey);
        setCacheEntry(cacheKey, ordered, Date.now());
        const routed = selectOptimalRecords(normalizedHost, smartPort, ordered, requestedFamily);
        if (routed.length > 1) {
          probeCandidateIps(normalizedHost, smartPort, routed);
        }
        if (debugTiming()) {
          console.error(`[Timing][DNS] miss host=${normalizedHost} family=${requestedFamily} resolved=${routed[0].address} count=${routed.length} ms=${elapsedMs}`);
        }
        for (const w of waiters) {
          if (w.wantsAll) {
            w.callback(null, routed.map((r) => ({ address: r.address, family: r.family })));
          } else {
            w.callback(null, routed[0].address, routed[0].family);
          }
        }
      };

      const finishFailure = (err, elapsedMs) => {
        inFlight.delete(cacheKey);
        if (staleRecords && staleRecords.length > 0) {
          stats.staleFallbacks++;
          setCacheEntry(cacheKey, staleRecords, Date.now());
          const routedStale = selectOptimalRecords(normalizedHost, smartPort, staleRecords, requestedFamily);
          if (debugTiming()) {
            console.error(`[Timing][DNS] stale-fallback host=${normalizedHost} resolved=${routedStale[0].address} ms=${elapsedMs}`);
          }
          for (const w of waiters) {
            if (w.wantsAll) {
              w.callback(null, routedStale.map((r) => ({ address: r.address, family: r.family })));
            } else {
              w.callback(null, routedStale[0].address, routedStale[0].family);
            }
          }
          return;
        }
        stats.errors++;
        if (debugTiming()) {
          console.error(`[Timing][DNS] error host=${normalizedHost} ms=${elapsedMs} err=${err ? err.code || err.message : 'empty'}`);
        }
        const failureErr = err || new Error(`DNS lookup returned empty records for ${normalizedHost}`);
        for (const w of waiters) {
          w.callback(failureErr);
        }
      };

      const runCaresFallback = (origErr) => {
        resolveViaSystemCaresServers(normalizedHost, requestedFamily, (_fbErr, fbResults) => {
          if (Array.isArray(fbResults) && fbResults.length > 0) {
            stats.caresFallbacks++;
            if (debugTiming()) {
              console.error(`[Timing][DNS] cares-fallback host=${normalizedHost} resolved=${fbResults[0].address}`);
            }
            finishSuccess(fbResults, Date.now() - t0);
            return;
          }
          finishFailure(origErr, Date.now() - t0);
        });
      };

      origLookup(hostname, lookupOpts, (err, results) => {
        const elapsedMs = Date.now() - t0;

        if (!err && Array.isArray(results) && results.length > 0) {
          finishSuccess(sortAddresses(results, requestedFamily), elapsedMs);
          return;
        }

        const resolvChanged = syncResolvConfIfChanged();
        if (resolvChanged || (err && (err.code === 'EAI_AGAIN' || err.code === 'ETIMEOUT'))) {
          origLookup(hostname, lookupOpts, (retryErr, retryResults) => {
            if (!retryErr && Array.isArray(retryResults) && retryResults.length > 0) {
              finishSuccess(sortAddresses(retryResults, requestedFamily), Date.now() - t0);
              return;
            }
            runCaresFallback(retryErr || err);
          });
          return;
        }

        runCaresFallback(err);
      });
    };
  }

  const origLookup = dns.lookup.bind(dns);
  const patchedLookup = createCachedLookup(origLookup);
  dns.lookup = patchedLookup;

  if (dns.promises && typeof dns.promises.lookup === 'function') {
    dns.promises.lookup = function cachedPromisesLookup(hostname, options) {
      const wantsAll = Boolean(options && typeof options === 'object' && options.all);
      return new Promise((resolve, reject) => {
        patchedLookup(hostname, options, (err, addressOrList, family) => {
          if (err) {
            reject(err);
          } else if (wantsAll) {
            resolve(addressOrList);
          } else {
            resolve({ address: addressOrList, family });
          }
        });
      });
    };
  }

  // 5. Smart Routing + Parallel HTTP 206 Range Chunked Download Accelerator
  const { EventEmitter } = require('events');
  const { PassThrough } = require('stream');

  const origHttpRequest = http.request.bind(http);
  const origHttpsRequest = https.request.bind(https);
  const origHttpGet = http.get.bind(http);
  const origHttpsGet = https.get.bind(https);

  const PROBE_CHUNK_BYTES = 65_536; // 64 KiB
  const MIN_CHUNKED_TOTAL_BYTES = 262_144; // 256 KiB
  const TARGET_CHUNK_WORKERS = 6;
  const MAX_CHUNK_SIZE_BYTES = 2 * 1024 * 1024; // 2 MiB
  const MIN_CHUNK_SIZE_BYTES = 262_144; // 256 KiB
  const MAX_BUFFERED_CHUNKS = 12;
  const MAX_CHUNK_RETRIES = 3;
  const MAX_REDIRECT_HOPS = 6;

  function parseRequestArgs(defaultProtocol, urlOrOptions, maybeOptions, maybeCb) {
    let urlObj = null;
    let opts = {};
    let cb = null;

    if (typeof urlOrOptions === 'string' || (urlOrOptions && typeof URL !== 'undefined' && urlOrOptions instanceof URL)) {
      urlObj = typeof urlOrOptions === 'string' ? new URL(urlOrOptions) : urlOrOptions;
      if (typeof maybeOptions === 'function') {
        cb = maybeOptions;
      } else if (maybeOptions && typeof maybeOptions === 'object') {
        opts = Object.assign({}, maybeOptions);
        if (typeof maybeCb === 'function') cb = maybeCb;
      }
    } else {
      opts = urlOrOptions && typeof urlOrOptions === 'object' ? Object.assign({}, urlOrOptions) : {};
      if (typeof maybeOptions === 'function') cb = maybeOptions;
    }

    const protocol = (opts.protocol || (urlObj && urlObj.protocol) || defaultProtocol || 'https:').toLowerCase();
    const hostname = opts.hostname || opts.host || (urlObj && urlObj.hostname) || '';
    const defaultPort = protocol === 'https:' ? 443 : 80;
    const rawPort = opts.port || (urlObj && urlObj.port ? Number(urlObj.port) : defaultPort);
    const port = Number(rawPort) || defaultPort;
    const pathPart = opts.path || (urlObj ? `${urlObj.pathname || '/'}${urlObj.search || ''}` : '/');
    const method = String(opts.method || 'GET').toUpperCase();
    const headers = Object.assign({}, opts.headers || {});

    return {
      urlObj,
      opts,
      cb,
      protocol,
      hostname,
      port,
      path: pathPart,
      method,
      headers
    };
  }

  function hasHeaderCaseInsensitive(headers, name) {
    if (!headers || typeof headers !== 'object') return false;
    const target = String(name).toLowerCase();
    for (const k of Object.keys(headers)) {
      if (k.toLowerCase() === target && headers[k] != null && headers[k] !== '') {
        return true;
      }
    }
    return false;
  }

  function cloneHeadersWithoutRangeOrAuth(headers, stripSensitive) {
    const out = {};
    if (!headers || typeof headers !== 'object') return out;
    for (const k of Object.keys(headers)) {
      const lower = k.toLowerCase();
      if (lower === 'range' || lower === 'if-range' || lower === 'host' || lower === 'content-length') continue;
      if (stripSensitive && (lower === 'authorization' || lower === 'cookie' || lower === 'proxy-authorization')) continue;
      out[k] = headers[k];
    }
    return out;
  }

  function isChunkEligibleRequest(reqInfo) {
    if (process.env.VSCODIUM_DISABLE_CHUNKED_DOWNLOAD === '1') return false;
    if (!reqInfo || reqInfo.method !== 'GET') return false;
    if (!reqInfo.hostname || reqInfo.opts.socketPath) return false;
    if (hasHeaderCaseInsensitive(reqInfo.headers, 'range') ||
        hasHeaderCaseInsensitive(reqInfo.headers, 'if-range') ||
        hasHeaderCaseInsensitive(reqInfo.headers, 'x-vscodium-no-chunk')) {
      return false;
    }
    if (typeof reqInfo.opts.createConnection === 'function' || typeof reqInfo.opts.lookup === 'function') {
      return false;
    }
    if (globalThis.__vscodiumEnableTestChunking === true || process.env.VSCODIUM_TEST_CHUNKING === '1') {
      return true;
    }
    const hostLower = String(reqInfo.hostname).toLowerCase();
    const rawPath = String(reqInfo.path || '/');
    const pathNoQuery = rawPath.split('?')[0].split('#')[0];
    const fullTarget = `${hostLower}${rawPath}`;
    if (isLoopbackOrIp(hostLower)) {
      return false;
    }
    if (/\.(?:json|png|jpe?g|gif|webp|svg|ico|md|txt|map|wasm|css|js|xml)$/i.test(pathNoQuery)) {
      return false;
    }
    return (
      /\.(?:vsix|whl|tar\.gz|tgz|zip|deb|rpm|appimage)(?:$|[?#])/i.test(fullTarget) ||
      /\/(?:vspackage|releases\/download|packages)\//i.test(fullTarget) ||
      /\/_apis\/public\/gallery\/.*\/AssetType\//i.test(fullTarget) ||
      /\/api\/[^/]+\/[^/]+(?:\/[^/]+)?\/file\//i.test(pathNoQuery) ||
      /(?:^|\.)(?:eclipsecontent\.org|vsassets\.io|objects\.githubusercontent\.com|files\.pythonhosted\.org)$/i.test(hostLower)
    );
  }

  function parseContentRangeHeader(val) {
    if (typeof val !== 'string') return null;
    const m = /^bytes\s+(\d+)-(\d+)\/(\d+|\*)$/i.exec(val.trim());
    if (!m) return null;
    const start = Number(m[1]);
    const end = Number(m[2]);
    const total = m[3] === '*' ? NaN : Number(m[3]);
    if (!Number.isFinite(start) || !Number.isFinite(end) || end < start) return null;
    return { start, end, total: Number.isFinite(total) ? total : null };
  }

  function createSmartSocketLookup(hostname, port) {
    return function smartRouteLookup(host, opts, cb) {
      const lookupOpts = Object.assign(
        typeof opts === 'number' ? { family: opts } : (opts || {}),
        { __vscRoutePort: port }
      );
      patchedLookup(host || hostname, lookupOpts, cb);
    };
  }

  function wireSmartSocketTelemetry(req, hostname, port) {
    if (!req || !hostname || isLoopbackOrIp(hostname)) return;
    stats.smartRoutes++;
    const startedAt = Date.now();
    req.on('socket', (sock) => {
      if (!sock || sock.__vscSmartRouteWired) return;
      sock.__vscSmartRouteWired = true;
      const onConnect = () => {
        if (sock.remoteAddress) {
          recordRouteOutcome(hostname, sock.remoteAddress, port, Date.now() - startedAt, true);
        }
      };
      const onFail = () => {
        if (sock.remoteAddress) {
          recordRouteOutcome(hostname, sock.remoteAddress, port, Date.now() - startedAt, false);
        }
      };
      sock.once('connect', onConnect);
      sock.once('error', onFail);
      sock.once('timeout', onFail);
    });
  }

  function buildRawRequestOptions(target, extraHeaders) {
    const rawOpts = Object.assign({}, target.opts);
    delete rawOpts.url;
    rawOpts.protocol = target.protocol;
    rawOpts.hostname = target.hostname;
    rawOpts.port = target.port;
    rawOpts.path = target.path;
    rawOpts.method = 'GET';
    if (!rawOpts.lookup && !isLoopbackOrIp(target.hostname)) {
      rawOpts.lookup = createSmartSocketLookup(target.hostname, target.port);
    }
    rawOpts.headers = Object.assign({}, target.headers, extraHeaders || {});
    return rawOpts;
  }

  function dispatchRawRequest(target, extraHeaders, responseCb) {
    const rawOpts = buildRawRequestOptions(target, extraHeaders);
    const requester = target.protocol === 'https:' ? origHttpsRequest : origHttpRequest;
    const req = requester(rawOpts, responseCb);
    wireSmartSocketTelemetry(req, target.hostname, target.port);
    return req;
  }

  function decorateIncomingStream(stream, req, statusCode, statusMessage, headersObj) {
    stream.statusCode = statusCode;
    stream.statusMessage = statusMessage || 'OK';
    stream.headers = headersObj;
    stream.rawHeaders = [];
    for (const [k, v] of Object.entries(headersObj)) {
      if (Array.isArray(v)) {
        for (const item of v) {
          stream.rawHeaders.push(k, String(item));
        }
      } else if (v != null) {
        stream.rawHeaders.push(k, String(v));
      }
    }
    stream.httpVersion = '1.1';
    stream.httpVersionMajor = 1;
    stream.httpVersionMinor = 1;
    stream.complete = false;
    stream.aborted = false;
    stream.req = req;
    const origEnd = stream.end.bind(stream);
    stream.end = function patchedStreamEnd() {
      stream.complete = true;
      return origEnd.apply(stream, arguments);
    };
    return stream;
  }

  function executeChunkedDownloadFacade(reqInfo) {
    const facade = new EventEmitter();
    facade.method = reqInfo.method;
    facade.path = reqInfo.path;
    facade.host = reqInfo.hostname;
    facade.protocol = reqInfo.protocol;
    facade.aborted = false;
    facade.destroyed = false;

    const activeChildReqs = new Set();
    let activeStream = null;
    let settledError = false;
    let timeoutMs = typeof reqInfo.opts.timeout === 'number' ? reqInfo.opts.timeout : 0;
    let timeoutHandle = null;
    const timeoutListeners = [];

    function resetIdleTimer() {
      if (timeoutHandle) {
        clearTimeout(timeoutHandle);
        timeoutHandle = null;
      }
      if (timeoutMs > 0 && !facade.destroyed && !settledError) {
        timeoutHandle = setTimeout(() => {
          facade.emit('timeout');
          for (const fn of timeoutListeners) {
            try { fn.call(facade); } catch (_) {}
          }
        }, timeoutMs);
      }
    }

    function clearIdleTimer() {
      if (timeoutHandle) {
        clearTimeout(timeoutHandle);
        timeoutHandle = null;
      }
    }

    function cleanupChildren() {
      clearIdleTimer();
      for (const r of activeChildReqs) {
        try { r.destroy(); } catch (_) {}
      }
      activeChildReqs.clear();
    }

    function failFacade(err) {
      if (settledError) return;
      settledError = true;
      cleanupChildren();
      if (activeStream && !activeStream.destroyed) {
        activeStream.destroy(err);
      }
      if (facade.listenerCount('error') > 0) {
        facade.emit('error', err);
      }
    }

    facade.setTimeout = function(ms, fn) {
      timeoutMs = Number(ms) || 0;
      if (typeof fn === 'function') timeoutListeners.push(fn);
      resetIdleTimer();
      return facade;
    };
    facade.setNoDelay = () => facade;
    facade.setSocketKeepAlive = () => facade;
    facade.getHeader = (name) => {
      const target = String(name).toLowerCase();
      for (const k of Object.keys(reqInfo.headers)) {
        if (k.toLowerCase() === target) return reqInfo.headers[k];
      }
      return undefined;
    };
    facade.setHeader = (name, value) => {
      reqInfo.headers[name] = value;
      return facade;
    };
    facade.removeHeader = (name) => {
      const target = String(name).toLowerCase();
      for (const k of Object.keys(reqInfo.headers)) {
        if (k.toLowerCase() === target) delete reqInfo.headers[k];
      }
      return facade;
    };
    facade.write = () => true;
    facade.flushHeaders = () => {};
    facade.abort = function() {
      facade.aborted = true;
      facade.destroyed = true;
      cleanupChildren();
      if (activeStream && !activeStream.destroyed) {
        activeStream.aborted = true;
        activeStream.destroy();
      }
      facade.emit('abort');
      facade.emit('close');
    };
    facade.destroy = function(err) {
      if (facade.destroyed) return facade;
      facade.destroyed = true;
      if (err) {
        failFacade(err);
      } else {
        cleanupChildren();
        if (activeStream && !activeStream.destroyed) activeStream.destroy();
        facade.emit('close');
      }
      return facade;
    };

    if (typeof reqInfo.cb === 'function') {
      facade.once('response', reqInfo.cb);
    }

    function deliverPassThroughResponse(res) {
      clearIdleTimer();
      facade.emit('response', res);
    }

    function runProbeWithRedirects(target, hopCount) {
      if (facade.destroyed || settledError) return;
      const probeHeaders = {
        Range: `bytes=0-${PROBE_CHUNK_BYTES - 1}`
      };
      if (!hasHeaderCaseInsensitive(target.headers, 'accept-encoding')) {
        probeHeaders['Accept-Encoding'] = 'identity';
      } else {
        probeHeaders['Accept-Encoding'] = 'identity';
      }

      const probeReq = dispatchRawRequest(target, probeHeaders, (probeRes) => {
        activeChildReqs.delete(probeReq);
        if (facade.destroyed || settledError) {
          probeRes.destroy();
          return;
        }
        resetIdleTimer();

        const sc = probeRes.statusCode || 0;
        const loc = probeRes.headers && probeRes.headers.location;
        if ((sc === 301 || sc === 302 || sc === 303 || sc === 307 || sc === 308) && loc && hopCount < MAX_REDIRECT_HOPS) {
          probeRes.resume();
          try {
            const baseUrl = `${target.protocol}//${target.hostname}:${target.port}${target.path}`;
            const nextUrl = new URL(loc, baseUrl);
            const sameOrigin = (nextUrl.protocol === target.protocol && nextUrl.hostname === target.hostname &&
              (Number(nextUrl.port) || (nextUrl.protocol === 'https:' ? 443 : 80)) === target.port);
            const nextOpts = Object.assign({}, target.opts);
            if (!sameOrigin) {
              delete nextOpts.servername;
              delete nextOpts.host;
              delete nextOpts.hostname;
              delete nextOpts.port;
              delete nextOpts.path;
            }
            const nextTarget = {
              opts: nextOpts,
              protocol: nextUrl.protocol.toLowerCase(),
              hostname: nextUrl.hostname,
              port: Number(nextUrl.port) || (nextUrl.protocol === 'https:' ? 443 : 80),
              path: `${nextUrl.pathname || '/'}${nextUrl.search || ''}`,
              headers: cloneHeadersWithoutRangeOrAuth(target.headers, !sameOrigin)
            };
            runProbeWithRedirects(nextTarget, hopCount + 1);
            return;
          } catch (_) {
            // Fall through and return raw redirect response
          }
        }

        if (sc === 416) {
          probeRes.resume();
          stats.singleStreamFallbacks++;
          const plainReq = dispatchRawRequest(target, {}, (plainRes) => {
            activeChildReqs.delete(plainReq);
            if (facade.destroyed || settledError) {
              plainRes.destroy();
              return;
            }
            deliverPassThroughResponse(plainRes);
          });
          activeChildReqs.add(plainReq);
          plainReq.on('error', (err) => {
            activeChildReqs.delete(plainReq);
            failFacade(err);
          });
          plainReq.end();
          return;
        }

        const contentEncoding = String((probeRes.headers && probeRes.headers['content-encoding']) || '').trim().toLowerCase();
        const cr = sc === 206 ? parseContentRangeHeader(probeRes.headers['content-range']) : null;

        if (sc !== 206 || !cr || cr.start !== 0 || cr.total == null || (contentEncoding && contentEncoding !== 'identity')) {
          stats.singleStreamFallbacks++;
          deliverPassThroughResponse(probeRes);
          return;
        }

        const total = cr.total;
        const firstChunkExpectedLen = (cr.end - cr.start) + 1;
        const outHeaders = Object.assign({}, probeRes.headers);
        delete outHeaders['content-range'];
        outHeaders['content-length'] = String(total);
        outHeaders['accept-ranges'] = outHeaders['accept-ranges'] || 'bytes';

        const outStream = decorateIncomingStream(new PassThrough(), facade, 200, 'OK', outHeaders);
        activeStream = outStream;
        deliverPassThroughResponse(outStream);

        const chunk0Parts = [];
        let chunk0Len = 0;
        probeRes.on('data', (chunk) => {
          resetIdleTimer();
          chunk0Parts.push(chunk);
          chunk0Len += chunk.length;
        });
        probeRes.on('error', (err) => failFacade(err));
        probeRes.on('end', () => {
          if (facade.destroyed || settledError) return;
          const chunk0Buf = Buffer.concat(chunk0Parts, chunk0Len);
          if (chunk0Buf.length !== firstChunkExpectedLen) {
            failFacade(new Error(`Chunk 0 byte length mismatch (${chunk0Buf.length} !== ${firstChunkExpectedLen})`));
            return;
          }
          stats.chunkedDownloads++;
          stats.chunkedBytes += chunk0Buf.length;

          const startOffset = cr.end + 1;
          if (startOffset >= total || total < MIN_CHUNKED_TOTAL_BYTES) {
            // Single continuation or complete in chunk 0
            outStream.write(chunk0Buf);
            if (startOffset >= total) {
              clearIdleTimer();
              outStream.end();
              return;
            }
            fetchRangeChunk(target, startOffset, total - 1, 0, (err, remBuf) => {
              if (err) {
                failFacade(err);
                return;
              }
              stats.chunkedBytes += remBuf.length;
              outStream.write(remBuf);
              clearIdleTimer();
              outStream.end();
            });
            return;
          }

          // Multi-worker parallel range plan
          const remainingBytes = total - startOffset;
          const approxChunkSize = Math.min(
            MAX_CHUNK_SIZE_BYTES,
            Math.max(MIN_CHUNK_SIZE_BYTES, Math.ceil(remainingBytes / 16))
          );
          const jobs = [];
          for (let cursor = startOffset; cursor < total; cursor += approxChunkSize) {
            const endByte = Math.min(total - 1, cursor + approxChunkSize - 1);
            jobs.push({ index: jobs.length + 1, start: cursor, end: endByte });
          }

          const completed = new Map();
          let nextFlushIndex = 1;
          let nextDispatchIdx = 0;
          let activeWorkers = 0;

          outStream.write(chunk0Buf);

          function flushInOrder() {
            while (completed.has(nextFlushIndex)) {
              const buf = completed.get(nextFlushIndex);
              completed.delete(nextFlushIndex);
              nextFlushIndex++;
              if (!outStream.destroyed) {
                outStream.write(buf);
              }
            }
            if (nextFlushIndex > jobs.length && !facade.destroyed && !settledError) {
              clearIdleTimer();
              outStream.end();
            }
          }

          function pumpQueue() {
            if (facade.destroyed || settledError) return;
            while (
              activeWorkers < TARGET_CHUNK_WORKERS &&
              nextDispatchIdx < jobs.length &&
              (completed.size + activeWorkers) < MAX_BUFFERED_CHUNKS
            ) {
              const job = jobs[nextDispatchIdx++];
              activeWorkers++;
              fetchRangeChunkWithRetry(target, job, 0, (err, buf) => {
                activeWorkers--;
                if (facade.destroyed || settledError) return;
                if (err) {
                  failFacade(err);
                  return;
                }
                stats.chunkedBytes += buf.length;
                completed.set(job.index, buf);
                flushInOrder();
                pumpQueue();
              });
            }
          }

          pumpQueue();
        });
      });

      activeChildReqs.add(probeReq);
      probeReq.on('error', (err) => {
        activeChildReqs.delete(probeReq);
        failFacade(err);
      });
      probeReq.end();
    }

    function fetchRangeChunk(target, start, end, attempt, cb) {
      if (facade.destroyed || settledError) return;
      const expectedLen = (end - start) + 1;
      const rangeHeaders = {
        Range: `bytes=${start}-${end}`,
        'Accept-Encoding': 'identity'
      };
      const req = dispatchRawRequest(target, rangeHeaders, (res) => {
        activeChildReqs.delete(req);
        if (facade.destroyed || settledError) {
          res.destroy();
          return;
        }
        resetIdleTimer();
        if (res.statusCode !== 206) {
          res.resume();
          cb(new Error(`Unexpected HTTP status ${res.statusCode} for chunk ${start}-${end}`));
          return;
        }
        const parts = [];
        let got = 0;
        res.on('data', (chunk) => {
          resetIdleTimer();
          parts.push(chunk);
          got += chunk.length;
        });
        res.on('error', (err) => cb(err));
        res.on('end', () => {
          if (got !== expectedLen) {
            cb(new Error(`Chunk ${start}-${end} incomplete (${got} !== ${expectedLen})`));
            return;
          }
          cb(null, Buffer.concat(parts, got));
        });
      });
      activeChildReqs.add(req);
      req.on('error', (err) => {
        activeChildReqs.delete(req);
        cb(err);
      });
      req.end();
    }

    function fetchRangeChunkWithRetry(target, job, attempt, cb) {
      fetchRangeChunk(target, job.start, job.end, attempt, (err, buf) => {
        if (!err) {
          cb(null, buf);
          return;
        }
        if (facade.destroyed || settledError || attempt >= MAX_CHUNK_RETRIES) {
          cb(err);
          return;
        }
        stats.chunkRetries++;
        const delayMs = 80 * Math.pow(2, attempt);
        setTimeout(() => {
          if (facade.destroyed || settledError) return;
          fetchRangeChunkWithRetry(target, job, attempt + 1, cb);
        }, delayMs);
      });
    }

    facade.end = function(chunk, encoding, cb) {
      if (typeof chunk === 'function') chunk();
      else if (typeof encoding === 'function') encoding();
      else if (typeof cb === 'function') cb();
      resetIdleTimer();
      runProbeWithRedirects(reqInfo, 0);
      return facade;
    };

    return facade;
  }

  function createPatchedRequestFn(defaultProtocol, origRequestFn) {
    return function patchedHttpOrHttpsRequest(urlOrOptions, maybeOptions, maybeCb) {
      const reqInfo = parseRequestArgs(defaultProtocol, urlOrOptions, maybeOptions, maybeCb);
      if (isChunkEligibleRequest(reqInfo)) {
        return executeChunkedDownloadFacade(reqInfo);
      }

      if (typeof urlOrOptions === 'string' || (urlOrOptions && typeof URL !== 'undefined' && urlOrOptions instanceof URL)) {
        const nextOpts = (typeof maybeOptions === 'object' && maybeOptions !== null)
          ? Object.assign({}, maybeOptions)
          : {};
        const callback = typeof maybeOptions === 'function' ? maybeOptions : maybeCb;
        if (!nextOpts.lookup && !isLoopbackOrIp(reqInfo.hostname)) {
          nextOpts.lookup = createSmartSocketLookup(reqInfo.hostname, reqInfo.port);
        }
        const req = origRequestFn(urlOrOptions, nextOpts, callback);
        wireSmartSocketTelemetry(req, reqInfo.hostname, reqInfo.port);
        return req;
      }

      const nextOpts = Object.assign({}, urlOrOptions || {});
      if (!nextOpts.lookup && reqInfo.hostname && !isLoopbackOrIp(reqInfo.hostname) && !nextOpts.socketPath) {
        nextOpts.lookup = createSmartSocketLookup(reqInfo.hostname, reqInfo.port);
      }
      const req = origRequestFn(nextOpts, maybeOptions);
      wireSmartSocketTelemetry(req, reqInfo.hostname, reqInfo.port);
      return req;
    };
  }

  function createPatchedGetFn(requestFn) {
    return function patchedHttpOrHttpsGet(urlOrOptions, maybeOptions, maybeCb) {
      const req = requestFn(urlOrOptions, maybeOptions, maybeCb);
      req.end();
      return req;
    };
  }

  const patchedHttpRequest = createPatchedRequestFn('http:', origHttpRequest);
  const patchedHttpsRequest = createPatchedRequestFn('https:', origHttpsRequest);
  http.request = patchedHttpRequest;
  https.request = patchedHttpsRequest;
  http.get = createPatchedGetFn(patchedHttpRequest);
  https.get = createPatchedGetFn(patchedHttpsRequest);

  try {
    const mod = require('module');
    if (typeof mod.syncBuiltinESMExports === 'function') {
      mod.syncBuiltinESMExports();
    }
  } catch (_) {}

  const api = {
    clearDnsCache: () => {
      cache.clear();
      inFlight.clear();
      ipMetrics.clear();
    },
    refreshDnsServers: applyConfiguredDnsServers,
    readConfiguredDnsServers,
    getDnsCacheStats: () => Object.assign({ size: cache.size, routeMetricsSize: ipMetrics.size }, stats),
    createCachedLookup,
    isLoopbackOrIp,
    recordRouteOutcome,
    selectOptimalRecords,
    isChunkEligibleRequest,
    parseContentRangeHeader,
    origHttpGet,
    origHttpsGet,
    CACHE_TTL_MS,
    MAX_CACHE_ENTRIES
  };

  globalThis.__vscodiumNetworkRouting = api;
  if (typeof module !== 'undefined' && module.exports) {
    module.exports = api;
  }
})();
