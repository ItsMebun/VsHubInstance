/* Single-source mobile helper script for VSCodium Web Workbench.
 * Shared identically between Android WebView (WebViewConfigurator.kt + preload-platform-shim.js)
 * and Playwright snapshot harness.
 * Event-driven only: zero DOM mutation observers, zero animation-frame loops, zero intervals.
 */
(function() {
  if (window.__vscodiumMobileJsInstalled) return;
  window.__vscodiumMobileJsInstalled = true;

  var SYNC_TIMER_ID = null;
  var FORCE_LAYOUT_GUARD = false;
  var lastReportedDrawerOpen = null;
  var lastOrientationKey = null;
  var pendingSidebarReason = null;

  var SIDEBAR_STATE_KEY_PREFIX = 'vscodium_sidebar_v2_';
  var SIDEBAR_MIN_PCT = 51;
  var SIDEBAR_MAX_PCT = 85;
  var SIDEBAR_MID_PCT = 68;
  var INPUT_TRACE_MAX = 100;

  function traceInput(eventName, reason, detail) {
    if (!window.__vscodiumDebugInput) return;
    try {
      if (!Array.isArray(window.__vscodiumInputTrace)) {
        window.__vscodiumInputTrace = [];
      }
      var entry = {
        ts: Date.now(),
        event: String(eventName || ''),
        reason: String(reason || ''),
        detail: detail || undefined
      };
      window.__vscodiumInputTrace.push(entry);
      if (window.__vscodiumInputTrace.length > INPUT_TRACE_MAX) {
        window.__vscodiumInputTrace.shift();
      }
      if (typeof console !== 'undefined' && console.debug) {
        console.debug('[VSC-InputTrace] ' + JSON.stringify(entry));
      }
    } catch (_) {}
  }

  function applyMobileUiProbe() {
    var root = document.documentElement;
    if (!root || !root.dataset) return;
    if (!root.dataset.mobileUi) {
      root.dataset.mobileUi = window.__vscodiumMobileUiHash || 'active';
    }
  }

  function getOrientationKey() {
    return window.innerHeight > window.innerWidth ? 'portrait' : 'landscape';
  }

  function isDrawerMode() {
    if (window.innerWidth <= 1024) return true;
    try {
      return !!(window.matchMedia && window.matchMedia('(pointer: coarse)').matches);
    } catch (_) {
      return false;
    }
  }

  function getInstanceStorageScope() {
    if (window.__vscodiumInstanceId) {
      return String(window.__vscodiumInstanceId).replace(/[^a-zA-Z0-9_-]/g, '').slice(0, 36) || 'default';
    }
    try {
      if (window.location && window.location.host) {
        return String(window.location.host).replace(/[^a-zA-Z0-9_-]/g, '_');
      }
    } catch (_) {}
    return 'default';
  }

  function getViewportWidthPx() {
    return Math.max(240, window.innerWidth || 390);
  }

  function clampSidebarPct(pct) {
    var n = typeof pct === 'number' ? pct : parseFloat(pct);
    if (!isFinite(n)) return SIDEBAR_MIN_PCT;
    return Math.max(SIDEBAR_MIN_PCT, Math.min(SIDEBAR_MAX_PCT, n));
  }

  function pctToSidebarWidthPx(pct, vw) {
    var w = typeof vw === 'number' && vw > 0 ? vw : getViewportWidthPx();
    return Math.round((clampSidebarPct(pct) / 100) * w);
  }

  function pxToSidebarPct(px, vw) {
    var w = typeof vw === 'number' && vw > 0 ? vw : getViewportWidthPx();
    var rawPct = (px / w) * 100;
    return Number(clampSidebarPct(rawPct).toFixed(2));
  }

  function computeSidebarPctFromWidthPx(widthPx, vw) {
    var w = typeof vw === 'number' && vw > 0 ? vw : getViewportWidthPx();
    return Math.max(SIDEBAR_MIN_PCT, Math.min(SIDEBAR_MAX_PCT, Math.round((widthPx / w) * 100)));
  }

  function minSidebarWidth(vw) {
    return pctToSidebarWidthPx(SIDEBAR_MIN_PCT, vw);
  }

  function maxSidebarWidth(vw) {
    return pctToSidebarWidthPx(SIDEBAR_MAX_PCT, vw);
  }

  function clampSidebarWidth(px, vw) {
    var w = typeof vw === 'number' && vw > 0 ? vw : getViewportWidthPx();
    return Math.max(minSidebarWidth(w), Math.min(maxSidebarWidth(w), Math.round(px)));
  }

  function getSidebarStorageKey(orient) {
    return SIDEBAR_STATE_KEY_PREFIX + getInstanceStorageScope() + '_' + (orient || getOrientationKey());
  }

  function saveSidebarPct(orient, pct) {
    var normalized = clampSidebarPct(pct);
    var stored = String(Number(normalized.toFixed(2)));
    try {
      window.localStorage.setItem(getSidebarStorageKey(orient), stored);
    } catch (_) {}
    return normalized;
  }

  function getSavedSidebarPct(orient) {
    var key = getSidebarStorageKey(orient);
    try {
      var raw = window.localStorage.getItem(key);
      if (raw === 'wide') {
        return saveSidebarPct(orient, SIDEBAR_MAX_PCT);
      }
      if (raw === 'half') {
        return saveSidebarPct(orient, SIDEBAR_MIN_PCT);
      }
      if (raw !== null && raw !== '') {
        var parsed = parseFloat(raw);
        if (isFinite(parsed)) {
          return clampSidebarPct(parsed);
        }
      }
    } catch (_) {}
    return SIDEBAR_MIN_PCT;
  }

  function resolveSidebarWidthPx(orient, vw) {
    var o = orient || getOrientationKey();
    var w = typeof vw === 'number' && vw > 0 ? vw : getViewportWidthPx();
    return pctToSidebarWidthPx(getSavedSidebarPct(o), w);
  }

  function applySidebarWidthPx(px) {
    var clamped = clampSidebarWidth(px);
    var root = document.documentElement;
    if (root) {
      root.style.setProperty('--vsc-sidebar-w', clamped + 'px');
    }
    return clamped;
  }

  function updateOrientationAttr() {
    var root = document.documentElement;
    if (!root) return;
    var orient = getOrientationKey();
    root.setAttribute('data-vsc-orientation', orient);
    root.setAttribute('data-vsc-narrow', window.innerWidth < 700 ? 'true' : 'false');
    if (orient !== lastOrientationKey) {
      lastOrientationKey = orient;
      applySidebarWidthPx(resolveSidebarWidthPx(orient));
    }
    applyMobileUiProbe();
  }

  function dispatchWorkbenchKey(opts) {
    var target = document.querySelector('.monaco-workbench') || document.body || document.documentElement;
    if (!target) return;
    var active = document.activeElement;
    if (active && active.classList && active.classList.contains('xterm-helper-textarea')) {
      try { active.blur(); } catch (_) {}
    }
    var ev = new KeyboardEvent('keydown', {
      key: opts.key,
      code: opts.code,
      keyCode: opts.keyCode,
      which: opts.keyCode,
      ctrlKey: !!opts.ctrlKey,
      altKey: !!opts.altKey,
      shiftKey: !!opts.shiftKey,
      bubbles: true,
      cancelable: true
    });
    target.dispatchEvent(ev);
  }

  function toggleSidebarVisibility(reason) {
    pendingSidebarReason = reason || 'key-toggle';
    dispatchWorkbenchKey({ key: 'b', code: 'KeyB', keyCode: 66, ctrlKey: true });
    scheduleSync(60);
    scheduleSync(280);
  }

  function closeSidebarDrawer(reason) {
    closeSidebarViewsOverflowMenu();
    closePaneHeaderOverflowMenu();
    closePaneHeaderImportMenu();
    var sidebar = document.querySelector('.monaco-workbench .part.sidebar');
    if (sidebar) {
      sidebar.style.transition = '';
      sidebar.style.transform = '';
      sidebar.scrollLeft = 0;
    }
    var wb = document.querySelector('.monaco-workbench');
    if (wb && !wb.classList.contains('nosidebar')) {
      pendingSidebarReason = reason || 'api-close';
      toggleSidebarVisibility(pendingSidebarReason);
    }
    forceLayoutRecompute();
  }

  function openSidebarDrawer(reason) {
    var sidebar = document.querySelector('.monaco-workbench .part.sidebar');
    if (sidebar) {
      sidebar.style.transition = '';
      sidebar.style.transform = '';
      sidebar.scrollLeft = 0;
    }
    applySidebarWidthPx(resolveSidebarWidthPx(getOrientationKey()));
    var wb = document.querySelector('.monaco-workbench');
    if (wb && wb.classList.contains('nosidebar')) {
      pendingSidebarReason = reason || 'api-open';
      toggleSidebarVisibility(pendingSidebarReason);
    }
    forceLayoutRecompute();
  }

  function forceLayoutRecompute() {
    if (FORCE_LAYOUT_GUARD) return;
    FORCE_LAYOUT_GUARD = true;
    try {
      updateOrientationAttr();
      applySidebarWidthPx(resolveSidebarWidthPx(getOrientationKey()));
      syncMobileUi();
      try {
        window.dispatchEvent(new Event('resize'));
      } catch (_) {}
      try {
        syncActiveInputCaret();
        notifyWebviewsResizeSync(resolveSidebarWidthPx(getOrientationKey()));
      } catch (_) {}
      try {
        if (typeof window.__vscodiumReportThemeColor === 'function') {
          window.__vscodiumReportThemeColor();
        }
      } catch (_) {}
    } finally {
      FORCE_LAYOUT_GUARD = false;
    }
    setTimeout(function() {
      syncMobileUi();
      attachAllTouchScrollbars();
    }, 90);
    setTimeout(function() {
      attachAllTouchScrollbars();
    }, 280);
  }

  window.__vscodiumToggleSidebar = toggleSidebarVisibility;
  window.__vscodiumCloseSidebarDrawer = closeSidebarDrawer;
  window.__vscodiumOpenSidebarDrawer = openSidebarDrawer;
  window.__vscodiumForceLayout = forceLayoutRecompute;
  window.__vscodiumComputeSidebarWidth = function(vw, orient, pctOrPreset) {
    var pct = pctOrPreset === 'wide'
      ? SIDEBAR_MAX_PCT
      : (pctOrPreset === 'half' ? SIDEBAR_MIN_PCT : clampSidebarPct(pctOrPreset));
    return pctToSidebarWidthPx(pct, vw);
  };

  function triggerCommandAction(action) {
    if (action === 'command-palette') {
      dispatchWorkbenchKey({ key: 'F1', code: 'F1', keyCode: 112 });
    } else if (action === 'new-file') {
      dispatchWorkbenchKey({ key: 'n', code: 'KeyN', keyCode: 78, ctrlKey: true, altKey: true });
    } else if (action === 'open-folder') {
      dispatchWorkbenchKey({ key: 'k', code: 'KeyK', keyCode: 75, ctrlKey: true });
      setTimeout(function() {
        dispatchWorkbenchKey({ key: 'o', code: 'KeyO', keyCode: 79, ctrlKey: true });
      }, 30);
    }
    if (action === 'command-palette') {
      setTimeout(function() {
        wireContextViewBlocks();
        syncFloatingBackdrops();
      }, 40);
      setTimeout(function() {
        wireContextViewBlocks();
        syncFloatingBackdrops();
      }, 160);
    }
    scheduleSync(120);
    scheduleSync(450);
  }

  function syncOverlayWebviews(overrideWidth) {
    var contents = document.querySelectorAll('.webview-overlay-content');
    var sidebar = document.querySelector('.monaco-workbench .part.sidebar');
    if (!contents || contents.length === 0) {
      if (sidebar) sidebar.removeAttribute('data-vsc-has-sidebar-wv');
      return;
    }

    var wb = document.querySelector('.monaco-workbench');
    var drawerMode = isDrawerMode();
    var isSidebarOpen = !!wb && !wb.classList.contains('nosidebar');
    var hasVisibleSidebarWv = false;
    var sRect = sidebar ? sidebar.getBoundingClientRect() : null;
    if (isSidebarOpen && sidebar && (!sRect || sRect.width <= 12) && typeof overrideWidth !== 'number') {
      isSidebarOpen = false;
    }

    for (var i = 0; i < contents.length; i++) {
      var content = contents[i];
      var rootEl = content.parentElement;
      if (!rootEl) continue;

      var flowId = content.dataset ? content.dataset.parentFlowToElementId : null;
      var hostEl = flowId ? document.getElementById(flowId) : null;
      var host = 'editor';
      if (hostEl && hostEl.closest) {
        if (hostEl.closest('.part.sidebar')) {
          host = 'sidebar';
        } else if (hostEl.closest('.part.panel')) {
          host = 'panel';
        } else if (hostEl.closest('.part.editor')) {
          host = 'editor';
        }
      } else {
        var inlineZ = parseInt((content.style && content.style.zIndex) || '0', 10);
        if (inlineZ >= 60) {
          host = 'sidebar';
        }
      }

      rootEl.setAttribute('data-vsc-webview-host', host);

      if (host !== 'sidebar') {
        rootEl.removeAttribute('data-vsc-wv-bounds');
        rootEl.removeAttribute('data-vsc-wv-hidden');
        continue;
      }

      if (!drawerMode) {
        rootEl.removeAttribute('data-vsc-wv-bounds');
        rootEl.removeAttribute('data-vsc-wv-hidden');
        continue;
      }

      var upstreamHidden = !!(content.style && (content.style.visibility === 'hidden' || content.style.display === 'none'));
      var hostHidden = !!(hostEl && hostEl.closest && hostEl.closest('.hidden, .monaco-view-hidden'));
      if (!isSidebarOpen || upstreamHidden || hostHidden || !sidebar || !sRect) {
        rootEl.setAttribute('data-vsc-wv-hidden', 'true');
        rootEl.removeAttribute('data-vsc-wv-bounds');
        continue;
      }

      var contentArea = sidebar.querySelector('.content');
      var cRect = contentArea ? contentArea.getBoundingClientRect() : sRect;
      var anchorEl = (hostEl && hostEl.closest)
        ? (hostEl.closest('.pane-body') || hostEl.closest('.monaco-scrollable-element') || hostEl)
        : (contentArea || sidebar);
      var aRect = anchorEl && anchorEl.getBoundingClientRect ? anchorEl.getBoundingClientRect() : cRect;

      var effRight = (typeof overrideWidth === 'number')
        ? Math.round(Math.max(sRect.left, sRect.left + overrideWidth))
        : Math.round(sRect.right);

      var topBase = (aRect && aRect.height >= 24) ? Math.max(sRect.top, cRect.top, aRect.top) : Math.max(sRect.top, cRect.top);
      var leftBase = (aRect && aRect.width >= 24) ? Math.max(sRect.left, cRect.left, aRect.left) : Math.max(sRect.left, cRect.left);
      var bottomLimit = (cRect && cRect.height >= 24) ? Math.min(sRect.bottom, cRect.bottom) : sRect.bottom;
      var rightLimit = (cRect && cRect.width >= 24) ? Math.min(effRight, cRect.right) : effRight;

      var wvTop = Math.round(topBase);
      var wvLeft = Math.round(leftBase);
      var wvWidth = Math.round(rightLimit - leftBase);
      var wvHeight = Math.round(bottomLimit - topBase);

      if (wvWidth > 12 && wvHeight > 12) {
        hasVisibleSidebarWv = true;
        rootEl.removeAttribute('data-vsc-wv-hidden');
        rootEl.setAttribute('data-vsc-wv-bounds', 'true');
        rootEl.style.setProperty('--vsc-wv-top', wvTop + 'px');
        rootEl.style.setProperty('--vsc-wv-left', wvLeft + 'px');
        rootEl.style.setProperty('--vsc-wv-w', wvWidth + 'px');
        rootEl.style.setProperty('--vsc-wv-h', wvHeight + 'px');
      } else {
        rootEl.setAttribute('data-vsc-wv-hidden', 'true');
        rootEl.removeAttribute('data-vsc-wv-bounds');
      }
    }
    if (sidebar) {
      if (hasVisibleSidebarWv) {
        sidebar.setAttribute('data-vsc-has-sidebar-wv', 'true');
      } else {
        sidebar.removeAttribute('data-vsc-has-sidebar-wv');
      }
    }
  }

  function getDrawerChromeMountParent() {
    return document.querySelector('.monaco-workbench') || document.body;
  }

  function closeSidebarViewsOverflowMenu() {
    var existingMenu = document.querySelector('[data-vsc-role="sidebar-views-overflow-menu"]');
    if (existingMenu) {
      try { existingMenu.remove(); } catch (_) {}
    }
    var overflowBtn = document.querySelector('[data-vsc-role="sidebar-views-overflow"]');
    if (overflowBtn) {
      overflowBtn.setAttribute('aria-expanded', 'false');
    }
    syncFloatingBackdrops();
  }

  function isWorkbenchLightTheme() {
    var wb = document.querySelector('.monaco-workbench');
    return !!(wb && wb.classList && (wb.classList.contains('vs') || wb.classList.contains('hc-light')));
  }

  function extractCssMaskFromStyleSheets(el) {
    var out = {};
    if (!el || !document.styleSheets) return out;
    var rawCls = typeof el.className === 'string'
      ? el.className
      : (el.getAttribute ? (el.getAttribute('class') || '') : '');
    var clsParts = rawCls ? rawCls.trim().split(/\s+/) : [];
    if (clsParts.length === 0 && el.classList && typeof el.classList.length === 'number') {
      for (var ci = 0; ci < el.classList.length; ci++) {
        var token = el.classList.item ? el.classList.item(ci) : el.classList[ci];
        if (token) clsParts.push(token);
      }
    }
    var targetClasses = [];
    for (var c = 0; c < clsParts.length; c++) {
      var cls = clsParts[c];
      if (cls && (cls.indexOf('activity-') === 0 || cls.indexOf('terminal-uri-icon-') === 0 ||
          (cls !== 'action-label' && cls !== 'uri-icon' && cls !== 'icon' && cls !== 'codicon'))) {
        targetClasses.push('.' + cls);
      }
    }
    if (targetClasses.length === 0) return out;
    function extractUrlToken(raw) {
      if (!raw || raw === 'none') return '';
      var m = String(raw).match(/url\((?:["'][^"']*["']|[^)]+)\)/i);
      return m ? m[0] : '';
    }
    try {
      for (var s = 0; s < document.styleSheets.length; s++) {
        var rules = null;
        try { rules = document.styleSheets[s].cssRules; } catch (_) { continue; }
        if (!rules) continue;
        for (var r = 0; r < rules.length; r++) {
          var rule = rules[r];
          if (!rule || !rule.selectorText || !rule.style) continue;
          var matched = false;
          for (var t = 0; t < targetClasses.length; t++) {
            if (rule.selectorText.indexOf(targetClasses[t]) !== -1) {
              matched = true;
              break;
            }
          }
          if (!matched) continue;
          var rs = rule.style;
          var rWkMask = rs.webkitMaskImage || (rs.getPropertyValue && rs.getPropertyValue('-webkit-mask-image')) || extractUrlToken(rs.webkitMask || (rs.getPropertyValue && rs.getPropertyValue('-webkit-mask'))) || '';
          var rMask = rs.maskImage || (rs.getPropertyValue && rs.getPropertyValue('mask-image')) || extractUrlToken(rs.mask || (rs.getPropertyValue && rs.getPropertyValue('mask'))) || '';
          var rBg = rs.backgroundImage || '';
          if (rWkMask && rWkMask !== 'none') out.webkitMaskImage = rWkMask;
          if (rMask && rMask !== 'none') out.maskImage = rMask;
          if (rBg && rBg !== 'none') out.backgroundImage = rBg;
          if (rs.webkitMaskSize || rs.maskSize) out.maskSize = out.maskSize || rs.webkitMaskSize || rs.maskSize;
          if (rs.webkitMaskRepeat || rs.maskRepeat) out.maskRepeat = out.maskRepeat || rs.webkitMaskRepeat || rs.maskRepeat;
          if (rs.webkitMaskPosition || rs.maskPosition) out.maskPosition = out.maskPosition || rs.webkitMaskPosition || rs.maskPosition;
        }
      }
    } catch (_) {}
    return out;
  }

  function extractIconVisualMeta(el) {
    var bgImg = '';
    var wkMask = '';
    var maskImg = '';
    var maskSize = '';
    var maskRepeat = '';
    var maskPos = '';
    var imgSrc = '';
    var svgNode = null;
    var detectedCodiconClass = '';
    var pseudoContent = '';
    var pseudoFontFamily = '';
    if (!el) return {};

    function readNodeVisuals(node) {
      if (!node) return;
      try {
        if (node.classList && node.classList.contains('codicon')) {
          var clsStr = String(node.className || '');
          if (clsStr && clsStr.indexOf('codicon-') !== -1) {
            detectedCodiconClass = clsStr;
          }
        }
        if (node.style) {
          if (!bgImg && node.style.backgroundImage && node.style.backgroundImage !== 'none') bgImg = node.style.backgroundImage;
          if (!wkMask && node.style.webkitMaskImage && node.style.webkitMaskImage !== 'none') wkMask = node.style.webkitMaskImage;
          if (!maskImg && node.style.maskImage && node.style.maskImage !== 'none') maskImg = node.style.maskImage;
          if (!maskSize) maskSize = node.style.webkitMaskSize || node.style.maskSize || '';
          if (!maskRepeat) maskRepeat = node.style.webkitMaskRepeat || node.style.maskRepeat || '';
          if (!maskPos) maskPos = node.style.webkitMaskPosition || node.style.maskPosition || '';
          if (!bgImg && node.style.getPropertyValue) {
            var varPref = isWorkbenchLightTheme() ? '--background-light' : '--background-dark';
            var varAlt = isWorkbenchLightTheme() ? '--background-dark' : '--background-light';
            var bgVar = (node.style.getPropertyValue(varPref) || node.style.getPropertyValue(varAlt) || '').trim();
            if (bgVar && bgVar !== 'none') bgImg = bgVar;
          }
        }
        if (window.getComputedStyle) {
          var cs = window.getComputedStyle(node);
          if (cs) {
            if (!bgImg && cs.backgroundImage && cs.backgroundImage !== 'none') bgImg = cs.backgroundImage;
            var csWkMask = cs.webkitMaskImage || (cs.getPropertyValue && cs.getPropertyValue('-webkit-mask-image')) || '';
            if (!wkMask && csWkMask && csWkMask !== 'none') wkMask = csWkMask;
            if (!maskImg && cs.maskImage && cs.maskImage !== 'none') maskImg = cs.maskImage;
            if (!maskSize) maskSize = cs.maskSize || (cs.getPropertyValue && cs.getPropertyValue('-webkit-mask-size')) || '';
            if (!maskRepeat) maskRepeat = cs.maskRepeat || (cs.getPropertyValue && cs.getPropertyValue('-webkit-mask-repeat')) || '';
            if (!maskPos) maskPos = cs.maskPosition || (cs.getPropertyValue && cs.getPropertyValue('-webkit-mask-position')) || '';
            if (!bgImg && cs.getPropertyValue) {
              var csVarPref = isWorkbenchLightTheme() ? '--background-light' : '--background-dark';
              var csVarAlt = isWorkbenchLightTheme() ? '--background-dark' : '--background-light';
              var csBgVar = (cs.getPropertyValue(csVarPref) || cs.getPropertyValue(csVarAlt) || '').trim();
              if (csBgVar && csBgVar !== 'none') bgImg = csBgVar;
            }
          }
          var pseudos = ['::before', '::after'];
          for (var p = 0; p < pseudos.length; p++) {
            var pcs = null;
            try { pcs = window.getComputedStyle(node, pseudos[p]); } catch (_) {}
            if (!pcs) continue;
            if (!bgImg && pcs.backgroundImage && pcs.backgroundImage !== 'none') bgImg = pcs.backgroundImage;
            var pWkMask = pcs.webkitMaskImage || (pcs.getPropertyValue && pcs.getPropertyValue('-webkit-mask-image')) || '';
            if (!wkMask && pWkMask && pWkMask !== 'none') wkMask = pWkMask;
            if (!maskImg && pcs.maskImage && pcs.maskImage !== 'none') maskImg = pcs.maskImage;
            if (!maskSize) maskSize = pcs.maskSize || (pcs.getPropertyValue && pcs.getPropertyValue('-webkit-mask-size')) || '';
            if (!maskRepeat) maskRepeat = pcs.maskRepeat || (pcs.getPropertyValue && pcs.getPropertyValue('-webkit-mask-repeat')) || '';
            if (!maskPos) maskPos = pcs.maskPosition || (pcs.getPropertyValue && pcs.getPropertyValue('-webkit-mask-position')) || '';
            if (!pseudoContent && !detectedCodiconClass && pcs.content && pcs.content !== 'none' && pcs.content !== 'normal' && pcs.content !== '""' && pcs.content !== "''") {
              var stripped = pcs.content.replace(/^["']|["']$/g, '');
              if (stripped && pcs.fontFamily && /codicon|icon/i.test(pcs.fontFamily)) {
                pseudoContent = stripped;
                pseudoFontFamily = pcs.fontFamily;
              }
            }
          }
        }
      } catch (_) {}
    }

    try {
      var imgEl = el.querySelector ? el.querySelector('img') : null;
      if (imgEl && imgEl.src) imgSrc = imgEl.src;
      var svgEl = el.querySelector ? el.querySelector('svg') : null;
      if (svgEl) svgNode = svgEl;
    } catch (_) {}

    readNodeVisuals(el);
    try {
      if (el.querySelectorAll && (!detectedCodiconClass || (!bgImg && !wkMask && !maskImg))) {
        var childIcons = el.querySelectorAll('.codicon, .theme-icon, .uri-icon, .icon');
        for (var i = 0; i < childIcons.length; i++) {
          readNodeVisuals(childIcons[i]);
        }
      }
    } catch (_) {}

    if (!bgImg && !wkMask && !maskImg) {
      var sheetFallback = extractCssMaskFromStyleSheets(el);
      if (!wkMask && sheetFallback.webkitMaskImage) wkMask = sheetFallback.webkitMaskImage;
      if (!maskImg && sheetFallback.maskImage) maskImg = sheetFallback.maskImage;
      if (!bgImg && sheetFallback.backgroundImage) bgImg = sheetFallback.backgroundImage;
      if (!maskSize && sheetFallback.maskSize) maskSize = sheetFallback.maskSize;
      if (!maskRepeat && sheetFallback.maskRepeat) maskRepeat = sheetFallback.maskRepeat;
      if (!maskPos && sheetFallback.maskPosition) maskPos = sheetFallback.maskPosition;
    }

    return {
      backgroundImage: bgImg,
      webkitMaskImage: wkMask,
      maskImage: maskImg,
      maskSize: maskSize,
      maskRepeat: maskRepeat,
      maskPosition: maskPos,
      imgSrc: imgSrc,
      svgNode: svgNode,
      detectedCodiconClass: detectedCodiconClass,
      pseudoContent: pseudoContent,
      pseudoFontFamily: pseudoFontFamily
    };
  }

  function createGenericExtensionSvg() {
    var svgNs = 'http://www.w3.org/2000/svg';
    var svg = document.createElementNS(svgNs, 'svg');
    svg.setAttribute('width', '16');
    svg.setAttribute('height', '16');
    svg.setAttribute('viewBox', '0 0 16 16');
    svg.setAttribute('fill', 'none');
    svg.setAttribute('stroke', 'currentColor');
    svg.setAttribute('stroke-width', '1.3');
    svg.style.width = '16px';
    svg.style.height = '16px';
    svg.style.display = 'block';
    svg.style.pointerEvents = 'none';
    var p = document.createElementNS(svgNs, 'path');
    p.setAttribute('d', 'M2.5 4.5h4.5v4.5H2.5zM9 2.5h4.5V7H9zM9 9h4.5v4.5H9zM2.5 11h4.5v2.5H2.5z');
    p.setAttribute('stroke-linejoin', 'round');
    svg.appendChild(p);
    return svg;
  }

  function createViewButtonIconSpan(meta) {
    var iconSpan = document.createElement('span');
    iconSpan.setAttribute('aria-hidden', 'true');
    if (meta.iconClass) {
      iconSpan.className = meta.iconClass;
    } else if (meta.detectedCodiconClass) {
      iconSpan.className = meta.detectedCodiconClass;
    }
    if (meta.svgNode && typeof meta.svgNode.cloneNode === 'function') {
      var clonedSvg = meta.svgNode.cloneNode(true);
      clonedSvg.style.width = '16px';
      clonedSvg.style.height = '16px';
      clonedSvg.style.display = 'block';
      clonedSvg.style.pointerEvents = 'none';
      iconSpan.appendChild(clonedSvg);
      return iconSpan;
    }
    if (meta.imgSrc) {
      var img = document.createElement('img');
      img.src = meta.imgSrc;
      img.alt = '';
      img.style.width = '16px';
      img.style.height = '16px';
      img.style.display = 'block';
      img.style.objectFit = 'contain';
      img.style.pointerEvents = 'none';
      iconSpan.appendChild(img);
      return iconSpan;
    }
    if (meta.backgroundImage) {
      iconSpan.style.backgroundImage = meta.backgroundImage;
      iconSpan.style.display = 'inline-block';
      iconSpan.style.width = '16px';
      iconSpan.style.height = '16px';
      iconSpan.style.backgroundSize = 'contain';
      iconSpan.style.backgroundRepeat = 'no-repeat';
      iconSpan.style.backgroundPosition = 'center';
    }
    if (meta.webkitMaskImage) iconSpan.style.webkitMaskImage = meta.webkitMaskImage;
    if (meta.maskImage) iconSpan.style.maskImage = meta.maskImage;
    if (meta.webkitMaskImage || meta.maskImage) {
      iconSpan.style.display = 'inline-block';
      iconSpan.style.width = '16px';
      iconSpan.style.height = '16px';
      iconSpan.style.backgroundColor = 'currentColor';
      iconSpan.style.webkitMaskSize = meta.maskSize || 'contain';
      iconSpan.style.maskSize = meta.maskSize || 'contain';
      iconSpan.style.webkitMaskRepeat = meta.maskRepeat || 'no-repeat';
      iconSpan.style.maskRepeat = meta.maskRepeat || 'no-repeat';
      iconSpan.style.webkitMaskPosition = meta.maskPosition || 'center';
      iconSpan.style.maskPosition = meta.maskPosition || 'center';
    }
    if (!iconSpan.classList.contains('codicon') &&
        !iconSpan.style.backgroundImage &&
        !iconSpan.style.maskImage &&
        !iconSpan.style.webkitMaskImage) {
      if (meta.pseudoContent && meta.pseudoFontFamily) {
        iconSpan.textContent = meta.pseudoContent;
        iconSpan.style.fontFamily = meta.pseudoFontFamily;
        iconSpan.style.fontSize = '16px';
        iconSpan.style.lineHeight = '1';
      } else if (meta.fallbackText && meta.isMenuBarButton) {
        iconSpan.textContent = meta.fallbackText;
      } else {
        iconSpan.appendChild(createGenericExtensionSvg());
      }
    }
    return iconSpan;
  }

  function isNativeMenubarOpen() {
    var holders = document.querySelectorAll('.menubar-menu-items-holder');
    for (var i = 0; i < holders.length; i++) {
      if (isElementVisiblyShown(holders[i])) return true;
    }
    var openBtns = document.querySelectorAll('.menubar .menubar-menu-button.open, .menubar .menubar-menu-button[aria-expanded="true"]');
    for (var j = 0; j < openBtns.length; j++) {
      if (!isElementHiddenByAncestorDisplayNone(openBtns[j])) return true;
    }
    return false;
  }

  function isActionItemDropdownOpen(item) {
    if (!item || !item.isConnected) return false;
    if (item.classList && item.classList.contains('monaco-dropdown') && item.classList.contains('active')) return true;
    if (item.querySelector && item.querySelector('.monaco-dropdown.active')) return true;
    if (((item.getAttribute && item.getAttribute('aria-expanded') === 'true') ||
         (item.querySelector && item.querySelector('[aria-expanded="true"]'))) &&
        findOpenContextViews().length > 0) {
      return true;
    }
    var views = item.querySelectorAll ? item.querySelectorAll('.context-view') : [];
    for (var i = 0; i < views.length; i++) {
      if (isElementVisiblyShown(views[i]) && findVisiblePopupInView(views[i])) return true;
    }
    var hosts = item.querySelectorAll ? item.querySelectorAll('.shadow-root-host') : [];
    for (var h = 0; h < hosts.length; h++) {
      var sr = hosts[h] && hosts[h].shadowRoot;
      if (!sr) continue;
      var sViews = sr.querySelectorAll('.context-view');
      for (var j = 0; j < sViews.length; j++) {
        if (isElementVisiblyShown(sViews[j]) && findVisiblePopupInView(sViews[j])) return true;
      }
    }
    return false;
  }

  function applyTempDropdownHostStyles(item) {
    if (!item) return;
    item.__vscTempHostUntil = Date.now() + 300;
    item.setAttribute('data-vsc-temp-dropdown-host', 'true');
    item.style.display = 'inline-flex';
    item.style.width = '0px';
    item.style.height = '0px';
    item.style.overflow = 'visible';
    item.style.padding = '0px';
    item.style.margin = '0px';
  }

  function clearTempDropdownHostStyles(item) {
    if (!item) return;
    item.__vscTempHostUntil = 0;
    item.removeAttribute('data-vsc-temp-dropdown-host');
    item.style.width = '';
    item.style.height = '';
    item.style.overflow = '';
    item.style.padding = '';
    item.style.margin = '';
  }

  function hasOpenNativePopupInside(container) {
    if (!container || !container.isConnected) return false;
    if (container.classList && container.classList.contains('monaco-dropdown') && container.classList.contains('active')) return true;
    if (container.querySelector && container.querySelector('.monaco-dropdown.active')) return true;
    var views = container.querySelectorAll ? container.querySelectorAll('.context-view, .menubar-menu-items-holder') : [];
    for (var i = 0; i < views.length; i++) {
      if (isElementVisiblyShown(views[i]) && findVisiblePopupInView(views[i])) return true;
    }
    var hosts = container.querySelectorAll ? container.querySelectorAll('.shadow-root-host') : [];
    for (var h = 0; h < hosts.length; h++) {
      var sr = hosts[h] && hosts[h].shadowRoot;
      if (!sr) continue;
      var sViews = sr.querySelectorAll('.context-view');
      for (var j = 0; j < sViews.length; j++) {
        if (isElementVisiblyShown(sViews[j]) && findVisiblePopupInView(sViews[j])) return true;
      }
    }
    return false;
  }

  function restoreStaleTempDropdownHosts() {
    var tempHosts = document.querySelectorAll('.action-item[data-vsc-temp-dropdown-host="true"]');
    var now = Date.now();
    for (var i = 0; i < tempHosts.length; i++) {
      var host = tempHosts[i];
      if (!isActionItemDropdownOpen(host) && (!host.__vscTempHostUntil || now >= host.__vscTempHostUntil)) {
        clearTempDropdownHostStyles(host);
        if (host.getAttribute('data-vsc-overflowed') === 'true') {
          host.style.display = 'none';
        }
      }
    }
  }

  function syncMenubarOpenAttr() {
    restoreStaleTempDropdownHosts();
    var root = document.documentElement;
    var open = isNativeMenubarOpen();
    var sidebarMenuOpen = open;

    var panes = document.querySelectorAll('.monaco-pane-view .pane');
    for (var p = 0; p < panes.length; p++) {
      var pane = panes[p];
      if (hasOpenNativePopupInside(pane)) {
        pane.setAttribute('data-vsc-pane-menu-open', 'true');
        if (pane.closest && pane.closest('.part.sidebar')) {
          sidebarMenuOpen = true;
        }
      } else {
        pane.removeAttribute('data-vsc-pane-menu-open');
      }
    }

    var sidebar = document.querySelector('.monaco-workbench .part.sidebar');
    if (sidebar) {
      var compositeTitle = sidebar.querySelector(':scope > .composite.title');
      if (compositeTitle) {
        if (hasOpenNativePopupInside(compositeTitle)) {
          compositeTitle.setAttribute('data-vsc-title-menu-open', 'true');
          sidebarMenuOpen = true;
        } else {
          compositeTitle.removeAttribute('data-vsc-title-menu-open');
        }
      }
      if (!sidebarMenuOpen && hasOpenNativePopupInside(sidebar)) {
        sidebarMenuOpen = true;
      }
    }

    if (root) {
      root.setAttribute('data-vsc-menubar-open', open ? 'true' : 'false');
      root.setAttribute('data-vsc-sidebar-menu-open', sidebarMenuOpen ? 'true' : 'false');
    }
    return open;
  }

  function dismissAllMenubarPopups() {
    var holders = document.querySelectorAll('.menubar-menu-items-holder');
    for (var i = 0; i < holders.length; i++) {
      dismissContextView('menubar-toggle-close', holders[i]);
    }
    var openViews = findOpenContextViews();
    for (var v = 0; v < openViews.length; v++) {
      dismissContextView('menubar-toggle-close', openViews[v]);
    }
    try {
      var wb = document.querySelector('.monaco-workbench') || document.body;
      if (wb) {
        wb.dispatchEvent(new MouseEvent('mousedown', {
          bubbles: true, cancelable: true, view: window, button: 0, buttons: 1
        }));
      }
      document.dispatchEvent(new KeyboardEvent('keydown', {
        key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true, cancelable: true
      }));
    } catch (_) {}
    setTimeout(syncMenubarOpenAttr, 20);
  }

  function getVisualViewportHeight() {
    var innerH = Math.max(200, window.innerHeight || 800);
    if (window.visualViewport && typeof window.visualViewport.height === 'number' && window.visualViewport.height > 120) {
      return Math.min(innerH, Math.round(window.visualViewport.height));
    }
    return innerH;
  }

  function clampFloatingElementToViewport(el, anchorRect) {
    if (!el || !el.isConnected || !el.getBoundingClientRect) return;
    if (!isElementVisiblyShown(el)) return;
    try {
      var rect = el.getBoundingClientRect();
      if (!rect || rect.width <= 0 || rect.height <= 0) return;
      var vw = Math.max(240, window.innerWidth || 390);
      var vh = getVisualViewportHeight();
      var margin = 8;
      var maxLeft = Math.max(margin, vw - Math.ceil(rect.width) - margin);
      var maxTop = Math.max(margin, vh - Math.ceil(rect.height) - margin);

      var desiredLeft = rect.left;
      var desiredTop = rect.top;

      if (anchorRect && typeof anchorRect.bottom === 'number') {
        desiredLeft = anchorRect.left;
        var spaceBelow = vh - anchorRect.bottom - margin;
        var spaceAbove = anchorRect.top - margin;
        if (rect.height <= spaceBelow || spaceBelow >= spaceAbove) {
          desiredTop = anchorRect.bottom + 4;
        } else {
          desiredTop = Math.max(margin, anchorRect.top - rect.height - 4);
        }
      }

      var clampedLeft = Math.max(margin, Math.min(maxLeft, Math.round(desiredLeft)));
      var clampedTop = Math.max(margin, Math.min(maxTop, Math.round(desiredTop)));
      if (anchorRect || clampedLeft !== Math.round(rect.left)) {
        el.style.right = 'auto';
        el.style.left = clampedLeft + 'px';
      }
      if (anchorRect || clampedTop !== Math.round(rect.top)) {
        el.style.bottom = 'auto';
        el.style.top = clampedTop + 'px';
      }
    } catch (_) {}
  }

  function clampAndWireMenubarHolders(anchorBtn) {
    syncMenubarOpenAttr();
    var anchorRect = (anchorBtn && anchorBtn.getBoundingClientRect) ? anchorBtn.getBoundingClientRect() : null;
    var holders = document.querySelectorAll('.menubar-menu-items-holder');
    for (var i = 0; i < holders.length; i++) {
      var h = holders[i];
      if (!isElementVisiblyShown(h)) continue;
      var isSubmenu = (h.classList && (h.classList.contains('monaco-submenu') || h.classList.contains('context-view'))) ||
        !!(h.parentElement && h.parentElement.closest && h.parentElement.closest('.menubar-menu-items-holder'));
      clampFloatingElementToViewport(h, isSubmenu ? null : anchorRect);
    }
    wireContextViewBlocks();
  }

  function triggerNativeControl(targetEl, anchorEl) {
    if (!targetEl) return;
    var dropdownRoot = targetEl.closest ? targetEl.closest('.monaco-dropdown') : null;
    var dropdownLabel = (dropdownRoot && dropdownRoot.querySelector) ? dropdownRoot.querySelector('.dropdown-label') : null;
    var hostItem = dropdownRoot && dropdownRoot.closest ? dropdownRoot.closest('.action-item') : null;
    if (hostItem && (hostItem.getAttribute('data-vsc-overflowed') === 'true' || (hostItem.style && hostItem.style.display === 'none'))) {
      applyTempDropdownHostStyles(hostItem);
    }
    var restores = [];
    if (anchorEl && typeof anchorEl.getBoundingClientRect === 'function') {
      var rect = anchorEl.getBoundingClientRect();
      var overrideRect = {
        x: rect.left, y: rect.top,
        left: rect.left, top: rect.top,
        right: rect.right, bottom: rect.bottom,
        width: rect.width, height: rect.height,
        toJSON: function() { return this; }
      };
      var patchEls = [];
      function pushPatchEl(el) {
        if (el && patchEls.indexOf(el) === -1) patchEls.push(el);
      }
      pushPatchEl(targetEl);
      pushPatchEl(dropdownRoot);
      pushPatchEl(dropdownLabel);
      if (targetEl.querySelectorAll) {
        var kids = targetEl.querySelectorAll('.menubar-menu-title, .action-label, .dropdown-label, .codicon');
        for (var i = 0; i < kids.length; i++) pushPatchEl(kids[i]);
      }
      if (dropdownRoot && dropdownRoot.querySelectorAll) {
        var dKids = dropdownRoot.querySelectorAll('.dropdown-label, .action-label, .codicon');
        for (var di = 0; di < dKids.length; di++) pushPatchEl(dKids[di]);
      }
      for (var p = 0; p < patchEls.length; p++) {
        (function(el, origDesc) {
          try {
            Object.defineProperty(el, 'getBoundingClientRect', {
              configurable: true,
              writable: true,
              value: function() { return overrideRect; }
            });
            restores.push(function() {
              try {
                if (origDesc) Object.defineProperty(el, 'getBoundingClientRect', origDesc);
                else delete el.getBoundingClientRect;
              } catch (_) {}
            });
          } catch (_) {}
        })(patchEls[p], Object.getOwnPropertyDescriptor(patchEls[p], 'getBoundingClientRect'));
      }
    }
    try {
      var viewsBeforeCount = findOpenContextViews().length;
      var isMenuBarBtn = targetEl.classList && targetEl.classList.contains('menubar-menu-button');
      if (isMenuBarBtn || dropdownRoot) {
        var innerDropdownTarget = (dropdownLabel && dropdownLabel.contains && dropdownLabel.contains(targetEl) && targetEl !== dropdownLabel)
          ? targetEl
          : ((dropdownLabel && dropdownLabel.querySelector && dropdownLabel.querySelector('.action-label, button, a')) || dropdownLabel || targetEl);
        var dispatchTarget = isMenuBarBtn ? targetEl : innerDropdownTarget;
        var refRect = anchorEl && anchorEl.getBoundingClientRect ? anchorEl.getBoundingClientRect() : (dispatchTarget.getBoundingClientRect ? dispatchTarget.getBoundingClientRect() : null);
        var cx = refRect ? Math.round(refRect.left + Math.min(12, Math.max(2, refRect.width / 2))) : 16;
        var cy = refRect ? Math.round(refRect.top + Math.min(12, Math.max(2, refRect.height / 2))) : 64;
        if (isMenuBarBtn) {
          try {
            if (targetEl.focus) {
              try { targetEl.focus({ preventScroll: true }); } catch (_) { targetEl.focus(); }
            }
          } catch (_) {}
        }
        dispatchTarget.dispatchEvent(new MouseEvent('mousedown', {
          bubbles: true, cancelable: true, view: window, button: 0, buttons: 1, clientX: cx, clientY: cy
        }));
        dispatchTarget.dispatchEvent(new MouseEvent('mouseup', {
          bubbles: true, cancelable: true, view: window, button: 0, buttons: 0, clientX: cx, clientY: cy
        }));
        if (isMenuBarBtn) {
          var menuOpenedNow = isNativeMenubarOpen() ||
            (targetEl.classList && targetEl.classList.contains('open')) ||
            targetEl.getAttribute('aria-expanded') === 'true' ||
            findOpenContextViews().length > viewsBeforeCount;
          if (!menuOpenedNow) {
            try { targetEl.click(); } catch (_) {}
          }
          if (isNativeMenubarOpen() && anchorEl && document.activeElement === anchorEl) {
            try {
              if (targetEl.focus) {
                try { targetEl.focus({ preventScroll: true }); } catch (_) { targetEl.focus(); }
              }
            } catch (_) {}
          }
          clampAndWireMenubarHolders(anchorEl);
        } else {
          var dropdownOpenedNow = isActionItemDropdownOpen(hostItem || dropdownRoot) ||
            hasOpenNativePopupInside(dropdownRoot) ||
            findOpenContextViews().length > viewsBeforeCount;
          if (!dropdownOpenedNow) {
            try { dispatchTarget.click(); } catch (_) {}
          }
          syncMenubarOpenAttr();
        }
        scheduleContextViewWire();
      } else {
        var isActionMenuItem = targetEl.classList && targetEl.classList.contains('action-menu-item');
        var isMenuItemRole = !isActionMenuItem && (
          (targetEl.getAttribute && targetEl.getAttribute('role') === 'menuitem') ||
          (targetEl.closest && !!targetEl.closest('[role="menuitem"]'))
        );
        if (isActionMenuItem) {
          var amiRect = targetEl.getBoundingClientRect ? targetEl.getBoundingClientRect() : null;
          var ax = amiRect ? Math.round(amiRect.left + Math.max(2, amiRect.width / 2)) : 16;
          var ay = amiRect ? Math.round(amiRect.top + Math.max(2, amiRect.height / 2)) : 64;
          targetEl.dispatchEvent(new MouseEvent('mousedown', {
            bubbles: true, cancelable: true, view: window, button: 0, buttons: 1, clientX: ax, clientY: ay
          }));
          targetEl.dispatchEvent(new MouseEvent('mouseup', {
            bubbles: true, cancelable: true, view: window, button: 0, buttons: 0, clientX: ax, clientY: ay
          }));
        } else if (isMenuItemRole) {
          var clickTarget = (targetEl.classList && targetEl.classList.contains('action-item'))
            ? (targetEl.querySelector('.action-label, button, a') || targetEl)
            : targetEl;
          try {
            var mRect = clickTarget.getBoundingClientRect ? clickTarget.getBoundingClientRect() : null;
            var mx = mRect ? Math.round(mRect.left + Math.max(2, mRect.width / 2)) : 16;
            var my = mRect ? Math.round(mRect.top + Math.max(2, mRect.height / 2)) : 64;
            clickTarget.dispatchEvent(new MouseEvent('mousedown', {
              bubbles: true, cancelable: true, view: window, button: 0, buttons: 1, clientX: mx, clientY: my
            }));
            clickTarget.dispatchEvent(new MouseEvent('mouseup', {
              bubbles: true, cancelable: true, view: window, button: 0, buttons: 0, clientX: mx, clientY: my
            }));
          } catch (_) {}
          clickTarget.click();
        } else {
          targetEl.click();
        }
        syncMenubarOpenAttr();
        scheduleContextViewWire();
      }
    } finally {
      if (restores.length > 0) {
        setTimeout(function() {
          for (var r = 0; r < restores.length; r++) restores[r]();
        }, 220);
      }
    }
  }

  function populateSidebarViewsOverflowMenu(menu, viewsStrip) {
    if (!menu || !viewsStrip) return;
    menu.textContent = '';
    var overflowBtn = viewsStrip.querySelector('[data-vsc-role="sidebar-views-overflow"]');
    var overflowedBtns = viewsStrip.querySelectorAll('[data-vsc-role="sidebar-view-btn"][data-vsc-overflowed="true"]');
    for (var i = 0; i < overflowedBtns.length; i++) {
      (function(srcBtn) {
        var meta = srcBtn.__vscViewMeta || {};
        var itemBtn = document.createElement('button');
        itemBtn.type = 'button';
        itemBtn.setAttribute('role', 'menuitem');
        itemBtn.setAttribute('data-vsc-role', 'sidebar-views-overflow-item');
        if (srcBtn.getAttribute('data-vsc-active') === 'true') {
          itemBtn.setAttribute('data-vsc-active', 'true');
        }
        itemBtn.appendChild(createViewButtonIconSpan(meta));
        var textSpan = document.createElement('span');
        textSpan.textContent = meta.title || srcBtn.getAttribute('title') || 'View';
        itemBtn.appendChild(textSpan);
        wireActionButtonDirectTap(itemBtn, function() {
          var anchor = overflowBtn || itemBtn;
          closeSidebarViewsOverflowMenu();
          try {
            if (meta && meta.clickTarget) {
              triggerNativeControl(meta.clickTarget, anchor);
              if (meta.isMenuBarButton) {
                setTimeout(function() { clampAndWireMenubarHolders(anchor && anchor.isConnected ? anchor : null); }, 0);
                setTimeout(function() { clampAndWireMenubarHolders(anchor && anchor.isConnected ? anchor : null); }, 50);
                scheduleContextViewWire();
              }
            } else {
              srcBtn.click();
            }
          } catch (_) {}
          scheduleSync(40);
          scheduleSync(180);
          scheduleSync(420);
        });
        menu.appendChild(itemBtn);
      })(overflowedBtns[i]);
    }
  }

  function positionSidebarViewsOverflowMenu(menu, overflowBtn) {
    if (!menu || !overflowBtn || !overflowBtn.getBoundingClientRect) return;
    var rect = overflowBtn.getBoundingClientRect();
    var vw = Math.max(240, window.innerWidth || 390);
    var vh = getVisualViewportHeight();
    var measured = menu.isConnected ? menu.getBoundingClientRect() : null;
    var menuW = (measured && measured.width > 20) ? Math.ceil(measured.width) : 184;
    var menuH = (measured && measured.height > 20) ? Math.ceil(measured.height) : 140;
    var leftPx = Math.max(8, Math.min(vw - menuW - 8, Math.round(rect.right - menuW)));
    var topPx = Math.max(8, Math.min(vh - menuH - 8, Math.round(rect.bottom + 4)));
    menu.style.left = leftPx + 'px';
    menu.style.top = topPx + 'px';
  }

  function toggleSidebarViewsOverflowMenu(viewsStrip, overflowBtn) {
    var existingMenu = document.querySelector('[data-vsc-role="sidebar-views-overflow-menu"]');
    if (existingMenu) {
      closeSidebarViewsOverflowMenu();
      return;
    }
    closePaneHeaderOverflowMenu();
    closePaneHeaderImportMenu();
    var overflowed = viewsStrip ? viewsStrip.querySelectorAll('[data-vsc-role="sidebar-view-btn"][data-vsc-overflowed="true"]') : [];
    if (!overflowed || overflowed.length === 0) {
      closeSidebarViewsOverflowMenu();
      return;
    }
    var mountParent = getDrawerChromeMountParent();
    if (!mountParent) return;
    var menu = document.createElement('div');
    menu.setAttribute('data-vsc-role', 'sidebar-views-overflow-menu');
    menu.setAttribute('role', 'menu');
    menu.setAttribute('aria-label', 'More Sidebar Views');
    populateSidebarViewsOverflowMenu(menu, viewsStrip);
    mountParent.appendChild(menu);
    positionSidebarViewsOverflowMenu(menu, overflowBtn);
    if (overflowBtn) {
      overflowBtn.setAttribute('aria-expanded', 'true');
    }
    syncFloatingBackdrops();
  }

  function layoutCustomSidebarViewsOverflow(viewsStrip, overrideWidth) {
    if (!viewsStrip) return;
    var buttons = viewsStrip.querySelectorAll('[data-vsc-role="sidebar-view-btn"]');
    var overflowBtn = viewsStrip.querySelector('[data-vsc-role="sidebar-views-overflow"]');
    if (!overflowBtn) return;

    for (var i = 0; i < buttons.length; i++) {
      buttons[i].removeAttribute('data-vsc-overflowed');
    }
    if (buttons.length === 0) {
      overflowBtn.hidden = true;
      overflowBtn.setAttribute('data-vsc-active', 'false');
      closeSidebarViewsOverflowMenu();
      return;
    }

    var availableW = 0;
    if (typeof overrideWidth === 'number' && overrideWidth > 20) {
      availableW = Math.max(40, Math.round(overrideWidth) - 28);
    } else {
      try {
        availableW = Math.round((viewsStrip.getBoundingClientRect && viewsStrip.getBoundingClientRect().width) || viewsStrip.clientWidth || 0);
      } catch (_) {}
      if (availableW <= 0) {
        var sidebarEl = viewsStrip.closest ? viewsStrip.closest('.part.sidebar') : document.querySelector('.monaco-workbench .part.sidebar');
        if (sidebarEl && sidebarEl.getBoundingClientRect) {
          var sw = Math.round(sidebarEl.getBoundingClientRect().width);
          if (sw > 20) availableW = Math.max(40, sw - 28);
        }
      }
      if (availableW <= 0) {
        availableW = Math.max(120, resolveSidebarWidthPx(getOrientationKey()) - 28);
      }
    }

    var gap = 4;
    var totalWidth = 0;
    var widths = [];
    for (var j = 0; j < buttons.length; j++) {
      var rectW = 0;
      try {
        rectW = buttons[j].getBoundingClientRect ? buttons[j].getBoundingClientRect().width : 0;
      } catch (_) {}
      var w = Math.max(28, Math.ceil(rectW || buttons[j].offsetWidth || 32));
      widths.push(w);
      totalWidth += (j > 0 ? gap : 0) + w;
    }

    if (totalWidth <= availableW + 4) {
      overflowBtn.hidden = true;
      overflowBtn.setAttribute('data-vsc-active', 'false');
      closeSidebarViewsOverflowMenu();
      return;
    }

    overflowBtn.hidden = false;
    var overflowRectW = 0;
    try {
      overflowRectW = overflowBtn.getBoundingClientRect ? overflowBtn.getBoundingClientRect().width : 0;
    } catch (_) {}
    var overflowReserve = Math.max(30, Math.ceil(overflowRectW || overflowBtn.offsetWidth || 32)) + gap;
    var budget = Math.max(0, availableW - overflowReserve);

    var used = 0;
    var visibleCount = 0;
    for (var k = 0; k < buttons.length; k++) {
      var needed = (k > 0 ? gap : 0) + widths[k];
      if (used + needed <= budget || (k === 0 && budget >= widths[0])) {
        used += needed;
        visibleCount++;
      } else {
        break;
      }
    }

    // Avoid swapping a single icon for an overflow ellipsis button when it fits cleanly without one.
    if (buttons.length - visibleCount === 1 && totalWidth <= availableW + 8) {
      visibleCount = buttons.length;
    }

    var anyOverflowActive = false;
    for (var m = visibleCount; m < buttons.length; m++) {
      buttons[m].setAttribute('data-vsc-overflowed', 'true');
      if (buttons[m].getAttribute('data-vsc-active') === 'true') {
        anyOverflowActive = true;
      }
    }

    overflowBtn.hidden = visibleCount >= buttons.length;
    overflowBtn.setAttribute('data-vsc-active', anyOverflowActive ? 'true' : 'false');

    var openMenu = document.querySelector('[data-vsc-role="sidebar-views-overflow-menu"]');
    if (openMenu) {
      if (visibleCount >= buttons.length) {
        closeSidebarViewsOverflowMenu();
      } else {
        populateSidebarViewsOverflowMenu(openMenu, viewsStrip);
        positionSidebarViewsOverflowMenu(openMenu, overflowBtn);
      }
    }
  }

  var activePaneHeaderOverflowMenu = null;
  var activePaneHeaderImportMenu = null;

  function wireFloatingBackdropEvents(el, onDismiss) {
    if (!el || el.__vscBackdropWired) return;
    el.__vscBackdropWired = true;
    var touchMoved = false;
    var startPos = null;
    el.addEventListener('touchstart', function(e) {
      touchMoved = false;
      var t = (e.touches && e.touches[0]) ? e.touches[0] : null;
      startPos = t ? { x: t.clientX, y: t.clientY } : null;
      if (e.cancelable) e.preventDefault();
      e.stopPropagation();
    }, { passive: false });
    el.addEventListener('touchmove', function(e) {
      var t = (e.touches && e.touches[0]) ? e.touches[0] : null;
      if (startPos && t && (Math.abs(t.clientX - startPos.x) > 12 || Math.abs(t.clientY - startPos.y) > 12)) {
        touchMoved = true;
      }
      if (e.cancelable) e.preventDefault();
      e.stopPropagation();
    }, { passive: false });
    el.addEventListener('touchend', function(e) {
      if (e.cancelable) e.preventDefault();
      e.stopPropagation();
      var moved = touchMoved;
      touchMoved = false;
      startPos = null;
      if (!moved) {
        onDismiss('backdrop-touchend', e);
      }
    }, { passive: false });
    el.addEventListener('touchcancel', function(e) {
      touchMoved = false;
      startPos = null;
      e.stopPropagation();
    }, { passive: true });
    el.addEventListener('pointerdown', function(e) {
      if (e.pointerType === 'touch') {
        if (e.cancelable) e.preventDefault();
        e.stopPropagation();
        return;
      }
      if (e.cancelable) e.preventDefault();
      e.stopPropagation();
      onDismiss('backdrop-pointerdown', e);
    }, { passive: false });
    el.addEventListener('mousedown', function(e) {
      if (e.cancelable) e.preventDefault();
      e.stopPropagation();
      onDismiss('backdrop-mousedown', e);
    }, { passive: false });
    el.addEventListener('click', function(e) {
      if (e.cancelable) e.preventDefault();
      e.stopPropagation();
    }, { passive: false });
  }

  function syncFloatingBackdrops() {
    var mountParent = getDrawerChromeMountParent();
    if (!mountParent) return;

    var hasCustomMenu = !!(
      document.querySelector('[data-vsc-role="sidebar-views-overflow-menu"]') ||
      activePaneHeaderOverflowMenu ||
      activePaneHeaderImportMenu
    );
    var customBackdrop = document.querySelector('[data-vsc-role="vsc-floating-backdrop"]');
    if (hasCustomMenu) {
      if (!customBackdrop) {
        customBackdrop = document.createElement('div');
        customBackdrop.setAttribute('data-vsc-role', 'vsc-floating-backdrop');
        customBackdrop.setAttribute('aria-hidden', 'true');
        wireFloatingBackdropEvents(customBackdrop, function(reason, ev) {
          armCustomMenuDismissSuppress(ev);
          closeSidebarViewsOverflowMenu();
          closePaneHeaderOverflowMenu();
          closePaneHeaderImportMenu();
        });
      }
      if (customBackdrop.parentElement !== mountParent) {
        mountParent.appendChild(customBackdrop);
      }
    } else if (customBackdrop) {
      try { customBackdrop.remove(); } catch (_) {}
    }

    var hasQi = !!findVisibleQuickInput();
    var qiBackdrop = document.querySelector('[data-vsc-role="quick-input-backdrop"]');
    if (hasQi) {
      if (!qiBackdrop) {
        qiBackdrop = document.createElement('div');
        qiBackdrop.setAttribute('data-vsc-role', 'quick-input-backdrop');
        qiBackdrop.setAttribute('aria-hidden', 'true');
        wireFloatingBackdropEvents(qiBackdrop, function(reason, ev) {
          armCustomMenuDismissSuppress(ev);
          dismissQuickInputWidget(reason);
          setTimeout(syncFloatingBackdrops, 30);
        });
      }
      if (qiBackdrop.parentElement !== mountParent) {
        mountParent.appendChild(qiBackdrop);
      }
    } else if (qiBackdrop) {
      try { qiBackdrop.remove(); } catch (_) {}
    }
  }

  function closePaneHeaderOverflowMenu() {
    if (activePaneHeaderOverflowMenu) {
      try { activePaneHeaderOverflowMenu.remove(); } catch (_) {}
      activePaneHeaderOverflowMenu = null;
    }
    syncFloatingBackdrops();
  }

  function closePaneHeaderImportMenu() {
    if (activePaneHeaderImportMenu) {
      try { activePaneHeaderImportMenu.remove(); } catch (_) {}
      activePaneHeaderImportMenu = null;
    }
    syncFloatingBackdrops();
  }

  function getWorkbenchConnectionToken() {
    try {
      var qs = new URLSearchParams(window.location.search || '');
      var qTok = qs.get('tkn');
      if (qTok) return qTok;
    } catch (_) {}
    try {
      var m = String(document.cookie || '').match(/(?:^|;\s*)vscode-tkn=([^;]+)/);
      if (m) return decodeURIComponent(m[1]);
    } catch (_) {}
    return '';
  }

  function arrayBufferToBase64(buf) {
    var bytes = new Uint8Array(buf);
    var chunkSize = 8192;
    var parts = [];
    for (var i = 0; i < bytes.length; i += chunkSize) {
      var slice = bytes.subarray(i, Math.min(bytes.length, i + chunkSize));
      parts.push(String.fromCharCode.apply(null, slice));
    }
    return btoa(parts.join(''));
  }

  function uploadImportedFileList(fileList, isFolder) {
    if (!fileList || fileList.length === 0) return Promise.resolve({ ok: false, importedCount: 0 });
    var token = getWorkbenchConnectionToken();
    var endpoint = '/__vscodium_import' + (token ? ('?tkn=' + encodeURIComponent(token)) : '');
    var filesArr = [];
    for (var i = 0; i < fileList.length; i++) {
      filesArr.push(fileList[i]);
    }

    var idx = 0;
    var totalImported = 0;
    function sendNextBatch() {
      if (idx >= filesArr.length) {
        scheduleSync(120);
        scheduleSync(450);
        return Promise.resolve({ ok: true, importedCount: totalImported });
      }
      var batch = [];
      var approxBytes = 0;
      while (idx < filesArr.length && batch.length < 40 && approxBytes < 3 * 1024 * 1024) {
        var f = filesArr[idx++];
        approxBytes += Math.max(1024, f.size || 0);
        batch.push(f);
      }
      return Promise.all(batch.map(function(file) {
        var rel = (isFolder && file.webkitRelativePath) ? file.webkitRelativePath : file.name;
        var readPromise = typeof file.arrayBuffer === 'function'
          ? file.arrayBuffer()
          : new Promise(function(resolve, reject) {
              var fr = new FileReader();
              fr.onload = function() { resolve(fr.result); };
              fr.onerror = function() { reject(fr.error || new Error('read failed')); };
              fr.readAsArrayBuffer(file);
            });
        return readPromise.then(function(ab) {
          return {
            relativePath: rel,
            contentBase64: arrayBufferToBase64(ab)
          };
        });
      })).then(function(payloadFiles) {
        var hdrs = { 'Content-Type': 'application/json' };
        if (token) hdrs['x-vscode-token'] = token;
        return fetch(endpoint, {
          method: 'POST',
          headers: hdrs,
          body: JSON.stringify({ files: payloadFiles })
        });
      }).then(function(resp) {
        if (!resp || !resp.ok) {
          throw new Error('Import HTTP ' + (resp ? resp.status : 'error'));
        }
        return resp.json();
      }).then(function(resJson) {
        if (resJson && typeof resJson.importedCount === 'number') {
          totalImported += resJson.importedCount;
        }
        return sendNextBatch();
      });
    }

    return sendNextBatch().catch(function(err) {
      traceInput('import-error', 'upload-failed', { error: String(err && err.message || err) });
      return { ok: false, importedCount: totalImported };
    });
  }

  function togglePaneHeaderImportMenu(anchorBtn) {
    if (activePaneHeaderImportMenu && activePaneHeaderImportMenu.isConnected) {
      closePaneHeaderImportMenu();
      return;
    }
    if (activePaneHeaderImportMenu) activePaneHeaderImportMenu = null;
    closePaneHeaderOverflowMenu();
    closeSidebarViewsOverflowMenu();

    var menu = document.createElement('div');
    menu.setAttribute('data-vsc-role', 'pane-header-overflow-menu');
    menu.setAttribute('role', 'menu');

    var rect = anchorBtn ? anchorBtn.getBoundingClientRect() : null;
    var top = rect ? Math.min(window.innerHeight - 120, Math.max(10, rect.bottom + 4)) : 60;
    var left = rect ? Math.max(8, Math.min(window.innerWidth - 200, rect.left - 100)) : 20;
    menu.style.top = top + 'px';
    menu.style.left = left + 'px';

    var filesBtn = document.createElement('button');
    filesBtn.type = 'button';
    filesBtn.setAttribute('data-vsc-role', 'pane-header-overflow-item');
    filesBtn.textContent = 'Import Files...';
    wireActionButtonDirectTap(filesBtn, function() {
      closePaneHeaderImportMenu();
      try {
        if (window.VSCodiumImportBridge &&
            typeof window.VSCodiumImportBridge.requestImportFiles === 'function' &&
            window.__vscodiumDrawerToken) {
          window.VSCodiumImportBridge.requestImportFiles(window.__vscodiumDrawerToken);
          return;
        }
      } catch (_) {}
      var fi = document.createElement('input');
      fi.type = 'file';
      fi.multiple = true;
      fi.style.display = 'none';
      document.body.appendChild(fi);
      fi.addEventListener('change', function() {
        var picked = fi.files;
        uploadImportedFileList(picked, false).finally(function() {
          try { fi.remove(); } catch (_) {}
        });
      });
      fi.click();
    });

    var folderBtn = document.createElement('button');
    folderBtn.type = 'button';
    folderBtn.setAttribute('data-vsc-role', 'pane-header-overflow-item');
    folderBtn.textContent = 'Import Folder...';
    wireActionButtonDirectTap(folderBtn, function() {
      closePaneHeaderImportMenu();
      try {
        if (window.VSCodiumImportBridge &&
            typeof window.VSCodiumImportBridge.requestImportFolder === 'function' &&
            window.__vscodiumDrawerToken) {
          window.VSCodiumImportBridge.requestImportFolder(window.__vscodiumDrawerToken);
          return;
        }
      } catch (_) {}
      var fi = document.createElement('input');
      fi.type = 'file';
      fi.setAttribute('webkitdirectory', '');
      fi.setAttribute('directory', '');
      fi.multiple = true;
      fi.style.display = 'none';
      document.body.appendChild(fi);
      fi.addEventListener('change', function() {
        var picked = fi.files;
        uploadImportedFileList(picked, true).finally(function() {
          try { fi.remove(); } catch (_) {}
        });
      });
      fi.click();
    });

    menu.appendChild(filesBtn);
    menu.appendChild(folderBtn);
    (document.querySelector('.monaco-workbench') || document.body).appendChild(menu);
    clampFloatingElementToViewport(menu, rect);
    activePaneHeaderImportMenu = menu;
    syncFloatingBackdrops();
  }

  function togglePaneHeaderOverflowMenu(overflowLi) {
    if (activePaneHeaderOverflowMenu && activePaneHeaderOverflowMenu.isConnected) {
      closePaneHeaderOverflowMenu();
      return;
    }
    if (activePaneHeaderOverflowMenu) activePaneHeaderOverflowMenu = null;
    closePaneHeaderImportMenu();
    closeSidebarViewsOverflowMenu();

    var paneHeader = overflowLi ? overflowLi.closest('.pane-header') : null;
    if (!paneHeader) return;
    var overflowedItems = paneHeader.querySelectorAll('.action-item[data-vsc-overflowed="true"]');
    if (!overflowedItems || overflowedItems.length === 0) return;

    var menu = document.createElement('div');
    menu.setAttribute('data-vsc-role', 'pane-header-overflow-menu');
    menu.setAttribute('role', 'menu');

    var rect = overflowLi.getBoundingClientRect();
    var top = Math.min(window.innerHeight - 180, Math.max(10, rect.bottom + 4));
    var left = Math.max(8, Math.min(window.innerWidth - 210, rect.left - 120));
    menu.style.top = top + 'px';
    menu.style.left = left + 'px';

    for (var i = 0; i < overflowedItems.length; i++) {
      (function(srcItem) {
        if (!srcItem || srcItem.hidden || (srcItem.classList && srcItem.classList.contains('hidden'))) return;
        var srcBtn = srcItem.querySelector('a.action-label, button');
        if (!srcBtn) return;
        var btn = document.createElement('button');
        btn.type = 'button';
        btn.setAttribute('data-vsc-role', 'pane-header-overflow-item');
        var label = srcBtn.getAttribute('aria-label') || srcBtn.getAttribute('title') || srcBtn.textContent || 'Action';
        var itemMeta = extractIconVisualMeta(srcBtn);
        var clsStr = srcBtn.className ? String(srcBtn.className) : '';
        var codiconTokens = clsStr.match(/\bcodicon(?:-[a-z0-9-]+)?\b/gi);
        var cleanIconClass = (codiconTokens && codiconTokens.length > 0) ? codiconTokens.join(' ') : '';
        var iconSpan = createViewButtonIconSpan({
          iconClass: cleanIconClass || itemMeta.detectedCodiconClass || '',
          detectedCodiconClass: itemMeta.detectedCodiconClass || '',
          backgroundImage: itemMeta.backgroundImage || '',
          webkitMaskImage: itemMeta.webkitMaskImage || '',
          maskImage: itemMeta.maskImage || '',
          maskSize: itemMeta.maskSize || '',
          maskRepeat: itemMeta.maskRepeat || '',
          maskPosition: itemMeta.maskPosition || '',
          imgSrc: itemMeta.imgSrc || '',
          svgNode: itemMeta.svgNode || null,
          pseudoContent: itemMeta.pseudoContent || '',
          pseudoFontFamily: itemMeta.pseudoFontFamily || '',
          isMenuBarButton: false
        });
        btn.appendChild(iconSpan);
        var textSpan = document.createElement('span');
        textSpan.textContent = label;
        btn.appendChild(textSpan);

        wireActionButtonDirectTap(btn, function() {
          closePaneHeaderOverflowMenu();
          try { triggerNativeControl(srcBtn, overflowLi); } catch (_) {}
          scheduleSync(60);
          scheduleSync(200);
        });
        menu.appendChild(btn);
      })(overflowedItems[i]);
    }

    (document.querySelector('.monaco-workbench') || document.body).appendChild(menu);
    clampFloatingElementToViewport(menu, rect);
    activePaneHeaderOverflowMenu = menu;
    syncFloatingBackdrops();
  }

  function wirePaneHeaderActionsTapGuard(paneHeader) {
    if (!paneHeader || paneHeader.__vscPaneActionsWired) return;
    paneHeader.__vscPaneActionsWired = true;
    var actionsBox = paneHeader.querySelector('.actions');
    if (actionsBox && !actionsBox.__vscPaneActionsBoxWired) {
      actionsBox.__vscPaneActionsBoxWired = true;
      actionsBox.addEventListener('-monaco-gesturetap', function(e) {
        e.stopPropagation();
      }, false);
      actionsBox.addEventListener('click', function(e) {
        e.stopPropagation();
      }, false);
    }
    paneHeader.addEventListener('-monaco-gesturetap', function(e) {
      var initT = (e && e.initialTarget) ? e.initialTarget : getDeepEventTarget(e);
      if (e.target === paneHeader && initT && initT.closest && initT.closest('.actions, .actions-container')) {
        if (e.cancelable) e.preventDefault();
        if (typeof e.stopImmediatePropagation === 'function') e.stopImmediatePropagation();
        e.stopPropagation();
      }
    }, true);
    paneHeader.addEventListener('click', function(e) {
      var clickT = getDeepEventTarget(e);
      if (e.target === paneHeader && clickT && clickT.closest && clickT.closest('.actions, .actions-container')) {
        if (e && e.cancelable) e.preventDefault();
        if (typeof e.stopImmediatePropagation === 'function') e.stopImmediatePropagation();
        e.stopPropagation();
      }
    }, true);
  }

  function wireActionButtonDirectTap(btn, onActivate, onPressStart) {
    if (!btn || btn.__vscDirectTapWired) return;
    btn.__vscDirectTapWired = true;
    var touchPos = null;
    var lastTouchHandledTs = 0;
    btn.addEventListener('touchstart', function(e) {
      dismissStaleHoverTooltips(btn, e);
      if (typeof onPressStart === 'function') {
        try { onPressStart(e); } catch (_) {}
      }
      if (!e.touches || e.touches.length !== 1) {
        touchPos = null;
        return;
      }
      var t = e.touches[0];
      touchPos = { x: t.clientX, y: t.clientY, moved: false };
      e.stopPropagation();
    }, { passive: false });
    btn.addEventListener('touchmove', function(e) {
      if (!touchPos || !e.touches || e.touches.length !== 1) return;
      var t = e.touches[0];
      if (Math.abs(t.clientX - touchPos.x) > 12 || Math.abs(t.clientY - touchPos.y) > 12) {
        touchPos.moved = true;
      }
    }, { passive: true });
    btn.addEventListener('touchend', function(e) {
      var pos = touchPos;
      touchPos = null;
      var t = (e.changedTouches && e.changedTouches[0]) ? e.changedTouches[0] : null;
      var withinSlop = !pos || (!pos.moved && (!t || (Math.abs(t.clientX - pos.x) <= 12 && Math.abs(t.clientY - pos.y) <= 12)));
      e.stopPropagation();
      if (!withinSlop) return;
      if (e.cancelable) e.preventDefault();
      lastTouchHandledTs = Date.now();
      onActivate(e);
    }, { passive: false });
    btn.addEventListener('touchcancel', function() {
      touchPos = null;
    }, { passive: true });
    btn.addEventListener('mousedown', function(e) {
      if (Date.now() - lastTouchHandledTs < 350 && e && e.cancelable) {
        e.preventDefault();
      }
      if (typeof onPressStart === 'function') {
        try { onPressStart(e); } catch (_) {}
      }
      e.stopPropagation();
    }, { passive: false });
    btn.addEventListener('keydown', function(e) {
      if (e && (e.key === 'Enter' || e.key === ' ')) {
        if (e.cancelable) e.preventDefault();
        e.stopPropagation();
        onActivate(e);
      }
    });
    btn.addEventListener('click', function(e) {
      if (e && e.cancelable) e.preventDefault();
      e.stopPropagation();
      if (Date.now() - lastTouchHandledTs < 350) return;
      onActivate(e);
    });
  }

  function ensureImportFileAction(actionsUl, paneHeader) {
    if (!actionsUl || actionsUl.querySelector('[data-vsc-role="import-action-item"]')) return;
    var pane = paneHeader && paneHeader.closest ? paneHeader.closest('.pane') : (actionsUl.closest ? actionsUl.closest('.pane') : null);
    var hasExplorerView = !!(pane && pane.querySelector('.explorer-folders-view'));
    var isExplorer = !!(actionsUl.querySelector('.codicon-new-file, .codicon-new-folder, [aria-label*="New File"], [aria-label*="New Folder"]') || hasExplorerView);
    if (!isExplorer) return;

    var importLi = document.createElement('li');
    importLi.className = 'action-item';
    importLi.setAttribute('role', 'presentation');
    importLi.setAttribute('data-vsc-role', 'import-action-item');

    var importBtn = document.createElement('a');
    importBtn.className = 'action-label codicon';
    importBtn.setAttribute('role', 'button');
    importBtn.setAttribute('tabindex', '0');
    importBtn.setAttribute('aria-label', 'Import Files or Folders...');
    importBtn.setAttribute('title', 'Import Files or Folders...');
    var svgNs = 'http://www.w3.org/2000/svg';
    var importSvg = document.createElementNS(svgNs, 'svg');
    importSvg.setAttribute('width', '16');
    importSvg.setAttribute('height', '16');
    importSvg.setAttribute('viewBox', '0 0 16 16');
    importSvg.setAttribute('fill', 'currentColor');
    importSvg.style.width = '16px';
    importSvg.style.height = '16px';
    importSvg.style.minWidth = '16px';
    importSvg.style.minHeight = '16px';
    importSvg.style.display = 'block';
    importSvg.style.pointerEvents = 'none';
    var p1 = document.createElementNS(svgNs, 'path');
    p1.setAttribute('d', 'M7.646 1.146a.5.5 0 0 1 .708 0l3 3a.5.5 0 0 1-.708.708L8.5 2.707V10.5a.5.5 0 0 1-1 0V2.707L5.354 4.854a.5.5 0 1 1-.708-.708l3-3z');
    var p2 = document.createElementNS(svgNs, 'path');
    p2.setAttribute('d', 'M.5 9.9a.5.5 0 0 1 .5.5v2.5a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-2.5a.5.5 0 0 1 1 0v2.5a2 2 0 0 1-2 2H2a2 2 0 0 1-2-2v-2.5a.5.5 0 0 1 .5-.5z');
    importSvg.appendChild(p1);
    importSvg.appendChild(p2);
    importBtn.appendChild(importSvg);

    wireActionButtonDirectTap(importBtn, function() {
      togglePaneHeaderImportMenu(importBtn);
    });
    wireActionButtonDirectTap(importLi, function() {
      togglePaneHeaderImportMenu(importBtn);
    });

    var newFolderEl = actionsUl.querySelector('.codicon-new-folder, [aria-label*="New Folder"]');
    var anchorLi = newFolderEl ? newFolderEl.closest('.action-item') : null;
    if (anchorLi && anchorLi.nextSibling) {
      actionsUl.insertBefore(importLi, anchorLi.nextSibling);
    } else {
      var refreshEl = actionsUl.querySelector('.codicon-refresh, .codicon-collapse-all, [aria-label*="Refresh"], [aria-label*="Collapse"]');
      var refreshLi = refreshEl ? refreshEl.closest('.action-item') : null;
      if (refreshLi) {
        actionsUl.insertBefore(importLi, refreshLi);
      } else {
        actionsUl.appendChild(importLi);
      }
    }
    importLi.appendChild(importBtn);
  }

  function layoutPaneHeaderActionsOverflow(paneHeader, overrideWidth) {
    if (!paneHeader || !paneHeader.isConnected) return;
    wirePaneHeaderActionsTapGuard(paneHeader);
    var actionsUl = paneHeader.querySelector('.actions .actions-container');
    if (!actionsUl) return;
    ensureImportFileAction(actionsUl, paneHeader);

    var headerW = (typeof overrideWidth === 'number' && overrideWidth > 20)
      ? overrideWidth
      : paneHeader.getBoundingClientRect().width;
    if (!headerW || headerW <= 20) return;

    var titleEl = paneHeader.querySelector('.title, h3.title');
    var titleW = 64;
    if (titleEl) {
      var prevFlex = titleEl.style.flex;
      var prevFlexPriority = titleEl.style.getPropertyPriority ? titleEl.style.getPropertyPriority('flex') : '';
      var prevW = titleEl.style.width;
      var prevWPriority = titleEl.style.getPropertyPriority ? titleEl.style.getPropertyPriority('width') : '';
      paneHeader.setAttribute('data-vsc-measuring', 'true');
      titleEl.style.flex = '0 0 auto';
      titleEl.style.setProperty('flex', '0 0 auto', 'important');
      titleEl.style.setProperty('width', 'auto', 'important');
      var intrinsicW = (titleEl.getBoundingClientRect && titleEl.getBoundingClientRect().width) || titleEl.scrollWidth || 64;
      paneHeader.removeAttribute('data-vsc-measuring');
      if (prevFlex) titleEl.style.setProperty('flex', prevFlex, prevFlexPriority);
      else titleEl.style.removeProperty('flex');
      if (prevW) titleEl.style.setProperty('width', prevW, prevWPriority);
      else titleEl.style.removeProperty('width');
      titleW = Math.min(Math.round(headerW * 0.42), Math.max(36, Math.ceil(intrinsicW) + 6));
    }

    var headerCs = window.getComputedStyle ? window.getComputedStyle(paneHeader) : null;
    var padL = headerCs ? (parseFloat(headerCs.paddingLeft) || 0) : 4;
    var padR = headerCs ? (parseFloat(headerCs.paddingRight) || 0) : 18;
    var twistyEl = paneHeader.querySelector('.twisty-container');
    var twistyW = (twistyEl && twistyEl.getBoundingClientRect) ? (twistyEl.getBoundingClientRect().width || 18) : 18;
    var maxActionsW = Math.max(32, headerW - titleW - padL - padR - twistyW - 10);

    var overflowLi = actionsUl.querySelector('[data-vsc-role="pane-header-overflow"]');
    if (!overflowLi) {
      overflowLi = document.createElement('li');
      overflowLi.className = 'action-item';
      overflowLi.setAttribute('role', 'presentation');
      overflowLi.setAttribute('data-vsc-role', 'pane-header-overflow');
      overflowLi.hidden = true;

      var moreBtn = document.createElement('a');
      moreBtn.className = 'action-label codicon codicon-more';
      moreBtn.setAttribute('role', 'button');
      moreBtn.setAttribute('tabindex', '0');
      moreBtn.setAttribute('aria-label', 'More View Actions...');
      moreBtn.setAttribute('title', 'More View Actions...');
      wireActionButtonDirectTap(moreBtn, function() {
        togglePaneHeaderOverflowMenu(overflowLi);
      });
      wireActionButtonDirectTap(overflowLi, function() {
        togglePaneHeaderOverflowMenu(overflowLi);
      });
      overflowLi.appendChild(moreBtn);
      actionsUl.appendChild(overflowLi);
    } else {
      var existingMoreBtn = overflowLi.querySelector('.action-label');
      if (existingMoreBtn && existingMoreBtn.textContent) {
        existingMoreBtn.textContent = '';
      }
      if (!overflowLi.__vscDirectTapWired) {
        wireActionButtonDirectTap(overflowLi, function() {
          togglePaneHeaderOverflowMenu(overflowLi);
        });
      }
    }

    var items = actionsUl.querySelectorAll('.action-item:not([data-vsc-role="pane-header-overflow"])');
    var itemWidths = [];
    var itemOpenStates = [];
    var totalW = 0;
    for (var i = 0; i < items.length; i++) {
      var isOpenHost = isActionItemDropdownOpen(items[i]);
      itemOpenStates.push(isOpenHost);
      clearTempDropdownHostStyles(items[i]);
      if (items[i].hidden || (items[i].classList && items[i].classList.contains('hidden'))) {
        itemWidths.push(0);
        items[i].removeAttribute('data-vsc-overflowed');
        continue;
      }
      items[i].style.display = '';
      items[i].removeAttribute('data-vsc-overflowed');
      var w = items[i].getBoundingClientRect().width || 28;
      itemWidths.push(w);
      totalW += (i > 0 ? 2 : 0) + w;
    }

    if (totalW <= maxActionsW + 4) {
      overflowLi.hidden = true;
      closePaneHeaderOverflowMenu();
      return;
    }

    var budget = Math.max(28, maxActionsW - 30);
    var accum = 0;
    var overflowedCount = 0;
    for (var j = 0; j < items.length; j++) {
      accum += (j > 0 ? 2 : 0) + itemWidths[j];
      if (accum > budget) {
        overflowedCount++;
      }
    }

    // Do not hide a single icon behind an equally wide "..." button if it fits nearly within budget.
    if (overflowedCount <= 1 && totalW <= maxActionsW + 10) {
      overflowLi.hidden = true;
      closePaneHeaderOverflowMenu();
      return;
    }

    overflowLi.hidden = false;
    accum = 0;
    for (var k = 0; k < items.length; k++) {
      accum += (k > 0 ? 2 : 0) + itemWidths[k];
      if (accum > budget) {
        items[k].setAttribute('data-vsc-overflowed', 'true');
        if (itemOpenStates[k]) {
          applyTempDropdownHostStyles(items[k]);
        } else {
          clearTempDropdownHostStyles(items[k]);
          items[k].style.display = 'none';
        }
      } else {
        clearTempDropdownHostStyles(items[k]);
        items[k].style.display = '';
        items[k].removeAttribute('data-vsc-overflowed');
      }
    }
  }

  function layoutAllPaneHeaderActionsOverflow(overrideWidth) {
    var headers = document.querySelectorAll('.monaco-workbench .part.sidebar .monaco-pane-view .pane > .pane-header');
    for (var i = 0; i < headers.length; i++) {
      layoutPaneHeaderActionsOverflow(headers[i], overrideWidth);
    }
  }

  function isElementHiddenByAncestorDisplayNone(el) {
    var cur = el;
    var depth = 0;
    while (cur && cur.nodeType === 1 && depth < 32) {
      if (cur.hidden || (cur.getAttribute && cur.getAttribute('aria-hidden') === 'true')) return true;
      if (cur.style && cur.style.display === 'none') return true;
      try {
        var cs = window.getComputedStyle ? window.getComputedStyle(cur) : null;
        if (cs && cs.display === 'none') return true;
      } catch (_) {}
      if (cur === document.body || cur === document.documentElement) break;
      cur = cur.parentElement || (cur.getRootNode && cur.getRootNode().host) || null;
      depth++;
    }
    return false;
  }

  function ensureAllExplorerImportActionsIfNeeded() {
    var headers = document.querySelectorAll('.monaco-workbench .part.sidebar .monaco-pane-view .pane > .pane-header');
    for (var i = 0; i < headers.length; i++) {
      var actionsUl = headers[i].querySelector('.actions .actions-container');
      if (actionsUl && !actionsUl.querySelector('[data-vsc-role="import-action-item"]')) {
        layoutPaneHeaderActionsOverflow(headers[i]);
      }
    }
  }

  function collectSidebarSourceControls() {
    var entries = [];
    var seenClickTargets = [];
    var seenTitles = {};
    var addedAppMenu = false;

    function isMenuButtonHidden(el) {
      if (!el) return true;
      if (isElementHiddenByAncestorDisplayNone(el)) return true;
      if (el.style && el.style.visibility === 'hidden') return true;
      return false;
    }

    function addMenuBarButtons(selector) {
      var nodes = document.querySelectorAll(selector);
      for (var i = 0; i < nodes.length; i++) {
        var el = nodes[i];
        if (!el || seenClickTargets.indexOf(el) !== -1) continue;
        if (isMenuButtonHidden(el)) continue;
        var rawIconChild = el.querySelector('.codicon') || el;
        var rawIconCls = (rawIconChild && rawIconChild.className) ? String(rawIconChild.className) : '';
        var label = el.getAttribute('aria-label') || el.getAttribute('title') || 'Application Menu';
        var isCompactToggle = /toolbar-toggle-more|codicon-menubar-more|codicon-more|codicon-menu/.test(rawIconCls) ||
          /application\s*menu|^more$/i.test(label);
        if (isCompactToggle) {
          if (addedAppMenu) continue;
          addedAppMenu = true;
        }
        seenClickTargets.push(el);
        var normalizedIconCls = isCompactToggle
          ? 'codicon codicon-menu'
          : (rawIconCls || 'codicon codicon-menu');
        var iconMeta = extractIconVisualMeta(rawIconChild);
        entries.push({
          clickTarget: el,
          title: isCompactToggle ? 'Application Menu' : label,
          active: (el.classList && el.classList.contains('open')) || el.getAttribute('aria-expanded') === 'true',
          isMenuBarButton: true,
          iconClass: normalizedIconCls,
          detectedCodiconClass: iconMeta.detectedCodiconClass || '',
          backgroundImage: iconMeta.backgroundImage || '',
          webkitMaskImage: iconMeta.webkitMaskImage || '',
          maskImage: iconMeta.maskImage || '',
          maskSize: iconMeta.maskSize || '',
          maskRepeat: iconMeta.maskRepeat || '',
          maskPosition: iconMeta.maskPosition || '',
          imgSrc: iconMeta.imgSrc || '',
          svgNode: iconMeta.svgNode || null,
          pseudoContent: iconMeta.pseudoContent || '',
          pseudoFontFamily: iconMeta.pseudoFontFamily || '',
          fallbackText: '\u2261'
        });
      }
    }

    addMenuBarButtons('.part.sidebar > .header-or-footer .menubar .menubar-menu-button, .part.activitybar .menubar .menubar-menu-button');

    var actionSelectors = [
      '.part.sidebar > .header-or-footer .composite-bar .monaco-action-bar .action-item',
      '.part.sidebar > .header-or-footer .monaco-action-bar .action-item',
      '.part.sidebar > .composite.title > .composite-bar-container .monaco-action-bar .action-item',
      '.part.activitybar .composite-bar .monaco-action-bar .action-item',
      '.part.activitybar .monaco-action-bar .action-item'
    ];
    for (var s = 0; s < actionSelectors.length; s++) {
      var items = document.querySelectorAll(actionSelectors[s]);
      for (var i = 0; i < items.length; i++) {
        var item = items[i];
        if (!item || !item.querySelector) continue;
        if (item.closest && item.closest('.global-actions, .menubar, .menubar-menu-items-holder, .monaco-menu, .monaco-submenu')) continue;
        if (isElementHiddenByAncestorDisplayNone(item)) continue;
        var labelEl = item.querySelector('.action-label');
        if (!labelEl || seenClickTargets.indexOf(labelEl) !== -1) continue;
        if (labelEl.style && labelEl.style.visibility === 'hidden') continue;
        if (labelEl.classList && labelEl.classList.contains('separator')) continue;
        if (item.classList && item.classList.contains('disabled') && !labelEl.getAttribute('aria-label')) continue;
        var titleText = labelEl.getAttribute('aria-label') || labelEl.getAttribute('title') || labelEl.textContent || ('View ' + (entries.length + 1));
        var normalizedTitle = titleText.trim().replace(/\s+\([^)]*\)\s*$/, '').toLowerCase();
        if ((labelEl.classList && (labelEl.classList.contains('codicon-more') || labelEl.classList.contains('codicon-ellipsis') || labelEl.classList.contains('codicon-toolbar-more'))) ||
            /additional\s+views|more\s+actions|views\s+and\s+more|^more\.{0,3}$/i.test(titleText.trim())) {
          continue;
        }
        if (normalizedTitle && seenTitles[normalizedTitle]) {
          continue;
        }
        seenClickTargets.push(labelEl);
        if (normalizedTitle) seenTitles[normalizedTitle] = true;
        var isActive = (item.classList && item.classList.contains('checked')) ||
          labelEl.getAttribute('aria-checked') === 'true' ||
          labelEl.getAttribute('aria-selected') === 'true';
        var labelIconMeta = extractIconVisualMeta(labelEl);
        var effectiveCls = labelEl.className || '';
        if (labelIconMeta.detectedCodiconClass && (!effectiveCls || effectiveCls.indexOf('codicon') === -1)) {
          effectiveCls = labelIconMeta.detectedCodiconClass;
        }
        entries.push({
          clickTarget: labelEl,
          title: titleText,
          active: isActive,
          isMenuBarButton: false,
          iconClass: effectiveCls,
          detectedCodiconClass: labelIconMeta.detectedCodiconClass || '',
          backgroundImage: labelIconMeta.backgroundImage || '',
          webkitMaskImage: labelIconMeta.webkitMaskImage || '',
          maskImage: labelIconMeta.maskImage || '',
          maskSize: labelIconMeta.maskSize || '',
          maskRepeat: labelIconMeta.maskRepeat || '',
          maskPosition: labelIconMeta.maskPosition || '',
          imgSrc: labelIconMeta.imgSrc || '',
          svgNode: labelIconMeta.svgNode || null,
          pseudoContent: labelIconMeta.pseudoContent || '',
          pseudoFontFamily: labelIconMeta.pseudoFontFamily || '',
          fallbackText: titleText.trim().slice(0, 2).toUpperCase()
        });
      }
    }
    return entries;
  }

  function getSidebarSourceSignature(entries) {
    var parts = [];
    for (var i = 0; i < entries.length; i++) {
      var e = entries[i];
      var iconSig = [
        e.iconClass || '',
        e.detectedCodiconClass || '',
        e.webkitMaskImage || e.maskImage || '',
        e.backgroundImage || '',
        e.imgSrc || '',
        e.svgNode ? 'svg' : '',
        e.pseudoContent || ''
      ].join(',');
      parts.push(e.title + ':' + (e.active ? '1' : '0') + ':' + iconSig);
    }
    return parts.join('|');
  }

  function getSidebarStructuralSignature(entries) {
    var parts = [];
    for (var i = 0; i < entries.length; i++) {
      var e = entries[i];
      var iconSig = [
        e.iconClass || '',
        e.detectedCodiconClass || '',
        e.webkitMaskImage || e.maskImage || '',
        e.backgroundImage || '',
        e.imgSrc || '',
        e.svgNode ? 'svg' : '',
        e.pseudoContent || ''
      ].join(',');
      parts.push(e.title + ':' + (e.isMenuBarButton ? 'm' : 'v') + ':' + iconSig);
    }
    return parts.join('|');
  }

  function updateCustomSidebarViewsInPlace(viewsStrip, entries, overrideWidth) {
    if (!viewsStrip) return false;
    var nextStructSig = getSidebarStructuralSignature(entries);
    if (viewsStrip.__vscStructSig !== nextStructSig) return false;
    var existingBtns = viewsStrip.querySelectorAll('[data-vsc-role="sidebar-view-btn"]');
    if (!existingBtns || existingBtns.length !== entries.length) return false;
    viewsStrip.__vscSourceSig = getSidebarSourceSignature(entries);
    for (var i = 0; i < entries.length; i++) {
      var btn = existingBtns[i];
      var meta = entries[i];
      btn.__vscViewMeta = meta;
      if (meta.active) {
        btn.setAttribute('data-vsc-active', 'true');
      } else {
        btn.removeAttribute('data-vsc-active');
      }
    }
    layoutCustomSidebarViewsOverflow(viewsStrip, overrideWidth);
    return true;
  }

  function syncCustomSidebarViews(viewsStrip, overrideWidth, precollectedEntries) {
    if (!viewsStrip) return;
    var entries = precollectedEntries || collectSidebarSourceControls();
    if (updateCustomSidebarViewsInPlace(viewsStrip, entries, overrideWidth)) {
      return;
    }
    viewsStrip.__vscSourceSig = getSidebarSourceSignature(entries);
    viewsStrip.__vscStructSig = getSidebarStructuralSignature(entries);
    viewsStrip.textContent = '';
    for (var i = 0; i < entries.length; i++) {
      (function(meta) {
        var btn = document.createElement('button');
        btn.type = 'button';
        btn.setAttribute('data-vsc-role', 'sidebar-view-btn');
        btn.setAttribute('aria-label', meta.title);
        btn.setAttribute('title', meta.title);
        if (meta.active) {
          btn.setAttribute('data-vsc-active', 'true');
        }
        btn.__vscViewMeta = meta;
        btn.appendChild(createViewButtonIconSpan(meta));
        var onPressStartMenuBar = meta.isMenuBarButton ? function() {
          btn.__vscMenuWasOpenOnPress = isNativeMenubarOpen();
        } : undefined;
        wireActionButtonDirectTap(btn, function() {
          closeSidebarViewsOverflowMenu();
          closePaneHeaderOverflowMenu();
          closePaneHeaderImportMenu();
          var activeMeta = btn.__vscViewMeta || meta;
          if (activeMeta.isMenuBarButton && (btn.__vscMenuWasOpenOnPress || isNativeMenubarOpen())) {
            btn.__vscMenuWasOpenOnPress = false;
            dismissAllMenubarPopups();
            scheduleSync(80);
            return;
          }
          btn.__vscMenuWasOpenOnPress = false;
          try { triggerNativeControl(activeMeta.clickTarget, btn); } catch (_) {}
          if (activeMeta.isMenuBarButton) {
            setTimeout(function() { clampAndWireMenubarHolders(btn.isConnected ? btn : null); }, 0);
            setTimeout(function() { clampAndWireMenubarHolders(btn.isConnected ? btn : null); }, 50);
            scheduleContextViewWire();
          }
          scheduleSync(40);
          scheduleSync(180);
          scheduleSync(420);
        }, onPressStartMenuBar);
        viewsStrip.appendChild(btn);
      })(entries[i]);
    }

    var overflowBtn = document.createElement('button');
    overflowBtn.type = 'button';
    overflowBtn.setAttribute('data-vsc-role', 'sidebar-views-overflow');
    overflowBtn.setAttribute('aria-label', 'More Sidebar Views');
    overflowBtn.setAttribute('title', 'More Views');
    overflowBtn.setAttribute('aria-haspopup', 'menu');
    overflowBtn.setAttribute('aria-expanded', 'false');
    overflowBtn.hidden = true;
    var overflowIcon = document.createElement('span');
    overflowIcon.setAttribute('aria-hidden', 'true');
    overflowIcon.className = 'codicon codicon-more';
    overflowBtn.appendChild(overflowIcon);
    wireActionButtonDirectTap(overflowBtn, function() {
      toggleSidebarViewsOverflowMenu(viewsStrip, overflowBtn);
    });
    viewsStrip.appendChild(overflowBtn);

    layoutCustomSidebarViewsOverflow(viewsStrip, overrideWidth);
  }

  function ensureCustomSidebarChrome() {
    var sidebar = document.querySelector('.monaco-workbench .part.sidebar');
    if (!sidebar) return;
    var existingBar = sidebar.querySelector('[data-vsc-role="sidebar-custom-bar"]');
    if (!isDrawerMode()) {
      sidebar.removeAttribute('data-vsc-custom-sidebar');
      if (existingBar) existingBar.style.display = 'none';
      return;
    }

    sidebar.setAttribute('data-vsc-custom-sidebar', 'true');
    if (!existingBar) {
      existingBar = document.createElement('div');
      existingBar.setAttribute('data-vsc-role', 'sidebar-custom-bar');

      var metaRow = document.createElement('div');
      metaRow.setAttribute('data-vsc-role', 'sidebar-custom-meta');

      var titleSpan = document.createElement('span');
      titleSpan.setAttribute('data-vsc-role', 'sidebar-custom-title');
      titleSpan.textContent = 'Explorer';

      var actionsRow = document.createElement('div');
      actionsRow.setAttribute('data-vsc-role', 'sidebar-custom-actions');

      var widthBtn = document.createElement('button');
      widthBtn.type = 'button';
      widthBtn.setAttribute('data-vsc-role', 'sidebar-width-toggle');
      widthBtn.setAttribute('aria-label', 'Toggle sidebar width between 51% and 85%');
      widthBtn.textContent = Math.round(getSavedSidebarPct(getOrientationKey())) + '%';
      wireActionButtonDirectTap(widthBtn, function() {
        closeSidebarViewsOverflowMenu();
        closePaneHeaderOverflowMenu();
        closePaneHeaderImportMenu();
        var orient = getOrientationKey();
        var vw = getViewportWidthPx();
        var sidebarEl = document.querySelector('.monaco-workbench .part.sidebar');
        var measuredW = sidebarEl ? sidebarEl.getBoundingClientRect().width : 0;
        var currentPct = measuredW > 20
          ? pxToSidebarPct(measuredW, vw)
          : getSavedSidebarPct(orient);
        var nextPct = currentPct < SIDEBAR_MID_PCT ? SIDEBAR_MAX_PCT : SIDEBAR_MIN_PCT;
        saveSidebarPct(orient, nextPct);
        var nextW = pctToSidebarWidthPx(nextPct, vw);
        applySidebarWidthPx(nextW);
        forceLayoutRecompute();
        traceInput('sidebar-toggle', 'custom-bar-toggle', { pct: nextPct, width: nextW, orient: orient });
      });

      var closeBtn = document.createElement('button');
      closeBtn.type = 'button';
      closeBtn.setAttribute('data-vsc-role', 'sidebar-close-btn');
      closeBtn.setAttribute('aria-label', 'Close custom sidebar');
      closeBtn.textContent = '\u2715';
      wireActionButtonDirectTap(closeBtn, function() {
        closeSidebarDrawer('custom-bar-close');
      });

      actionsRow.appendChild(widthBtn);
      actionsRow.appendChild(closeBtn);
      metaRow.appendChild(titleSpan);
      metaRow.appendChild(actionsRow);

      var viewsStrip = document.createElement('div');
      viewsStrip.setAttribute('data-vsc-role', 'sidebar-views');
      viewsStrip.setAttribute('role', 'tablist');
      viewsStrip.setAttribute('aria-label', 'Sidebar Views');

      existingBar.appendChild(metaRow);
      existingBar.appendChild(viewsStrip);
      if (sidebar.firstChild) {
        sidebar.insertBefore(existingBar, sidebar.firstChild);
      } else {
        sidebar.appendChild(existingBar);
      }
    }
    existingBar.style.display = '';

    var titleNode = sidebar.querySelector(':scope > .composite.title .title-label > h2');
    var customTitleNode = existingBar.querySelector('[data-vsc-role="sidebar-custom-title"]');
    if (customTitleNode && titleNode && titleNode.textContent) {
      var trimmedTitle = titleNode.textContent.trim();
      if (customTitleNode.textContent !== trimmedTitle) {
        customTitleNode.textContent = trimmedTitle;
      }
    }
    var actionsRowNode = existingBar.querySelector('[data-vsc-role="sidebar-custom-actions"]');
    var widthToggleNode = actionsRowNode ? actionsRowNode.querySelector('[data-vsc-role="sidebar-width-toggle"]') : null;
    if (actionsRowNode) {
      var titleActionItems = sidebar.querySelectorAll(':scope > .composite.title .title-actions .action-item');
      var visibleTitleActions = [];
      var proxiedSigParts = [];
      for (var aIdx = 0; aIdx < titleActionItems.length; aIdx++) {
        var aItem = titleActionItems[aIdx];
        if (!aItem || (aItem.classList && aItem.classList.contains('disabled'))) continue;
        var aLabel = aItem.querySelector('.action-label');
        if (!aLabel || (aLabel.classList && aLabel.classList.contains('separator'))) continue;
        var aTitle = aLabel.getAttribute('aria-label') || aLabel.getAttribute('title') || aLabel.textContent || '';
        if ((aLabel.classList && (aLabel.classList.contains('codicon-more') || aLabel.classList.contains('codicon-ellipsis') || aLabel.classList.contains('codicon-toolbar-more'))) ||
            /views\s+and\s+more|more\s+actions|additional\s+views|^more\.{0,3}$/i.test(aTitle.trim())) {
          continue;
        }
        try {
          var aCs = window.getComputedStyle ? window.getComputedStyle(aItem) : null;
          if (aCs && aCs.display === 'none') continue;
        } catch (_) {}
        var pMeta = extractIconVisualMeta(aLabel);
        visibleTitleActions.push({ item: aItem, label: aLabel, title: aTitle, iconMeta: pMeta });
        proxiedSigParts.push(aTitle + ':' + (aLabel.className || '') + ':' + (pMeta.webkitMaskImage || pMeta.maskImage || pMeta.backgroundImage || pMeta.imgSrc || (pMeta.svgNode ? 'svg' : '')));
      }
      var nextProxiedSig = visibleTitleActions.length <= 2 ? proxiedSigParts.join('|') : '__HIDDEN__';
      if (actionsRowNode.__vscProxiedSig !== nextProxiedSig) {
        actionsRowNode.__vscProxiedSig = nextProxiedSig;
        var oldProxied = actionsRowNode.querySelectorAll('[data-vsc-role="sidebar-proxied-action"]');
        for (var pIdx = 0; pIdx < oldProxied.length; pIdx++) {
          oldProxied[pIdx].remove();
        }
        if (visibleTitleActions.length <= 2) {
          for (var vIdx = 0; vIdx < visibleTitleActions.length; vIdx++) {
            (function(entry) {
              var srcLabel = entry.label;
              var pBtn = document.createElement('button');
              pBtn.type = 'button';
              pBtn.setAttribute('data-vsc-role', 'sidebar-proxied-action');
              var pTitle = entry.title || 'Action';
              pBtn.setAttribute('aria-label', pTitle);
              pBtn.setAttribute('title', pTitle);
              var clsTokens = (srcLabel.className || '').match(/\bcodicon(?:-[a-z0-9-]+)?\b/gi);
              var cleanCls = (clsTokens && clsTokens.length > 0) ? clsTokens.join(' ') : (entry.iconMeta.detectedCodiconClass || '');
              var pSpan = createViewButtonIconSpan({
                iconClass: cleanCls,
                detectedCodiconClass: entry.iconMeta.detectedCodiconClass || '',
                backgroundImage: entry.iconMeta.backgroundImage || '',
                webkitMaskImage: entry.iconMeta.webkitMaskImage || '',
                maskImage: entry.iconMeta.maskImage || '',
                maskSize: entry.iconMeta.maskSize || '',
                maskRepeat: entry.iconMeta.maskRepeat || '',
                maskPosition: entry.iconMeta.maskPosition || '',
                imgSrc: entry.iconMeta.imgSrc || '',
                svgNode: entry.iconMeta.svgNode || null,
                pseudoContent: entry.iconMeta.pseudoContent || '',
                pseudoFontFamily: entry.iconMeta.pseudoFontFamily || '',
                isMenuBarButton: false
              });
              pBtn.appendChild(pSpan);
              pBtn.__vscSrcLabel = srcLabel;
              wireActionButtonDirectTap(pBtn, function() {
                closeSidebarViewsOverflowMenu();
                closePaneHeaderOverflowMenu();
                closePaneHeaderImportMenu();
                try { triggerNativeControl(pBtn.__vscSrcLabel || srcLabel, pBtn); } catch (_) {}
                scheduleSync(60);
                scheduleSync(220);
              });
              if (widthToggleNode) {
                actionsRowNode.insertBefore(pBtn, widthToggleNode);
              } else {
                actionsRowNode.appendChild(pBtn);
              }
            })(visibleTitleActions[vIdx]);
          }
        }
      } else if (visibleTitleActions.length <= 2) {
        var curProxiedBtns = actionsRowNode.querySelectorAll('[data-vsc-role="sidebar-proxied-action"]');
        for (var uIdx = 0; uIdx < visibleTitleActions.length && uIdx < curProxiedBtns.length; uIdx++) {
          curProxiedBtns[uIdx].__vscSrcLabel = visibleTitleActions[uIdx].label;
        }
      }
      if (visibleTitleActions.length <= 2) {
        sidebar.setAttribute('data-vsc-hide-title', 'true');
      } else {
        sidebar.removeAttribute('data-vsc-hide-title');
      }
    }
    var viewsNode = existingBar.querySelector('[data-vsc-role="sidebar-views"]');
    if (viewsNode && (!dragSession || !dragSession.dragging)) {
      var sourceEntries = collectSidebarSourceControls();
      var nextViewsSig = getSidebarSourceSignature(sourceEntries);
      if (viewsNode.__vscSourceSig !== nextViewsSig) {
        syncCustomSidebarViews(viewsNode, undefined, sourceEntries);
      } else {
        layoutCustomSidebarViewsOverflow(viewsNode);
      }
    }
    syncOverlayWebviews();
  }

  function syncActiveInputCaret() {
    if (dragSession && dragSession.dragging) return;
    try {
      var active = document.activeElement;
      if (!active || !active.tagName) return;
      var tag = active.tagName.toUpperCase();
      if ((tag === 'INPUT' || tag === 'TEXTAREA') &&
          !(active.classList && active.classList.contains('xterm-helper-textarea'))) {
        var sStart = active.selectionStart;
        var sEnd = active.selectionEnd;
        var sDir = active.selectionDirection;
        if (typeof active.setSelectionRange === 'function' && typeof sStart === 'number' && typeof sEnd === 'number') {
          active.setSelectionRange(sStart, sEnd, sDir || 'none');
        }
        var curScroll = active.scrollTop;
        active.scrollTop = curScroll + 1;
        active.scrollTop = curScroll;
      }
    } catch (_) {}
  }

  function notifyWebviewsResizeSync(sidebarWidthPx) {
    try {
      var frames = document.querySelectorAll('iframe.webview, iframe');
      for (var i = 0; i < frames.length; i++) {
        var f = frames[i];
        if (f && f.contentWindow && typeof f.contentWindow.postMessage === 'function') {
          f.contentWindow.postMessage({ type: 'vscodium-resize-sync', width: sidebarWidthPx || 0 }, '*');
        }
      }
    } catch (_) {}
  }

  var sidebarObserver = null;
  var lastObservedSidebarWidth = 0;
  var RESIZE_NOTIFY_TIMER = null;
  function observeSidebar() {
    if (typeof ResizeObserver === 'undefined') return;
    var sidebar = document.querySelector('.monaco-workbench .part.sidebar');
    if (sidebar && !sidebarObserver) {
      sidebarObserver = new ResizeObserver(function(entries) {
        var w = entries && entries[0] && entries[0].contentRect ? entries[0].contentRect.width : sidebar.getBoundingClientRect().width;
        updateHandlePosition(w > 20 ? w : undefined);
        syncAllTouchScrollbars();
        if (w > 20 && !FORCE_LAYOUT_GUARD && Math.abs(w - lastObservedSidebarWidth) >= 2) {
          if (RESIZE_NOTIFY_TIMER) clearTimeout(RESIZE_NOTIFY_TIMER);
          RESIZE_NOTIFY_TIMER = setTimeout(function() {
            RESIZE_NOTIFY_TIMER = null;
            try { window.dispatchEvent(new Event('resize')); } catch (_) {}
            syncOverlayWebviews();
            syncAllTouchScrollbars();
            syncActiveInputCaret();
            notifyWebviewsResizeSync(Math.round(w));
          }, 55);
        }
        lastObservedSidebarWidth = w;
      });
      sidebarObserver.observe(sidebar);
    }
  }

  function setControlRailState(role, state) {
    var el = document.querySelector('[data-vsc-role="' + role + '"]');
    if (el) {
      el.setAttribute('data-vsc-rail-state', state || 'idle');
    }
  }

  var badgeThrottleTimer = 0;
  var pendingBadgePct = null;
  var lastBadgeUpdateAt = 0;
  var BADGE_FRAME_INTERVAL_MS = 16;

  function badgeNowMs() {
    return (typeof performance !== 'undefined' && typeof performance.now === 'function')
      ? performance.now()
      : Date.now();
  }

  function cancelScheduledBadgeUpdate() {
    if (badgeThrottleTimer) {
      clearTimeout(badgeThrottleTimer);
      badgeThrottleTimer = 0;
    }
    pendingBadgePct = null;
  }

  function setSidebarWidthBadgeText(pct) {
    var widthBtn = document.querySelector('[data-vsc-role="sidebar-width-toggle"]');
    if (!widthBtn) return;
    var clampedInt = Math.max(SIDEBAR_MIN_PCT, Math.min(SIDEBAR_MAX_PCT, Math.round(pct)));
    var label = clampedInt + '%';
    if (widthBtn.textContent !== label) {
      widthBtn.textContent = label;
    }
    lastBadgeUpdateAt = badgeNowMs();
  }

  function scheduleBadgeUpdate(pct) {
    pendingBadgePct = Math.max(SIDEBAR_MIN_PCT, Math.min(SIDEBAR_MAX_PCT, Math.round(pct)));
    var elapsed = badgeNowMs() - lastBadgeUpdateAt;
    if (elapsed >= BADGE_FRAME_INTERVAL_MS) {
      if (badgeThrottleTimer) {
        clearTimeout(badgeThrottleTimer);
        badgeThrottleTimer = 0;
      }
      var immediatePct = pendingBadgePct;
      pendingBadgePct = null;
      setSidebarWidthBadgeText(immediatePct);
      return;
    }
    if (badgeThrottleTimer) return;
    var waitMs = Math.max(1, Math.ceil(BADGE_FRAME_INTERVAL_MS - elapsed));
    badgeThrottleTimer = setTimeout(function() {
      badgeThrottleTimer = 0;
      if (pendingBadgePct !== null) {
        var nextPct = pendingBadgePct;
        pendingBadgePct = null;
        setSidebarWidthBadgeText(nextPct);
      }
    }, waitMs);
  }

  function updateHandlePosition(overrideWidth) {
    var handle = document.querySelector('[data-vsc-role="sidebar-handle"]');
    var edgeTab = document.querySelector('[data-vsc-role="sidebar-edge-tab"]');
    var wb = document.querySelector('.monaco-workbench');
    var drawerMode = isDrawerMode();
    var drawerOpen = drawerMode && !!wb && !wb.classList.contains('nosidebar');

    if (edgeTab) {
      edgeTab.style.display = (drawerMode && !drawerOpen) ? 'flex' : 'none';
    }
    var sidebar = document.querySelector('.monaco-workbench .part.sidebar');
    var sRect = sidebar ? sidebar.getBoundingClientRect() : null;
    var baseLeft = (sRect && sRect.left > 0) ? sRect.left : 0;
    var measuredWidth = (typeof overrideWidth === 'number')
      ? overrideWidth
      : ((sRect && sRect.width > 20) ? sRect.width : resolveSidebarWidthPx(getOrientationKey()));

    var vwNow = getViewportWidthPx();
    var isDraggingSidebar = !!(dragSession && dragSession.dragging);
    var pctSourceWidth = (isDraggingSidebar && dragSession.type === 'edge')
      ? dragSession.startW
      : measuredWidth;
    var effectiveWidthForPct = Math.max(minSidebarWidth(vwNow), Math.min(maxSidebarWidth(vwNow), pctSourceWidth));
    var pct = computeSidebarPctFromWidthPx(effectiveWidthForPct, vwNow);
    if (isDraggingSidebar) {
      scheduleBadgeUpdate(pct);
    } else {
      cancelScheduledBadgeUpdate();
      setSidebarWidthBadgeText(pct);
    }

    if (handle) {
      if (!drawerOpen) {
        handle.style.display = 'none';
      } else {
        handle.style.display = 'flex';
        var targetRight = baseLeft + measuredWidth;
        var maxLeft = Math.max(0, window.innerWidth - 32);
        var leftPx = Math.max(0, Math.min(maxLeft, Math.round(targetRight - 16)));
        handle.style.left = leftPx + 'px';
        if (sRect && sRect.height > 20) {
          handle.style.top = Math.round(sRect.top) + 'px';
          handle.style.height = Math.round(sRect.height) + 'px';
          handle.style.bottom = 'auto';
        }
      }
    }

    var viewsStrip = document.querySelector('[data-vsc-role="sidebar-views"]');
    if (viewsStrip) {
      if (!dragSession || !dragSession.dragging) {
        var sourceEntries = collectSidebarSourceControls();
        var nextSig = getSidebarSourceSignature(sourceEntries);
        if (viewsStrip.__vscSourceSig !== nextSig) {
          syncCustomSidebarViews(viewsStrip, measuredWidth, sourceEntries);
        } else {
          layoutCustomSidebarViewsOverflow(viewsStrip, measuredWidth);
        }
      } else {
        layoutCustomSidebarViewsOverflow(viewsStrip, measuredWidth);
      }
    }
    layoutAllPaneHeaderActionsOverflow(measuredWidth);
    syncOverlayWebviews(overrideWidth);
  }

  function ensureDrawerChrome() {
    var mountParent = getDrawerChromeMountParent();
    if (!mountParent) return;
    var handle = document.querySelector('[data-vsc-role="sidebar-handle"]');
    if (!handle) {
      handle = document.createElement('button');
      handle.type = 'button';
      handle.setAttribute('data-vsc-role', 'sidebar-handle');
      handle.setAttribute('data-vsc-rail-state', 'idle');
      handle.setAttribute('aria-label', 'Drag to resize Side Bar, double-tap to close');
      var rail = document.createElement('span');
      rail.setAttribute('data-vsc-role', 'sidebar-rail');
      rail.setAttribute('aria-hidden', 'true');
      var grip = document.createElement('span');
      grip.setAttribute('data-vsc-role', 'sidebar-grip');
      grip.setAttribute('aria-hidden', 'true');
      rail.appendChild(grip);
      handle.appendChild(rail);
      handle.addEventListener('dblclick', function(e) {
        if (Date.now() - lastTouchHandledRailTs < 400) return;
        if (e && e.cancelable) e.preventDefault();
        closeSidebarDrawer('rail-double-tap');
      });
    }
    if (handle.parentElement !== mountParent) {
      mountParent.appendChild(handle);
    }
    var edgeTab = document.querySelector('[data-vsc-role="sidebar-edge-tab"]');
    if (!edgeTab) {
      edgeTab = document.createElement('button');
      edgeTab.type = 'button';
      edgeTab.setAttribute('data-vsc-role', 'sidebar-edge-tab');
      edgeTab.setAttribute('data-vsc-rail-state', 'idle');
      edgeTab.setAttribute('aria-label', 'Open Side Bar');
      var edgeGrip = document.createElement('span');
      edgeGrip.setAttribute('data-vsc-role', 'sidebar-edge-grip');
      edgeGrip.setAttribute('aria-hidden', 'true');
      var edgeIndicator = document.createElement('span');
      edgeIndicator.setAttribute('data-vsc-role', 'sidebar-edge-indicator');
      edgeIndicator.setAttribute('aria-hidden', 'true');
      edgeGrip.appendChild(edgeIndicator);
      edgeTab.appendChild(edgeGrip);
      edgeTab.addEventListener('click', function(e) {
        if (Date.now() - lastTouchHandledEdgeTs < 400) return;
        if (e && e.cancelable) e.preventDefault();
        openSidebarDrawer('edge-tab-tap');
      });
    }
    if (edgeTab.parentElement !== mountParent) {
      mountParent.appendChild(edgeTab);
    }
    ensureCustomSidebarChrome();
    observeSidebar();
  }

  /* Fix outside-tap dismissal & touch interaction on VS Code context menus / menubar popups / dropdowns / action widgets / quick-input / dialogs without fallthrough */
  var MENU_POPUP_SELECTOR = '.monaco-menu, .monaco-submenu, .menubar-menu-items-holder, .action-widget, .action-list-submenu-panel, .monaco-select-box-dropdown-container';

  function isElementVisiblyShown(el) {
    if (!el || !el.isConnected) return false;
    if (el.hidden || (el.getAttribute && el.getAttribute('aria-hidden') === 'true')) return false;
    if (el.style && (el.style.display === 'none' || el.style.visibility === 'hidden')) return false;
    try {
      if (typeof window.getComputedStyle === 'function') {
        var cs = window.getComputedStyle(el);
        if (cs && (cs.display === 'none' || cs.visibility === 'hidden')) return false;
      }
    } catch (_) {}
    try {
      if (document.body && document.body.getBoundingClientRect && el.getBoundingClientRect) {
        var bodyRect = document.body.getBoundingClientRect();
        if (bodyRect && bodyRect.width > 0 && bodyRect.height > 0) {
          var rect = el.getBoundingClientRect();
          if (rect && (rect.width <= 0 || rect.height <= 0)) return false;
        }
      }
    } catch (_) {}
    return true;
  }

  function findVisiblePopupInView(view) {
    if (!view || !view.querySelectorAll) return null;
    if (view.classList && (view.classList.contains('menubar-menu-items-holder') ||
        view.classList.contains('monaco-submenu') ||
        view.classList.contains('action-list-submenu-panel'))) {
      var menuChild = view.querySelector('.monaco-menu, .monaco-action-bar, .monaco-list');
      if (menuChild && isElementVisiblyShown(menuChild)) return menuChild;
      if (isElementVisiblyShown(view)) return view;
    }
    var popups = view.querySelectorAll(MENU_POPUP_SELECTOR);
    for (var i = 0; i < popups.length; i++) {
      var p = popups[i];
      if (!isElementVisiblyShown(p)) continue;
      if (p.classList && p.classList.contains('monaco-select-box-dropdown-container')) {
        if (!p.classList.contains('visible') && (!p.style || p.style.display === 'none')) {
          var cs = null;
          try { cs = window.getComputedStyle ? window.getComputedStyle(p) : null; } catch (_) {}
          if (cs && cs.display === 'none') continue;
        }
      }
      return p;
    }
    return null;
  }

  function findOpenContextViews() {
    var result = [];
    var seen = [];
    function collectFromRoot(root) {
      if (!root || !root.querySelectorAll) return;
      var views = root.querySelectorAll('.context-view');
      for (var i = 0; i < views.length; i++) {
        var v = views[i];
        if (!v || !v.isConnected || v.inert) continue;
        if (seen.indexOf(v) !== -1) continue;
        if (isElementVisiblyShown(v) && findVisiblePopupInView(v)) {
          seen.push(v);
          result.push(v);
        } else if (v.__vscTracedOpen) {
          v.__vscTracedOpen = false;
        }
      }
      var menuHolders = root.querySelectorAll('.menubar-menu-items-holder');
      for (var j = 0; j < menuHolders.length; j++) {
        var h = menuHolders[j];
        if (!h || !h.isConnected || h.inert) continue;
        if (seen.indexOf(h) !== -1) continue;
        if (h.classList && h.classList.contains('context-view')) continue;
        if (h.parentElement && h.parentElement.closest && h.parentElement.closest('.context-view, .menubar-menu-items-holder')) continue;
        if (isElementVisiblyShown(h) && findVisiblePopupInView(h)) {
          seen.push(h);
          result.push(h);
        } else if (h.__vscTracedOpen) {
          h.__vscTracedOpen = false;
        }
      }
      var submenus = root.querySelectorAll('.monaco-submenu, .action-list-submenu-panel');
      for (var sIdx = 0; sIdx < submenus.length; sIdx++) {
        var sub = submenus[sIdx];
        if (!sub || !sub.isConnected || sub.inert) continue;
        if (seen.indexOf(sub) !== -1) continue;
        if (isElementVisiblyShown(sub) && findVisiblePopupInView(sub)) {
          seen.push(sub);
          result.push(sub);
        } else if (sub.__vscTracedOpen) {
          sub.__vscTracedOpen = false;
        }
      }
    }
    collectFromRoot(document);
    var hosts = document.querySelectorAll('.shadow-root-host');
    for (var h = 0; h < hosts.length; h++) {
      if (hosts[h] && hosts[h].shadowRoot) {
        collectFromRoot(hosts[h].shadowRoot);
      }
    }
    return result;
  }

  function getDeepEventTarget(ev) {
    if (!ev) return null;
    try {
      if (typeof ev.composedPath === 'function') {
        var path = ev.composedPath();
        if (path && path.length > 0 && path[0]) {
          return path[0];
        }
      }
    } catch (_) {}
    return ev.target || null;
  }

  function isEventPathMatching(ev, selector) {
    if (!ev || typeof ev.composedPath !== 'function') return false;
    try {
      var path = ev.composedPath();
      for (var i = 0; i < path.length; i++) {
        var node = path[i];
        if (node && node.matches && node.matches(selector)) {
          return true;
        }
      }
    } catch (_) {}
    return false;
  }

  function isTargetInsideMenuPopup(target, ev) {
    if (isEventPathMatching(ev, MENU_POPUP_SELECTOR + ', .action-menu-item, .action-list-item, .select-box-dropdown-list-container')) {
      return true;
    }
    var deepTarget = getDeepEventTarget(ev) || target;
    if (!deepTarget || !deepTarget.closest) return false;
    return !!deepTarget.closest(MENU_POPUP_SELECTOR + ', .action-menu-item, .action-list-item, .select-box-dropdown-list-container');
  }

  function findVisibleQuickInput() {
    var qi = document.querySelector('.quick-input-widget');
    return (qi && isElementVisiblyShown(qi)) ? qi : null;
  }

  function dismissQuickInputWidget(reason) {
    var qi = findVisibleQuickInput();
    if (!qi) return;
    traceInput('quick-input-dismiss', reason || 'outside-tap');
    try {
      var escOpts = {
        key: 'Escape',
        code: 'Escape',
        keyCode: 27,
        which: 27,
        bubbles: true,
        cancelable: true
      };
      var inputEl = qi.querySelector('input, .input');
      if (inputEl) inputEl.dispatchEvent(new KeyboardEvent('keydown', escOpts));
      qi.dispatchEvent(new KeyboardEvent('keydown', escOpts));
      document.dispatchEvent(new KeyboardEvent('keydown', escOpts));
      try {
        if (document.activeElement && qi.contains(document.activeElement) && document.activeElement.blur) {
          document.activeElement.blur();
        }
      } catch (_) {}
    } catch (_) {}
  }

  function findVisibleDialogModal() {
    var dlg = document.querySelector('.monaco-dialog-modal-block');
    return (dlg && isElementVisiblyShown(dlg)) ? dlg : null;
  }

  function dismissDialogModal(reason) {
    var dlg = findVisibleDialogModal();
    if (!dlg) return;
    traceInput('dialog-dismiss', reason || 'backdrop-tap');
    try {
      var closeBtn = dlg.querySelector('.dialog-toolbar-row .codicon-dialog-close, .dialog-toolbar-row .action-label');
      if (closeBtn && typeof closeBtn.click === 'function') {
        closeBtn.click();
        return;
      }
      var escOpts = {
        key: 'Escape',
        code: 'Escape',
        keyCode: 27,
        which: 27,
        bubbles: true,
        cancelable: true
      };
      var box = dlg.querySelector('.monaco-dialog-box');
      if (box) box.dispatchEvent(new KeyboardEvent('keydown', escOpts));
      dlg.dispatchEvent(new KeyboardEvent('keydown', escOpts));
      document.dispatchEvent(new KeyboardEvent('keydown', escOpts));
    } catch (_) {}
  }

  function clampPopupOrSubmenuToViewport(el, anchorRect) {
    if (!el || !el.isConnected || !el.getBoundingClientRect) return;
    if (!isElementVisiblyShown(el)) return;
    if (!anchorRect && el.classList && el.classList.contains('monaco-submenu') && el.parentElement && el.parentElement.closest) {
      var parentItem = el.parentElement.closest('.action-item');
      if (parentItem && parentItem.getBoundingClientRect) {
        var pRect = parentItem.getBoundingClientRect();
        var sRect = el.getBoundingClientRect();
        if (pRect && pRect.width > 0 && pRect.height > 0 && sRect && sRect.width > 0 && sRect.height > 0) {
          var vw = Math.max(240, window.innerWidth || 390);
          var vh = getVisualViewportHeight();
          var margin = 8;
          var desiredLeft = (pRect.right + sRect.width + margin <= vw)
            ? (pRect.right - 6)
            : Math.max(margin, Math.min(vw - sRect.width - margin, pRect.left + 20));
          var desiredTop = Math.max(margin, Math.min(vh - sRect.height - margin, pRect.top + 4));
          el.style.right = 'auto';
          el.style.bottom = 'auto';
          el.style.left = Math.round(desiredLeft) + 'px';
          el.style.top = Math.round(desiredTop) + 'px';
          return;
        }
      }
    }
    clampFloatingElementToViewport(el, anchorRect);
  }

  function clampAllFloatingWidgets() {
    var floatSelectors = [
      '.menubar-menu-items-holder',
      '.monaco-submenu',
      '.action-widget',
      '.action-list-submenu-panel',
      '.monaco-select-box-dropdown-container',
      '.monaco-hover',
      '.suggest-widget',
      '.parameter-hints-widget',
      '.notifications-center'
    ];
    for (var s = 0; s < floatSelectors.length; s++) {
      var nodes = document.querySelectorAll(floatSelectors[s]);
      for (var i = 0; i < nodes.length; i++) {
        clampPopupOrSubmenuToViewport(nodes[i], null);
      }
    }
    var qi = findVisibleQuickInput();
    if (qi) {
      try {
        var vh = getVisualViewportHeight();
        var qiRect = qi.getBoundingClientRect();
        if (qiRect && (qiRect.top < 4 || qiRect.bottom > vh - 4)) {
          var nextTop = Math.max(4, Math.min(Math.max(4, vh - Math.min(qiRect.height, vh - 8) - 4), Math.round(qiRect.top)));
          qi.style.top = nextTop + 'px';
        }
      } catch (_) {}
    }
  }

  function dismissContextView(reason, view) {
    traceInput('menu-dismiss', reason || 'outside-tap', view ? { classes: view.className } : undefined);
    try {
      var popup = view ? (findVisiblePopupInView(view) || view.querySelector(MENU_POPUP_SELECTOR)) : null;
      if (popup && popup.blur) popup.blur();
      if (view && view.querySelectorAll) {
        var focusedInside = view.querySelectorAll('[tabindex], a, button, input, .action-label');
        for (var i = 0; i < focusedInside.length; i++) {
          if (focusedInside[i] && focusedInside[i].blur) {
            focusedInside[i].blur();
          }
        }
      }
      if (view && view.getRootNode) {
        var root = view.getRootNode();
        if (root && root.activeElement && root.activeElement.blur) {
          root.activeElement.blur();
        }
      }
      var active = document.activeElement;
      if (active && active !== document.body && active.blur) {
        active.blur();
      }
    } catch (_) {}

    try {
      var wb = document.querySelector('.monaco-workbench');
      var target = wb || document.body;
      if (target) {
        target.dispatchEvent(new MouseEvent('mousedown', {
          bubbles: true,
          cancelable: true,
          view: window,
          button: 0,
          buttons: 1
        }));
        target.dispatchEvent(new MouseEvent('mouseup', {
          bubbles: true,
          cancelable: true,
          view: window,
          button: 0,
          buttons: 0
        }));
      }
    } catch (_) {}

    // If non-JFi context view (e.g. SelectBox dropdown / ActionWidget / async ToolBar menu) remains open
    // after blur + outside mousedown, send targeted Escape keydown ONLY while that view is still open.
    setTimeout(function() {
      var openNow = findOpenContextViews();
      var stillOpen = view ? (openNow.indexOf(view) !== -1) : (openNow.length > 0);
      if (!stillOpen) return;
      var targetView = view || openNow[0];
      var popup = findVisiblePopupInView(targetView) || targetView.querySelector(MENU_POPUP_SELECTOR) || targetView;
      traceInput('menu-dismiss-escape-fallback', reason || 'outside-tap', { classes: targetView.className });
      var escOpts = {
        key: 'Escape',
        code: 'Escape',
        keyCode: 27,
        which: 27,
        bubbles: true,
        cancelable: true
      };
      try {
        popup.dispatchEvent(new KeyboardEvent('keydown', escOpts));
        if (targetView !== popup) targetView.dispatchEvent(new KeyboardEvent('keydown', escOpts));
        document.dispatchEvent(new KeyboardEvent('keydown', escOpts));
      } catch (_) {}
    }, 16);
  }

  function wireShadowRootMenuTouchIsolation(host) {
    if (!host || !host.shadowRoot || host.shadowRoot.__vscMenuTouchIsolated) return;
    host.shadowRoot.__vscMenuTouchIsolated = true;
    function isolateTouch(e) {
      if (findOpenContextViews().length === 0) return;
      if (isTargetInsideMenuPopup(getDeepEventTarget(e), e)) {
        // Isolate touch events inside Shadow DOM menus so document-level Gesture (Rx) on
        // .monaco-editor never intercepts the tap or suppresses synthesized click activation.
        e.stopPropagation();
      }
    }
    host.shadowRoot.addEventListener('touchstart', isolateTouch, { capture: false, passive: true });
    host.shadowRoot.addEventListener('touchmove', isolateTouch, { capture: false, passive: true });
    host.shadowRoot.addEventListener('touchend', isolateTouch, { capture: false, passive: true });
    host.shadowRoot.addEventListener('touchcancel', isolateTouch, { capture: false, passive: true });
  }

  function wireContextViewBlocks() {
    var shadowHosts = document.querySelectorAll('.shadow-root-host');
    for (var s = 0; s < shadowHosts.length; s++) {
      wireShadowRootMenuTouchIsolation(shadowHosts[s]);
    }
    var openViews = findOpenContextViews();
    for (var i = 0; i < openViews.length; i++) {
      (function(view) {
        if (!view.__vscOpenedAt) {
          view.__vscOpenedAt = Date.now();
        }
        if (!view.__vscTracedOpen) {
          view.__vscTracedOpen = true;
          traceInput('menu-open', 'context-view-shown', { classes: view.className });
        }
        try {
          view.style.overflow = 'visible';
        } catch (_) {}
        var popupEl = findVisiblePopupInView(view);
        if (popupEl) {
          var popupAnchor = null;
          if (popupEl.classList && popupEl.classList.contains('menubar-menu-items-holder')) {
            var holderAppBtn = document.querySelector('[data-vsc-role="sidebar-view-btn"][aria-label="Application Menu"]');
            popupAnchor = (holderAppBtn && holderAppBtn.getBoundingClientRect) ? holderAppBtn.getBoundingClientRect() : null;
          }
          clampPopupOrSubmenuToViewport(popupEl, popupAnchor);
        }
        if (view.classList && (view.classList.contains('menubar-menu-items-holder') || view.classList.contains('monaco-submenu'))) {
          var viewAnchor = null;
          if (!view.classList.contains('monaco-submenu') && !view.classList.contains('context-view')) {
            var sidebarAppBtn = document.querySelector('[data-vsc-role="sidebar-view-btn"][aria-label="Application Menu"]');
            viewAnchor = (sidebarAppBtn && sidebarAppBtn.getBoundingClientRect) ? sidebarAppBtn.getBoundingClientRect() : null;
          }
          clampPopupOrSubmenuToViewport(view, viewAnchor);
        }
        var hasAncestorPopupView = !!(view.parentElement && view.parentElement.closest &&
          view.parentElement.closest('.context-view, .menubar-menu-items-holder, .monaco-submenu, .action-list-submenu-panel'));
        if (!hasAncestorPopupView && view.classList &&
            (view.classList.contains('menubar-menu-items-holder') ||
             (view.parentElement && view.parentElement.closest && view.parentElement.closest('.menubar-menu-button'))) &&
            !view.__vscMenubarBubbleStopped) {
          view.__vscMenubarBubbleStopped = true;
          function stopBubbleToMenubarButton(ev) {
            var bt = getDeepEventTarget(ev);
            if (bt && bt.closest && bt.closest('.context-view-block') && bt === bt.closest('.context-view-block')) return;
            ev.stopPropagation();
          }
          view.addEventListener('mousedown', stopBubbleToMenubarButton, false);
          view.addEventListener('mouseup', stopBubbleToMenubarButton, false);
          view.addEventListener('click', stopBubbleToMenubarButton, false);
        }
        var block = view.querySelector(':scope > .context-view-block');
        if (hasAncestorPopupView) {
          if (block) {
            try { block.remove(); } catch (_) {}
          }
        } else {
          if (!block) {
            block = document.createElement('div');
            block.className = 'context-view-block';
            block.setAttribute('data-vsc-role', 'context-view-block');
            view.insertBefore(block, view.firstChild);
          }
          try {
            block.style.position = 'fixed';
            block.style.top = '0px';
            block.style.left = '0px';
            block.style.width = '100vw';
            block.style.height = '100vh';
            block.style.zIndex = '-1';
            block.style.pointerEvents = 'auto';
            block.style.touchAction = 'none';
          } catch (_) {}
          if (!block.__vscDismissWired) {
            block.__vscDismissWired = true;
            function isInsideMenuPopupInBlock(ev) {
              var bt = getDeepEventTarget(ev);
              return !!(bt && bt !== block && bt.closest && bt.closest(MENU_POPUP_SELECTOR));
            }

            block.addEventListener('touchstart', function(e) {
              if (isInsideMenuPopupInBlock(e)) return;
              if (e.cancelable) e.preventDefault();
              e.stopPropagation();
            }, { passive: false });
            block.addEventListener('touchmove', function(e) {
              if (isInsideMenuPopupInBlock(e)) return;
              if (e.cancelable) e.preventDefault();
              e.stopPropagation();
            }, { passive: false });
            block.addEventListener('touchend', function(e) {
              if (isInsideMenuPopupInBlock(e)) return;
              if (e.cancelable) e.preventDefault();
              e.stopPropagation();
              dismissContextView('context-block-touchend', view);
            }, { passive: false });
            block.addEventListener('touchcancel', function(e) {
              if (isInsideMenuPopupInBlock(e)) return;
              e.stopPropagation();
            }, { passive: true });
            block.addEventListener('pointerdown', function(e) {
              if (isInsideMenuPopupInBlock(e)) return;
              if (e.pointerType === 'touch') {
                if (e.cancelable) e.preventDefault();
                e.stopPropagation();
                return;
              }
              if (e.cancelable) e.preventDefault();
              e.stopPropagation();
              dismissContextView('context-block-pointerdown', view);
            }, { passive: false });
            block.addEventListener('mousedown', function(e) {
              if (isInsideMenuPopupInBlock(e)) return;
              if (e.cancelable) e.preventDefault();
              e.stopPropagation();
              dismissContextView('context-block-mousedown', view);
            }, { passive: false });
            block.addEventListener('click', function(e) {
              if (isInsideMenuPopupInBlock(e)) return;
              if (e.cancelable) e.preventDefault();
              e.stopPropagation();
            }, { passive: false });
          }
        }

        if (!view.__vscTouchDispatchWired) {
          view.__vscTouchDispatchWired = true;
          view.addEventListener('touchstart', function(ev) {
            var dt = getDeepEventTarget(ev);
            var ownerView = (dt && dt.closest)
              ? dt.closest('.context-view, .menubar-menu-items-holder, .monaco-submenu, .action-list-submenu-panel')
              : null;
            if (ownerView && ownerView !== view && ownerView.__vscTouchDispatchWired) return;
            if (!view.__vscOpenedAt) view.__vscOpenedAt = Date.now();
            var t = (ev.touches && ev.touches[0]) ? ev.touches[0] : null;
            view.__vscMenuTouch = t ? { x: t.clientX, y: t.clientY } : null;
          }, { capture: true, passive: true });

          view.addEventListener('touchend', function(ev) {
            var deepTarget = getDeepEventTarget(ev);
            if (!deepTarget) return;
            var ownerView = deepTarget.closest
              ? deepTarget.closest('.context-view, .menubar-menu-items-holder, .monaco-submenu, .action-list-submenu-panel')
              : null;
            if (ownerView && ownerView !== view && ownerView.__vscTouchDispatchWired) return;
            var t = (ev.changedTouches && ev.changedTouches[0]) ? ev.changedTouches[0] : null;
            var startPos = view.__vscMenuTouch;
            view.__vscMenuTouch = null;
            if (startPos && t) {
              if (Math.abs(t.clientX - startPos.x) > 12 || Math.abs(t.clientY - startPos.y) > 12) {
                return;
              }
            }
            if (deepTarget.closest && deepTarget.closest('.context-view-block') && !deepTarget.closest(MENU_POPUP_SELECTOR)) return;

            var listRow = deepTarget.closest ? deepTarget.closest('.monaco-list-row, .action-list-item') : null;
            if (listRow) {
              if ((listRow.classList && (listRow.classList.contains('group-header') || listRow.classList.contains('separator') ||
                  listRow.classList.contains('disabled') || listRow.classList.contains('option-disabled'))) ||
                  listRow.getAttribute('aria-disabled') === 'true') {
                return;
              }
              var subBtn = deepTarget.closest ? deepTarget.closest('a, button, .action-label, .action-list-item-inline-toggle') : null;
              var rowTarget = (subBtn && listRow.contains(subBtn)) ? subBtn : (deepTarget !== listRow ? deepTarget : listRow);
              if (ev.cancelable) ev.preventDefault();
              ev.stopPropagation();
              var rRect = rowTarget.getBoundingClientRect ? rowTarget.getBoundingClientRect() : null;
              var rx = t ? t.clientX : (rRect ? rRect.left + rRect.width / 2 : 0);
              var ry = t ? t.clientY : (rRect ? rRect.top + rRect.height / 2 : 0);
              try {
                if (typeof PointerEvent === 'function') {
                  rowTarget.dispatchEvent(new PointerEvent('pointerdown', {
                    bubbles: true, cancelable: true, view: window, clientX: rx, clientY: ry, button: 0, buttons: 1, pointerType: 'touch', isPrimary: true
                  }));
                }
                rowTarget.dispatchEvent(new MouseEvent('mousedown', {
                  bubbles: true, cancelable: true, view: window, clientX: rx, clientY: ry, button: 0, buttons: 1
                }));
                if (typeof PointerEvent === 'function') {
                  rowTarget.dispatchEvent(new PointerEvent('pointerup', {
                    bubbles: true, cancelable: true, view: window, clientX: rx, clientY: ry, button: 0, buttons: 0, pointerType: 'touch', isPrimary: true
                  }));
                }
                rowTarget.dispatchEvent(new MouseEvent('mouseup', {
                  bubbles: true, cancelable: true, view: window, clientX: rx, clientY: ry, button: 0, buttons: 0
                }));
                rowTarget.dispatchEvent(new MouseEvent('click', {
                  bubbles: true, cancelable: true, view: window, clientX: rx, clientY: ry, button: 0, buttons: 0
                }));
              } catch (_) {}
              setTimeout(scheduleContextViewWire, 25);
              return;
            }

            var item = deepTarget.closest
              ? (deepTarget.closest('.action-menu-item, .action-item') || deepTarget.closest('.action-label'))
              : null;
            if (!item) return;
            var disabledHost = (item.closest && item.closest('.disabled, [aria-disabled="true"]')) || item.getAttribute('aria-disabled') === 'true';
            if (disabledHost) return;

            var dispatchTarget = (item.classList && item.classList.contains('action-item'))
              ? (item.querySelector('.action-menu-item, a.action-label, .action-label') || item)
              : item;
            var isSubmenu = dispatchTarget.getAttribute('aria-haspopup') === 'true' ||
              (item.getAttribute && item.getAttribute('aria-haspopup') === 'true') ||
              (dispatchTarget.classList && dispatchTarget.classList.contains('monaco-submenu-item'));

            if (ev.cancelable) ev.preventDefault();
            ev.stopPropagation();

            var rect = dispatchTarget.getBoundingClientRect ? dispatchTarget.getBoundingClientRect() : null;
            var cx = t ? t.clientX : (rect ? rect.left + rect.width / 2 : 0);
            var cy = t ? t.clientY : (rect ? rect.top + rect.height / 2 : 0);

            function isPopupViewStillOpen(v) {
              if (!v || !v.isConnected || !isElementVisiblyShown(v)) return false;
              var openList = findOpenContextViews();
              for (var oi = 0; oi < openList.length; oi++) {
                var ov = openList[oi];
                if (ov === v || (ov && ov.contains && ov.contains(v))) return true;
              }
              return false;
            }

            function fireActivation() {
              try {
                dispatchTarget.dispatchEvent(new MouseEvent('mouseenter', {
                  bubbles: false, cancelable: true, view: window, clientX: cx, clientY: cy
                }));
                dispatchTarget.dispatchEvent(new MouseEvent('mousemove', {
                  bubbles: true, cancelable: true, view: window, clientX: cx, clientY: cy
                }));
                dispatchTarget.dispatchEvent(new MouseEvent('mousedown', {
                  bubbles: true, cancelable: true, view: window, clientX: cx, clientY: cy, button: 0, buttons: 1
                }));
                dispatchTarget.dispatchEvent(new MouseEvent('mouseup', {
                  bubbles: true, cancelable: true, view: window, clientX: cx, clientY: cy, button: 0, buttons: 0
                }));
                if (isSubmenu) {
                  setTimeout(function() {
                    clampAndWireMenubarHolders(null);
                    clampAllFloatingWidgets();
                  }, 20);
                  setTimeout(function() {
                    var openChildSub = false;
                    var hostSubContainer = (item && item.isConnected) ? item : view;
                    if (hostSubContainer && hostSubContainer.querySelectorAll) {
                      var nestedSubs = hostSubContainer.querySelectorAll('.monaco-submenu, .action-list-submenu-panel');
                      for (var ns = 0; ns < nestedSubs.length; ns++) {
                        if (isElementVisiblyShown(nestedSubs[ns])) {
                          openChildSub = true;
                          break;
                        }
                      }
                    }
                    if (!openChildSub && dispatchTarget.isConnected && isPopupViewStillOpen(view)) {
                      try {
                        dispatchTarget.dispatchEvent(new MouseEvent('click', {
                          bubbles: true, cancelable: true, view: window, clientX: cx, clientY: cy, button: 0, buttons: 0
                        }));
                      } catch (_) {}
                    }
                    clampAndWireMenubarHolders(null);
                    clampAllFloatingWidgets();
                  }, 45);
                  setTimeout(function() {
                    clampAndWireMenubarHolders(null);
                    clampAllFloatingWidgets();
                  }, 110);
                  setTimeout(function() {
                    clampAndWireMenubarHolders(null);
                    clampAllFloatingWidgets();
                  }, 220);
                } else {
                  setTimeout(function() {
                    var stillOpen = isPopupViewStillOpen(view);
                    if (stillOpen && dispatchTarget.isConnected) {
                      dispatchTarget.dispatchEvent(new MouseEvent('click', {
                        bubbles: true, cancelable: true, view: window, clientX: cx, clientY: cy, button: 0, buttons: 0
                      }));
                    }
                  }, 40);
                }
              } catch (_) {}
            }

            // Upstream ActionMenuItem attaches its MOUSE_UP listener after a 100ms guard timer.
            var elapsedSinceOpen = Date.now() - (view.__vscOpenedAt || 0);
            var waitMs = elapsedSinceOpen < 110 ? (110 - elapsedSinceOpen) : 0;
            if (waitMs > 0) {
              setTimeout(fireActivation, waitMs);
            } else {
              fireActivation();
            }
          }, { capture: true, passive: false });
        }
      })(openViews[i]);
    }
    syncMenubarOpenAttr();
    syncFloatingBackdrops();
    clampAllFloatingWidgets();
  }

  function scheduleContextViewWire() {
    wireContextViewBlocks();
    setTimeout(wireContextViewBlocks, 0);
    setTimeout(wireContextViewBlocks, 40);
    setTimeout(wireContextViewBlocks, 140);
  }

  function ensureBannerToggle() {
    var banners = document.querySelectorAll('.part.banner, .editor-banner');
    for (var i = 0; i < banners.length; i++) {
      var banner = banners[i];
      if (banner.querySelector('[data-vsc-role="banner-toggle"]')) continue;
      var toggle = document.createElement('button');
      toggle.type = 'button';
      toggle.setAttribute('data-vsc-role', 'banner-toggle');
      toggle.setAttribute('aria-label', 'Expand or collapse banner details');
      toggle.setAttribute('aria-expanded', 'false');
      toggle.textContent = '\u25BE';
      (function(b, btn) {
        function doToggleBanner(e) {
          if (e && e.cancelable) e.preventDefault();
          if (e) e.stopPropagation();
          var expanded = b.getAttribute('data-vsc-banner-expanded') === 'true';
          var next = !expanded;
          b.setAttribute('data-vsc-banner-expanded', next ? 'true' : 'false');
          btn.setAttribute('aria-expanded', next ? 'true' : 'false');
          btn.textContent = next ? '\u25B4' : '\u25BE';
          try {
            if (typeof window.__vscodiumForceLayout === 'function') {
              window.__vscodiumForceLayout();
            } else {
              window.dispatchEvent(new Event('resize'));
            }
          } catch (_) {}
        }
        btn.addEventListener('click', doToggleBanner);
        var msgContainer = b.querySelector('.message-container');
        if (msgContainer && !msgContainer.__vscBannerTapWired) {
          msgContainer.__vscBannerTapWired = true;
          msgContainer.addEventListener('click', function(ev) {
            var t = getDeepEventTarget(ev);
            if (t && t.closest && t.closest('a, button, .action-label')) return;
            doToggleBanner(ev);
          });
        }
      })(banner, toggle);
      var anchor = banner.querySelector('.action-container') || banner.querySelector('.monaco-action-bar');
      if (anchor && anchor.parentNode === banner) {
        banner.insertBefore(toggle, anchor);
      } else {
        banner.appendChild(toggle);
      }
    }
  }

  function ensureEmptyEditorTouchActions() {
    var containers = document.querySelectorAll('.editor-group-watermark > .watermark-container');
    for (var i = 0; i < containers.length; i++) {
      var wc = containers[i];
      if (wc.querySelector('[data-vsc-role="empty-actions"]')) continue;
      var wrap = document.createElement('div');
      wrap.setAttribute('data-vsc-role', 'empty-actions');

      var defs = [
        { action: 'open-folder', label: 'Open Folder', primary: true },
        { action: 'new-file', label: 'New File', primary: false },
        { action: 'command-palette', label: 'Command Palette', primary: false }
      ];
      for (var j = 0; j < defs.length; j++) {
        (function(def) {
          var btn = document.createElement('button');
          btn.type = 'button';
          btn.textContent = def.label;
          btn.setAttribute('data-vsc-role', 'empty-action-btn');
          btn.setAttribute('data-vsc-action', def.action);
          if (def.primary) btn.setAttribute('data-vsc-primary', 'true');
          btn.addEventListener('click', function(e) {
            e.preventDefault();
            e.stopPropagation();
            triggerCommandAction(def.action);
          });
          wrap.appendChild(btn);
        })(defs[j]);
      }
      wc.appendChild(wrap);
    }
  }

  /* Custom Right-Edge Touch Scrollbars (Editor, Explorer, Extensions, Settings, Keybindings, Profiles, Terminal — Portrait + Landscape) */
  var TARGET_SCROLLABLE_SELECTOR = [
    '.monaco-editor .monaco-scrollable-element',
    '.explorer-folders-view .monaco-scrollable-element',
    '.part.sidebar .pane-body .monaco-scrollable-element',
    '.extensions-list .monaco-scrollable-element',
    '.settings-editor .settings-tree-container .monaco-scrollable-element',
    '.keybindings-editor .monaco-table .monaco-scrollable-element',
    '.profiles-editor .monaco-list .monaco-scrollable-element',
    '.terminal-wrapper .xterm-scrollable-element'
  ].join(', ');

  var attachedScrollables = [];

  function findDirectChild(parent, selector) {
    if (!parent || !parent.children) return null;
    for (var i = 0; i < parent.children.length; i++) {
      var c = parent.children[i];
      if (c.matches && c.matches(selector)) return c;
    }
    return null;
  }

  function getScrollbarParts(scrollable) {
    if (!scrollable) return null;
    var vBar = findDirectChild(scrollable, '.scrollbar.vertical');
    var slider = vBar ? vBar.querySelector('.slider') : null;
    if (vBar && slider) {
      return { vBar: vBar, slider: slider, isXterm: false };
    }
    var isXtermEl = (scrollable.classList && scrollable.classList.contains('xterm-scrollable-element')) ||
      (scrollable.closest && !!scrollable.closest('.terminal-wrapper'));
    if (isXtermEl) {
      vBar = findDirectChild(scrollable, '.xterm-scrollbar');
      slider = vBar ? vBar.querySelector('.xterm-slider') : null;
      if (vBar && slider) {
        return { vBar: vBar, slider: slider, isXterm: true };
      }
    }
    return null;
  }

  function getTouchScrollbarHost(scrollable) {
    if (scrollable && scrollable.classList && scrollable.classList.contains('xterm-scrollable-element')) {
      var xtermHost = scrollable.closest ? scrollable.closest('.xterm') : null;
      if (xtermHost) return xtermHost;
    }
    return scrollable;
  }

  function isTargetScrollable(el) {
    if (!el || !el.isConnected) return false;
    if (el.closest('.minimap') || el.closest('.suggest-widget')) return false;
    var host = getTouchScrollbarHost(el);
    var rect = host.getBoundingClientRect();
    if (rect.width < 40 || rect.height < 60) return false;
    return !!getScrollbarParts(el);
  }

  function updateTouchScrollbarGeometry(entry) {
    var scrollable = entry.scrollable;
    var host = entry.host || scrollable;
    var overlay = entry.overlay;
    var thumb = entry.thumb;
    if (!scrollable.isConnected || !host.isConnected || !overlay.isConnected) return;

    var parts = getScrollbarParts(scrollable);
    if (!parts) {
      overlay.style.display = 'none';
      return;
    }
    var vBar = parts.vBar;
    var slider = parts.slider;

    var trackHeight = overlay.clientHeight || host.clientHeight || scrollable.clientHeight;
    if (trackHeight <= 20) {
      overlay.style.display = 'none';
      return;
    }

    var vRect = vBar.getBoundingClientRect();
    var sRect = slider.getBoundingClientRect();
    var barH = vRect.height > 10 ? vRect.height : trackHeight;
    var sliderH = sRect.height > 0 ? sRect.height : parseFloat(slider.style.height || '0');
    var sliderTop = sRect.height > 0 ? (sRect.top - vRect.top) : parseFloat(slider.style.top || '0');

    if (!sliderH || sliderH >= barH - 2) {
      overlay.style.display = 'none';
      return;
    }

    overlay.style.display = 'block';
    var scaledTop = Math.max(0, Math.round((sliderTop / barH) * trackHeight));
    var scaledH = Math.max(28, Math.min(trackHeight, Math.round((sliderH / barH) * trackHeight)));
    if (scaledTop + scaledH > trackHeight) {
      scaledTop = Math.max(0, trackHeight - scaledH);
    }
    thumb.style.top = scaledTop + 'px';
    thumb.style.height = scaledH + 'px';
  }

  function showTouchScrollbarBriefly(entry) {
    updateTouchScrollbarGeometry(entry);
    if (entry.overlay.style.display === 'none') return;
    entry.overlay.setAttribute('data-vsc-visible', 'true');
    if (entry.hideTimer) clearTimeout(entry.hideTimer);
    entry.hideTimer = setTimeout(function() {
      if (entry.overlay.getAttribute('data-vsc-active') !== 'true') {
        entry.overlay.setAttribute('data-vsc-visible', 'false');
      }
    }, 1100);
  }

  function makeSyntheticPointerEvent(type, clientX, clientY, optOffsetX, optOffsetY) {
    var pageX = clientX + (window.scrollX || window.pageXOffset || 0);
    var pageY = clientY + (window.scrollY || window.pageYOffset || 0);
    var ev;
    try {
      ev = new PointerEvent(type, {
        bubbles: true,
        cancelable: true,
        view: window,
        button: 0,
        buttons: type === 'pointerup' ? 0 : 1,
        clientX: clientX,
        clientY: clientY,
        pointerId: 91,
        pointerType: 'touch',
        isPrimary: true
      });
    } catch (_) {
      ev = new MouseEvent(type === 'pointerdown' ? 'mousedown' : (type === 'pointermove' ? 'mousemove' : 'mouseup'), {
        bubbles: true,
        cancelable: true,
        view: window,
        button: 0,
        buttons: type === 'pointerup' ? 0 : 1,
        clientX: clientX,
        clientY: clientY
      });
    }
    if (ev.pageX !== pageX) {
      try { Object.defineProperty(ev, 'pageX', { value: pageX }); } catch (_) {}
    }
    if (ev.pageY !== pageY) {
      try { Object.defineProperty(ev, 'pageY', { value: pageY }); } catch (_) {}
    }
    if (typeof optOffsetX === 'number') {
      try { Object.defineProperty(ev, 'offsetX', { value: optOffsetX }); } catch (_) {}
    }
    if (typeof optOffsetY === 'number') {
      try { Object.defineProperty(ev, 'offsetY', { value: optOffsetY }); } catch (_) {}
    }
    return ev;
  }

  function attachTouchScrollbar(scrollable) {
    if (scrollable.__vscTouchSbEntry) {
      updateTouchScrollbarGeometry(scrollable.__vscTouchSbEntry);
      return;
    }

    var host = getTouchScrollbarHost(scrollable);
    scrollable.setAttribute('data-vsc-has-touch-sb', 'true');
    if (host && host !== scrollable) {
      host.setAttribute('data-vsc-has-touch-sb', 'true');
    }

    var overlay = document.createElement('div');
    overlay.setAttribute('data-vsc-role', 'touch-scrollbar');
    overlay.setAttribute('data-vsc-visible', 'false');
    overlay.setAttribute('data-vsc-active', 'false');
    overlay.setAttribute('aria-hidden', 'true');

    var thumb = document.createElement('div');
    thumb.setAttribute('data-vsc-role', 'touch-thumb');
    overlay.appendChild(thumb);
    (host || scrollable).appendChild(overlay);

    var entry = {
      scrollable: scrollable,
      host: host || scrollable,
      overlay: overlay,
      thumb: thumb,
      hideTimer: null,
      sbDrag: null
    };
    scrollable.__vscTouchSbEntry = entry;
    attachedScrollables.push(entry);

    var revealHandler = function() {
      showTouchScrollbarBriefly(entry);
    };
    entry.host.addEventListener('scroll', revealHandler, { capture: true, passive: true });
    entry.host.addEventListener('wheel', revealHandler, { passive: true });
    entry.host.addEventListener('touchstart', revealHandler, { passive: true });
    entry.host.addEventListener('touchmove', revealHandler, { passive: true });
    if (entry.host !== scrollable) {
      scrollable.addEventListener('scroll', revealHandler, { capture: true, passive: true });
    }

    var startDrag = function(clientX, clientY, e) {
      if (e && e.cancelable) e.preventDefault();
      if (e) e.stopPropagation();

      if (entry.hideTimer) clearTimeout(entry.hideTimer);
      overlay.setAttribute('data-vsc-active', 'true');
      overlay.setAttribute('data-vsc-visible', 'true');
      updateTouchScrollbarGeometry(entry);

      var parts = getScrollbarParts(scrollable);
      if (!parts) return;
      var vBar = parts.vBar;
      var slider = parts.slider;

      var sRect = slider.getBoundingClientRect();
      var vRect = vBar.getBoundingClientRect();
      var oRect = overlay.getBoundingClientRect();
      var refTop = vRect.height > 10 ? vRect.top : oRect.top;
      var refH = vRect.height > 10 ? vRect.height : oRect.height;
      var anchorX = sRect.width > 0 ? (sRect.left + sRect.width / 2) : (vRect.width > 0 ? (vRect.left + vRect.width / 2) : clientX);

      // If touch landed outside the current slider thumb, jump to tapped track location first
      var sliderTop = sRect.height > 0 ? sRect.top : (refTop + parseFloat(slider.style.top || '0'));
      var sliderH = sRect.height > 0 ? sRect.height : parseFloat(slider.style.height || '0');
      var sliderBottom = sliderTop + sliderH;
      if (sliderH > 0 && (clientY < sliderTop || clientY > sliderBottom)) {
        try {
          var relX = Math.max(0, anchorX - (vRect.width > 0 ? vRect.left : oRect.left));
          var relY = Math.max(0, Math.min(refH, clientY - refTop));
          vBar.dispatchEvent(makeSyntheticPointerEvent('pointerdown', anchorX, clientY, relX, relY));
          window.dispatchEvent(makeSyntheticPointerEvent('pointerup', anchorX, clientY));
        } catch (_) {}
      }

      sRect = slider.getBoundingClientRect();
      var curSliderH = sRect.height > 0 ? sRect.height : parseFloat(slider.style.height || '0');
      var curSliderTop = sRect.height > 0 ? sRect.top : (refTop + parseFloat(slider.style.top || '0'));
      var startSliderY = curSliderH > 0 ? Math.max(curSliderTop + 1, Math.min(curSliderTop + curSliderH - 1, clientY)) : clientY;
      entry.sbDrag = {
        slider: slider,
        anchorX: anchorX,
        startTouchY: clientY,
        startSliderY: startSliderY
      };

      try {
        slider.dispatchEvent(makeSyntheticPointerEvent('pointerdown', anchorX, startSliderY));
      } catch (_) {}
    };

    var moveDrag = function(clientY, e) {
      if (!entry.sbDrag) return;
      if (e && e.cancelable) e.preventDefault();
      var curY = entry.sbDrag.startSliderY + (clientY - entry.sbDrag.startTouchY);
      try {
        window.dispatchEvent(makeSyntheticPointerEvent('pointermove', entry.sbDrag.anchorX, curY));
        entry.sbDrag.slider.dispatchEvent(makeSyntheticPointerEvent('pointermove', entry.sbDrag.anchorX, curY));
      } catch (_) {}
      updateTouchScrollbarGeometry(entry);
      if (scrollable.classList && scrollable.classList.contains('xterm-scrollable-element')) {
        syncTermJumpBottomButton(scrollable.closest ? scrollable.closest('.terminal-wrapper') : null);
      } else if (editorSelState.editorEl && scrollable.closest && scrollable.closest('.monaco-editor') === editorSelState.editorEl) {
        syncEditorSelectionOverlays(editorSelState.editorEl);
      }
    };

    var endDrag = function(clientY) {
      if (!entry.sbDrag) return;
      var curY = entry.sbDrag.startSliderY + ((typeof clientY === 'number' ? clientY : entry.sbDrag.startTouchY) - entry.sbDrag.startTouchY);
      try {
        window.dispatchEvent(makeSyntheticPointerEvent('pointerup', entry.sbDrag.anchorX, curY));
        entry.sbDrag.slider.dispatchEvent(makeSyntheticPointerEvent('pointerup', entry.sbDrag.anchorX, curY));
      } catch (_) {}
      entry.sbDrag = null;
      overlay.setAttribute('data-vsc-active', 'false');
      showTouchScrollbarBriefly(entry);
    };

    overlay.addEventListener('touchstart', function(e) {
      if (!e.touches || e.touches.length !== 1) return;
      startDrag(e.touches[0].clientX, e.touches[0].clientY, e);
    }, { passive: false });

    overlay.addEventListener('touchmove', function(e) {
      if (!entry.sbDrag || !e.touches || e.touches.length !== 1) return;
      moveDrag(e.touches[0].clientY, e);
    }, { passive: false });

    overlay.addEventListener('touchend', function(e) {
      if (!entry.sbDrag) return;
      var y = (e.changedTouches && e.changedTouches[0]) ? e.changedTouches[0].clientY : entry.sbDrag.startTouchY;
      endDrag(y);
    }, { passive: true });

    overlay.addEventListener('touchcancel', function() {
      endDrag();
    }, { passive: true });

    updateTouchScrollbarGeometry(entry);
  }

  function syncAllTouchScrollbars() {
    var alive = [];
    for (var i = 0; i < attachedScrollables.length; i++) {
      var entry = attachedScrollables[i];
      if (!entry.scrollable.isConnected || !entry.host.isConnected || !entry.overlay.isConnected) {
        if (entry.hideTimer) clearTimeout(entry.hideTimer);
        try { entry.overlay.remove(); } catch (_) {}
        continue;
      }
      updateTouchScrollbarGeometry(entry);
      alive.push(entry);
    }
    attachedScrollables = alive;
  }

  function attachAllTouchScrollbars() {
    syncAllTouchScrollbars();
    var nodes = document.querySelectorAll(TARGET_SCROLLABLE_SELECTOR);
    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      if (isTargetScrollable(el)) {
        attachTouchScrollbar(el);
      }
    }
  }

  function syncMobileUi() {
    applyMobileUiProbe();
    updateOrientationAttr();
    ensureDrawerChrome();
    ensureBannerToggle();
    ensureEmptyEditorTouchActions();

    var root = document.documentElement;
    var wb = document.querySelector('.monaco-workbench');
    var drawerMode = isDrawerMode();
    var sidebarVisible = !!wb && !wb.classList.contains('nosidebar');
    var drawerOpen = drawerMode && sidebarVisible;

    if (!dragSession || !dragSession.dragging) {
      var sidebarEl = document.querySelector('.monaco-workbench .part.sidebar');
      if (sidebarEl) {
        if (sidebarEl.style.transform) sidebarEl.style.transform = '';
        if (sidebarEl.style.transition) sidebarEl.style.transition = '';
        if (sidebarEl.scrollLeft) sidebarEl.scrollLeft = 0;
      }
    }

    if (root) {
      root.setAttribute('data-vsc-drawer-mode', drawerMode ? 'true' : 'false');
      root.setAttribute('data-vsc-drawer-open', drawerOpen ? 'true' : 'false');
      if (!dragSession || !dragSession.dragging) {
        applySidebarWidthPx(resolveSidebarWidthPx(getOrientationKey()));
      }
      var tb = document.querySelector('.monaco-workbench .part.titlebar');
      var sb = document.querySelector('.monaco-workbench .part.statusbar');
      var topPx = tb ? Math.max(0, Math.round(tb.getBoundingClientRect().bottom)) : 35;
      var bottomPx = sb ? Math.max(0, Math.round(window.innerHeight - sb.getBoundingClientRect().top)) : 22;
      root.style.setProperty('--vsc-drawer-top', topPx + 'px');
      root.style.setProperty('--vsc-drawer-bottom', bottomPx + 'px');
      root.style.setProperty('--vsc-vv-h', getVisualViewportHeight() + 'px');
    }

    ensureTerminalBodyListeners();
    updateHandlePosition();
    layoutAllPaneHeaderActionsOverflow();
    wireContextViewBlocks();
    syncFloatingBackdrops();
    attachAllTouchScrollbars();
    syncTermJumpBottomButton();
    if (editorSelState.editorEl) {
      syncEditorSelectionOverlays(editorSelState.editorEl);
    }

    if (lastReportedDrawerOpen !== drawerOpen) {
      var prevDrawerOpen = lastReportedDrawerOpen;
      var changeReason = pendingSidebarReason || (prevDrawerOpen === null ? 'initial-sync' : 'workbench-sync');
      pendingSidebarReason = null;
      traceInput(drawerOpen ? 'sidebar-open' : 'sidebar-close', changeReason, {
        orient: getOrientationKey(),
        drawerMode: drawerMode
      });
      lastReportedDrawerOpen = drawerOpen;
      if (drawerOpen && prevDrawerOpen === false) {
        setTimeout(function() {
          try { window.dispatchEvent(new Event('resize')); } catch (_) {}
          syncOverlayWebviews();
        }, 60);
        setTimeout(function() {
          try { window.dispatchEvent(new Event('resize')); } catch (_) {}
          syncOverlayWebviews();
        }, 250);
      }
      try {
        if (window.VSCodiumDrawerBridge &&
            typeof window.VSCodiumDrawerBridge.notifySidebarOpen === 'function' &&
            window.__vscodiumDrawerToken) {
          window.VSCodiumDrawerBridge.notifySidebarOpen(window.__vscodiumDrawerToken, drawerOpen);
        }
      } catch (_) {}
    }
  }

  function scheduleSync(delayMs) {
    if (SYNC_TIMER_ID) clearTimeout(SYNC_TIMER_ID);
    SYNC_TIMER_ID = setTimeout(syncMobileUi, delayMs || 80);
  }

  window.__vscodiumSyncMobileUi = syncMobileUi;
  window.__vscodiumSyncOverlayWebviews = syncOverlayWebviews;

  updateOrientationAttr();
  document.addEventListener('DOMContentLoaded', function() {
    syncMobileUi();
    setTimeout(syncMobileUi, 350);
    setTimeout(syncMobileUi, 1100);
    setTimeout(syncMobileUi, 2400);
    setTimeout(syncMobileUi, 4500);
    setTimeout(syncMobileUi, 6800);
    setTimeout(syncMobileUi, 10500);
  }, { once: true });
  document.addEventListener('visibilitychange', function() {
    if (!document.hidden) {
      scheduleSync(100);
    }
  }, { passive: true });
  window.addEventListener('load', function() {
    syncMobileUi();
    setTimeout(syncMobileUi, 500);
  }, { once: true });
  window.addEventListener('resize', function() {
    if (!FORCE_LAYOUT_GUARD) {
      updateOrientationAttr();
      syncMobileUi();
    }
  }, { passive: true });
  window.addEventListener('orientationchange', function() {
    setTimeout(forceLayoutRecompute, 150);
  }, { passive: true });
  if (window.visualViewport) {
    var vpTimer = null;
    window.visualViewport.addEventListener('resize', function() {
      if (vpTimer) clearTimeout(vpTimer);
      vpTimer = setTimeout(function() {
        if (!FORCE_LAYOUT_GUARD) {
          forceLayoutRecompute();
        }
      }, 100);
    }, { passive: true });
  }
  window.addEventListener('contextmenu', function() {
    scheduleContextViewWire();
  }, { capture: false, passive: true });
  window.addEventListener('mousedown', function(e) {
    wireContextViewBlocks();
    var target = getDeepEventTarget(e);
    if (target && (!target.closest || (!target.closest('[data-vsc-role="sidebar-views-overflow-menu"]') && !target.closest('[data-vsc-role="sidebar-views-overflow"]')))) {
      closeSidebarViewsOverflowMenu();
    }
    if (target && (!target.closest || (!target.closest('[data-vsc-role="pane-header-overflow-menu"]') && !target.closest('[data-vsc-role="pane-header-overflow"]') && !target.closest('[data-vsc-role="import-action-item"]')))) {
      closePaneHeaderOverflowMenu();
      closePaneHeaderImportMenu();
    }
  }, { capture: false, passive: true });
  window.addEventListener('pointerup', function() {
    scheduleContextViewWire();
  }, { capture: false, passive: true });
  window.addEventListener('click', function() {
    scheduleContextViewWire();
    scheduleSync(120);
  }, { capture: false, passive: true });
  window.addEventListener('keyup', function(e) {
    if (e && e.key === 'Escape') {
      closeSidebarViewsOverflowMenu();
      closePaneHeaderOverflowMenu();
      closePaneHeaderImportMenu();
    }
    wireContextViewBlocks();
    scheduleSync(150);
  }, { capture: false, passive: true });
  window.addEventListener('focusin', function() {
    scheduleContextViewWire();
    scheduleSync(150);
  }, { capture: false, passive: true });
  window.addEventListener('transitionend', function() { scheduleSync(80); }, { capture: false, passive: true });

  // Route external window.open() calls through an anchor click on top window so
  // Android WebView shouldOverrideUrlLoading opens external URLs in the system browser.
  if (window.top === window && !window.__vscodiumWindowOpenPatched) {
    window.__vscodiumWindowOpenPatched = true;
    var origOpen = window.open;
    window.open = function(url, target, features) {
      if (url != null) {
        var s = String(url).trim();
        if (/^https?:\/\//i.test(s)) {
          var isSameOrigin = false;
          try {
            isSameOrigin = new URL(s, window.location.href).origin === window.location.origin;
          } catch (_) {
            isSameOrigin = s.indexOf(window.location.origin) === 0;
          }
          if (!isSameOrigin) {
            try {
              var a = document.createElement('a');
              a.href = s;
              a.rel = 'noopener noreferrer';
              if (document.body) {
                document.body.appendChild(a);
                a.click();
                a.remove();
              }
              return null;
            } catch (_) {}
          }
        }
      }
      return origOpen ? origOpen.call(window, url, target, features) : null;
    };
  }

  function dismissStaleHoverTooltips(target, ev) {
    try {
      if (isEventPathMatching(ev, '.monaco-hover')) return;
      var deepTarget = getDeepEventTarget(ev) || target;
      if (deepTarget && deepTarget.closest && deepTarget.closest('.monaco-hover')) return;
      var hovers = document.querySelectorAll('.monaco-hover');
      for (var i = 0; i < hovers.length; i++) {
        var h = hovers[i];
        if (h && h.style) {
          h.style.display = 'none';
        }
      }
    } catch (_) {}
  }

  // Event-driven touch gestures:
  // 1) Statusbar right-items horizontal pan
  // 2) Full-height sidebar rail smooth resize [200px .. 85% vw] + snap points (closed / half / wide 85%) + double-tap close
  // 3) Closed left-edge reopen tab tap/swipe + left-edge swipe right to open (taps/swipes inside .part.sidebar NEVER close sidebar)
  // Idle global listeners are strictly non-capturing & passive; capture is used ONLY during active rail drag.
  var activeStrip = null;
  var stripStartX = 0;
  var stripStartLeft = 0;
  var dragSession = null;
  var activeDragCaptureAttached = false;
  var hadOpenContextMenuAtTouchStart = false;
  var hadCustomMenuAtTouchStart = false;
  var hadQuickInputAtTouchStart = false;
  var hadDialogAtTouchStart = false;
  var outsideTouchStartPos = null;
  var customMenuDismissSuppressUntil = 0;
  var customMenuDismissPos = null;
  function armCustomMenuDismissSuppress(ev) {
    customMenuDismissSuppressUntil = Date.now() + 260;
    var pt = null;
    if (ev && ev.changedTouches && ev.changedTouches[0]) pt = ev.changedTouches[0];
    else if (ev && ev.touches && ev.touches[0]) pt = ev.touches[0];
    else if (ev && typeof ev.clientX === 'number' && typeof ev.clientY === 'number') pt = ev;
    customMenuDismissPos = pt ? { x: pt.clientX, y: pt.clientY } : null;
  }
  var lastRailTapTs = 0;
  var lastTouchHandledRailTs = 0;
  var lastTouchHandledEdgeTs = 0;

  function onActiveDragTouchMove(e) {
    if (!dragSession || !dragSession.dragging) return;
    if (e.cancelable) e.preventDefault();
    handleTouchMove(e);
  }

  function attachActiveDragCaptureListeners() {
    if (activeDragCaptureAttached) return;
    activeDragCaptureAttached = true;
    window.addEventListener('touchmove', onActiveDragTouchMove, { capture: true, passive: false });
    window.addEventListener('touchend', endTouch, { capture: true, passive: true });
    window.addEventListener('touchcancel', endTouch, { capture: true, passive: true });
  }

  function detachActiveDragCaptureListeners() {
    if (!activeDragCaptureAttached) return;
    activeDragCaptureAttached = false;
    window.removeEventListener('touchmove', onActiveDragTouchMove, { capture: true });
    window.removeEventListener('touchend', endTouch, { capture: true });
    window.removeEventListener('touchcancel', endTouch, { capture: true });
  }

  window.addEventListener('touchstart', function(e) {
    wireContextViewBlocks();
    hadOpenContextMenuAtTouchStart = findOpenContextViews().length > 0;
    hadCustomMenuAtTouchStart = !!(document.querySelector('[data-vsc-role="sidebar-views-overflow-menu"]') || activePaneHeaderOverflowMenu || activePaneHeaderImportMenu);
    hadQuickInputAtTouchStart = !!findVisibleQuickInput();
    hadDialogAtTouchStart = !!findVisibleDialogModal();
    if (!e.touches || e.touches.length !== 1) return;
    var t = e.touches[0];
    outsideTouchStartPos = { x: t.clientX, y: t.clientY };
    var target = getDeepEventTarget(e);
    dismissStaleHoverTooltips(target, e);
    var anyOverlayOpen = hadOpenContextMenuAtTouchStart || hadCustomMenuAtTouchStart || hadQuickInputAtTouchStart || hadDialogAtTouchStart;
    if (anyOverlayOpen) {
      activeStrip = null;
      dragSession = null;
      return;
    }
    if (target && target.closest && target.closest('.part.sidebar')) {
      ensureAllExplorerImportActionsIfNeeded();
    }

    activeStrip = (target && target.closest)
      ? target.closest('.part.statusbar > .right-items, .part.editor > .content .editor-group-container > .title .editor-toolbars, .part.editor > .content .editor-group-container > .title .tabs-container')
      : null;
    if (activeStrip) {
      stripStartX = t.clientX;
      stripStartLeft = activeStrip.scrollLeft;
      activeStrip.__vscStripDragged = false;
    }

    if (!isDrawerMode()) {
      dragSession = null;
      return;
    }

    var wb = document.querySelector('.monaco-workbench');
    var isClosed = !wb || wb.classList.contains('nosidebar');
    var currentW = resolveSidebarWidthPx(getOrientationKey());

    var handleEl = target && target.closest ? target.closest('[data-vsc-role="sidebar-handle"]') : null;
    var edgeTabEl = target && target.closest ? target.closest('[data-vsc-role="sidebar-edge-tab"]') : null;
    if (handleEl && !isClosed) {
      var sidebarEl = document.querySelector('.monaco-workbench .part.sidebar');
      var measuredW = sidebarEl ? Math.round(sidebarEl.getBoundingClientRect().width) : currentW;
      setControlRailState('sidebar-handle', 'pressed');
      dragSession = {
        type: 'handle',
        startX: t.clientX,
        startY: t.clientY,
        startTime: Date.now(),
        startW: clampSidebarWidth(measuredW || currentW),
        curW: clampSidebarWidth(measuredW || currentW),
        isClosed: false,
        dragging: false
      };
    } else if (isClosed && (edgeTabEl || t.clientX <= 14)) {
      if (edgeTabEl) {
        setControlRailState('sidebar-edge-tab', 'pressed');
      }
      dragSession = {
        type: 'edge',
        fromTab: !!edgeTabEl,
        startX: t.clientX,
        startY: t.clientY,
        startTime: Date.now(),
        startW: currentW,
        curW: 0,
        isClosed: true,
        dragging: false
      };
    } else {
      // Never start a close/drag session from inside .part.sidebar or elsewhere on the page.
      dragSession = null;
    }
  }, { capture: false, passive: true });

  window.addEventListener('click', function(e) {
    if (customMenuDismissSuppressUntil && Date.now() < customMenuDismissSuppressUntil) {
      var isGhostClick = true;
      if (customMenuDismissPos && typeof e.clientX === 'number' && typeof e.clientY === 'number') {
        isGhostClick = Math.abs(e.clientX - customMenuDismissPos.x) <= 28 &&
          Math.abs(e.clientY - customMenuDismissPos.y) <= 28;
      }
      if (isGhostClick) {
        customMenuDismissSuppressUntil = 0;
        customMenuDismissPos = null;
        if (e.cancelable) e.preventDefault();
        e.stopPropagation();
        return;
      }
    }
    var target = getDeepEventTarget(e);
    var strip = (target && target.closest)
      ? target.closest('.part.statusbar > .right-items, .part.editor > .content .editor-group-container > .title .editor-toolbars, .part.editor > .content .editor-group-container > .title .tabs-container')
      : null;
    if (strip && strip.__vscSuppressClickUntil && Date.now() < strip.__vscSuppressClickUntil) {
      strip.__vscSuppressClickUntil = 0;
      if (e.cancelable) e.preventDefault();
      e.stopPropagation();
    }
  }, true);

  function handleTouchMove(e) {
    if (!e.touches || e.touches.length !== 1) {
      activeStrip = null;
      dragSession = null;
      setControlRailState('sidebar-handle', 'idle');
      setControlRailState('sidebar-edge-tab', 'idle');
      detachActiveDragCaptureListeners();
      return;
    }
    var t = e.touches[0];
    if (activeStrip) {
      var stripDeltaX = t.clientX - stripStartX;
      var stripDeltaY = outsideTouchStartPos ? (t.clientY - outsideTouchStartPos.y) : 0;
      var overflow = activeStrip.scrollWidth - activeStrip.clientWidth;
      if (overflow > 1 && Math.abs(stripDeltaX) > 6 && Math.abs(stripDeltaX) >= Math.abs(stripDeltaY)) {
        activeStrip.__vscStripDragged = true;
        activeStrip.scrollLeft = Math.max(0, Math.min(overflow, stripStartLeft - stripDeltaX));
      }
    }

    if (!dragSession) return;
    var dx = t.clientX - dragSession.startX;
    var dy = t.clientY - dragSession.startY;
    var sidebar = document.querySelector('.monaco-workbench .part.sidebar');

    if (!dragSession.dragging) {
      var startMoved = dragSession.type === 'edge'
        ? (dx > 6 && dx > Math.abs(dy))
        : (Math.abs(dx) > 6 && Math.abs(dx) > Math.abs(dy) * 0.75);
      if (startMoved) {
        dragSession.dragging = true;
        attachActiveDragCaptureListeners();
        if (dragSession.type === 'handle') {
          setControlRailState('sidebar-handle', 'dragging');
        } else {
          setControlRailState('sidebar-edge-tab', 'dragging');
        }
        if (dragSession.isClosed) {
          var wb = document.querySelector('.monaco-workbench');
          if (wb && wb.classList.contains('nosidebar')) {
            toggleSidebarVisibility('edge-swipe');
          }
        }
      }
    }

    if (!dragSession.dragging) return;
    var vw = getViewportWidthPx();
    var minW = minSidebarWidth(vw);
    var maxW = maxSidebarWidth(vw);

    if (dragSession.type === 'edge') {
      var offset = Math.max(0, Math.min(dragSession.startW, dx));
      applySidebarWidthPx(dragSession.startW);
      if (sidebar) {
        sidebar.style.transition = 'none';
        sidebar.style.transform = 'translate3d(' + (-dragSession.startW + offset) + 'px, 0, 0)';
      }
      updateHandlePosition(offset);
      dragSession.curW = offset;
    } else if (dragSession.type === 'handle') {
      var rawW = Math.max(0, Math.min(maxW, dragSession.startW + dx));
      dragSession.curW = rawW;
      if (rawW >= minW) {
        applySidebarWidthPx(rawW);
        if (sidebar) {
          sidebar.style.transition = 'none';
          sidebar.style.transform = '';
        }
        updateHandlePosition(rawW);
      } else {
        applySidebarWidthPx(minW);
        if (sidebar) {
          sidebar.style.transition = 'none';
          sidebar.style.transform = 'translate3d(' + (rawW - minW) + 'px, 0, 0)';
        }
        updateHandlePosition(rawW);
      }
    }
  }

  window.addEventListener('touchmove', function(e) {
    if (activeDragCaptureAttached) return;
    handleTouchMove(e);
  }, { capture: false, passive: true });

  var activeTouchEndSeq = 0;
  var handledTouchEndSeq = 0;

  function endTouch(e, overrideDeepTarget) {
    handledTouchEndSeq = activeTouchEndSeq;
    detachActiveDragCaptureListeners();
    setControlRailState('sidebar-handle', 'idle');
    setControlRailState('sidebar-edge-tab', 'idle');
    if (activeStrip) {
      if (activeStrip.__vscStripDragged) {
        activeStrip.__vscSuppressClickUntil = Date.now() + 260;
      }
      activeStrip.__vscStripDragged = false;
      activeStrip = null;
    }
    if (dragSession) {
      var s = dragSession;
      dragSession = null;
      var isCancel = e && e.type === 'touchcancel';
      var endX = (e && e.changedTouches && e.changedTouches[0]) ? e.changedTouches[0].clientX : s.startX;
      var dx = endX - s.startX;
      var dt = Math.max(1, Date.now() - s.startTime);
      var vx = dx / dt;
      var vw = getViewportWidthPx();
      var orient = getOrientationKey();
      var minW = minSidebarWidth(vw);
      var maxW = maxSidebarWidth(vw);
      var closeThreshold = Math.min(140, Math.round(minW * 0.62));
      var sidebar = document.querySelector('.monaco-workbench .part.sidebar');

      if (sidebar) {
        sidebar.style.transition = '';
        sidebar.style.transform = '';
        sidebar.scrollLeft = 0;
      }

      if (s.type === 'handle') {
        if (!s.dragging) {
          if (!isCancel) {
            var now = Date.now();
            if (now - lastRailTapTs <= 320) {
              lastRailTapTs = 0;
              lastTouchHandledRailTs = now;
              closeSidebarDrawer('rail-double-tap');
            } else {
              lastRailTapTs = now;
            }
          }
        } else {
          lastRailTapTs = 0;
          lastTouchHandledRailTs = Date.now();
          cancelScheduledBadgeUpdate();
          var finalW = s.curW;
          if (finalW < closeThreshold || (finalW < minW && vx < -0.45 && dx < -32)) {
            closeSidebarDrawer('rail-drag');
          } else {
            var clampedW = Math.max(minW, Math.min(maxW, Math.round(finalW)));
            var finalPct = pxToSidebarPct(clampedW, vw);
            var savedPct = saveSidebarPct(orient, finalPct);
            var resolvedW = pctToSidebarWidthPx(savedPct, vw);
            applySidebarWidthPx(resolvedW);
            forceLayoutRecompute();
            traceInput('sidebar-resize', 'rail-drag', { pct: savedPct, width: resolvedW, orient: orient });
          }
        }
      } else if (s.type === 'edge') {
        if (s.dragging) {
          lastTouchHandledEdgeTs = Date.now();
          if (!isCancel && (dx > s.startW * 0.30 || vx > 0.30)) {
            applySidebarWidthPx(resolveSidebarWidthPx(orient));
            forceLayoutRecompute();
          } else {
            closeSidebarDrawer('edge-swipe-cancel');
          }
        } else if (s.fromTab && !isCancel) {
          lastTouchHandledEdgeTs = Date.now();
          openSidebarDrawer('edge-tab-tap');
        }
      }
    } else if (e && e.type === 'touchend') {
      var deepTarget = overrideDeepTarget || getDeepEventTarget(e);
      var endT = (e.changedTouches && e.changedTouches[0]) ? e.changedTouches[0] : null;
      var wasCleanTap = !outsideTouchStartPos || !endT ||
        (Math.abs(endT.clientX - outsideTouchStartPos.x) <= 12 && Math.abs(endT.clientY - outsideTouchStartPos.y) <= 12);

      if (hadCustomMenuAtTouchStart && wasCleanTap) {
        var closedAnyCustomMenu = false;
        if (document.querySelector('[data-vsc-role="sidebar-views-overflow-menu"]') &&
            (!deepTarget || !deepTarget.closest || (!deepTarget.closest('[data-vsc-role="sidebar-views-overflow-menu"]') && !deepTarget.closest('[data-vsc-role="sidebar-views-overflow"]')))) {
          closeSidebarViewsOverflowMenu();
          closedAnyCustomMenu = true;
        }
        if ((activePaneHeaderOverflowMenu || activePaneHeaderImportMenu) &&
            (!deepTarget || !deepTarget.closest || (!deepTarget.closest('[data-vsc-role="pane-header-overflow-menu"]') && !deepTarget.closest('[data-vsc-role="pane-header-overflow"]') && !deepTarget.closest('[data-vsc-role="import-action-item"]')))) {
          closePaneHeaderOverflowMenu();
          closePaneHeaderImportMenu();
          closedAnyCustomMenu = true;
        }
        if (closedAnyCustomMenu) {
          armCustomMenuDismissSuppress(e);
        }
      }

      if (hadOpenContextMenuAtTouchStart) {
        // Belt-and-suspenders outside-tap menu dismissal fallback if menu sits inside a container
        // not covered by a wired .context-view-block.
        var openMenus = findOpenContextViews();
        if (openMenus.length > 0 && !isTargetInsideMenuPopup(deepTarget, e) &&
            !isEventPathMatching(e, '.context-view-block, .monaco-dropdown.active') &&
            !(deepTarget && deepTarget.closest && (deepTarget.closest('.context-view-block') || deepTarget.closest('.monaco-dropdown.active')))) {
          dismissContextView('outside-tap-fallback', openMenus[0]);
        }
      } else if (hadDialogAtTouchStart && wasCleanTap) {
        var openDialog = findVisibleDialogModal();
        if (openDialog && deepTarget && (deepTarget === openDialog || openDialog.contains(deepTarget)) &&
            (!deepTarget.closest || !deepTarget.closest('.monaco-dialog-box'))) {
          dismissDialogModal('outside-tap');
          armCustomMenuDismissSuppress(e);
        }
      } else if (hadQuickInputAtTouchStart && wasCleanTap) {
        var openQi = findVisibleQuickInput();
        if (openQi && (!deepTarget || !deepTarget.closest || !deepTarget.closest('.quick-input-widget'))) {
          dismissQuickInputWidget('outside-tap');
          armCustomMenuDismissSuppress(e);
        }
      }
    }
    hadOpenContextMenuAtTouchStart = false;
    hadCustomMenuAtTouchStart = false;
    hadQuickInputAtTouchStart = false;
    hadDialogAtTouchStart = false;
    outsideTouchStartPos = null;
    scheduleContextViewWire();
    scheduleSync(120);
  }
  window.addEventListener('touchend', function(e) {
    var mySeq = ++activeTouchEndSeq;
    var capturedTarget = getDeepEventTarget(e);
    var capturedInPopup = isTargetInsideMenuPopup(capturedTarget, e);
    scheduleContextViewWire();
    setTimeout(function() {
      if (handledTouchEndSeq !== mySeq) {
        if (capturedInPopup) {
          handledTouchEndSeq = mySeq;
          detachActiveDragCaptureListeners();
          setControlRailState('sidebar-handle', 'idle');
          setControlRailState('sidebar-edge-tab', 'idle');
          if (activeStrip) {
            if (activeStrip.__vscStripDragged) {
              activeStrip.__vscSuppressClickUntil = Date.now() + 260;
            }
            activeStrip.__vscStripDragged = false;
            activeStrip = null;
          }
          dragSession = null;
          hadOpenContextMenuAtTouchStart = false;
          hadCustomMenuAtTouchStart = false;
          hadQuickInputAtTouchStart = false;
          hadDialogAtTouchStart = false;
          outsideTouchStartPos = null;
          scheduleContextViewWire();
          scheduleSync(120);
        } else {
          endTouch(e, capturedTarget);
        }
      } else {
        wireContextViewBlocks();
        syncFloatingBackdrops();
      }
    }, 0);
  }, { capture: true, passive: true });
  window.addEventListener('touchcancel', function(e) {
    var mySeq = ++activeTouchEndSeq;
    setTimeout(function() {
      if (handledTouchEndSeq !== mySeq) {
        endTouch(e);
      }
    }, 0);
  }, { capture: true, passive: true });
  window.addEventListener('touchend', endTouch, { capture: false, passive: true });
  window.addEventListener('touchcancel', endTouch, { capture: false, passive: true });

  // =====================================================================
  // Editor Long-Press Selection, Handles, & Floating Toolbar (keeps keyboard open)
  // =====================================================================
  var editorMenuEl = null;
  var editorLongPressTimer = 0;
  var editorTouchStart = null;
  var editorMenuJustOpenedAt = 0;
  var editorHoldTriggeredThisTouch = false;
  var editorSelState = {
    editorEl: null,
    targetZone: null,
    handleStartEl: null,
    handleEndEl: null,
    dragRole: null,
    syncTimer: 0
  };

  function dismissEditorTouchMenu() {
    if (editorLongPressTimer) {
      clearTimeout(editorLongPressTimer);
      editorLongPressTimer = 0;
    }
    if (editorMenuEl && editorMenuEl.parentNode) {
      editorMenuEl.parentNode.removeChild(editorMenuEl);
    }
    editorMenuEl = null;
  }

  function clearEditorSelectionOverlays() {
    dismissEditorTouchMenu();
    if (editorSelState.syncTimer) {
      clearTimeout(editorSelState.syncTimer);
      editorSelState.syncTimer = 0;
    }
    var els = [editorSelState.handleStartEl, editorSelState.handleEndEl];
    for (var i = 0; i < els.length; i++) {
      if (els[i] && els[i].parentNode) els[i].parentNode.removeChild(els[i]);
    }
    editorSelState.handleStartEl = null;
    editorSelState.handleEndEl = null;
    editorSelState.dragRole = null;
    editorSelState.editorEl = null;
    editorSelState.targetZone = null;
  }

  function focusEditorInputSafely(editorEl, fallbackTarget) {
    var focusEl = null;
    if (editorEl) {
      focusEl = editorEl.querySelector('.native-edit-context, .inputarea');
    }
    if (!focusEl) focusEl = fallbackTarget;
    if (focusEl && typeof focusEl.focus === 'function') {
      try { focusEl.focus({ preventScroll: true }); } catch (_) { try { focusEl.focus(); } catch (_) {} }
    }
  }

  function pickMonacoMouseTarget(editorEl, clientX, clientY) {
    if (!editorEl) return null;
    var viewLines = editorEl.querySelector('.view-lines');
    var hit = null;
    try { hit = document.elementFromPoint(clientX, clientY); } catch (_) {}
    if (hit && editorEl.contains(hit) && (!viewLines || viewLines.contains(hit)) &&
        !(hit.classList && (hit.classList.contains('inputarea') || hit.classList.contains('native-edit-context')))) {
      return hit;
    }
    if (viewLines) {
      var lines = viewLines.querySelectorAll('.view-line');
      for (var i = 0; i < lines.length; i++) {
        var lr = lines[i].getBoundingClientRect();
        if (lr && lr.height > 0 && clientY >= lr.top && clientY <= lr.bottom) {
          return lines[i];
        }
      }
      return viewLines;
    }
    return editorEl;
  }

  function dispatchMonacoMouse(type, target, clientX, clientY, detail, shiftKey) {
    if (!target) return;
    try {
      target.dispatchEvent(new MouseEvent(type, {
        bubbles: true,
        cancelable: true,
        view: window,
        button: 0,
        buttons: type === 'mouseup' ? 0 : 1,
        clientX: clientX,
        clientY: clientY,
        detail: detail || 1,
        shiftKey: !!shiftKey
      }));
    } catch (_) {}
  }

  function getMonacoSelectionRects(editorEl) {
    if (!editorEl || !editorEl.isConnected) return [];
    var edRect = editorEl.getBoundingClientRect();
    if (!edRect || edRect.width < 20 || edRect.height < 20) return [];
    var nodes = editorEl.querySelectorAll('.view-overlays .selected-text, .selected-text');
    var rects = [];
    for (var i = 0; i < nodes.length; i++) {
      var r = nodes[i].getBoundingClientRect();
      if (!r || r.width < 1 || r.height < 4) continue;
      if (r.bottom <= edRect.top || r.top >= edRect.bottom) continue;
      if (r.right <= edRect.left || r.left >= edRect.right) continue;
      rects.push({
        left: Math.max(edRect.left, r.left),
        top: Math.max(edRect.top, r.top),
        right: Math.min(edRect.right, r.right),
        bottom: Math.min(edRect.bottom, r.bottom)
      });
    }
    rects.sort(function(a, b) {
      var dy = Math.round(a.top) - Math.round(b.top);
      return dy !== 0 ? dy : (a.left - b.left);
    });
    return rects;
  }

  function buildEditorTouchMenuBar(x, y, targetEl) {
    dismissEditorTouchMenu();
    editorMenuJustOpenedAt = Date.now();
    var bar = document.createElement('div');
    bar.setAttribute('data-vsc-role', 'editor-touch-menu');
    bar.setAttribute('role', 'toolbar');
    bar.setAttribute('aria-label', 'Editor clipboard actions');

    var actions = [
      { id: 'copy', label: 'Copy' },
      { id: 'cut', label: 'Cut' },
      { id: 'paste', label: 'Paste' },
      { id: 'selectAll', label: 'Select All' },
      { id: 'undo', label: 'Undo' }
    ];

    for (var i = 0; i < actions.length; i++) {
      (function(act) {
        var btn = document.createElement('button');
        btn.type = 'button';
        btn.setAttribute('data-vsc-role', 'editor-touch-btn');
        btn.setAttribute('data-vsc-action', act.id);
        btn.textContent = act.label;
        var stopFocusLoss = function(ev) {
          if (ev.cancelable) ev.preventDefault();
          ev.stopPropagation();
        };
        btn.addEventListener('touchstart', stopFocusLoss, { capture: true, passive: false });
        btn.addEventListener('mousedown', stopFocusLoss, true);
        btn.addEventListener('pointerdown', stopFocusLoss, true);
        btn.addEventListener('touchend', function(ev) {
          if (ev.cancelable) ev.preventDefault();
          ev.stopPropagation();
          runEditorMenuAction(act.id, x, y, targetEl);
        }, { capture: true, passive: false });
        btn.addEventListener('click', function(ev) {
          if (ev.cancelable) ev.preventDefault();
          ev.stopPropagation();
          runEditorMenuAction(act.id, x, y, targetEl);
        }, true);
        bar.appendChild(btn);
      })(actions[i]);
    }

    document.body.appendChild(bar);
    editorMenuEl = bar;
    positionEditorTouchMenu(x, y);
  }

  function positionEditorTouchMenu(x, y, optBottomY) {
    if (!editorMenuEl || !editorMenuEl.isConnected) return;
    editorMenuEl.style.display = 'inline-flex';
    var vvW = (window.visualViewport && window.visualViewport.width) || window.innerWidth || 360;
    var vvH = (window.visualViewport && window.visualViewport.height) || window.innerHeight || 640;
    var vvLeft = (window.visualViewport && window.visualViewport.offsetLeft) || 0;
    var vvTop = (window.visualViewport && window.visualViewport.offsetTop) || 0;
    var rect = editorMenuEl.getBoundingClientRect();
    var left = Math.round(x - rect.width / 2);
    left = Math.max(vvLeft + 8, Math.min(vvLeft + vvW - rect.width - 8, left));
    var top = Math.round(y - rect.height - 16);
    if (top < vvTop + 8) {
      var belowBase = (typeof optBottomY === 'number' ? optBottomY : y) + 42;
      top = Math.min(vvTop + vvH - rect.height - 8, Math.round(belowBase));
    }
    editorMenuEl.style.left = left + 'px';
    editorMenuEl.style.top = top + 'px';
  }

  function showEditorTouchMenu(x, y, targetEl) {
    buildEditorTouchMenuBar(x, y, targetEl);
  }

  function createEditorHandleElement(role) {
    var el = document.createElement('div');
    el.setAttribute('data-vsc-role', role === 'start' ? 'editor-handle-start' : 'editor-handle-end');
    el.setAttribute('aria-label', role === 'start' ? 'Editor selection start handle' : 'Editor selection end handle');

    var startDrag = function(ev) {
      if (ev.cancelable) ev.preventDefault();
      ev.stopPropagation();
      var ed = editorSelState.editorEl;
      if (!ed || !ed.isConnected) return;
      editorSelState.dragRole = role;
      if (editorMenuEl) {
        editorMenuEl.style.display = 'none';
      }
      focusEditorInputSafely(ed, editorSelState.targetZone);
      var rects = getMonacoSelectionRects(ed);
      if (rects.length > 0) {
        var first = rects[0];
        var last = rects[rects.length - 1];
        var oppX = role === 'start'
          ? Math.max(last.left + 1, last.right - 1)
          : Math.min(first.right - 1, first.left + 1);
        var oppY = role === 'start'
          ? (last.top + last.bottom) / 2
          : (first.top + first.bottom) / 2;
        var curX = role === 'start'
          ? Math.min(first.right - 1, first.left + 1)
          : Math.max(last.left + 1, last.right - 1);
        var curY = role === 'start'
          ? (first.top + first.bottom) / 2
          : (last.top + last.bottom) / 2;
        var oppTarget = pickMonacoMouseTarget(ed, oppX, oppY);
        var curTarget = pickMonacoMouseTarget(ed, curX, curY);
        dispatchMonacoMouse('mousedown', oppTarget, oppX, oppY, 1, false);
        dispatchMonacoMouse('mouseup', oppTarget, oppX, oppY, 1, false);
        dispatchMonacoMouse('mousedown', curTarget, curX, curY, 1, true);
        dispatchMonacoMouse('mouseup', curTarget, curX, curY, 1, true);
      }
    };

    var moveDrag = function(ev) {
      if (editorSelState.dragRole !== role || !ev.touches || ev.touches.length !== 1) return;
      if (ev.cancelable) ev.preventDefault();
      ev.stopPropagation();
      var ed = editorSelState.editorEl;
      if (!ed || !ed.isConnected) return;
      var t = ev.touches[0];
      var edRect = ed.getBoundingClientRect();
      var linesEl = ed.querySelector('.view-lines') || ed;
      var lRect = linesEl.getBoundingClientRect();
      var sampleX = Math.max(lRect.left + 2, Math.min(lRect.right - 2, t.clientX));
      var sampleY = Math.max(edRect.top + 4, Math.min(edRect.bottom - 4, t.clientY - 22));
      var target = pickMonacoMouseTarget(ed, sampleX, sampleY);
      dispatchMonacoMouse('mousedown', target, sampleX, sampleY, 1, true);
      dispatchMonacoMouse('mousemove', target, sampleX, sampleY, 1, true);
      dispatchMonacoMouse('mouseup', target, sampleX, sampleY, 1, true);
      if (t.clientY < edRect.top + 30 || t.clientY > edRect.bottom - 30) {
        var scrollTarget = ed.querySelector('.monaco-scrollable-element') || target;
        if (scrollTarget) {
          try {
            scrollTarget.dispatchEvent(new WheelEvent('wheel', {
              deltaY: t.clientY < edRect.top + 30 ? -24 : 24,
              deltaMode: 0,
              bubbles: true,
              cancelable: true
            }));
          } catch (_) {}
        }
      }
      if (editorSelState.syncTimer) clearTimeout(editorSelState.syncTimer);
      editorSelState.syncTimer = setTimeout(function() {
        editorSelState.syncTimer = 0;
        syncEditorSelectionOverlays(ed);
      }, 12);
    };

    var endDrag = function(ev) {
      if (editorSelState.dragRole !== role) return;
      if (ev.cancelable) ev.preventDefault();
      ev.stopPropagation();
      editorSelState.dragRole = null;
      var ed = editorSelState.editorEl;
      setTimeout(function() {
        syncEditorSelectionOverlays(ed, { showMenu: true });
      }, 24);
    };

    el.addEventListener('touchstart', startDrag, { capture: true, passive: false });
    el.addEventListener('touchmove', moveDrag, { capture: true, passive: false });
    el.addEventListener('touchend', endDrag, { capture: true, passive: false });
    el.addEventListener('touchcancel', endDrag, { capture: true, passive: false });
    el.addEventListener('mousedown', startDrag, true);
    return el;
  }

  function syncEditorSelectionOverlays(preferredEditor, opts) {
    var ed = (preferredEditor && preferredEditor.isConnected) ? preferredEditor : editorSelState.editorEl;
    if (!ed || !ed.isConnected) {
      clearEditorSelectionOverlays();
      return false;
    }
    editorSelState.editorEl = ed;
    var rects = getMonacoSelectionRects(ed);
    if (rects.length === 0) {
      if (editorSelState.handleStartEl && editorSelState.handleStartEl.parentNode) {
        editorSelState.handleStartEl.parentNode.removeChild(editorSelState.handleStartEl);
      }
      if (editorSelState.handleEndEl && editorSelState.handleEndEl.parentNode) {
        editorSelState.handleEndEl.parentNode.removeChild(editorSelState.handleEndEl);
      }
      editorSelState.handleStartEl = null;
      editorSelState.handleEndEl = null;
      if (opts && opts.showMenu && opts.menuAnchor) {
        buildEditorTouchMenuBar(opts.menuAnchor.x, opts.menuAnchor.y, opts.menuAnchor.zone || editorSelState.targetZone);
      } else if (!(opts && opts.keepMenuIfEmpty)) {
        dismissEditorTouchMenu();
      }
      if (window.__vscodiumKeys && typeof window.__vscodiumKeys.syncSelectionState === 'function') {
        try { window.__vscodiumKeys.syncSelectionState(false); } catch (_) {}
      }
      return false;
    }

    var first = rects[0];
    var last = rects[rects.length - 1];
    var vvW = (window.visualViewport && window.visualViewport.width) || window.innerWidth || 360;
    var vvH = (window.visualViewport && window.visualViewport.height) || window.innerHeight || 640;

    if (!editorSelState.handleStartEl) {
      editorSelState.handleStartEl = createEditorHandleElement('start');
      document.body.appendChild(editorSelState.handleStartEl);
    }
    if (!editorSelState.handleEndEl) {
      editorSelState.handleEndEl = createEditorHandleElement('end');
      document.body.appendChild(editorSelState.handleEndEl);
    }

    editorSelState.handleStartEl.style.left = Math.max(2, Math.min(vvW - 30, Math.round(first.left - 24))) + 'px';
    editorSelState.handleStartEl.style.top = Math.max(2, Math.min(vvH - 38, Math.round(first.bottom))) + 'px';

    editorSelState.handleEndEl.style.left = Math.max(2, Math.min(vvW - 30, Math.round(last.right - 4))) + 'px';
    editorSelState.handleEndEl.style.top = Math.max(2, Math.min(vvH - 38, Math.round(last.bottom))) + 'px';

    if ((opts && opts.showMenu || (editorMenuEl && editorMenuEl.isConnected)) && !editorSelState.dragRole) {
      var centerX = Math.round((first.left + last.right) / 2);
      var anchorTop = Math.round(first.top);
      var anchorBottom = Math.round(Math.max(first.bottom, last.bottom));
      if (!editorMenuEl || !editorMenuEl.isConnected) {
        buildEditorTouchMenuBar(centerX, anchorTop, editorSelState.targetZone || ed);
      } else {
        positionEditorTouchMenu(centerX, anchorTop, anchorBottom);
      }
    }

    if (window.__vscodiumKeys && typeof window.__vscodiumKeys.syncSelectionState === 'function') {
      try { window.__vscodiumKeys.syncSelectionState(true); } catch (_) {}
    }
    return true;
  }

  function runEditorMenuAction(actionId, x, y, targetEl) {
    var activeEd = editorSelState.editorEl || (targetEl && targetEl.closest ? targetEl.closest('.monaco-editor') : null);
    if (actionId === 'selectAll') {
      if (window.__vscodiumKeys && typeof window.__vscodiumKeys.performEditAction === 'function') {
        window.__vscodiumKeys.performEditAction('selectAll');
      }
      if (activeEd) {
        editorSelState.editorEl = activeEd;
        setTimeout(function() {
          syncEditorSelectionOverlays(activeEd, {
            showMenu: true,
            keepMenuIfEmpty: true,
            menuAnchor: { x: x, y: y, zone: targetEl }
          });
        }, 25);
        setTimeout(function() {
          syncEditorSelectionOverlays(activeEd, {
            showMenu: true,
            keepMenuIfEmpty: true,
            menuAnchor: { x: x, y: y, zone: targetEl }
          });
        }, 90);
      }
      return;
    }

    if (window.__vscodiumKeys && typeof window.__vscodiumKeys.performEditAction === 'function') {
      window.__vscodiumKeys.performEditAction(actionId);
    }

    if (actionId === 'undo') {
      dismissEditorTouchMenu();
      if (activeEd) {
        setTimeout(function() {
          syncEditorSelectionOverlays(activeEd);
        }, 40);
      }
      return;
    }

    clearEditorSelectionOverlays();
  }

  window.__vscodiumEditorSelection = {
    sync: function() { return syncEditorSelectionOverlays(editorSelState.editorEl); },
    clear: clearEditorSelectionOverlays,
    hasHandles: function() { return !!(editorSelState.handleStartEl || editorSelState.handleEndEl); }
  };

  function ensureEditorLongPressListeners() {
    if (!document.body || document.body.__vscEditorLongPressWired) return;
    document.body.__vscEditorLongPressWired = true;

    document.body.addEventListener('touchstart', function(e) {
      var deepTarget = getDeepEventTarget(e);
      if (deepTarget && deepTarget.closest &&
          (deepTarget.closest('[data-vsc-role="editor-touch-menu"]') ||
           deepTarget.closest('[data-vsc-role="editor-handle-start"]') ||
           deepTarget.closest('[data-vsc-role="editor-handle-end"]'))) {
        return;
      }
      dismissEditorTouchMenu();
      editorHoldTriggeredThisTouch = false;
      if (!e.touches || e.touches.length !== 1) {
        editorTouchStart = null;
        return;
      }
      if (!deepTarget || !deepTarget.closest) {
        clearEditorSelectionOverlays();
        return;
      }
      if (deepTarget.closest('.terminal-wrapper') ||
          deepTarget.closest('[data-vsc-role="touch-scrollbar"]') ||
          deepTarget.closest('[data-vsc-role="sidebar-handle"]') ||
          deepTarget.closest('[data-vsc-role="sidebar-edge-tab"]')) {
        clearEditorSelectionOverlays();
        return;
      }
      var monacoZone = deepTarget.closest('.monaco-editor .view-lines, .monaco-editor .lines-content, .monaco-editor .native-edit-context, .monaco-editor .inputarea');
      var plainZone = (!monacoZone && (deepTarget.tagName === 'TEXTAREA' || (deepTarget.tagName === 'INPUT' && !/^(button|checkbox|radio|submit|reset|file)$/i.test(deepTarget.type || 'text'))))
        ? deepTarget
        : null;
      var zone = monacoZone || plainZone;
      if (!zone) {
        editorTouchStart = null;
        clearEditorSelectionOverlays();
        return;
      }
      var monacoEd = monacoZone ? (monacoZone.closest ? monacoZone.closest('.monaco-editor') : null) : null;
      var t = e.touches[0];
      editorTouchStart = {
        x: t.clientX,
        y: t.clientY,
        target: deepTarget,
        zone: zone,
        editorEl: monacoEd,
        moved: false
      };
      if (editorLongPressTimer) clearTimeout(editorLongPressTimer);
      editorLongPressTimer = setTimeout(function() {
        editorLongPressTimer = 0;
        if (!editorTouchStart || editorTouchStart.moved) return;
        var s = editorTouchStart;
        editorTouchStart = null;
        editorHoldTriggeredThisTouch = true;
        if (s.editorEl) {
          editorSelState.editorEl = s.editorEl;
          editorSelState.targetZone = s.zone;
          focusEditorInputSafely(s.editorEl, s.zone);
          var wordTarget = pickMonacoMouseTarget(s.editorEl, s.x, s.y);
          dispatchMonacoMouse('mousedown', wordTarget, s.x, s.y, 1, false);
          dispatchMonacoMouse('mouseup', wordTarget, s.x, s.y, 1, false);
          dispatchMonacoMouse('mousedown', wordTarget, s.x, s.y, 2, false);
          dispatchMonacoMouse('mouseup', wordTarget, s.x, s.y, 2, false);
          setTimeout(function() {
            syncEditorSelectionOverlays(s.editorEl, {
              showMenu: true,
              keepMenuIfEmpty: true,
              menuAnchor: { x: s.x, y: s.y, zone: s.zone }
            });
          }, 32);
        } else {
          showEditorTouchMenu(s.x, s.y, s.zone);
        }
      }, 450);
    }, { capture: true, passive: true });

    document.body.addEventListener('touchmove', function(e) {
      if (!editorTouchStart || !e.touches || e.touches.length !== 1) return;
      var t = e.touches[0];
      if (Math.abs(t.clientX - editorTouchStart.x) > 10 || Math.abs(t.clientY - editorTouchStart.y) > 10) {
        editorTouchStart.moved = true;
        if (editorLongPressTimer) {
          clearTimeout(editorLongPressTimer);
          editorLongPressTimer = 0;
        }
      }
    }, { capture: true, passive: true });

    var finishEditorTouch = function() {
      var hadMoved = !!(editorTouchStart && editorTouchStart.moved);
      var hadEd = editorTouchStart ? editorTouchStart.editorEl : null;
      editorTouchStart = null;
      if (editorLongPressTimer) {
        clearTimeout(editorLongPressTimer);
        editorLongPressTimer = 0;
      }
      if (editorHoldTriggeredThisTouch) {
        editorHoldTriggeredThisTouch = false;
        return;
      }
      if (!editorSelState.dragRole) {
        if (hadMoved && editorSelState.editorEl) {
          if (editorSelState.syncTimer) clearTimeout(editorSelState.syncTimer);
          editorSelState.syncTimer = setTimeout(function() {
            editorSelState.syncTimer = 0;
            syncEditorSelectionOverlays(editorSelState.editorEl);
          }, 30);
        } else if (!hadMoved && hadEd && (editorSelState.handleStartEl || editorSelState.handleEndEl)) {
          setTimeout(function() {
            if (!editorSelState.dragRole) {
              syncEditorSelectionOverlays(hadEd);
            }
          }, 50);
        }
      }
    };
    document.body.addEventListener('touchend', finishEditorTouch, { capture: true, passive: true });
    document.body.addEventListener('touchcancel', finishEditorTouch, { capture: true, passive: true });

    var handleEditorScroll = function(ev) {
      if (!editorSelState.editorEl || editorSelState.dragRole) return;
      var t = ev && ev.target;
      if (t && t.closest && t.closest('.monaco-editor') === editorSelState.editorEl) {
        if (editorSelState.syncTimer) clearTimeout(editorSelState.syncTimer);
        editorSelState.syncTimer = setTimeout(function() {
          editorSelState.syncTimer = 0;
          syncEditorSelectionOverlays(editorSelState.editorEl);
        }, 24);
      }
    };
    document.addEventListener('scroll', handleEditorScroll, { capture: true, passive: true });
    document.addEventListener('wheel', handleEditorScroll, { capture: true, passive: true });

    window.addEventListener('keydown', function(ev) {
      if (ev.key !== 'Shift' && ev.key !== 'Control' && ev.key !== 'Alt' && ev.key !== 'Meta') {
        if (editorMenuEl || editorSelState.handleStartEl || editorSelState.handleEndEl) {
          clearEditorSelectionOverlays();
        }
      }
    }, true);
  }

  // =====================================================================
  // Termux-Style Terminal Selection, Draggable Handles, Copy & Paste
  // =====================================================================
  var termSelState = {
    wrap: null,
    term: null,
    anchor: null,
    focus: null,
    activeMode: false,
    marking: false,
    cursor: null,
    handleStartEl: null,
    handleEndEl: null,
    cursorEl: null,
    badgeEl: null,
    menuEl: null,
    dragRole: null,
    autoScrollTimer: 0
  };
  var termLongPressTimer = 0;
  var termTouchSession = null;
  var bodyHadOpenMenuAtTouchStart = false;
  var termHoldTriggeredThisTouch = false;

  function resolveTerminalWrapAndInstance(preferredWrap) {
    var wrap = preferredWrap;
    if (!wrap || !wrap.isConnected) {
      var activeEl = document.activeElement;
      if (activeEl && activeEl.closest) {
        wrap = activeEl.closest('.terminal-wrapper');
      }
    }
    if (!wrap || !wrap.isConnected) {
      var all = document.querySelectorAll('.terminal-wrapper');
      for (var i = 0; i < all.length; i++) {
        var r = all[i].getBoundingClientRect();
        if (r && r.width > 20 && r.height > 20) {
          wrap = all[i];
          break;
        }
      }
    }
    if (!wrap) return null;
    var term = wrap.xterm || null;
    if (!term) return null;
    return { wrap: wrap, term: term };
  }

  function getTermMetrics(wrap, term) {
    var screenEl = wrap.querySelector('.xterm-screen') || wrap;
    var rect = screenEl.getBoundingClientRect();
    var cols = Math.max(1, (term && term.cols) || 80);
    var rows = Math.max(1, (term && term.rows) || 24);
    var buf = term && term.buffer && term.buffer.active;
    var viewportY = buf ? (buf.viewportY || 0) : 0;
    var length = buf ? (buf.length || rows) : rows;
    var cellW = Math.max(2, rect.width / cols);
    var cellH = Math.max(4, rect.height / rows);
    return {
      screenEl: screenEl,
      rect: rect,
      cols: cols,
      rows: rows,
      cellW: cellW,
      cellH: cellH,
      viewportY: viewportY,
      length: length
    };
  }

  function pointToTermCell(wrap, term, clientX, clientY) {
    var m = getTermMetrics(wrap, term);
    var col = Math.floor((clientX - m.rect.left) / m.cellW);
    var row = Math.floor((clientY - m.rect.top) / m.cellH);
    col = Math.max(0, Math.min(m.cols - 1, col));
    row = Math.max(0, Math.min(m.rows - 1, row));
    var absRow = Math.max(0, Math.min(Math.max(0, m.length - 1), m.viewportY + row));
    return { col: col, absRow: absRow };
  }

  function cellToScreenRect(wrap, term, absRow, col) {
    var m = getTermMetrics(wrap, term);
    var visRow = absRow - m.viewportY;
    var x = m.rect.left + col * m.cellW;
    var y = m.rect.top + visRow * m.cellH;
    return {
      x: x,
      y: y,
      right: x + m.cellW,
      bottom: y + m.cellH,
      cellW: m.cellW,
      cellH: m.cellH,
      visible: visRow >= 0 && visRow < m.rows,
      metrics: m
    };
  }

  function compareCells(a, b) {
    if (a.absRow !== b.absRow) return a.absRow - b.absRow;
    return a.col - b.col;
  }

  function selectTermRange(term, anchor, focus) {
    if (!term || !anchor || !focus) return;
    var cols = Math.max(1, term.cols || 80);
    var start = compareCells(anchor, focus) <= 0 ? anchor : focus;
    var end = compareCells(anchor, focus) <= 0 ? focus : anchor;
    var span = (end.absRow - start.absRow) * cols + (end.col - start.col) + 1;
    try {
      if (typeof term.select === 'function') {
        term.select(start.col, start.absRow, Math.max(1, span));
      }
    } catch (_) {}
  }

  function getLineString(term, absRow) {
    try {
      var buf = term && term.buffer && term.buffer.active;
      var line = buf && typeof buf.getLine === 'function' ? buf.getLine(absRow) : null;
      return line && typeof line.translateToString === 'function' ? line.translateToString(false) : '';
    } catch (_) {
      return '';
    }
  }

  function findWordBoundsAtCell(term, absRow, col) {
    var cols = Math.max(1, term.cols || 80);
    var str = getLineString(term, absRow);
    var clampedCol = Math.max(0, Math.min(cols - 1, col));
    if (!str || clampedCol >= str.length) {
      return { startCol: clampedCol, endCol: clampedCol };
    }
    var isWordChar = function(ch) {
      return !!ch && /[a-zA-Z0-9_.\-~/:@=+]/.test(ch);
    };
    if (!isWordChar(str.charAt(clampedCol))) {
      return { startCol: clampedCol, endCol: clampedCol };
    }
    var s = clampedCol;
    var e = clampedCol;
    while (s > 0 && isWordChar(str.charAt(s - 1))) s--;
    while (e + 1 < str.length && e + 1 < cols && isWordChar(str.charAt(e + 1))) e++;
    return { startCol: s, endCol: e };
  }

  function notifyKeyBridgeSelection(hasSel) {
    try {
      if (window.__vscodiumKeys && typeof window.__vscodiumKeys.syncSelectionState === 'function') {
        window.__vscodiumKeys.syncSelectionState(!!hasSel);
      }
    } catch (_) {}
  }

  function writeTerminalClipboard(text) {
    if (!text) return Promise.resolve(false);
    if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
      return navigator.clipboard.writeText(text).then(function() { return true; }).catch(function() { return false; });
    }
    try {
      var ta = document.createElement('textarea');
      ta.value = text;
      ta.style.position = 'fixed';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.select();
      var ok = document.execCommand('copy');
      document.body.removeChild(ta);
      return Promise.resolve(!!ok);
    } catch (_) {
      return Promise.resolve(false);
    }
  }

  function pasteIntoTerminal(wrap, overrideText) {
    var resolved = resolveTerminalWrapAndInstance(wrap || termSelState.wrap);
    if (!resolved) return false;
    var applyText = function(text) {
      if (typeof text !== 'string' || text.length === 0) return;
      try {
        if (typeof resolved.term.paste === 'function') {
          resolved.term.paste(text);
          return;
        }
      } catch (_) {}
      var ta = resolved.wrap.querySelector('.xterm-helper-textarea');
      if (ta) {
        try {
          ta.value = text;
          ta.dispatchEvent(new InputEvent('input', { data: text, inputType: 'insertFromPaste', bubbles: true }));
        } catch (_) {}
      }
    };
    if (typeof overrideText === 'string') {
      applyText(overrideText);
      return true;
    }
    if (!navigator.clipboard || typeof navigator.clipboard.readText !== 'function') return false;
    navigator.clipboard.readText().then(function(clipText) {
      applyText(clipText);
    }).catch(function() {});
    return true;
  }

  function copyTerminalSelection(wrap) {
    var resolved = resolveTerminalWrapAndInstance(wrap || termSelState.wrap);
    if (!resolved) return false;
    var term = resolved.term;
    var text = '';
    try {
      if (typeof term.getSelection === 'function') {
        text = term.getSelection() || '';
      }
    } catch (_) {}
    if (!text && termSelState.anchor && termSelState.focus) {
      selectTermRange(term, termSelState.anchor, termSelState.focus);
      try { text = term.getSelection() || ''; } catch (_) {}
    }
    if (!text) return false;
    writeTerminalClipboard(text);
    return true;
  }

  function clearTermSelectionOverlay(clearXtermSelection) {
    if (termSelState.autoScrollTimer) {
      clearTimeout(termSelState.autoScrollTimer);
      termSelState.autoScrollTimer = 0;
    }
    if (clearXtermSelection && termSelState.term && typeof termSelState.term.clearSelection === 'function') {
      try { termSelState.term.clearSelection(); } catch (_) {}
    }
    var els = [termSelState.handleStartEl, termSelState.handleEndEl, termSelState.cursorEl, termSelState.badgeEl, termSelState.menuEl];
    for (var i = 0; i < els.length; i++) {
      if (els[i] && els[i].parentNode) els[i].parentNode.removeChild(els[i]);
    }
    termSelState.handleStartEl = null;
    termSelState.handleEndEl = null;
    termSelState.cursorEl = null;
    termSelState.badgeEl = null;
    termSelState.menuEl = null;
    termSelState.anchor = null;
    termSelState.focus = null;
    termSelState.marking = false;
    termSelState.dragRole = null;
    notifyKeyBridgeSelection(false);
  }

  function ensureTermHandlesAndMenu() {
    if (!termSelState.wrap || !termSelState.term || !termSelState.anchor || !termSelState.focus) return;
    if (!termSelState.handleStartEl) {
      termSelState.handleStartEl = createTermHandleElement('start');
      document.body.appendChild(termSelState.handleStartEl);
    }
    if (!termSelState.handleEndEl) {
      termSelState.handleEndEl = createTermHandleElement('end');
      document.body.appendChild(termSelState.handleEndEl);
    }
    if (!termSelState.activeMode && !termSelState.menuEl) {
      termSelState.menuEl = createTermMenuElement();
      document.body.appendChild(termSelState.menuEl);
    }
    positionTermSelectionOverlays();
  }

  function createTermHandleElement(role) {
    var el = document.createElement('div');
    el.setAttribute('data-vsc-role', role === 'start' ? 'term-handle-start' : 'term-handle-end');
    el.setAttribute('aria-label', role === 'start' ? 'Selection start handle' : 'Selection end handle');
    var startDrag = function(ev) {
      if (ev.cancelable) ev.preventDefault();
      ev.stopPropagation();
      termSelState.dragRole = role;
    };
    var moveDrag = function(ev) {
      if (termSelState.dragRole !== role || !ev.touches || ev.touches.length !== 1) return;
      if (ev.cancelable) ev.preventDefault();
      ev.stopPropagation();
      var t = ev.touches[0];
      updateHandleDragPosition(role, t.clientX, t.clientY);
    };
    var endDrag = function(ev) {
      if (termSelState.dragRole !== role) return;
      if (ev.cancelable) ev.preventDefault();
      ev.stopPropagation();
      termSelState.dragRole = null;
      if (termSelState.autoScrollTimer) {
        clearTimeout(termSelState.autoScrollTimer);
        termSelState.autoScrollTimer = 0;
      }
      positionTermSelectionOverlays();
    };
    el.addEventListener('touchstart', startDrag, { capture: true, passive: false });
    el.addEventListener('touchmove', moveDrag, { capture: true, passive: false });
    el.addEventListener('touchend', endDrag, { capture: true, passive: false });
    el.addEventListener('touchcancel', endDrag, { capture: true, passive: false });
    el.addEventListener('mousedown', startDrag, true);
    return el;
  }

  function updateHandleDragPosition(role, clientX, clientY) {
    if (!termSelState.wrap || !termSelState.term) return;
    var m = getTermMetrics(termSelState.wrap, termSelState.term);
    var sampleY = clientY - Math.round(m.cellH * 0.75);
    var cell = pointToTermCell(termSelState.wrap, termSelState.term, clientX, sampleY);
    if (role === 'start') {
      termSelState.anchor = cell;
    } else {
      termSelState.focus = cell;
    }
    if (compareCells(termSelState.anchor, termSelState.focus) > 0) {
      var tmp = termSelState.anchor;
      termSelState.anchor = termSelState.focus;
      termSelState.focus = tmp;
      termSelState.dragRole = role === 'start' ? 'end' : 'start';
    }
    selectTermRange(termSelState.term, termSelState.anchor, termSelState.focus);
    notifyKeyBridgeSelection(true);
    positionTermSelectionOverlays();

    if (sampleY < m.rect.top + 16 && m.viewportY > 0 && typeof termSelState.term.scrollLines === 'function') {
      termSelState.term.scrollLines(-1);
    } else if (sampleY > m.rect.bottom - 16 && typeof termSelState.term.scrollLines === 'function') {
      termSelState.term.scrollLines(1);
    }
  }

  function createTermMenuElement() {
    var bar = document.createElement('div');
    bar.setAttribute('data-vsc-role', 'term-touch-menu');
    bar.setAttribute('role', 'toolbar');
    bar.setAttribute('aria-label', 'Terminal selection actions');

    var items = [
      { id: 'copy', label: 'Copy' },
      { id: 'paste', label: 'Paste' },
      { id: 'selMode', label: 'Select Text' },
      { id: 'selectAll', label: 'Select All' },
      { id: 'clear', label: 'Clear' }
    ];
    for (var i = 0; i < items.length; i++) {
      (function(item) {
        var btn = document.createElement('button');
        btn.type = 'button';
        btn.setAttribute('data-vsc-role', 'term-touch-btn');
        btn.textContent = item.label;
        var preventFocus = function(ev) {
          if (ev.cancelable) ev.preventDefault();
          ev.stopPropagation();
        };
        btn.addEventListener('touchstart', preventFocus, { capture: true, passive: false });
        btn.addEventListener('mousedown', preventFocus, true);
        btn.addEventListener('pointerdown', preventFocus, true);
        var exec = function(ev) {
          if (ev.cancelable) ev.preventDefault();
          ev.stopPropagation();
          if (item.id === 'copy') {
            copyTerminalSelection(termSelState.wrap);
            clearTermSelectionOverlay(true);
          } else if (item.id === 'paste') {
            var targetWrap = termSelState.wrap;
            clearTermSelectionOverlay(true);
            pasteIntoTerminal(targetWrap);
          } else if (item.id === 'selMode') {
            var w = termSelState.wrap;
            enterTerminalSelectionMode(w, termSelState.focus);
          } else if (item.id === 'selectAll') {
            selectAllInTerminal(termSelState.wrap);
          } else if (item.id === 'clear') {
            clearTermSelectionOverlay(true);
          }
        };
        btn.addEventListener('touchend', exec, { capture: true, passive: false });
        btn.addEventListener('click', exec, true);
        bar.appendChild(btn);
      })(items[i]);
    }
    return bar;
  }

  function positionTermSelectionOverlays() {
    if (!termSelState.wrap || !termSelState.term) return;
    var vvW = (window.visualViewport && window.visualViewport.width) || window.innerWidth || 360;
    var vvH = (window.visualViewport && window.visualViewport.height) || window.innerHeight || 640;

    if (termSelState.anchor && termSelState.focus) {
      var orderedStart = compareCells(termSelState.anchor, termSelState.focus) <= 0 ? termSelState.anchor : termSelState.focus;
      var orderedEnd = compareCells(termSelState.anchor, termSelState.focus) <= 0 ? termSelState.focus : termSelState.anchor;
      var startPos = cellToScreenRect(termSelState.wrap, termSelState.term, orderedStart.absRow, orderedStart.col);
      var endPos = cellToScreenRect(termSelState.wrap, termSelState.term, orderedEnd.absRow, orderedEnd.col);

      if (termSelState.handleStartEl) {
        termSelState.handleStartEl.style.display = startPos.visible ? 'block' : 'none';
        termSelState.handleStartEl.style.left = Math.round(startPos.x - 20) + 'px';
        termSelState.handleStartEl.style.top = Math.round(startPos.bottom) + 'px';
      }
      if (termSelState.handleEndEl) {
        termSelState.handleEndEl.style.display = endPos.visible ? 'block' : 'none';
        termSelState.handleEndEl.style.left = Math.round(endPos.right - 4) + 'px';
        termSelState.handleEndEl.style.top = Math.round(endPos.bottom) + 'px';
      }
      if (termSelState.menuEl) {
        var menuRect = termSelState.menuEl.getBoundingClientRect();
        var centerX = (startPos.x + endPos.right) / 2;
        var left = Math.round(centerX - menuRect.width / 2);
        left = Math.max(8, Math.min(vvW - menuRect.width - 8, left));
        var top = Math.round(Math.min(startPos.y, endPos.y) - menuRect.height - 12);
        if (top < 8) {
          top = Math.min(vvH - menuRect.height - 8, Math.round(Math.max(startPos.bottom, endPos.bottom) + 34));
        }
        termSelState.menuEl.style.left = left + 'px';
        termSelState.menuEl.style.top = top + 'px';
      }
    }

    if (termSelState.activeMode && termSelState.cursorEl && termSelState.cursor) {
      var curPos = cellToScreenRect(termSelState.wrap, termSelState.term, termSelState.cursor.absRow, termSelState.cursor.col);
      termSelState.cursorEl.style.display = curPos.visible ? 'block' : 'none';
      termSelState.cursorEl.style.left = Math.round(curPos.x) + 'px';
      termSelState.cursorEl.style.top = Math.round(curPos.y) + 'px';
      termSelState.cursorEl.style.width = Math.max(6, Math.round(curPos.cellW)) + 'px';
      termSelState.cursorEl.style.height = Math.max(12, Math.round(curPos.cellH)) + 'px';
    }
  }

  function updateSelectionBadgeUi() {
    if (!termSelState.badgeEl) return;
    var labelEl = termSelState.badgeEl.querySelector('[data-vsc-role="term-sel-status"]');
    if (labelEl) {
      labelEl.textContent = termSelState.marking ? 'SEL · MARKING' : 'SEL · MOVE';
    }
    var markBtn = termSelState.badgeEl.querySelector('[data-vsc-action="mark"]');
    if (markBtn) {
      markBtn.textContent = termSelState.marking ? 'Unmark' : 'Mark';
    }
  }

  function ensureSelectionModeBadge() {
    if (termSelState.badgeEl) {
      updateSelectionBadgeUi();
      return;
    }
    var badge = document.createElement('div');
    badge.setAttribute('data-vsc-role', 'term-sel-badge');

    var statusSpan = document.createElement('span');
    statusSpan.setAttribute('data-vsc-role', 'term-sel-status');
    statusSpan.textContent = 'SEL · MOVE';
    badge.appendChild(statusSpan);

    var btns = [
      { id: 'mark', label: 'Mark' },
      { id: 'all', label: 'All' },
      { id: 'copy', label: 'Copy' },
      { id: 'paste', label: 'Paste' },
      { id: 'exit', label: 'Done' }
    ];
    for (var i = 0; i < btns.length; i++) {
      (function(bSpec) {
        var btn = document.createElement('button');
        btn.type = 'button';
        btn.setAttribute('data-vsc-role', 'term-sel-badge-btn');
        btn.setAttribute('data-vsc-action', bSpec.id);
        btn.textContent = bSpec.label;
        var stopBlur = function(ev) {
          if (ev.cancelable) ev.preventDefault();
          ev.stopPropagation();
        };
        btn.addEventListener('touchstart', stopBlur, { capture: true, passive: false });
        btn.addEventListener('mousedown', stopBlur, true);
        var actFn = function(ev) {
          if (ev.cancelable) ev.preventDefault();
          ev.stopPropagation();
          if (bSpec.id === 'mark') {
            toggleTermSelectionMark();
          } else if (bSpec.id === 'all') {
            selectAllInTerminal(termSelState.wrap);
          } else if (bSpec.id === 'copy') {
            copyTerminalSelection(termSelState.wrap);
            exitTerminalSelectionMode();
          } else if (bSpec.id === 'paste') {
            var w = termSelState.wrap;
            exitTerminalSelectionMode();
            pasteIntoTerminal(w);
          } else if (bSpec.id === 'exit') {
            exitTerminalSelectionMode();
          }
        };
        btn.addEventListener('touchend', actFn, { capture: true, passive: false });
        btn.addEventListener('click', actFn, true);
        badge.appendChild(btn);
      })(btns[i]);
    }
    document.body.appendChild(badge);
    termSelState.badgeEl = badge;
    updateSelectionBadgeUi();
  }

  function scrollCursorIntoTermView() {
    var term = termSelState.term;
    if (!term || !termSelState.cursor) return;
    var buf = term.buffer && term.buffer.active;
    if (!buf) return;
    var vy = buf.viewportY || 0;
    var rows = term.rows || 24;
    if (termSelState.cursor.absRow < vy && typeof term.scrollToLine === 'function') {
      term.scrollToLine(termSelState.cursor.absRow);
    } else if (termSelState.cursor.absRow >= vy + rows && typeof term.scrollToLine === 'function') {
      term.scrollToLine(Math.max(0, termSelState.cursor.absRow - rows + 1));
    }
  }

  function toggleTermSelectionMark(forceMarking) {
    if (!termSelState.term || !termSelState.cursor) return;
    var next = typeof forceMarking === 'boolean' ? forceMarking : !termSelState.marking;
    termSelState.marking = next;
    if (next) {
      termSelState.anchor = { col: termSelState.cursor.col, absRow: termSelState.cursor.absRow };
      termSelState.focus = { col: termSelState.cursor.col, absRow: termSelState.cursor.absRow };
      selectTermRange(termSelState.term, termSelState.anchor, termSelState.focus);
      ensureTermHandlesAndMenu();
      notifyKeyBridgeSelection(true);
    } else {
      if (termSelState.handleStartEl && termSelState.handleStartEl.parentNode) termSelState.handleStartEl.parentNode.removeChild(termSelState.handleStartEl);
      if (termSelState.handleEndEl && termSelState.handleEndEl.parentNode) termSelState.handleEndEl.parentNode.removeChild(termSelState.handleEndEl);
      termSelState.handleStartEl = null;
      termSelState.handleEndEl = null;
      termSelState.anchor = null;
      termSelState.focus = null;
      if (typeof termSelState.term.clearSelection === 'function') {
        try { termSelState.term.clearSelection(); } catch (_) {}
      }
      notifyKeyBridgeSelection(false);
    }
    updateSelectionBadgeUi();
    positionTermSelectionOverlays();
  }

  function moveTermSelectionCursor(deltaCol, deltaRow, withShift) {
    if (!termSelState.term || !termSelState.cursor) return;
    var term = termSelState.term;
    var buf = term.buffer && term.buffer.active;
    var cols = Math.max(1, term.cols || 80);
    var maxRow = Math.max(0, ((buf && buf.length) || term.rows || 24) - 1);
    if (withShift && !termSelState.marking) {
      toggleTermSelectionMark(true);
    }
    termSelState.cursor.col = Math.max(0, Math.min(cols - 1, termSelState.cursor.col + deltaCol));
    termSelState.cursor.absRow = Math.max(0, Math.min(maxRow, termSelState.cursor.absRow + deltaRow));
    scrollCursorIntoTermView();
    if (termSelState.marking) {
      termSelState.focus = { col: termSelState.cursor.col, absRow: termSelState.cursor.absRow };
      selectTermRange(term, termSelState.anchor, termSelState.focus);
      ensureTermHandlesAndMenu();
      notifyKeyBridgeSelection(true);
    }
    positionTermSelectionOverlays();
  }

  function enterTerminalSelectionMode(preferredWrap, startCell) {
    var resolved = resolveTerminalWrapAndInstance(preferredWrap);
    if (!resolved) return false;
    var wrap = resolved.wrap;
    var term = resolved.term;
    if (termSelState.menuEl && termSelState.menuEl.parentNode) {
      termSelState.menuEl.parentNode.removeChild(termSelState.menuEl);
      termSelState.menuEl = null;
    }
    termSelState.wrap = wrap;
    termSelState.term = term;
    termSelState.activeMode = true;
    var buf = term.buffer && term.buffer.active;
    var initCell = startCell || {
      col: Math.max(0, Math.min((term.cols || 80) - 1, (buf && buf.cursorX) || 0)),
      absRow: Math.max(0, ((buf && buf.viewportY) || 0) + ((buf && buf.cursorY) || 0))
    };
    termSelState.cursor = { col: initCell.col, absRow: initCell.absRow };
    if (!termSelState.cursorEl) {
      termSelState.cursorEl = document.createElement('div');
      termSelState.cursorEl.setAttribute('data-vsc-role', 'term-sel-cursor');
      document.body.appendChild(termSelState.cursorEl);
    }
    ensureSelectionModeBadge();
    if (termSelState.anchor && termSelState.focus) {
      termSelState.marking = true;
      updateSelectionBadgeUi();
      ensureTermHandlesAndMenu();
    }
    positionTermSelectionOverlays();
    var ta = wrap.querySelector('.xterm-helper-textarea');
    if (ta && typeof ta.focus === 'function') {
      try { ta.focus({ preventScroll: true }); } catch (_) {}
    }
    return true;
  }

  function exitTerminalSelectionMode() {
    termSelState.activeMode = false;
    termSelState.cursor = null;
    clearTermSelectionOverlay(true);
    return true;
  }

  function selectAllInTerminal(preferredWrap) {
    var resolved = resolveTerminalWrapAndInstance(preferredWrap);
    if (!resolved) return false;
    var wrap = resolved.wrap;
    var term = resolved.term;
    var buf = term.buffer && term.buffer.active;
    var totalRows = Math.max(1, (buf && buf.length) || term.rows || 24);
    var cols = Math.max(1, term.cols || 80);
    termSelState.wrap = wrap;
    termSelState.term = term;
    termSelState.anchor = { col: 0, absRow: 0 };
    termSelState.focus = { col: cols - 1, absRow: totalRows - 1 };
    if (typeof term.selectAll === 'function') {
      try { term.selectAll(); } catch (_) { selectTermRange(term, termSelState.anchor, termSelState.focus); }
    } else {
      selectTermRange(term, termSelState.anchor, termSelState.focus);
    }
    if (termSelState.activeMode) {
      termSelState.marking = true;
      updateSelectionBadgeUi();
    }
    ensureTermHandlesAndMenu();
    notifyKeyBridgeSelection(true);
    return true;
  }

  window.__vscodiumTerminalActions = {
    enterSelectionMode: enterTerminalSelectionMode,
    exitSelectionMode: exitTerminalSelectionMode,
    isSelectionMode: function() { return !!termSelState.activeMode; },
    hasSelection: function() {
      var res = resolveTerminalWrapAndInstance(termSelState.wrap);
      if (res && typeof res.term.hasSelection === 'function' && res.term.hasSelection()) return true;
      return !!(termSelState.anchor && termSelState.focus);
    },
    copy: function() { return copyTerminalSelection(termSelState.wrap); },
    paste: function(text) { return pasteIntoTerminal(termSelState.wrap, text); },
    selectAll: function() { return selectAllInTerminal(termSelState.wrap); }
  };

  function handleTerminalKeyboardShortcuts(e) {
    var active = document.activeElement;
    var inTerminal = termSelState.activeMode ||
      (active && ((active.className && String(active.className).indexOf('xterm-helper-textarea') !== -1) ||
        (active.closest && active.closest('.terminal-wrapper'))));
    if (!inTerminal) return;
    var wrap = (active && active.closest && active.closest('.terminal-wrapper')) || termSelState.wrap;

    // Paste shortcuts: Ctrl+Shift+V, Alt+V, Shift+Insert
    if ((e.ctrlKey && e.shiftKey && !e.altKey && (e.key === 'V' || e.key === 'v')) ||
        (e.altKey && !e.ctrlKey && !e.shiftKey && (e.key === 'v' || e.key === 'V')) ||
        (e.shiftKey && !e.ctrlKey && !e.altKey && e.key === 'Insert')) {
      if (e.cancelable) e.preventDefault();
      e.stopPropagation();
      pasteIntoTerminal(wrap);
      return;
    }

    // Copy shortcut: Ctrl+Shift+C
    if (e.ctrlKey && e.shiftKey && !e.altKey && (e.key === 'C' || e.key === 'c')) {
      if (e.cancelable) e.preventDefault();
      e.stopPropagation();
      copyTerminalSelection(wrap);
      if (termSelState.activeMode) exitTerminalSelectionMode();
      else clearTermSelectionOverlay(true);
      return;
    }

    // Termux Selection Mode toggle: Ctrl+Shift+Space or Ctrl+Shift+M
    if (e.ctrlKey && e.shiftKey && !e.altKey &&
        (e.code === 'Space' || e.key === ' ' || e.key === 'M' || e.key === 'm')) {
      if (e.cancelable) e.preventDefault();
      e.stopPropagation();
      if (termSelState.activeMode) exitTerminalSelectionMode();
      else enterTerminalSelectionMode(wrap);
      return;
    }

    if (!termSelState.activeMode || !termSelState.term || !termSelState.cursor) return;

    // Ignore lone modifier presses
    if (e.key === 'Shift' || e.key === 'Control' || e.key === 'Alt' || e.key === 'Meta') return;
    if (e.cancelable) e.preventDefault();
    e.stopPropagation();

    var buf = termSelState.term.buffer && termSelState.term.buffer.active;
    var cols = Math.max(1, termSelState.term.cols || 80);
    var rows = Math.max(1, termSelState.term.rows || 24);
    var maxRow = Math.max(0, ((buf && buf.length) || rows) - 1);

    if (e.key === 'Escape' || e.key === 'q') {
      exitTerminalSelectionMode();
    } else if (e.key === 'Enter' || e.key === 'y') {
      copyTerminalSelection(termSelState.wrap);
      exitTerminalSelectionMode();
    } else if (e.key === 'p') {
      var targetWrap = termSelState.wrap;
      exitTerminalSelectionMode();
      pasteIntoTerminal(targetWrap);
    } else if (e.key === ' ' || e.key === 'v') {
      toggleTermSelectionMark();
    } else if ((e.ctrlKey && (e.key === 'a' || e.key === 'A')) || e.key === 'a') {
      selectAllInTerminal(termSelState.wrap);
    } else if (e.key === 'ArrowLeft' || (!e.ctrlKey && !e.altKey && e.key === 'h')) {
      moveTermSelectionCursor(-1, 0, e.shiftKey);
    } else if (e.key === 'ArrowRight' || (!e.ctrlKey && !e.altKey && e.key === 'l')) {
      moveTermSelectionCursor(1, 0, e.shiftKey);
    } else if (e.key === 'ArrowUp' || (!e.ctrlKey && !e.altKey && e.key === 'k')) {
      moveTermSelectionCursor(0, -1, e.shiftKey);
    } else if (e.key === 'ArrowDown' || (!e.ctrlKey && !e.altKey && e.key === 'j')) {
      moveTermSelectionCursor(0, 1, e.shiftKey);
    } else if (e.key === 'PageUp') {
      moveTermSelectionCursor(0, -Math.max(1, rows - 2), e.shiftKey);
    } else if (e.key === 'PageDown') {
      moveTermSelectionCursor(0, Math.max(1, rows - 2), e.shiftKey);
    } else if (e.key === 'Home' || e.key === '0' || e.key === '^') {
      moveTermSelectionCursor(-termSelState.cursor.col, 0, e.shiftKey);
    } else if (e.key === 'End' || e.key === '$') {
      var lineTxt = getLineString(termSelState.term, termSelState.cursor.absRow).replace(/\s+$/, '');
      var endCol = Math.max(0, Math.min(cols - 1, lineTxt.length > 0 ? lineTxt.length - 1 : cols - 1));
      moveTermSelectionCursor(endCol - termSelState.cursor.col, 0, e.shiftKey);
    } else if (e.key === 'g') {
      moveTermSelectionCursor(-termSelState.cursor.col, -termSelState.cursor.absRow, e.shiftKey);
    } else if (e.key === 'G') {
      moveTermSelectionCursor(0, maxRow - termSelState.cursor.absRow, e.shiftKey);
    } else if (e.key === 'w') {
      var curLineW = getLineString(termSelState.term, termSelState.cursor.absRow);
      var pos = termSelState.cursor.col;
      while (pos < curLineW.length && /\S/.test(curLineW.charAt(pos))) pos++;
      while (pos < curLineW.length && /\s/.test(curLineW.charAt(pos))) pos++;
      if (pos >= cols) pos = cols - 1;
      moveTermSelectionCursor(pos - termSelState.cursor.col, 0, e.shiftKey);
    } else if (e.key === 'b') {
      var curLineB = getLineString(termSelState.term, termSelState.cursor.absRow);
      var posB = Math.max(0, termSelState.cursor.col - 1);
      while (posB > 0 && /\s/.test(curLineB.charAt(posB))) posB--;
      while (posB > 0 && /\S/.test(curLineB.charAt(posB - 1))) posB--;
      moveTermSelectionCursor(posB - termSelState.cursor.col, 0, e.shiftKey);
    }
  }

  window.addEventListener('keydown', handleTerminalKeyboardShortcuts, true);

  var termJumpBottomEl = null;
  var termMomentumTimer = 0;
  var termMomentumState = null;

  function stopTermMomentum() {
    if (termMomentumTimer) {
      clearTimeout(termMomentumTimer);
      termMomentumTimer = 0;
    }
    termMomentumState = null;
  }

  function ensureTermJumpBottomElement() {
    if (termJumpBottomEl && termJumpBottomEl.isConnected) return termJumpBottomEl;
    var btn = document.createElement('button');
    btn.type = 'button';
    btn.setAttribute('data-vsc-role', 'term-jump-bottom');
    btn.setAttribute('data-vsc-visible', 'false');
    btn.setAttribute('aria-label', 'Jump to bottom');
    btn.setAttribute('title', 'Jump to bottom');
    btn.textContent = '↓ Bottom';

    var preventFocusLoss = function(ev) {
      if (ev.cancelable) ev.preventDefault();
      ev.stopPropagation();
    };
    var doJump = function(ev) {
      if (ev.cancelable) ev.preventDefault();
      ev.stopPropagation();
      stopTermMomentum();
      var resolved = resolveTerminalWrapAndInstance(termSelState.wrap);
      if (resolved && resolved.term) {
        try {
          if (typeof resolved.term.scrollToBottom === 'function') {
            resolved.term.scrollToBottom();
          } else {
            var buf = resolved.term.buffer && resolved.term.buffer.active;
            if (buf && typeof resolved.term.scrollLines === 'function') {
              resolved.term.scrollLines(Math.max(0, (buf.baseY || 0) - (buf.viewportY || 0)));
            }
          }
        } catch (_) {}
        var sbEl = resolved.wrap.querySelector('.xterm-scrollable-element');
        if (sbEl && sbEl.__vscTouchSbEntry) {
          showTouchScrollbarBriefly(sbEl.__vscTouchSbEntry);
        }
        var ta = resolved.wrap.querySelector('.xterm-helper-textarea');
        if (ta && typeof ta.focus === 'function') {
          try { ta.focus({ preventScroll: true }); } catch (_) {}
        }
      }
      syncTermJumpBottomButton(resolved ? resolved.wrap : null, resolved ? resolved.term : null);
      if (termSelState.handleStartEl || termSelState.handleEndEl) {
        positionTermSelectionOverlays();
      }
    };
    btn.addEventListener('touchstart', preventFocusLoss, { capture: true, passive: false });
    btn.addEventListener('mousedown', preventFocusLoss, true);
    btn.addEventListener('pointerdown', preventFocusLoss, true);
    btn.addEventListener('touchend', doJump, { capture: true, passive: false });
    btn.addEventListener('click', doJump, true);
    document.body.appendChild(btn);
    termJumpBottomEl = btn;
    return btn;
  }

  function syncTermJumpBottomButton(preferredWrap, preferredTerm) {
    var resolved = preferredTerm && preferredWrap && preferredWrap.isConnected
      ? { wrap: preferredWrap, term: preferredTerm }
      : resolveTerminalWrapAndInstance(preferredWrap);
    if (!resolved || !resolved.wrap || !resolved.term) {
      if (termJumpBottomEl) termJumpBottomEl.setAttribute('data-vsc-visible', 'false');
      return;
    }
    var wrap = resolved.wrap;
    var term = resolved.term;
    if (!term.__vscScrollHooked && typeof term.onScroll === 'function') {
      term.__vscScrollHooked = true;
      try {
        term.onScroll(function() {
          syncTermJumpBottomButton(wrap, term);
          if (termSelState.handleStartEl || termSelState.handleEndEl) {
            positionTermSelectionOverlays();
          }
        });
      } catch (_) {}
    }
    var buf = term.buffer && term.buffer.active;
    var wrapRect = wrap.getBoundingClientRect();
    var isHidden = !wrapRect || wrapRect.width < 40 || wrapRect.height < 40 || wrap.offsetParent === null;
    var isScrolledUp = !isHidden && !!buf && buf.type !== 'alternate' && (buf.baseY || 0) > 0 && (buf.viewportY || 0) < (buf.baseY || 0);
    if (!isScrolledUp) {
      if (termJumpBottomEl) termJumpBottomEl.setAttribute('data-vsc-visible', 'false');
      return;
    }
    var btn = ensureTermJumpBottomElement();
    btn.setAttribute('data-vsc-visible', 'true');
    var vvW = (window.visualViewport && window.visualViewport.width) || window.innerWidth || 360;
    var vvH = (window.visualViewport && window.visualViewport.height) || window.innerHeight || 640;
    var btnRect = btn.getBoundingClientRect();
    var bw = Math.max(44, Math.round((btnRect && btnRect.width) || 92));
    var bh = Math.max(44, Math.round((btnRect && btnRect.height) || 44));
    var left = Math.max(8, Math.min(vvW - bw - 8, Math.round(wrapRect.right - bw - 14)));
    var top = Math.max(8, Math.min(vvH - bh - 8, Math.round(wrapRect.bottom - bh - 12)));
    btn.style.left = left + 'px';
    btn.style.top = top + 'px';
  }

  function scrollTerminalByPx(wrap, term, deltaPx, stateObj) {
    if (!wrap || !wrap.isConnected) return { scrolled: false, atBoundary: true };
    var resolvedTerm = term || wrap.xterm || null;
    var buf = resolvedTerm && resolvedTerm.buffer && resolvedTerm.buffer.active;
    var atBoundary = false;

    if (buf && buf.type !== 'alternate' && (buf.baseY || 0) > 0 && typeof resolvedTerm.scrollLines === 'function') {
      var m = getTermMetrics(wrap, resolvedTerm);
      var cellH = Math.max(8, m.cellH || 18);
      stateObj.scrollAccum = (stateObj.scrollAccum || 0) + deltaPx;
      var lines = Math.trunc(stateObj.scrollAccum / cellH);
      if (lines !== 0) {
        stateObj.scrollAccum -= lines * cellH;
        try { resolvedTerm.scrollLines(lines); } catch (_) {}
      }
      var curY = buf.viewportY || 0;
      var maxY = buf.baseY || 0;
      atBoundary = (deltaPx < 0 && curY <= 0) || (deltaPx > 0 && curY >= maxY);
    } else {
      var wheelTarget = wrap.querySelector('.xterm-screen') || wrap.querySelector('.xterm-scrollable-element');
      if (wheelTarget) {
        try {
          wheelTarget.dispatchEvent(new WheelEvent('wheel', {
            deltaY: deltaPx * 1.4,
            deltaMode: 0,
            bubbles: true,
            cancelable: true
          }));
        } catch (_) {}
      }
    }

    var sbEl = wrap.querySelector('.xterm-scrollable-element');
    if (sbEl && sbEl.__vscTouchSbEntry) {
      showTouchScrollbarBriefly(sbEl.__vscTouchSbEntry);
    }
    syncTermJumpBottomButton(wrap, resolvedTerm);
    if (termSelState.handleStartEl || termSelState.handleEndEl) {
      positionTermSelectionOverlays();
    }
    return { scrolled: true, atBoundary: atBoundary };
  }

  function startTermMomentum(wrap, initialVelocityPxPerMs, initialAccum) {
    stopTermMomentum();
    if (!wrap || !wrap.isConnected) return;
    var clampedV = Math.max(-4.5, Math.min(4.5, initialVelocityPxPerMs));
    if (Math.abs(clampedV) < 0.12) return;
    termMomentumState = {
      wrap: wrap,
      v: clampedV,
      scrollAccum: initialAccum || 0
    };
    var step = function() {
      var st = termMomentumState;
      if (!st || !st.wrap || !st.wrap.isConnected) {
        stopTermMomentum();
        return;
      }
      var deltaPx = st.v * 16;
      st.v *= 0.92;
      var res = scrollTerminalByPx(st.wrap, st.wrap.xterm || null, deltaPx, st);
      if (!res.scrolled || res.atBoundary || Math.abs(st.v) < 0.04) {
        stopTermMomentum();
        return;
      }
      termMomentumTimer = setTimeout(step, 16);
    };
    termMomentumTimer = setTimeout(step, 16);
  }

  function ensureTerminalBodyListeners() {
    ensureEditorLongPressListeners();
    if (!document.body || document.body.__vscTermTouchWired) return;
    document.body.__vscTermTouchWired = true;

    document.body.addEventListener('touchstart', function(e) {
      stopTermMomentum();
      var deepTarget = getDeepEventTarget(e);
      if (deepTarget && deepTarget.closest &&
          (deepTarget.closest('[data-vsc-role="term-handle-start"]') ||
           deepTarget.closest('[data-vsc-role="term-handle-end"]') ||
           deepTarget.closest('[data-vsc-role="term-touch-menu"]') ||
           deepTarget.closest('[data-vsc-role="term-sel-badge"]') ||
           deepTarget.closest('[data-vsc-role="term-jump-bottom"]'))) {
        return;
      }

      if (termLongPressTimer) {
        clearTimeout(termLongPressTimer);
        termLongPressTimer = 0;
      }
      termHoldTriggeredThisTouch = false;

      bodyHadOpenMenuAtTouchStart = findOpenContextViews().length > 0 ||
        !!document.querySelector('[data-vsc-role="sidebar-views-overflow-menu"]') ||
        !!activePaneHeaderOverflowMenu ||
        !!activePaneHeaderImportMenu ||
        !!findVisibleQuickInput() ||
        !!findVisibleDialogModal();
      if (bodyHadOpenMenuAtTouchStart || !e.touches || e.touches.length !== 1) {
        termTouchSession = null;
        return;
      }
      var target = e.target;
      if (!target || !target.closest) {
        termTouchSession = null;
        return;
      }
      if (target.closest('[data-vsc-role="touch-scrollbar"]') ||
          target.closest('.xterm-scrollbar') ||
          target.closest('[data-vsc-role="sidebar-handle"]') ||
          target.closest('[data-vsc-role="sidebar-edge-tab"]')) {
        termTouchSession = null;
        return;
      }
      var termWrap = target.closest('.terminal-wrapper');
      if (!termWrap) {
        if ((termSelState.anchor || termSelState.activeMode) && (!deepTarget || !deepTarget.closest || !deepTarget.closest('.terminal-wrapper'))) {
          exitTerminalSelectionMode();
        }
        termTouchSession = null;
        return;
      }
      var t = e.touches[0];
      termTouchSession = {
        wrap: termWrap,
        startX: t.clientX,
        startY: t.clientY,
        lastY: t.clientY,
        lastTime: Date.now(),
        velocityPxPerMs: 0,
        scrollAccum: 0,
        moved: false,
        isOnScreen: !!target.closest('.xterm-screen')
      };
      syncTermJumpBottomButton(termWrap, termWrap.xterm || null);

      if (termTouchSession.isOnScreen) {
        termLongPressTimer = setTimeout(function() {
          termLongPressTimer = 0;
          if (!termTouchSession || termTouchSession.moved) return;
          var resolved = resolveTerminalWrapAndInstance(termTouchSession.wrap);
          if (!resolved) return;
          termHoldTriggeredThisTouch = true;
          var cell = pointToTermCell(resolved.wrap, resolved.term, termTouchSession.startX, termTouchSession.startY);
          var bounds = findWordBoundsAtCell(resolved.term, cell.absRow, cell.col);
          termSelState.wrap = resolved.wrap;
          termSelState.term = resolved.term;
          termSelState.activeMode = false;
          termSelState.marking = false;
          termSelState.anchor = { col: bounds.startCol, absRow: cell.absRow };
          termSelState.focus = { col: bounds.endCol, absRow: cell.absRow };
          selectTermRange(resolved.term, termSelState.anchor, termSelState.focus);
          ensureTermHandlesAndMenu();
          notifyKeyBridgeSelection(true);
        }, 460);
      }
    }, { capture: false, passive: true });

    document.body.addEventListener('touchmove', function(e) {
      if (!termTouchSession || termHoldTriggeredThisTouch || termSelState.dragRole || !e.touches || e.touches.length !== 1) return;
      var t = e.touches[0];
      if (!termTouchSession.moved && (Math.abs(t.clientX - termTouchSession.startX) > 10 || Math.abs(t.clientY - termTouchSession.startY) > 10)) {
        termTouchSession.moved = true;
        if (termLongPressTimer) {
          clearTimeout(termLongPressTimer);
          termLongPressTimer = 0;
        }
      }
      var now = Date.now();
      var dt = Math.max(1, now - termTouchSession.lastTime);
      var stepY = termTouchSession.lastY - t.clientY;
      termTouchSession.lastY = t.clientY;
      termTouchSession.lastTime = now;

      if (termTouchSession.moved) {
        if (e.cancelable) e.preventDefault();
        var instV = stepY / dt;
        termTouchSession.velocityPxPerMs = (termTouchSession.velocityPxPerMs * 0.45) + (instV * 0.55);
        if (Math.abs(stepY) >= 0.5) {
          scrollTerminalByPx(termTouchSession.wrap, termTouchSession.wrap.xterm || null, stepY, termTouchSession);
        }
      }
    }, { capture: false, passive: false });

    document.body.addEventListener('touchend', function(e) {
      if (termLongPressTimer) {
        clearTimeout(termLongPressTimer);
        termLongPressTimer = 0;
      }
      var s = termTouchSession;
      termTouchSession = null;
      if (termHoldTriggeredThisTouch) {
        termHoldTriggeredThisTouch = false;
        return;
      }
      if (!s) return;
      if (s.moved) {
        if (Date.now() - s.lastTime <= 90 && Math.abs(s.velocityPxPerMs) > 0.12) {
          startTermMomentum(s.wrap, s.velocityPxPerMs, s.scrollAccum);
        }
        return;
      }
      if (dragSession || bodyHadOpenMenuAtTouchStart || hadOpenContextMenuAtTouchStart) return;
      if (findOpenContextViews().length > 0) return;
      var t = (e.changedTouches && e.changedTouches[0]) ? e.changedTouches[0] : null;
      if (t && (Math.abs(t.clientX - s.startX) > 10 || Math.abs(t.clientY - s.startY) > 10)) return;
      if (termSelState.anchor && !termSelState.activeMode) {
        clearTermSelectionOverlay(true);
      }
      var ta = s.wrap.querySelector('.xterm-helper-textarea');
      if (ta && typeof ta.focus === 'function') {
        traceInput('terminal-focus', 'terminal-tap');
        try {
          ta.focus({ preventScroll: true });
        } catch (_) {
          try { ta.focus(); } catch (_) {}
        }
      }
    }, { capture: false, passive: true });

    document.body.addEventListener('touchcancel', function() {
      if (termLongPressTimer) {
        clearTimeout(termLongPressTimer);
        termLongPressTimer = 0;
      }
      termHoldTriggeredThisTouch = false;
      termTouchSession = null;
      stopTermMomentum();
    }, { capture: false, passive: true });
  }
})();

