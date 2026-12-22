'use strict';
// Liquid Glass optics & spring interaction layer (inspired by liquidglass.onemorethink.dev).
// Free at rest: builds a single offscreen convex-bevel displacement map once, and only updates
// specular sheen / gel-pull / travelling lens on active pointer or tab interactions.
(function () {
  const reduced = matchMedia('(prefers-reduced-motion: reduce)');
  let prevNavRect = null;
  let prevSwitchRect = null;

  function buildDisplacementDataUrl(size, bevelFrac, power) {
    const c = document.createElement('canvas');
    c.width = c.height = size;
    const ctx = c.getContext('2d');
    if (!ctx) return '';
    const img = ctx.createImageData(size, size);
    const d = img.data;
    const half = (size - 1) / 2;
    for (let y = 0; y < size; y++) {
      const ny = (y - half) / half; // -1..1
      for (let x = 0; x < size; x++) {
        const nx = (x - half) / half; // -1..1
        // Rounded-box / superellipse distance to edge (n = 4 for capsule-like bezel)
        const ax = Math.abs(nx), ay = Math.abs(ny);
        const dist = Math.pow(Math.pow(ax, 4) + Math.pow(ay, 4), 0.25);
        let dx = 0, dy = 0;
        const inner = 1 - bevelFrac;
        if (dist > inner) {
          const t = Math.min(1, (dist - inner) / bevelFrac);
          // Smooth convex meniscus slope: gentle rise then crisp optical bend at the rim
          const mag = Math.sin(t * Math.PI * 0.5) * Math.pow(t, power);
          const len = Math.hypot(nx, ny) || 1;
          dx = -(nx / len) * mag;
          dy = -(ny / len) * mag;
        }
        const idx = (y * size + x) * 4;
        d[idx] = Math.max(0, Math.min(255, Math.round(128 + dx * 127)));
        d[idx + 1] = Math.max(0, Math.min(255, Math.round(128 + dy * 127)));
        d[idx + 2] = 128;
        d[idx + 3] = 255;
      }
    }
    ctx.putImageData(img, 0, 0);
    try { return c.toDataURL('image/png'); } catch { return ''; }
  }

  function injectSvgFilters() {
    if (document.getElementById('lg-refract')) return;
    const svg = document.querySelector('body > svg');
    if (!svg) return;
    const ctrlMap = buildDisplacementDataUrl(128, 0.28, 1.35);
    const barMap = buildDisplacementDataUrl(128, 0.24, 1.25);
    if (!ctrlMap || !barMap) return;
    const ns = 'http://www.w3.org/2000/svg';
    const defs = document.createElementNS(ns, 'defs');
    defs.innerHTML =
      '<filter id="lg-refract" x="-5%" y="-5%" width="110%" height="110%" color-interpolation-filters="sRGB">' +
        '<feImage href="' + ctrlMap + '" preserveAspectRatio="none" result="map"/>' +
        '<feDisplacementMap in="SourceGraphic" in2="map" scale="11" xChannelSelector="R" yChannelSelector="G"/>' +
      '</filter>' +
      '<filter id="lg-bar-refract" x="-5%" y="-5%" width="110%" height="110%" color-interpolation-filters="sRGB">' +
        '<feImage href="' + barMap + '" preserveAspectRatio="none" result="map"/>' +
        '<feDisplacementMap in="SourceGraphic" in2="map" scale="16" xChannelSelector="R" yChannelSelector="G"/>' +
      '</filter>';
    svg.appendChild(defs);
  }

  // Pointer-reactive specular highlight on Liquid Glass controls & floating nav
  const GLASS_SEL = '.app.glass .primary, .app.glass .outline, .app.glass nav, .app.glass .sheet';
  document.addEventListener('pointermove', function (e) {
    const el = e.target.closest?.(GLASS_SEL);
    if (!el) return;
    const r = el.getBoundingClientRect();
    if (!r.width || !r.height) return;
    const px = Math.max(0, Math.min(100, ((e.clientX - r.left) / r.width) * 100));
    const py = Math.max(0, Math.min(100, ((e.clientY - r.top) / r.height) * 100));
    el.style.setProperty('--gx', px.toFixed(1) + '%');
    el.style.setProperty('--gy', py.toFixed(1) + '%');
  }, { passive: true });

  // Soft gel-pull physics on Liquid Glass buttons (like GlassButton pull={true})
  let pullEl = null, pullStart = null;
  document.addEventListener('pointerdown', function (e) {
    if (reduced.matches) return;
    const el = e.target.closest?.('.app.glass .primary:not(:disabled), .app.glass .outline:not(:disabled)');
    if (!el) return;
    pullEl = el;
    pullStart = { x: e.clientX, y: e.clientY };
  }, { passive: true });

  document.addEventListener('pointermove', function (e) {
    if (!pullEl || !pullStart) return;
    const dx = Math.max(-6, Math.min(6, (e.clientX - pullStart.x) * 0.14));
    const dy = Math.max(-5, Math.min(5, (e.clientY - pullStart.y) * 0.14));
    pullEl.style.transform = 'translate(' + dx.toFixed(1) + 'px,' + dy.toFixed(1) + 'px) scale(0.985)';
  }, { passive: true });

  function releasePull() {
    if (!pullEl) return;
    const el = pullEl;
    pullEl = null; pullStart = null;
    el.style.transform = '';
  }
  document.addEventListener('pointerup', releasePull, { passive: true });
  document.addEventListener('pointercancel', releasePull, { passive: true });

  // Travelling glass lens animation when switching active nav or segmented tabs
  function animateLens(el, prev) {
    if (!el || !prev || reduced.matches || !document.querySelector('.app.glass')) return;
    const cur = el.getBoundingClientRect();
    if (!cur.width || !cur.height) return;
    const dx = prev.left - cur.left;
    const dy = prev.top - cur.top;
    if (Math.abs(dx) + Math.abs(dy) < 4) return;
    const sx = prev.width / cur.width;
    const sy = prev.height / cur.height;
    el.animate([
      { transform: 'translate(' + dx.toFixed(1) + 'px,' + dy.toFixed(1) + 'px) scale(' + sx.toFixed(3) + ',' + sy.toFixed(3) + ')' },
      { transform: 'translate(' + (dx * 0.15).toFixed(1) + 'px,' + (dy * 0.15).toFixed(1) + 'px) scale(1.06, 0.96)', offset: 0.62 },
      { transform: 'translate(0,0) scale(1,1)' }
    ], { duration: 320, easing: 'cubic-bezier(.22, 1.28, .36, 1)' });
  }

  function capture() {
    const activeNav = document.querySelector('.app nav .nav[aria-pressed="true"]');
    prevNavRect = activeNav ? activeNav.getBoundingClientRect() : null;
    const activeSw = document.querySelector('.app .switcher [aria-pressed="true"]');
    prevSwitchRect = activeSw ? activeSw.getBoundingClientRect() : null;
  }

  function sync() {
    const activeNav = document.querySelector('.app nav .nav[aria-pressed="true"]');
    if (activeNav) {
      animateLens(activeNav, prevNavRect);
      prevNavRect = activeNav.getBoundingClientRect();
    }
    const activeSw = document.querySelector('.app .switcher [aria-pressed="true"]');
    if (activeSw) {
      animateLens(activeSw, prevSwitchRect);
      prevSwitchRect = activeSw.getBoundingClientRect();
    }
  }

  injectSvgFilters();
  window.LiquidGlass = { capture, sync };
})();
