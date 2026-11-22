// preload-network-dns.js
// Clean-room Node.js network routing & DNS cache preload for Android arm64 (Bionic libnode.so).
// Preloaded via preload-platform-shim.js inside VSCodium's local Node.js server process.
//
// Design invariants:
// - Uses strictly the Android system DNS resolver (libc getaddrinfo / netd via Node's orig dns.lookup).
// - Never hardcodes IPs, never uses third-party DoH resolvers, mirrors, or proxies.
// - Never disables or relaxes TLS certificate verification.
// - Orders dual-stack results IPv4-first (respecting explicit family: 6) and sets fast Happy Eyeballs
//   failover timeout so unreachable mobile IPv6 routes do not stall extension marketplace requests.

'use strict';

(function installNetworkRouting() {
  const dns = require('dns');
  const net = require('net');
  const http = require('http');
  const https = require('https');

  if (globalThis.__vscodiumNetworkRoutingInstalled) {
    return;
  }
  globalThis.__vscodiumNetworkRoutingInstalled = true;

  const CACHE_TTL_MS = 60_000;
  const MAX_CACHE_ENTRIES = 128;
  const AUTO_SELECT_FAMILY_TIMEOUT_MS = 500;
  const KEEP_ALIVE_MSECS = 15_000;

  const debugTiming = () => process.env.VSCODIUM_DEBUG_TIMING === '1';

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
  const stats = { hits: 0, misses: 0, deduped: 0, errors: 0 };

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
      expiresAt: now + CACHE_TTL_MS
    });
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

      const requestedFamily = options.family === 4 || options.family === 6 ? options.family : 0;
      const hints = typeof options.hints === 'number' ? options.hints : 0;
      const wantsAll = Boolean(options.all);
      const normalizedHost = String(hostname).trim().toLowerCase();
      const cacheKey = `${normalizedHost}|f=${requestedFamily}|h=${hints}`;
      const now = Date.now();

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

      origLookup(hostname, lookupOpts, (err, results) => {
        inFlight.delete(cacheKey);
        const elapsedMs = Date.now() - t0;

        if (err || !Array.isArray(results) || results.length === 0) {
          stats.errors++;
          if (debugTiming()) {
            console.error(`[Timing][DNS] error host=${normalizedHost} ms=${elapsedMs} err=${err ? err.code || err.message : 'empty'}`);
          }
          const failureErr = err || new Error(`DNS lookup returned empty records for ${normalizedHost}`);
          for (const w of waiters) {
            w.callback(failureErr);
          }
          return;
        }

        const ordered = sortAddresses(results, requestedFamily);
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
      });
    };
  }

  const origLookup = dns.lookup.bind(dns);
  dns.lookup = createCachedLookup(origLookup);

  const api = {
    clearDnsCache: () => {
      cache.clear();
      inFlight.clear();
    },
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
