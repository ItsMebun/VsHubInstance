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

  function minOpenSidebarWidthPx(vw) {
    var w = typeof vw === 'number' && vw > 0 ? vw : Math.max(240, window.innerWidth || 390);
    return Math.max(176, Math.min(200, w - 48));
  }

  function getWideSidebarWidthPx(vw) {
    var w = typeof vw === 'number' && vw > 0 ? vw : Math.max(240, window.innerWidth || 390);
    return Math.max(minOpenSidebarWidthPx(w), Math.round(w * 0.85));
  }

  function getHalfSidebarWidthPx(vw, orient) {
    var w = typeof vw === 'number' && vw > 0 ? vw : Math.max(240, window.innerWidth || 390);
    var o = orient || getOrientationKey();
    if (o === 'landscape') {
      var minLand = Math.min(w - 48, 200);
      var maxLand = Math.max(minLand, 380);
      return Math.max(minLand, Math.min(maxLand, Math.round(w * 0.38)));
    }
    var minPort = Math.min(w - 48, Math.max(160, Math.round(w * 0.45)));
    var maxPort = Math.max(minPort, Math.round(w * 0.56));
    return Math.max(minPort, Math.min(maxPort, Math.round(w * 0.50)));
  }

  function minSidebarWidth() {
    return minOpenSidebarWidthPx(window.innerWidth);
  }

  function maxSidebarWidth() {
    return getWideSidebarWidthPx(window.innerWidth);
  }

  function clampSidebarWidth(px) {
    return Math.max(minSidebarWidth(), Math.min(maxSidebarWidth(), Math.round(px)));
  }

  function getSidebarStorageKey(orient) {
    return SIDEBAR_STATE_KEY_PREFIX + getInstanceStorageScope() + '_' + (orient || getOrientationKey());
  }

  function getSavedSidebarPreset(orient) {
    try {
      var raw = window.localStorage.getItem(getSidebarStorageKey(orient));
      if (raw === 'wide' || raw === 'half') return raw;
    } catch (_) {}
    return 'half';
  }

  function saveSidebarPreset(orient, preset) {
    var normalized = preset === 'wide' ? 'wide' : 'half';
    try {
      window.localStorage.setItem(getSidebarStorageKey(orient), normalized);
    } catch (_) {}
  }

  function resolveSidebarWidthPx(orient) {
    var o = orient || getOrientationKey();
    var vw = Math.max(240, window.innerWidth || 390);
    var preset = getSavedSidebarPreset(o);
    return preset === 'wide' ? getWideSidebarWidthPx(vw) : getHalfSidebarWidthPx(vw, o);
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
  window.__vscodiumComputeSidebarWidth = function(vw, orient, preset) {
    return preset === 'wide' ? getWideSidebarWidthPx(vw) : getHalfSidebarWidthPx(vw, orient);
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
    scheduleSync(120);
    scheduleSync(450);
  }

  function syncOverlayWebviews(overrideWidth) {
    var contents = document.querySelectorAll('.webview-overlay-content');
    if (!contents || contents.length === 0) return;

    var wb = document.querySelector('.monaco-workbench');
    var sidebar = document.querySelector('.monaco-workbench .part.sidebar');
    var drawerMode = isDrawerMode();
    var isSidebarOpen = !!wb && !wb.classList.contains('nosidebar');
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
  }

  function createViewButtonIconSpan(meta) {
    var iconSpan = document.createElement('span');
    iconSpan.setAttribute('aria-hidden', 'true');
    if (meta.iconClass) {
      iconSpan.className = meta.iconClass;
    }
    if (meta.backgroundImage) iconSpan.style.backgroundImage = meta.backgroundImage;
    if (meta.webkitMaskImage) iconSpan.style.webkitMaskImage = meta.webkitMaskImage;
    if (meta.maskImage) iconSpan.style.maskImage = meta.maskImage;
    if (!iconSpan.classList.contains('codicon') &&
        !iconSpan.style.backgroundImage &&
        !iconSpan.style.maskImage &&
        !iconSpan.style.webkitMaskImage) {
      iconSpan.textContent = meta.fallbackText || '•';
    }
    return iconSpan;
  }

  function triggerNativeControl(targetEl, anchorEl) {
    if (!targetEl) return;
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
      var patchEls = [targetEl];
      if (targetEl.querySelectorAll) {
        var kids = targetEl.querySelectorAll('.menubar-menu-title, .action-label');
        for (var i = 0; i < kids.length; i++) patchEls.push(kids[i]);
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
      var isMenuBarBtn = targetEl.classList && targetEl.classList.contains('menubar-menu-button');
      if (isMenuBarBtn) {
        var cx = anchorEl ? Math.round(anchorEl.getBoundingClientRect().left + 12) : 16;
        var cy = anchorEl ? Math.round(anchorEl.getBoundingClientRect().top + 12) : 64;
        targetEl.dispatchEvent(new MouseEvent('mousedown', {
          bubbles: true, cancelable: true, view: window, button: 0, buttons: 1, clientX: cx, clientY: cy
        }));
        targetEl.dispatchEvent(new MouseEvent('mouseup', {
          bubbles: true, cancelable: true, view: window, button: 0, buttons: 0, clientX: cx, clientY: cy
        }));
      } else {
        targetEl.click();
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
        itemBtn.addEventListener('click', function(ev) {
          if (ev && ev.cancelable) ev.preventDefault();
          ev.stopPropagation();
          var anchor = overflowBtn || itemBtn;
          closeSidebarViewsOverflowMenu();
          try {
            if (meta && meta.clickTarget) {
              triggerNativeControl(meta.clickTarget, anchor);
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
    var vh = Math.max(240, window.innerHeight || 800);
    var leftPx = Math.max(8, Math.min(vw - 188, Math.round(rect.right - 176)));
    var topPx = Math.max(8, Math.min(vh - 80, Math.round(rect.bottom + 4)));
    menu.style.left = leftPx + 'px';
    menu.style.top = topPx + 'px';
  }

  function toggleSidebarViewsOverflowMenu(viewsStrip, overflowBtn) {
    var existingMenu = document.querySelector('[data-vsc-role="sidebar-views-overflow-menu"]');
    if (existingMenu) {
      closeSidebarViewsOverflowMenu();
      return;
    }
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
    positionSidebarViewsOverflowMenu(menu, overflowBtn);
    mountParent.appendChild(menu);
    if (overflowBtn) {
      overflowBtn.setAttribute('aria-expanded', 'true');
    }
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

  function closePaneHeaderOverflowMenu() {
    if (activePaneHeaderOverflowMenu) {
      try { activePaneHeaderOverflowMenu.remove(); } catch (_) {}
      activePaneHeaderOverflowMenu = null;
    }
  }

  function closePaneHeaderImportMenu() {
    if (activePaneHeaderImportMenu) {
      try { activePaneHeaderImportMenu.remove(); } catch (_) {}
      activePaneHeaderImportMenu = null;
    }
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
    if (activePaneHeaderImportMenu) {
      closePaneHeaderImportMenu();
      return;
    }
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
    filesBtn.addEventListener('click', function(ev) {
      if (ev && ev.cancelable) ev.preventDefault();
      ev.stopPropagation();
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
    folderBtn.addEventListener('click', function(ev) {
      if (ev && ev.cancelable) ev.preventDefault();
      ev.stopPropagation();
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
    activePaneHeaderImportMenu = menu;
  }

  function togglePaneHeaderOverflowMenu(overflowLi) {
    if (activePaneHeaderOverflowMenu) {
      closePaneHeaderOverflowMenu();
      return;
    }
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
        var srcBtn = srcItem.querySelector('a.action-label, button');
        if (!srcBtn) return;
        var btn = document.createElement('button');
        btn.type = 'button';
        btn.setAttribute('data-vsc-role', 'pane-header-overflow-item');
        var label = srcBtn.getAttribute('aria-label') || srcBtn.getAttribute('title') || srcBtn.textContent || 'Action';
        btn.textContent = label;

        var iconSpan = document.createElement('span');
        iconSpan.setAttribute('aria-hidden', 'true');
        if (srcBtn.className) iconSpan.className = srcBtn.className;
        btn.insertBefore(iconSpan, btn.firstChild);

        btn.addEventListener('click', function(ev) {
          if (ev && ev.cancelable) ev.preventDefault();
          ev.stopPropagation();
          closePaneHeaderOverflowMenu();
          try { triggerNativeControl(srcBtn, overflowLi); } catch (_) {}
          scheduleSync(60);
          scheduleSync(200);
        });
        menu.appendChild(btn);
      })(overflowedItems[i]);
    }

    (document.querySelector('.monaco-workbench') || document.body).appendChild(menu);
    activePaneHeaderOverflowMenu = menu;
  }

  function ensureImportFileAction(actionsUl) {
    if (!actionsUl || actionsUl.querySelector('[data-vsc-role="import-action-item"]')) return;
    var isExplorer = !!actionsUl.querySelector('.codicon-new-file, .codicon-new-folder, [aria-label*="New File"], [aria-label*="New Folder"]');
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
    importSvg.style.display = 'block';
    importSvg.style.pointerEvents = 'none';
    var p1 = document.createElementNS(svgNs, 'path');
    p1.setAttribute('d', 'M7.646 1.146a.5.5 0 0 1 .708 0l3 3a.5.5 0 0 1-.708.708L8.5 2.707V10.5a.5.5 0 0 1-1 0V2.707L5.354 4.854a.5.5 0 1 1-.708-.708l3-3z');
    var p2 = document.createElementNS(svgNs, 'path');
    p2.setAttribute('d', 'M.5 9.9a.5.5 0 0 1 .5.5v2.5a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-2.5a.5.5 0 0 1 1 0v2.5a2 2 0 0 1-2 2H2a2 2 0 0 1-2-2v-2.5a.5.5 0 0 1 .5-.5z');
    importSvg.appendChild(p1);
    importSvg.appendChild(p2);
    importBtn.appendChild(importSvg);

    importBtn.addEventListener('click', function(e) {
      if (e && e.cancelable) e.preventDefault();
      e.stopPropagation();
      togglePaneHeaderImportMenu(importBtn);
    });

    var newFolderEl = actionsUl.querySelector('.codicon-new-folder, [aria-label*="New Folder"]');
    var anchorLi = newFolderEl ? newFolderEl.closest('.action-item') : null;
    if (anchorLi && anchorLi.nextSibling) {
      actionsUl.insertBefore(importLi, anchorLi.nextSibling);
    } else {
      actionsUl.appendChild(importLi);
    }
  }

  function layoutPaneHeaderActionsOverflow(paneHeader, overrideWidth) {
    if (!paneHeader || !paneHeader.isConnected) return;
    var actionsUl = paneHeader.querySelector('.actions .actions-container');
    if (!actionsUl) return;
    ensureImportFileAction(actionsUl);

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
      moreBtn.addEventListener('click', function(e) {
        if (e && e.cancelable) e.preventDefault();
        e.stopPropagation();
        togglePaneHeaderOverflowMenu(overflowLi);
      });
      overflowLi.appendChild(moreBtn);
      actionsUl.appendChild(overflowLi);
    } else {
      var existingMoreBtn = overflowLi.querySelector('.action-label');
      if (existingMoreBtn && existingMoreBtn.textContent) {
        existingMoreBtn.textContent = '';
      }
    }

    var items = actionsUl.querySelectorAll('.action-item:not([data-vsc-role="pane-header-overflow"])');
    var itemWidths = [];
    var totalW = 0;
    for (var i = 0; i < items.length; i++) {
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
        items[k].style.display = 'none';
        items[k].setAttribute('data-vsc-overflowed', 'true');
      } else {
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

  function collectSidebarSourceControls() {
    var entries = [];
    var seenClickTargets = [];
    var addedAppMenu = false;

    function isMenuButtonHidden(el) {
      if (!el) return true;
      if (el.hidden || el.getAttribute('aria-hidden') === 'true') return true;
      if (el.style && (el.style.display === 'none' || el.style.visibility === 'hidden')) return true;
      try {
        var cs = window.getComputedStyle ? window.getComputedStyle(el) : null;
        if (cs && cs.display === 'none') return true;
      } catch (_) {}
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
        entries.push({
          clickTarget: el,
          title: isCompactToggle ? 'Application Menu' : label,
          active: el.getAttribute('aria-expanded') === 'true',
          iconClass: normalizedIconCls,
          backgroundImage: rawIconChild.style ? rawIconChild.style.backgroundImage : '',
          webkitMaskImage: rawIconChild.style ? rawIconChild.style.webkitMaskImage : '',
          maskImage: rawIconChild.style ? rawIconChild.style.maskImage : '',
          fallbackText: '\u2261'
        });
      }
    }

    addMenuBarButtons('.part.activitybar .menubar .menubar-menu-button, .part.sidebar > .header-or-footer .menubar .menubar-menu-button');

    var actionSelectors = [
      '.part.activitybar .composite-bar .monaco-action-bar .action-item',
      '.part.activitybar .monaco-action-bar .action-item',
      '.part.sidebar > .header-or-footer .composite-bar .monaco-action-bar .action-item',
      '.part.sidebar > .header-or-footer .monaco-action-bar .action-item',
      '.part.sidebar > .composite.title > .composite-bar-container .monaco-action-bar .action-item'
    ];
    for (var s = 0; s < actionSelectors.length; s++) {
      var items = document.querySelectorAll(actionSelectors[s]);
      for (var i = 0; i < items.length; i++) {
        var item = items[i];
        if (!item || !item.querySelector) continue;
        var labelEl = item.querySelector('.action-label');
        if (!labelEl || seenClickTargets.indexOf(labelEl) !== -1) continue;
        if (labelEl.classList && labelEl.classList.contains('separator')) continue;
        if (item.classList && item.classList.contains('disabled') && !labelEl.getAttribute('aria-label')) continue;
        var titleText = labelEl.getAttribute('aria-label') || labelEl.getAttribute('title') || labelEl.textContent || ('View ' + (entries.length + 1));
        if ((labelEl.classList && (labelEl.classList.contains('codicon-more') || labelEl.classList.contains('codicon-ellipsis') || labelEl.classList.contains('codicon-toolbar-more'))) ||
            /additional\s+views|more\s+actions|views\s+and\s+more|^more\.{0,3}$/i.test(titleText.trim())) {
          continue;
        }
        seenClickTargets.push(labelEl);
        var isActive = (item.classList && item.classList.contains('checked')) ||
          labelEl.getAttribute('aria-checked') === 'true' ||
          labelEl.getAttribute('aria-selected') === 'true';
        entries.push({
          clickTarget: labelEl,
          title: titleText,
          active: isActive,
          iconClass: labelEl.className || '',
          backgroundImage: labelEl.style ? labelEl.style.backgroundImage : '',
          webkitMaskImage: labelEl.style ? labelEl.style.webkitMaskImage : '',
          maskImage: labelEl.style ? labelEl.style.maskImage : '',
          fallbackText: titleText.trim().slice(0, 2).toUpperCase()
        });
      }
    }
    return entries;
  }

  function getSidebarSourceSignature(entries) {
    var parts = [];
    for (var i = 0; i < entries.length; i++) {
      parts.push(entries[i].title + ':' + (entries[i].active ? '1' : '0'));
    }
    return parts.join('|');
  }

  function syncCustomSidebarViews(viewsStrip, overrideWidth, precollectedEntries) {
    if (!viewsStrip) return;
    var entries = precollectedEntries || collectSidebarSourceControls();
    viewsStrip.__vscSourceSig = getSidebarSourceSignature(entries);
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
        btn.addEventListener('click', function(e) {
          if (e && e.cancelable) e.preventDefault();
          e.stopPropagation();
          closeSidebarViewsOverflowMenu();
          try { triggerNativeControl(meta.clickTarget, btn); } catch (_) {}
          scheduleSync(40);
          scheduleSync(180);
          scheduleSync(420);
        });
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
    overflowBtn.addEventListener('click', function(e) {
      if (e && e.cancelable) e.preventDefault();
      e.stopPropagation();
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
      widthBtn.setAttribute('aria-label', 'Toggle sidebar half or wide width');
      widthBtn.textContent = '50%';
      widthBtn.addEventListener('click', function(e) {
        if (e && e.cancelable) e.preventDefault();
        e.stopPropagation();
        var orient = getOrientationKey();
        var nextPreset = getSavedSidebarPreset(orient) === 'wide' ? 'half' : 'wide';
        saveSidebarPreset(orient, nextPreset);
        var nextW = resolveSidebarWidthPx(orient);
        applySidebarWidthPx(nextW);
        forceLayoutRecompute();
        traceInput('sidebar-snap', 'custom-bar-toggle', { preset: nextPreset, width: nextW, orient: orient });
      });

      var closeBtn = document.createElement('button');
      closeBtn.type = 'button';
      closeBtn.setAttribute('data-vsc-role', 'sidebar-close-btn');
      closeBtn.setAttribute('aria-label', 'Close custom sidebar');
      closeBtn.textContent = '\u2715';
      closeBtn.addEventListener('click', function(e) {
        if (e && e.cancelable) e.preventDefault();
        e.stopPropagation();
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
      customTitleNode.textContent = titleNode.textContent.trim();
    }
    var actionsRowNode = existingBar.querySelector('[data-vsc-role="sidebar-custom-actions"]');
    var widthToggleNode = actionsRowNode ? actionsRowNode.querySelector('[data-vsc-role="sidebar-width-toggle"]') : null;
    if (actionsRowNode) {
      var oldProxied = actionsRowNode.querySelectorAll('[data-vsc-role="sidebar-proxied-action"]');
      for (var pIdx = 0; pIdx < oldProxied.length; pIdx++) {
        oldProxied[pIdx].remove();
      }
      var titleActionItems = sidebar.querySelectorAll(':scope > .composite.title .title-actions .action-item');
      var visibleTitleActions = [];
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
        visibleTitleActions.push({ item: aItem, label: aLabel });
      }
      if (visibleTitleActions.length <= 2) {
        for (var vIdx = 0; vIdx < visibleTitleActions.length; vIdx++) {
          (function(srcLabel) {
            var pBtn = document.createElement('button');
            pBtn.type = 'button';
            pBtn.setAttribute('data-vsc-role', 'sidebar-proxied-action');
            var pTitle = srcLabel.getAttribute('aria-label') || srcLabel.getAttribute('title') || srcLabel.textContent || 'Action';
            pBtn.setAttribute('aria-label', pTitle);
            pBtn.setAttribute('title', pTitle);
            var pSpan = document.createElement('span');
            pSpan.setAttribute('aria-hidden', 'true');
            if (srcLabel.className) {
              pSpan.className = srcLabel.className;
            }
            if (!pSpan.classList.contains('codicon')) {
              pSpan.textContent = pTitle.trim().slice(0, 2);
            }
            pBtn.appendChild(pSpan);
            pBtn.addEventListener('click', function(ev) {
              if (ev && ev.cancelable) ev.preventDefault();
              ev.stopPropagation();
              try { triggerNativeControl(srcLabel, pBtn); } catch (_) {}
              scheduleSync(60);
              scheduleSync(220);
            });
            if (widthToggleNode) {
              actionsRowNode.insertBefore(pBtn, widthToggleNode);
            } else {
              actionsRowNode.appendChild(pBtn);
            }
          })(visibleTitleActions[vIdx].label);
        }
        sidebar.setAttribute('data-vsc-hide-title', 'true');
      } else {
        sidebar.removeAttribute('data-vsc-hide-title');
      }
    }
    var viewsNode = existingBar.querySelector('[data-vsc-role="sidebar-views"]');
    if (viewsNode) {
      syncCustomSidebarViews(viewsNode);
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

    var widthBtn = document.querySelector('[data-vsc-role="sidebar-width-toggle"]');
    if (widthBtn) {
      var vwNow = Math.max(240, window.innerWidth || 390);
      var pct = Math.max(20, Math.min(90, Math.round((measuredWidth / vwNow) * 100)));
      widthBtn.textContent = pct + '%';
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
        saveSidebarPreset(getOrientationKey(), 'half');
        openSidebarDrawer('edge-tab-tap');
      });
    }
    if (edgeTab.parentElement !== mountParent) {
      mountParent.appendChild(edgeTab);
    }
    ensureCustomSidebarChrome();
    observeSidebar();
  }

  /* Fix outside-tap dismissal on VS Code context menus / dropdowns / action widgets without fallthrough */
  var MENU_POPUP_SELECTOR = '.monaco-menu, .monaco-submenu, .action-widget, .monaco-select-box-dropdown-container';

  function isElementVisiblyShown(el) {
    if (!el || !el.isConnected) return false;
    if (el.hidden || el.getAttribute && el.getAttribute('aria-hidden') === 'true') return false;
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
    var popups = view.querySelectorAll(MENU_POPUP_SELECTOR);
    for (var i = 0; i < popups.length; i++) {
      var p = popups[i];
      if (!isElementVisiblyShown(p)) continue;
      if (p.classList && p.classList.contains('monaco-select-box-dropdown-container')) {
        if (!p.classList.contains('visible') && (!p.style || p.style.display === 'none')) {
          // Wait: allow visible SelectBox popups even if inline display wasn't set, only skip explicitly hidden non-visible ones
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
    if (isEventPathMatching(ev, MENU_POPUP_SELECTOR + ', .action-menu-item')) {
      return true;
    }
    var deepTarget = getDeepEventTarget(ev) || target;
    if (!deepTarget || !deepTarget.closest) return false;
    return !!deepTarget.closest(MENU_POPUP_SELECTOR + ', .action-menu-item');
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
        var block = view.querySelector('.context-view-block');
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

          block.addEventListener('touchstart', function(e) {
            if (e.cancelable) e.preventDefault();
            e.stopPropagation();
          }, { passive: false });
          block.addEventListener('touchmove', function(e) {
            if (e.cancelable) e.preventDefault();
            e.stopPropagation();
          }, { passive: false });
          block.addEventListener('touchend', function(e) {
            if (e.cancelable) e.preventDefault();
            e.stopPropagation();
            dismissContextView('context-block-touchend', view);
          }, { passive: false });
          block.addEventListener('touchcancel', function(e) {
            e.stopPropagation();
          }, { passive: true });
          block.addEventListener('pointerdown', function(e) {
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
            if (e.cancelable) e.preventDefault();
            e.stopPropagation();
            dismissContextView('context-block-mousedown', view);
          }, { passive: false });
          block.addEventListener('click', function(e) {
            if (e.cancelable) e.preventDefault();
            e.stopPropagation();
          }, { passive: false });
        }

        if (!view.__vscTouchDispatchWired) {
          view.__vscTouchDispatchWired = true;
          view.addEventListener('touchstart', function(ev) {
            if (!view.__vscOpenedAt) view.__vscOpenedAt = Date.now();
            var t = (ev.touches && ev.touches[0]) ? ev.touches[0] : null;
            view.__vscMenuTouch = t ? { x: t.clientX, y: t.clientY } : null;
          }, { capture: true, passive: true });

          view.addEventListener('touchend', function(ev) {
            var deepTarget = getDeepEventTarget(ev);
            if (!deepTarget) return;
            var t = (ev.changedTouches && ev.changedTouches[0]) ? ev.changedTouches[0] : null;
            var startPos = view.__vscMenuTouch;
            view.__vscMenuTouch = null;
            if (startPos && t) {
              if (Math.abs(t.clientX - startPos.x) > 12 || Math.abs(t.clientY - startPos.y) > 12) {
                return;
              }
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
              (item.getAttribute && item.getAttribute('aria-haspopup') === 'true');

            if (ev.cancelable) ev.preventDefault();
            ev.stopPropagation();

            var rect = dispatchTarget.getBoundingClientRect ? dispatchTarget.getBoundingClientRect() : null;
            var cx = t ? t.clientX : (rect ? rect.left + rect.width / 2 : 0);
            var cy = t ? t.clientY : (rect ? rect.top + rect.height / 2 : 0);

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
                if (!isSubmenu) {
                  setTimeout(function() {
                    var stillOpen = findOpenContextViews().indexOf(view) !== -1;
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
        btn.addEventListener('click', function(e) {
          e.preventDefault();
          e.stopPropagation();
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
        });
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
    }

    ensureTerminalBodyListeners();
    updateHandlePosition();
    layoutAllPaneHeaderActionsOverflow();
    wireContextViewBlocks();
    attachAllTouchScrollbars();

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
  }, { once: true });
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
    if (!e.touches || e.touches.length !== 1) return;
    var t = e.touches[0];
    var target = getDeepEventTarget(e);
    dismissStaleHoverTooltips(target, e);
    if (target && (!target.closest || (!target.closest('[data-vsc-role="sidebar-views-overflow-menu"]') && !target.closest('[data-vsc-role="sidebar-views-overflow"]')))) {
      closeSidebarViewsOverflowMenu();
    }
    if (target && (!target.closest || (!target.closest('[data-vsc-role="pane-header-overflow-menu"]') && !target.closest('[data-vsc-role="pane-header-overflow"]') && !target.closest('[data-vsc-role="import-action-item"]')))) {
      closePaneHeaderOverflowMenu();
      closePaneHeaderImportMenu();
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
    } else if (isClosed && (edgeTabEl || t.clientX <= 24)) {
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
      if (Math.abs(stripDeltaX) > 6) {
        activeStrip.__vscStripDragged = true;
      }
      var overflow = activeStrip.scrollWidth - activeStrip.clientWidth;
      if (overflow > 0) {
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
    var vw = Math.max(240, window.innerWidth);
    var minW = minOpenSidebarWidthPx(vw);
    var maxW = getWideSidebarWidthPx(vw);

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

  function endTouch(e) {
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
      var vw = Math.max(240, window.innerWidth);
      var orient = getOrientationKey();
      var halfW = getHalfSidebarWidthPx(vw, orient);
      var wideW = getWideSidebarWidthPx(vw);
      var closeThreshold = Math.min(140, Math.round(halfW * 0.62));
      var wideThreshold = Math.round((halfW + wideW) * 0.55);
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
          var finalW = s.curW;
          if (finalW < closeThreshold || (vx < -0.45 && dx < -32)) {
            closeSidebarDrawer('rail-drag');
          } else if (finalW >= wideThreshold || (vx > 0.35 && finalW > halfW + 24)) {
            saveSidebarPreset(orient, 'wide');
            applySidebarWidthPx(wideW);
            forceLayoutRecompute();
            traceInput('sidebar-snap', 'rail-drag-wide', { width: wideW, orient: orient });
          } else {
            saveSidebarPreset(orient, 'half');
            applySidebarWidthPx(halfW);
            forceLayoutRecompute();
            traceInput('sidebar-snap', 'rail-drag-half', { width: halfW, orient: orient });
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
          saveSidebarPreset(orient, 'half');
          openSidebarDrawer('edge-tab-tap');
        }
      }
    } else if (e && e.type === 'touchend' && hadOpenContextMenuAtTouchStart) {
      // Belt-and-suspenders outside-tap menu dismissal fallback if menu sits inside a container
      // not covered by a wired .context-view-block.
      var openMenus = findOpenContextViews();
      var deepTarget = getDeepEventTarget(e);
      if (openMenus.length > 0 && !isTargetInsideMenuPopup(deepTarget, e) &&
          !isEventPathMatching(e, '.context-view-block, .monaco-dropdown.active') &&
          !(deepTarget && deepTarget.closest && (deepTarget.closest('.context-view-block') || deepTarget.closest('.monaco-dropdown.active')))) {
        dismissContextView('outside-tap-fallback', openMenus[0]);
      }
    }
    hadOpenContextMenuAtTouchStart = false;
    scheduleContextViewWire();
    scheduleSync(120);
  }
  window.addEventListener('touchend', endTouch, { capture: false, passive: true });
  window.addEventListener('touchcancel', endTouch, { capture: false, passive: true });

  // Terminal touch handling on document.body (fires BEFORE xterm Gesture's stopPropagation on document):
  // 1) Vertical swipe outside .xterm-screen scrolls .xterm-scrollable-element via WheelEvent
  // 2) Clean single tap inside .terminal-wrapper focuses .xterm-helper-textarea so soft IME opens reliably
  var termTouchSession = null;
  var bodyHadOpenMenuAtTouchStart = false;

  function ensureTerminalBodyListeners() {
    if (!document.body || document.body.__vscTermTouchWired) return;
    document.body.__vscTermTouchWired = true;

    document.body.addEventListener('touchstart', function(e) {
      bodyHadOpenMenuAtTouchStart = findOpenContextViews().length > 0;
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
        termTouchSession = null;
        return;
      }
      var t = e.touches[0];
      termTouchSession = {
        wrap: termWrap,
        startX: t.clientX,
        startY: t.clientY,
        lastY: t.clientY,
        moved: false,
        isOnScreen: !!target.closest('.xterm-screen')
      };
    }, { capture: false, passive: true });

    document.body.addEventListener('touchmove', function(e) {
      if (!termTouchSession || !e.touches || e.touches.length !== 1) return;
      var t = e.touches[0];
      if (Math.abs(t.clientX - termTouchSession.startX) > 10 || Math.abs(t.clientY - termTouchSession.startY) > 10) {
        termTouchSession.moved = true;
      }
      if (!termTouchSession.isOnScreen) {
        var stepY = termTouchSession.lastY - t.clientY;
        termTouchSession.lastY = t.clientY;
        if (Math.abs(stepY) >= 1) {
          var wheelTarget = termTouchSession.wrap.querySelector('.xterm-screen') ||
            termTouchSession.wrap.querySelector('.xterm-scrollable-element');
          if (wheelTarget) {
            try {
              wheelTarget.dispatchEvent(new WheelEvent('wheel', {
                deltaY: stepY * 1.5,
                deltaMode: 0,
                bubbles: true,
                cancelable: true
              }));
            } catch (_) {}
          }
          var sbEl = termTouchSession.wrap.querySelector('.xterm-scrollable-element');
          if (sbEl && sbEl.__vscTouchSbEntry) {
            showTouchScrollbarBriefly(sbEl.__vscTouchSbEntry);
          }
        }
      }
    }, { capture: false, passive: true });

    document.body.addEventListener('touchend', function(e) {
      var s = termTouchSession;
      termTouchSession = null;
      if (!s || s.moved || dragSession || bodyHadOpenMenuAtTouchStart || hadOpenContextMenuAtTouchStart) return;
      if (findOpenContextViews().length > 0) return;
      var t = (e.changedTouches && e.changedTouches[0]) ? e.changedTouches[0] : null;
      if (t && (Math.abs(t.clientX - s.startX) > 10 || Math.abs(t.clientY - s.startY) > 10)) return;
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
      termTouchSession = null;
    }, { capture: false, passive: true });
  }
})();
