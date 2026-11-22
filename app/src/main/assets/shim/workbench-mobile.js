/* Single-source mobile helper script for VSCodium Web Workbench.
 * Shared identically between Android WebView (WebViewConfigurator.kt + preload-platform-shim.js)
 * and Playwright snapshot harness.
 * Event-driven only: NO MutationObserver, NO requestAnimationFrame, NO setInterval loops.
 */
(function() {
  if (window.__vscodiumMobileJsInstalled) return;
  window.__vscodiumMobileJsInstalled = true;

  var SYNC_TIMER_ID = null;
  var lastReportedDrawerOpen = null;

  function applyMobileUiProbe() {
    var root = document.documentElement;
    if (!root || !root.dataset) return;
    if (!root.dataset.mobileUi) {
      root.dataset.mobileUi = window.__vscodiumMobileUiHash || 'active';
    }
  }

  function updateOrientationAttr() {
    var root = document.documentElement;
    if (!root) return;
    var isPortrait = window.innerHeight > window.innerWidth;
    root.setAttribute('data-vsc-orientation', isPortrait ? 'portrait' : 'landscape');
    root.setAttribute('data-vsc-narrow', window.innerWidth < 640 ? 'true' : 'false');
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

  function toggleSidebarVisibility() {
    dispatchWorkbenchKey({ key: 'b', code: 'KeyB', keyCode: 66, ctrlKey: true });
    scheduleSync(60);
    scheduleSync(280);
  }

  function closeSidebarDrawer() {
    var wb = document.querySelector('.monaco-workbench');
    if (wb && !wb.classList.contains('nosidebar')) {
      toggleSidebarVisibility();
    }
  }

  function openSidebarDrawer() {
    var wb = document.querySelector('.monaco-workbench');
    if (wb && wb.classList.contains('nosidebar')) {
      toggleSidebarVisibility();
    }
  }

  window.__vscodiumToggleSidebar = toggleSidebarVisibility;
  window.__vscodiumCloseSidebarDrawer = closeSidebarDrawer;
  window.__vscodiumOpenSidebarDrawer = openSidebarDrawer;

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

  function ensureDrawerChrome() {
    if (!document.body) return;
    var scrim = document.querySelector('[data-vsc-role="sidebar-scrim"]');
    if (!scrim) {
      scrim = document.createElement('div');
      scrim.setAttribute('data-vsc-role', 'sidebar-scrim');
      scrim.setAttribute('aria-hidden', 'true');
      scrim.addEventListener('click', function(e) {
        e.preventDefault();
        e.stopPropagation();
        closeSidebarDrawer();
      });
      document.body.appendChild(scrim);
    }

    var handle = document.querySelector('[data-vsc-role="sidebar-handle"]');
    if (!handle) {
      handle = document.createElement('button');
      handle.type = 'button';
      handle.setAttribute('data-vsc-role', 'sidebar-handle');
      handle.setAttribute('aria-label', 'Toggle Side Bar Drawer');
      var grip = document.createElement('span');
      grip.setAttribute('data-vsc-role', 'sidebar-grip');
      grip.setAttribute('aria-hidden', 'true');
      handle.appendChild(grip);
      handle.addEventListener('click', function(e) {
        e.preventDefault();
        e.stopPropagation();
        toggleSidebarVisibility();
      });
      document.body.appendChild(handle);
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

  function syncMobileUi() {
    applyMobileUiProbe();
    updateOrientationAttr();
    ensureDrawerChrome();
    ensureEmptyEditorTouchActions();

    var root = document.documentElement;
    var wb = document.querySelector('.monaco-workbench');
    var narrow = window.innerWidth < 640;
    var sidebarVisible = !!(wb && !wb.classList.contains('nosidebar'));
    var drawerOpen = narrow && sidebarVisible;

    if (root) {
      root.setAttribute('data-vsc-drawer-open', drawerOpen ? 'true' : 'false');
      var tb = document.querySelector('.monaco-workbench .part.titlebar');
      var sb = document.querySelector('.monaco-workbench .part.statusbar');
      var topPx = tb ? Math.max(0, Math.round(tb.getBoundingClientRect().bottom)) : 35;
      var bottomPx = sb ? Math.max(0, Math.round(window.innerHeight - sb.getBoundingClientRect().top)) : 22;
      root.style.setProperty('--vsc-drawer-top', topPx + 'px');
      root.style.setProperty('--vsc-drawer-bottom', bottomPx + 'px');
    }

    var handle = document.querySelector('[data-vsc-role="sidebar-handle"]');
    var sidebar = document.querySelector('.monaco-workbench .part.sidebar');
    if (handle) {
      if (drawerOpen && sidebar) {
        var sRect = sidebar.getBoundingClientRect();
        if (sRect.width > 40) {
          handle.style.left = Math.max(0, Math.round(sRect.right - 12)) + 'px';
        } else {
          handle.style.left = '';
        }
      } else {
        handle.style.left = '';
      }
    }

    if (lastReportedDrawerOpen !== drawerOpen) {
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

  // Expose explicit hook for tests / WebView callbacks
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
  window.addEventListener('resize', function() { syncMobileUi(); }, { passive: true });
  window.addEventListener('click', function() { scheduleSync(120); }, { capture: true, passive: true });
  window.addEventListener('keyup', function() { scheduleSync(150); }, { capture: true, passive: true });
  window.addEventListener('focusin', function() { scheduleSync(150); }, { capture: true, passive: true });
  window.addEventListener('transitionend', function() { scheduleSync(80); }, { capture: true, passive: true });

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
  // 2) Left-edge swipe right to open sidebar drawer, swipe left on open drawer/scrim to close
  var activeStrip = null;
  var stripStartX = 0;
  var stripStartLeft = 0;
  var swipeTrack = null;

  window.addEventListener('touchstart', function(e) {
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

    if (window.innerWidth < 640) {
      var wb = document.querySelector('.monaco-workbench');
      var closed = !wb || wb.classList.contains('nosidebar');
      if (closed && t.clientX <= 28) {
        swipeTrack = { mode: 'open', startX: t.clientX, startY: t.clientY, triggered: false };
      } else if (!closed && target && target.closest &&
        (target.closest('.part.sidebar') || target.closest('[data-vsc-role="sidebar-scrim"]') || target.closest('[data-vsc-role="sidebar-handle"]'))) {
        swipeTrack = { mode: 'close', startX: t.clientX, startY: t.clientY, triggered: false };
      } else {
        swipeTrack = null;
      }
    } else {
      swipeTrack = null;
    }
  }, { capture: true, passive: true });

  window.addEventListener('touchmove', function(e) {
    if (!e.touches || e.touches.length !== 1) {
      activeStrip = null;
      swipeTrack = null;
      return;
    }
    var t = e.touches[0];
    if (activeStrip) {
      var overflow = activeStrip.scrollWidth - activeStrip.clientWidth;
      if (overflow > 0) {
        activeStrip.scrollLeft = Math.max(-overflow, Math.min(overflow, stripStartLeft - (t.clientX - stripStartX)));
      }
    }
    if (swipeTrack && !swipeTrack.triggered) {
      var dx = t.clientX - swipeTrack.startX;
      var dy = t.clientY - swipeTrack.startY;
      if (swipeTrack.mode === 'open' && dx > 48 && Math.abs(dx) > Math.abs(dy) * 1.3) {
        swipeTrack.triggered = true;
        openSidebarDrawer();
      } else if (swipeTrack.mode === 'close' && dx < -48 && Math.abs(dx) > Math.abs(dy) * 1.3) {
        swipeTrack.triggered = true;
        closeSidebarDrawer();
      }
    }
  }, { capture: true, passive: true });

  var endTouch = function() {
    activeStrip = null;
    swipeTrack = null;
    scheduleSync(120);
  };
  window.addEventListener('touchend', endTouch, { capture: true, passive: true });
  window.addEventListener('touchcancel', endTouch, { capture: true, passive: true });
})();
