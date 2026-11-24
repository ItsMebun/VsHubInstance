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

  var SIDEBAR_PCT_KEY_PREFIX = 'vscodium_sidebar_pct_';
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

  function minSidebarWidth() {
    return Math.max(120, Math.min(180, Math.round(window.innerWidth * 0.45)));
  }

  function maxSidebarWidth() {
    return Math.max(minSidebarWidth(), window.innerWidth);
  }

  function clampSidebarWidth(px) {
    return Math.max(minSidebarWidth(), Math.min(maxSidebarWidth(), Math.round(px)));
  }

  function getSavedSidebarPct(orient) {
    try {
      var raw = window.localStorage.getItem(SIDEBAR_PCT_KEY_PREFIX + orient);
      var parsed = parseInt(raw, 10);
      if (parsed === 60 || parsed === 100 || (parsed >= 35 && parsed <= 100)) {
        return parsed;
      }
    } catch (_) {}
    return 60;
  }

  function saveSidebarPct(orient, pct) {
    try {
      window.localStorage.setItem(SIDEBAR_PCT_KEY_PREFIX + orient, String(pct));
    } catch (_) {}
  }

  function resolveSidebarWidthPx(orient) {
    var pct = getSavedSidebarPct(orient || getOrientationKey());
    return clampSidebarWidth(Math.round((window.innerWidth * pct) / 100));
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
    var wb = document.querySelector('.monaco-workbench');
    if (wb && !wb.classList.contains('nosidebar')) {
      pendingSidebarReason = reason || 'api-close';
      toggleSidebarVisibility(pendingSidebarReason);
    }
    forceLayoutRecompute();
  }

  function openSidebarDrawer(reason) {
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
      applySidebarWidthPx(resolveSidebarWidthPx(getOrientationKey()));
      syncMobileUi();
      try {
        window.dispatchEvent(new Event('resize'));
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

  var sidebarObserver = null;
  function observeSidebar() {
    if (typeof ResizeObserver === 'undefined') return;
    var sidebar = document.querySelector('.monaco-workbench .part.sidebar');
    if (sidebar && !sidebarObserver) {
      sidebarObserver = new ResizeObserver(function() {
        updateHandlePosition();
        syncAllTouchScrollbars();
      });
      sidebarObserver.observe(sidebar);
    }
  }

  function updateHandlePosition(overrideWidth) {
    var handle = document.querySelector('[data-vsc-role="sidebar-handle"]');
    if (!handle) return;
    var wb = document.querySelector('.monaco-workbench');
    var drawerOpen = isDrawerMode() && !!wb && !wb.classList.contains('nosidebar');
    if (!drawerOpen) {
      handle.style.display = 'none';
      return;
    }
    handle.style.display = 'flex';

    var targetRight;
    if (typeof overrideWidth === 'number') {
      targetRight = overrideWidth;
    } else {
      var sidebar = document.querySelector('.monaco-workbench .part.sidebar');
      if (sidebar) {
        var sRect = sidebar.getBoundingClientRect();
        targetRight = sRect.width > 20 ? sRect.right : resolveSidebarWidthPx(getOrientationKey());
      } else {
        targetRight = resolveSidebarWidthPx(getOrientationKey());
      }
    }
    var maxLeft = Math.max(0, window.innerWidth - 30);
    var leftPx = Math.max(0, Math.min(maxLeft, Math.round(targetRight - 15)));
    handle.style.left = leftPx + 'px';
  }

  function ensureDrawerChrome() {
    if (!document.body) return;
    var handle = document.querySelector('[data-vsc-role="sidebar-handle"]');
    if (!handle) {
      handle = document.createElement('button');
      handle.type = 'button';
      handle.setAttribute('data-vsc-role', 'sidebar-handle');
      handle.setAttribute('aria-label', 'Resize or Close Side Bar');
      var grip = document.createElement('span');
      grip.setAttribute('data-vsc-role', 'sidebar-grip');
      grip.setAttribute('aria-hidden', 'true');
      handle.appendChild(grip);
      document.body.appendChild(handle);
    }
    observeSidebar();
  }

  /* Fix outside-tap dismissal on VS Code context menus / dropdowns / action widgets without fallthrough */
  var MENU_POPUP_SELECTOR = '.monaco-menu, .monaco-submenu, .action-widget, .monaco-select-box-dropdown-container';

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
        if (v.querySelector(MENU_POPUP_SELECTOR)) {
          seen.push(v);
          result.push(v);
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
      var active = document.activeElement;
      if (view && view.getRootNode) {
        var root = view.getRootNode();
        if (root && root.activeElement && root.activeElement.blur) {
          root.activeElement.blur();
        }
      }
      if (active && active !== document.body && active.blur) {
        active.blur();
      }
    } catch (_) {}

    try {
      if (document.body) {
        document.body.dispatchEvent(new MouseEvent('mousedown', {
          bubbles: true,
          cancelable: true,
          view: window,
          button: 0,
          buttons: 1
        }));
        document.body.dispatchEvent(new MouseEvent('mouseup', {
          bubbles: true,
          cancelable: true,
          view: window,
          button: 0,
          buttons: 0
        }));
      }
    } catch (_) {}

    // If non-JFi context view (e.g. SelectBox dropdown / ActionWidget) remains open after outside mousedown,
    // send targeted Escape keydown ONLY while that view is still open.
    setTimeout(function() {
      var openNow = findOpenContextViews();
      var stillOpen = view ? (openNow.indexOf(view) !== -1) : (openNow.length > 0);
      if (!stillOpen) return;
      var targetView = view || openNow[0];
      var popup = targetView.querySelector(MENU_POPUP_SELECTOR) || targetView;
      traceInput('menu-dismiss-escape-fallback', reason || 'outside-tap', { classes: targetView.className });
      try {
        popup.dispatchEvent(new KeyboardEvent('keydown', {
          key: 'Escape',
          code: 'Escape',
          keyCode: 27,
          which: 27,
          bubbles: true,
          cancelable: true
        }));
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

  function ensureBannerToggle() {
    var banners = document.querySelectorAll('.editor-banner');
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
        });
      })(banner, toggle);
      var actionsBar = banner.querySelector('.monaco-action-bar');
      if (actionsBar && actionsBar.parentNode === banner) {
        banner.insertBefore(toggle, actionsBar);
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

  /* Custom Right-Edge Touch Scrollbars (Editor, Explorer, Extensions, Settings, Keybindings — Portrait + Landscape) */
  var TARGET_SCROLLABLE_SELECTOR = [
    '.monaco-editor .monaco-scrollable-element',
    '.explorer-folders-view .monaco-scrollable-element',
    '.part.sidebar .pane-body .monaco-scrollable-element',
    '.extensions-list .monaco-scrollable-element',
    '.settings-editor .settings-tree-container .monaco-scrollable-element',
    '.keybindings-editor .monaco-table .monaco-scrollable-element',
    '.profiles-editor .monaco-list .monaco-scrollable-element'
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

  function isTargetScrollable(el) {
    if (!el || !el.isConnected) return false;
    if (el.closest('.minimap') || el.closest('.suggest-widget')) return false;
    var rect = el.getBoundingClientRect();
    if (rect.width < 40 || rect.height < 60) return false;
    return !!findDirectChild(el, '.scrollbar.vertical');
  }

  function updateTouchScrollbarGeometry(entry) {
    var scrollable = entry.scrollable;
    var overlay = entry.overlay;
    var thumb = entry.thumb;
    if (!scrollable.isConnected || !overlay.isConnected) return;

    var vBar = findDirectChild(scrollable, '.scrollbar.vertical');
    var slider = vBar ? vBar.querySelector('.slider') : null;
    if (!vBar || !slider) {
      overlay.style.display = 'none';
      return;
    }

    var trackHeight = overlay.clientHeight || scrollable.clientHeight;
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

    scrollable.setAttribute('data-vsc-has-touch-sb', 'true');
    var overlay = document.createElement('div');
    overlay.setAttribute('data-vsc-role', 'touch-scrollbar');
    overlay.setAttribute('data-vsc-visible', 'false');
    overlay.setAttribute('data-vsc-active', 'false');
    overlay.setAttribute('aria-hidden', 'true');

    var thumb = document.createElement('div');
    thumb.setAttribute('data-vsc-role', 'touch-thumb');
    overlay.appendChild(thumb);
    scrollable.appendChild(overlay);

    var entry = {
      scrollable: scrollable,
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
    scrollable.addEventListener('scroll', revealHandler, { capture: true, passive: true });
    scrollable.addEventListener('wheel', revealHandler, { passive: true });
    scrollable.addEventListener('touchstart', revealHandler, { passive: true });
    scrollable.addEventListener('touchmove', revealHandler, { passive: true });

    var startDrag = function(clientX, clientY, e) {
      if (e && e.cancelable) e.preventDefault();
      if (e) e.stopPropagation();

      if (entry.hideTimer) clearTimeout(entry.hideTimer);
      overlay.setAttribute('data-vsc-active', 'true');
      overlay.setAttribute('data-vsc-visible', 'true');
      updateTouchScrollbarGeometry(entry);

      var vBar = findDirectChild(scrollable, '.scrollbar.vertical');
      var slider = vBar ? vBar.querySelector('.slider') : null;
      if (!vBar || !slider) return;

      var sRect = slider.getBoundingClientRect();
      var vRect = vBar.getBoundingClientRect();
      var anchorX = sRect.width > 0 ? (sRect.left + sRect.width / 2) : (vRect.left + vRect.width / 2);

      // If touch landed outside the current slider thumb, jump to tapped track location first
      if (sRect.height > 0 && (clientY < sRect.top || clientY > sRect.bottom)) {
        try {
          var relX = Math.max(0, anchorX - vRect.left);
          var relY = Math.max(0, Math.min(vRect.height, clientY - vRect.top));
          vBar.dispatchEvent(makeSyntheticPointerEvent('pointerdown', anchorX, clientY, relX, relY));
          window.dispatchEvent(makeSyntheticPointerEvent('pointerup', anchorX, clientY));
        } catch (_) {}
      }

      sRect = slider.getBoundingClientRect();
      var startSliderY = sRect.height > 0 ? Math.max(sRect.top + 1, Math.min(sRect.bottom - 1, clientY)) : clientY;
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
      if (!entry.scrollable.isConnected || !entry.overlay.isConnected) {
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

    if (root) {
      root.setAttribute('data-vsc-drawer-open', drawerOpen ? 'true' : 'false');
      if (!root.style.getPropertyValue('--vsc-sidebar-w')) {
        applySidebarWidthPx(resolveSidebarWidthPx(getOrientationKey()));
      }
      var tb = document.querySelector('.monaco-workbench .part.titlebar');
      var sb = document.querySelector('.monaco-workbench .part.statusbar');
      var topPx = tb ? Math.max(0, Math.round(tb.getBoundingClientRect().bottom)) : 35;
      var bottomPx = sb ? Math.max(0, Math.round(window.innerHeight - sb.getBoundingClientRect().top)) : 22;
      root.style.setProperty('--vsc-drawer-top', topPx + 'px');
      root.style.setProperty('--vsc-drawer-bottom', bottomPx + 'px');
    }

    updateHandlePosition();
    wireContextViewBlocks();
    attachAllTouchScrollbars();

    if (lastReportedDrawerOpen !== drawerOpen) {
      var changeReason = pendingSidebarReason || (lastReportedDrawerOpen === null ? 'initial-sync' : 'workbench-sync');
      pendingSidebarReason = null;
      traceInput(drawerOpen ? 'sidebar-open' : 'sidebar-close', changeReason, {
        orient: getOrientationKey(),
        drawerMode: drawerMode
      });
      lastReportedDrawerOpen = drawerOpen;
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
  window.addEventListener('click', function() {
    wireContextViewBlocks();
    setTimeout(wireContextViewBlocks, 0);
    scheduleSync(120);
  }, { capture: false, passive: true });
  window.addEventListener('keyup', function() {
    wireContextViewBlocks();
    scheduleSync(150);
  }, { capture: false, passive: true });
  window.addEventListener('focusin', function() {
    wireContextViewBlocks();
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
        if (/^https?:\/\//i.test(s) && s.indexOf(window.location.origin) !== 0) {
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
      return origOpen ? origOpen.call(window, url, target, features) : null;
    };
  }

  // Event-driven touch gestures:
  // 1) Statusbar right-items horizontal pan
  // 2) Sidebar handle smooth resize + snap points (hidden / 60% / full width) + per-orientation persistence
  // 3) Left-edge swipe right to open sidebar (taps/swipes inside .part.sidebar NEVER close sidebar)
  // Idle global listeners are strictly non-capturing & passive; capture is used ONLY during active rail drag.
  var activeStrip = null;
  var stripStartX = 0;
  var stripStartLeft = 0;
  var dragSession = null;
  var activeDragCaptureAttached = false;
  var hadOpenContextMenuAtTouchStart = false;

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
    if (handleEl && !isClosed) {
      var sidebarEl = document.querySelector('.monaco-workbench .part.sidebar');
      var measuredW = sidebarEl ? Math.round(sidebarEl.getBoundingClientRect().width) : currentW;
      dragSession = {
        type: 'handle',
        startX: t.clientX,
        startY: t.clientY,
        startTime: Date.now(),
        startW: Math.max(minSidebarWidth(), measuredW || currentW),
        curW: Math.max(minSidebarWidth(), measuredW || currentW),
        isClosed: false,
        dragging: false
      };
    } else if (isClosed && t.clientX <= 24) {
      dragSession = {
        type: 'edge',
        startX: t.clientX,
        startY: t.clientY,
        startTime: Date.now(),
        startW: currentW,
        curW: currentW,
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
      if (Math.abs(dx) > 6 && Math.abs(dx) > Math.abs(dy)) {
        dragSession.dragging = true;
        attachActiveDragCaptureListeners();
        if (dragSession.isClosed) {
          var wb = document.querySelector('.monaco-workbench');
          if (wb && wb.classList.contains('nosidebar')) {
            toggleSidebarVisibility('edge-swipe');
          }
        }
      }
    }

    if (!dragSession.dragging) return;
    var vw = Math.max(320, window.innerWidth);
    var minW = minSidebarWidth();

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
      var rawW = Math.max(0, Math.min(vw, dragSession.startW + dx));
      dragSession.curW = rawW;
      if (rawW >= minW) {
        applySidebarWidthPx(rawW);
        if (sidebar) {
          sidebar.style.transition = 'none';
          sidebar.style.transform = 'translate3d(0, 0, 0)';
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
    activeStrip = null;
    if (dragSession) {
      var s = dragSession;
      dragSession = null;
      var endX = (e && e.changedTouches && e.changedTouches[0]) ? e.changedTouches[0].clientX : s.startX;
      var dx = endX - s.startX;
      var dt = Math.max(1, Date.now() - s.startTime);
      var vx = dx / dt;
      var vw = Math.max(320, window.innerWidth);
      var orient = getOrientationKey();
      var sidebar = document.querySelector('.monaco-workbench .part.sidebar');

      if (sidebar) {
        sidebar.style.transition = '';
        sidebar.style.transform = '';
      }

      if (s.type === 'handle') {
        if (!s.dragging) {
          var curPct = getSavedSidebarPct(orient);
          var nextPct = curPct >= 90 ? 60 : 100;
          saveSidebarPct(orient, nextPct);
          applySidebarWidthPx(Math.round((vw * nextPct) / 100));
          forceLayoutRecompute();
        } else {
          var finalW = s.curW;
          if (finalW < vw * 0.34 || vx < -0.45) {
            closeSidebarDrawer('rail-drag');
          } else if (finalW >= vw * 0.80 || (vx > 0.35 && finalW > vw * 0.50)) {
            saveSidebarPct(orient, 100);
            applySidebarWidthPx(vw);
            forceLayoutRecompute();
          } else {
            saveSidebarPct(orient, 60);
            applySidebarWidthPx(Math.round(vw * 0.60));
            forceLayoutRecompute();
          }
        }
      } else if (s.type === 'edge' && s.dragging) {
        if (dx > s.startW * 0.30 || vx > 0.30) {
          applySidebarWidthPx(resolveSidebarWidthPx(orient));
          forceLayoutRecompute();
        } else {
          closeSidebarDrawer('edge-swipe-cancel');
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
    setTimeout(wireContextViewBlocks, 0);
    scheduleSync(120);
  }
  window.addEventListener('touchend', endTouch, { capture: false, passive: true });
  window.addEventListener('touchcancel', endTouch, { capture: false, passive: true });
})();
