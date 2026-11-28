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

  function syncCustomSidebarViews(viewsStrip) {
    if (!viewsStrip) return;
    var items = document.querySelectorAll('.part.activitybar .monaco-action-bar .action-item');
    viewsStrip.textContent = '';
    for (var i = 0; i < items.length; i++) {
      var item = items[i];
      if (!item || !item.querySelector) continue;
      var labelEl = item.querySelector('.action-label');
      if (!labelEl) continue;
      if (labelEl.classList && labelEl.classList.contains('separator')) continue;
      if (item.classList && item.classList.contains('disabled') && !labelEl.getAttribute('aria-label')) continue;

      var btn = document.createElement('button');
      btn.type = 'button';
      btn.setAttribute('data-vsc-role', 'sidebar-view-btn');
      var titleText = labelEl.getAttribute('aria-label') || labelEl.getAttribute('title') || labelEl.textContent || ('View ' + (i + 1));
      btn.setAttribute('aria-label', titleText);
      btn.setAttribute('title', titleText);

      var isActive = (item.classList && item.classList.contains('checked')) ||
        labelEl.getAttribute('aria-checked') === 'true' ||
        labelEl.getAttribute('aria-selected') === 'true';
      if (isActive) {
        btn.setAttribute('data-vsc-active', 'true');
      }

      var iconSpan = document.createElement('span');
      iconSpan.setAttribute('aria-hidden', 'true');
      if (labelEl.className) {
        iconSpan.className = labelEl.className;
      }
      if (labelEl.style) {
        if (labelEl.style.backgroundImage) iconSpan.style.backgroundImage = labelEl.style.backgroundImage;
        if (labelEl.style.webkitMaskImage) iconSpan.style.webkitMaskImage = labelEl.style.webkitMaskImage;
        if (labelEl.style.maskImage) iconSpan.style.maskImage = labelEl.style.maskImage;
      }
      if (!iconSpan.classList.contains('codicon') && !iconSpan.style.backgroundImage && !iconSpan.style.maskImage && !iconSpan.style.webkitMaskImage) {
        iconSpan.textContent = titleText.trim().slice(0, 2).toUpperCase();
      }
      btn.appendChild(iconSpan);

      (function(srcLabel) {
        btn.addEventListener('click', function(e) {
          if (e && e.cancelable) e.preventDefault();
          e.stopPropagation();
          try { srcLabel.click(); } catch (_) {}
          scheduleSync(40);
          scheduleSync(180);
          scheduleSync(420);
        });
      })(labelEl);
      viewsStrip.appendChild(btn);
    }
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
        try {
          var aCs = window.getComputedStyle ? window.getComputedStyle(aItem) : null;
          if (aCs && (aCs.display === 'none' || aCs.visibility === 'hidden')) continue;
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
              try { srcLabel.click(); } catch (_) {}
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
        updateHandlePosition();
        syncAllTouchScrollbars();
        var w = entries && entries[0] && entries[0].contentRect ? entries[0].contentRect.width : sidebar.getBoundingClientRect().width;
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

    syncOverlayWebviews(overrideWidth);
  }

  function ensureDrawerChrome() {
    if (!document.body) return;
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
      document.body.appendChild(handle);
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
      document.body.appendChild(edgeTab);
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

  function isTargetInsideMenuPopup(target) {
    if (!target || !target.closest) return false;
    return !!target.closest(MENU_POPUP_SELECTOR);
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

  function wireContextViewBlocks() {
    var openViews = findOpenContextViews();
    for (var i = 0; i < openViews.length; i++) {
      (function(view) {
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
        if (block.__vscDismissWired) return;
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
  window.addEventListener('mousedown', function() {
    wireContextViewBlocks();
  }, { capture: false, passive: true });
  window.addEventListener('pointerup', function() {
    scheduleContextViewWire();
  }, { capture: false, passive: true });
  window.addEventListener('click', function() {
    scheduleContextViewWire();
    scheduleSync(120);
  }, { capture: false, passive: true });
  window.addEventListener('keyup', function() {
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

  function dismissStaleHoverTooltips(target) {
    try {
      if (target && target.closest && target.closest('.monaco-hover')) return;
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
    var target = e.target;
    dismissStaleHoverTooltips(target);

    activeStrip = (target && target.closest)
      ? target.closest('.part.statusbar > .right-items')
      : null;
    if (activeStrip) {
      stripStartX = t.clientX;
      stripStartLeft = activeStrip.scrollLeft;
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
      var overflow = activeStrip.scrollWidth - activeStrip.clientWidth;
      if (overflow > 0) {
        activeStrip.scrollLeft = Math.max(-overflow, Math.min(overflow, stripStartLeft - (t.clientX - stripStartX)));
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
    activeStrip = null;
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
      if (openMenus.length > 0 && !isTargetInsideMenuPopup(e.target) &&
          !(e.target && e.target.closest && (e.target.closest('.context-view-block') || e.target.closest('.monaco-dropdown.active')))) {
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
