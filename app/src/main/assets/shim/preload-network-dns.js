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
      agent.maxSockets = 16;
    }
    if (!Number.isFinite(agent.maxFreeSockets) || agent.maxFreeSockets < 4) {
      agent.maxFreeSockets = 6;
    }
  }

  try {
    configureAgentKeepAlive(http.globalAgent);
    configureAgentKeepAlive(https.globalAgent);
  } catch (_) {}

  // 3. Bounded-TTL, bounded-size in-memory DNS lookup cache + in-flight deduplication
  const cache = new Map();
  const inFlight = new Map();
  const stats = { hits: 0, misses: 0, deduped: 0, errors: 0, caresFallbacks: 0, staleFallbacks: 0 };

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
      const cacheKey = `${normalizedHost}|f=${requestedFamily}|h=${hints}`;
      const now = Date.now();

      let staleRecords = null;
      const cached = cache.get(cacheKey);
      if (cached) {
        if (cached.expiresAt > now && cached.records.length > 0) {
          stats.hits++;
          // Refresh LRU order
          cache.delete(cacheKey);
          cache.set(cacheKey, cached);
          if (debugTiming()) {
            console.error(`[Timing][DNS] hit host=${normalizedHost} family=${requestedFamily} entries=${cached.records.length}`);
          }
          deliverCached(cached.records, wantsAll, callback);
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
      if (requestedFamily === 0 && !('order' in lookupOpts)) {
        lookupOpts.order = 'ipv4first';
      }

      const finishSuccess = (ordered, elapsedMs) => {
        inFlight.delete(cacheKey);
        setCacheEntry(cacheKey, ordered, Date.now());
        if (debugTiming()) {
          console.error(`[Timing][DNS] miss host=${normalizedHost} family=${requestedFamily} resolved=${ordered[0].address} count=${ordered.length} ms=${elapsedMs}`);
        }
        for (const w of waiters) {
          if (w.wantsAll) {
            w.callback(null, ordered.map((r) => ({ address: r.address, family: r.family })));
          } else {
            w.callback(null, ordered[0].address, ordered[0].family);
          }
        }
      };

      const finishFailure = (err, elapsedMs) => {
        inFlight.delete(cacheKey);
        if (staleRecords && staleRecords.length > 0) {
          stats.staleFallbacks++;
          setCacheEntry(cacheKey, staleRecords, Date.now());
          if (debugTiming()) {
            console.error(`[Timing][DNS] stale-fallback host=${normalizedHost} resolved=${staleRecords[0].address} ms=${elapsedMs}`);
          }
          for (const w of waiters) {
            if (w.wantsAll) {
              w.callback(null, staleRecords.map((r) => ({ address: r.address, family: r.family })));
            } else {
              w.callback(null, staleRecords[0].address, staleRecords[0].family);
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

  const api = {
    clearDnsCache: () => {
      cache.clear();
      inFlight.clear();
    },
    refreshDnsServers: applyConfiguredDnsServers,
    readConfiguredDnsServers,
    getDnsCacheStats: () => Object.assign({ size: cache.size }, stats),
    createCachedLookup,
    isLoopbackOrIp,
    CACHE_TTL_MS,
    MAX_CACHE_ENTRIES
  };

  globalThis.__vscodiumNetworkRouting = api;
  if (typeof module !== 'undefined' && module.exports) {
    module.exports = api;
  }
})();
