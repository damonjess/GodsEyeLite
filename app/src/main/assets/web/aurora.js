/**
 * God's Eye Lite — live aurora oval and space weather (NOAA SWPC).
 *
 * The layer starts off: nothing is fetched until AURORA is switched on, so
 * startup costs no bandwidth. Kotlin loads three keyless SWPC feeds in parallel
 * and hands over the filtered oval grid (prob >= 4), the planetary K index and
 * the current NOAA G/S/R storm scales.
 *
 * The oval is ONE Cesium primitive: an ellipsoid 110 km above WGS84 painted
 * with a canvas texture. Cesium's EllipsoidGeometry derives texture
 * coordinates from each vertex normal as
 *
 *     u = atan2(-n.y, -n.x) / 2π + 0.5   ->  0 at 0°E, 0.25 at 90°E
 *     v = asin(n.z) / π + 0.5            ->  0 at 90°S, 1 at 90°N
 *
 * (verified against the Cesium 1.124 build in index.html), so the NOAA grid —
 * longitude 0..359 east, latitude +90..−90 — is painted with x = lon and
 * y = 90 − lat, north at the top. Cesium uploads its material textures with
 * flipY = true, which is why north-at-top ends up at v = 1. A conventional
 * −180..180 canvas here would land the oval half a world away.
 */
(() => {
  'use strict';

  const CFG = {
    refreshMs: 5 * 60 * 1000,
    minRequestGapMs: 30 * 1000,
    altitudeM: 110_000,
    gridWidth: 360,
    gridHeight: 181,
    textureWidth: 720,
    textureHeight: 360,
    blurPx: 2.5,
    north: { lat: 78, lon: 15, height: 6_500_000 },
    south: { lat: -78, lon: 150, height: 6_500_000 },
  };

  const state = {
    viewer: null,
    enabled: false,
    pendingEnable: false,
    loaded: false,
    pending: false,
    payload: null,
    primitive: null,
    primitiveShown: false,
    note: '',
    lastRequestMs: 0,
    timer: 0,
    cardOpen: false,
    dismissed: false,
    ui: {},
  };

  function bridge() {
    return typeof window.GEVAndroid === 'object' ? window.GEVAndroid : null;
  }

  function log(message) {
    const api = bridge();
    if (api && typeof api.log === 'function') api.log('aurora: ' + message);
  }

  // ── Colour ramps ───────────────────────────────────────────────────────────

  /** Probability ramp: emerald fringe -> neon green -> yellow-green/magenta -> crimson core. */
  const RAMP = [
    { p: 4, rgb: [20, 235, 130], a: 0.05 },
    { p: 20, rgb: [43, 255, 158], a: 0.22 },
    { p: 50, rgb: [198, 255, 61], a: 0.55 },
    { p: 65, rgb: [255, 210, 75], a: 0.7 },
    { p: 80, rgb: [217, 70, 239], a: 0.88 },
    { p: 100, rgb: [255, 59, 107], a: 0.97 },
  ];

  function ramp(prob) {
    let low = RAMP[0];
    let high = RAMP[RAMP.length - 1];
    for (let i = 0; i < RAMP.length - 1; i++) {
      if (prob <= RAMP[i + 1].p) {
        low = RAMP[i];
        high = RAMP[i + 1];
        break;
      }
    }
    const span = high.p - low.p || 1;
    const t = Math.max(0, Math.min(1, (prob - low.p) / span));
    const mix = (a, b) => Math.round(a + (b - a) * t);
    return [
      mix(low.rgb[0], high.rgb[0]),
      mix(low.rgb[1], high.rgb[1]),
      mix(low.rgb[2], high.rgb[2]),
      low.a + (high.a - low.a) * t,
    ];
  }

  function kpColor(kp) {
    if (!Number.isFinite(kp)) return '#8a8aa0';
    if (kp < 4) return '#35e0c8';
    if (kp < 5) return '#ffc24b';
    if (kp < 6) return '#ff9a3c';
    return '#ff5b6e';
  }

  // ── Texture ────────────────────────────────────────────────────────────────

  /**
   * Paints the sparse grid at 1° resolution, upscales 2x with smoothing and
   * blurs it. The blur is what turns 1° cells into a continuous curtain; the
   * manual pass only runs on a WebView that ignores ctx.filter.
   */
  function paintTexture(cells) {
    const base = document.createElement('canvas');
    base.width = CFG.gridWidth;
    base.height = CFG.gridHeight;
    const baseCtx = base.getContext('2d');
    const image = baseCtx.createImageData(CFG.gridWidth, CFG.gridHeight);
    const data = image.data;

    for (let i = 0; i < cells.length; i++) {
      const cell = cells[i];
      if (!Array.isArray(cell) || cell.length < 3) continue;
      const lon = Number(cell[0]);
      const lat = Number(cell[1]);
      const prob = Number(cell[2]);
      if (!Number.isFinite(lon) || !Number.isFinite(lat) || !Number.isFinite(prob)) continue;
      if (prob < 4) continue;
      // EllipsoidGeometry's u is east longitude / 360 and v is latitude / 180
      // + 0.5; a north-up canvas then matches v after Cesium's flipY upload.
      const x = ((Math.round(lon) % 360) + 360) % 360;
      const y = Math.max(0, Math.min(CFG.gridHeight - 1, 90 - Math.round(lat)));
      const rgba = ramp(prob);
      const offset = (y * CFG.gridWidth + x) * 4;
      data[offset] = rgba[0];
      data[offset + 1] = rgba[1];
      data[offset + 2] = rgba[2];
      data[offset + 3] = Math.max(data[offset + 3], Math.round(rgba[3] * 255));
    }
    baseCtx.putImageData(image, 0, 0);

    // Cesium samples this texture with CLAMP_TO_EDGE, and u = 0/1 is the 0°
    // meridian. Blurring the tile alone therefore left a dark meridian line
    // through the oval, so the tile is drawn three times with a blur-wide pad
    // and the middle tile is cropped: the blur on each side now sees the
    // opposite edge of the world.
    const pad = Math.max(4, Math.ceil(CFG.blurPx * 3));
    const width = CFG.textureWidth;
    const height = CFG.textureHeight;
    const padded = document.createElement('canvas');
    padded.width = width + pad * 2;
    padded.height = height;
    const paddedCtx = padded.getContext('2d');
    paddedCtx.imageSmoothingEnabled = true;
    paddedCtx.imageSmoothingQuality = 'high';
    for (const offset of [-width, 0, width]) {
      paddedCtx.drawImage(base, pad + offset, 0, width, height);
    }

    const blurred = document.createElement('canvas');
    blurred.width = padded.width;
    blurred.height = height;
    const blurredCtx = blurred.getContext('2d');
    const filter = 'blur(' + CFG.blurPx + 'px)';
    blurredCtx.filter = filter;
    const filtered = blurredCtx.filter === filter;
    blurredCtx.drawImage(padded, 0, 0);
    blurredCtx.filter = 'none';
    if (!filtered) blurCanvas(blurredCtx, blurred.width, height);

    const texture = document.createElement('canvas');
    texture.width = width;
    texture.height = height;
    const ctx = texture.getContext('2d');
    ctx.drawImage(blurred, pad, 0, width, height, 0, 0, width, height);
    return texture.toDataURL('image/png');
  }

  /** Separable 3x3 box blur on premultiplied alpha, used when ctx.filter is ignored. */
  function blurCanvas(ctx, width, height) {
    const image = ctx.getImageData(0, 0, width, height);
    const src = image.data;
    const out = ctx.createImageData(width, height);
    const dst = out.data;
    const pre = new Float32Array(src.length);
    for (let i = 0; i < src.length; i += 4) {
      const alpha = src[i + 3] / 255;
      pre[i] = src[i] * alpha;
      pre[i + 1] = src[i + 1] * alpha;
      pre[i + 2] = src[i + 2] * alpha;
      pre[i + 3] = src[i + 3];
    }
    for (let y = 0; y < height; y++) {
      for (let x = 0; x < width; x++) {
        let r = 0;
        let g = 0;
        let b = 0;
        let a = 0;
        let n = 0;
        for (let dy = -1; dy <= 1; dy++) {
          const yy = y + dy;
          if (yy < 0 || yy >= height) continue;
          for (let dx = -1; dx <= 1; dx++) {
            const xx = x + dx;
            if (xx < 0 || xx >= width) continue;
            const o = (yy * width + xx) * 4;
            r += pre[o];
            g += pre[o + 1];
            b += pre[o + 2];
            a += pre[o + 3];
            n++;
          }
        }
        const o = (y * width + x) * 4;
        const alpha = a / n;
        const scale = alpha > 0 ? 255 / alpha : 0;
        dst[o] = Math.min(255, (r / n) * scale);
        dst[o + 1] = Math.min(255, (g / n) * scale);
        dst[o + 2] = Math.min(255, (b / n) * scale);
        dst[o + 3] = alpha;
      }
    }
    ctx.putImageData(out, 0, 0);
  }

  // ── Primitive ──────────────────────────────────────────────────────────────

  function removePrimitive() {
    if (state.primitive && state.viewer) {
      // PrimitiveCollection.remove destroys the primitive, releasing its
      // material texture; keeping the old one around would leak every rebuild.
      state.viewer.scene.primitives.remove(state.primitive);
    }
    state.primitive = null;
    state.primitiveShown = false;
  }

  function buildPrimitive() {
    if (!state.viewer || !state.payload) return;
    const cells = Array.isArray(state.payload.cells) ? state.payload.cells : [];
    if (!cells.length) {
      removePrimitive();
      log('no active oval cells');
      return;
    }

    let image;
    try {
      image = paintTexture(cells);
    } catch (error) {
      log('texture failed: ' + (error && error.message));
      return;
    }

    const wgs84 = Cesium.Ellipsoid.WGS84.radii;
    const radii = new Cesium.Cartesian3(
      wgs84.x + CFG.altitudeM,
      wgs84.y + CFG.altitudeM,
      wgs84.z + CFG.altitudeM,
    );
    const geometry = new Cesium.EllipsoidGeometry({
      radii,
      vertexFormat: Cesium.MaterialAppearance.MaterialSupport.TEXTURED.vertexFormat,
      slicePartitions: 64,
      stackPartitions: 32,
    });

    // flat: true makes the shell unlit, so it glows across the terminator even
    // when DAY / NIGHT SUN darkens the globe underneath it.
    const appearance = new Cesium.MaterialAppearance({
      flat: true,
      faceForward: true,
      translucent: true,
      closed: false,
      material: Cesium.Material.fromType('Image', { image }),
      renderState: {
        cull: { enabled: false },
        depthMask: false,
      },
    });

    const primitive = new Cesium.Primitive({
      geometryInstances: new Cesium.GeometryInstance({ geometry }),
      appearance,
      asynchronous: false,
      allowPicking: false,
    });
    primitive.show = state.enabled;

    removePrimitive();
    state.viewer.scene.primitives.add(primitive);
    state.primitive = primitive;
    state.primitiveShown = !!primitive.show;
    log('oval built from ' + cells.length + ' cells');
  }

  // ── Card UI ────────────────────────────────────────────────────────────────

  function injectUi() {
    const style = document.createElement('style');
    style.textContent = `
      #auroraCard {
        position: fixed; left: 12px; bottom: 34px;
        width: min(300px, calc(100vw - 24px)); box-sizing: border-box;
        z-index: 8; display: none;
        background: rgba(8, 12, 16, 0.95); border: 1px solid #35404f;
        border-left: 3px solid #35e0c8; border-radius: 10px;
        padding: 9px 11px; color: #e8e8f0; font-family: monospace; font-size: 10px;
      }
      #auroraCard .sw-head { display: flex; align-items: center; gap: 8px; }
      #auroraCard .sw-title {
        flex: 1; font-size: 9px; letter-spacing: 1.4px; color: #9a9ab0;
      }
      #auroraCard .sw-close {
        background: none; border: 0; color: #9a9ab0;
        font-size: 20px; line-height: 1; padding: 0 2px;
      }
      #auroraCard .sw-kprow {
        display: flex; align-items: flex-end; gap: 12px; margin-top: 5px;
      }
      #auroraCard .sw-kp b {
        display: block; font-size: 27px; line-height: 1; font-weight: 700;
      }
      #auroraCard .sw-kp span {
        color: #9a9ab0; font-size: 8px; letter-spacing: 1px;
      }
      #auroraCard .sw-spark {
        flex: 1; display: flex; align-items: flex-end; gap: 3px; height: 27px;
      }
      #auroraCard .sw-spark i {
        flex: 1; min-width: 2px; border-radius: 1px 1px 0 0; opacity: 0.9;
      }
      #auroraCard .sw-badges { display: flex; gap: 5px; margin-top: 8px; }
      #auroraCard .sw-badge {
        flex: 1; text-align: center; padding: 3px 0; border-radius: 4px;
        border: 1px solid #2b3440; color: #6f7480; font-size: 9px;
        letter-spacing: 0.8px; background: rgba(20, 24, 32, 0.6);
      }
      #auroraCard .sw-badge.lit {
        color: #ffd27a; border-color: #ffb24b; background: rgba(255, 178, 75, 0.12);
      }
      #auroraCard .sw-badge.lit.sev {
        color: #ff8a9a; border-color: #ff5b6e; background: rgba(255, 91, 110, 0.14);
      }
      #auroraCard .sw-peak {
        margin-top: 8px; font-size: 11px; color: #9fffe0; letter-spacing: 0.3px;
      }
      #auroraCard .sw-time {
        margin-top: 2px; font-size: 8px; color: #8a8aa0; letter-spacing: 0.6px;
      }
      #auroraCard .sw-actions { display: flex; gap: 5px; margin-top: 9px; }
      #auroraCard .sw-actions button {
        flex: 1; background: rgba(17, 24, 32, 0.94); border: 1px solid #35404f;
        color: #c8c8d8; border-radius: 5px; padding: 5px 0;
        font: 700 9px monospace; letter-spacing: 0.8px;
      }
      #auroraCard .sw-actions button.on {
        border-color: #ffd27a; color: #ffd27a; background: rgba(255, 210, 122, 0.12);
      }
      #auroraPill {
        position: fixed; left: 12px; bottom: 34px; z-index: 8; display: none;
        padding: 5px 10px; border-radius: 999px;
        background: rgba(8, 12, 16, 0.92); border: 1px solid #35e0c8;
        color: #35e0c8; font: 700 9px monospace; letter-spacing: 1px;
      }
      /* Cockpit mode is the one state that owns the bottom of the screen. */
      body.cockpit-active #auroraCard,
      body.cockpit-active #auroraPill { display: none !important; }
    `;
    document.head.appendChild(style);

    const card = document.createElement('div');
    card.id = 'auroraCard';
    card.innerHTML = `
      <div class="sw-head">
        <span class="sw-title">AURORA / SPACE WEATHER</span>
        <button class="sw-close" id="auroraClose" type="button" aria-label="Minimize">&times;</button>
      </div>
      <div class="sw-kprow">
        <div class="sw-kp"><b id="auroraKp">&mdash;</b><span>KP INDEX</span></div>
        <div class="sw-spark" id="auroraSpark"></div>
      </div>
      <div class="sw-badges" id="auroraBadges"></div>
      <div class="sw-peak" id="auroraPeak">PEAK &mdash;</div>
      <div class="sw-time" id="auroraTime">NOAA SWPC</div>
      <div class="sw-actions">
        <button type="button" data-sw="north">NORTH</button>
        <button type="button" data-sw="south">SOUTH</button>
        <button type="button" data-sw="solar">NIGHT SUN</button>
      </div>`;
    document.body.appendChild(card);
    state.ui.card = card;

    const badges = document.getElementById('auroraBadges');
    for (const key of ['G', 'S', 'R']) {
      const badge = document.createElement('span');
      badge.className = 'sw-badge';
      badge.id = 'auroraBadge' + key;
      badge.textContent = key + '\u2014';
      badges.appendChild(badge);
    }
    state.ui.spark = document.getElementById('auroraSpark');

    const pill = document.createElement('button');
    pill.id = 'auroraPill';
    pill.type = 'button';
    pill.textContent = 'KP \u2014';
    document.body.appendChild(pill);
    state.ui.pill = pill;

    document.getElementById('auroraClose').addEventListener('click', () => hideCard(true));
    pill.addEventListener('click', showCard);
    card.addEventListener('click', (event) => {
      const target = event.target && event.target.closest
        ? event.target.closest('[data-sw]')
        : null;
      if (!target) return;
      const action = target.dataset.sw;
      if (action === 'north') flyTo(CFG.north);
      else if (action === 'south') flyTo(CFG.south);
      else if (action === 'solar') toggleSolar();
    });
  }

  function formatUtc(text) {
    const match = /T(\d{2}):(\d{2})/.exec(String(text || ''));
    return match ? match[1] + ':' + match[2] : '';
  }

  function isSolarOn() {
    const api = window.GEVLite || {};
    return typeof api.isSolarEnabled === 'function' ? !!api.isSolarEnabled() : false;
  }

  function updateCard() {
    const payload = state.payload;
    const kp = payload ? Number(payload.kp) : NaN;
    const kpElement = document.getElementById('auroraKp');
    if (kpElement) {
      kpElement.textContent = Number.isFinite(kp) ? kp.toFixed(1) : '\u2014';
      kpElement.style.color = kpColor(kp);
    }

    const spark = state.ui.spark;
    if (spark) {
      spark.replaceChildren();
      const history = payload && Array.isArray(payload.kpHistory) ? payload.kpHistory : [];
      for (const raw of history.slice(-8)) {
        const value = Number(raw);
        if (!Number.isFinite(value)) continue;
        const bar = document.createElement('i');
        bar.style.height = Math.max(8, Math.min(100, (value / 9) * 100)) + '%';
        bar.style.background = kpColor(value);
        spark.appendChild(bar);
      }
    }

    const scales = payload && payload.scales ? payload.scales : null;
    for (const key of ['g', 's', 'r']) {
      const badge = document.getElementById('auroraBadge' + key.toUpperCase());
      if (!badge) continue;
      const level = scales ? Number(scales[key]) : NaN;
      badge.textContent =
        key.toUpperCase() + (Number.isFinite(level) ? String(level) : '\u2014');
      badge.title = scales ? String(scales[key + 'Text'] || '') : '';
      badge.classList.toggle('lit', Number.isFinite(level) && level > 0);
      badge.classList.toggle('sev', Number.isFinite(level) && level >= 3);
    }

    const north = payload ? Number(payload.northMax) : NaN;
    const south = payload ? Number(payload.southMax) : NaN;
    const peak = document.getElementById('auroraPeak');
    if (peak) {
      peak.textContent =
        Number.isFinite(north) || Number.isFinite(south)
          ? 'PEAK  N ' + (Number.isFinite(north) ? Math.round(north) : '\u2014') +
            '%  \u00b7  S ' + (Number.isFinite(south) ? Math.round(south) : '\u2014') + '%'
          : 'PEAK  \u2014';
    }

    const time = document.getElementById('auroraTime');
    if (time) {
      const stamp = payload && payload.forecastTime ? formatUtc(payload.forecastTime) : '';
      time.textContent = stamp ? 'FORECAST ' + stamp + ' UTC  \u00b7  NOAA SWPC' : 'NOAA SWPC';
    }

    const solar = document.querySelector('#auroraCard [data-sw="solar"]');
    if (solar) solar.classList.toggle('on', isSolarOn());
  }

  function pillText() {
    const kp = state.payload ? Number(state.payload.kp) : NaN;
    return Number.isFinite(kp) ? 'KP ' + kp.toFixed(1) : 'SPACE WEATHER';
  }

  function showCard() {
    if (!state.ui.card) return;
    // One card at a time: the other layers close theirs on this event.
    window.dispatchEvent(new CustomEvent('gev:dismissCards', { detail: 'aurora' }));
    state.ui.card.style.display = 'block';
    state.cardOpen = true;
    state.dismissed = false;
    if (state.ui.pill) state.ui.pill.style.display = 'none';
    // Programmatic opens still need the HUD awake (same trick as the search panel).
    window.dispatchEvent(new Event('pointerdown'));
    updateCard();
  }

  function hideCard(dismissed) {
    if (state.ui.card) state.ui.card.style.display = 'none';
    state.cardOpen = false;
    if (dismissed) state.dismissed = true;
    const showPill = state.enabled && state.dismissed;
    if (state.ui.pill) {
      state.ui.pill.style.display = showPill ? 'block' : 'none';
      if (showPill) state.ui.pill.textContent = pillText();
    }
  }

  function flyTo(view) {
    if (!state.viewer) return;
    const api = window.GEVLite || {};
    if (typeof api.stopChase === 'function') api.stopChase();
    state.viewer.camera.flyTo({
      destination: Cesium.Cartesian3.fromDegrees(view.lon, view.lat, view.height),
      orientation: { heading: 0, pitch: -Cesium.Math.PI_OVER_TWO, roll: 0 },
      duration: 1.6,
    });
  }

  function toggleSolar() {
    const api = window.GEVLite || {};
    if (typeof api.setSolarEnabled !== 'function') return;
    const on = !isSolarOn();
    api.setSolarEnabled(on);
    const solar = document.querySelector('#auroraCard [data-sw="solar"]');
    if (solar) solar.classList.toggle('on', on);
  }

  // ── Layer state ────────────────────────────────────────────────────────────

  function renderToggle() {
    const note = document.getElementById('auroraStatus');
    if (!note) return;
    if (!state.enabled) {
      note.textContent = 'OFF';
    } else if (state.note) {
      note.textContent = state.note;
    } else {
      const kp = state.payload ? Number(state.payload.kp) : NaN;
      const g = state.payload && state.payload.scales
        ? Number(state.payload.scales.g)
        : NaN;
      note.textContent = Number.isFinite(kp)
        ? 'Kp ' + kp.toFixed(1) + (Number.isFinite(g) ? ' \u00b7 G' + g : '')
        : 'LIVE';
    }
  }

  function setNote(note) {
    if (state.note === note) return;
    state.note = note;
    renderToggle();
  }

  function request() {
    if (!state.enabled || document.hidden || state.pending) return;
    const api = bridge();
    if (!api || typeof api.requestSpaceWeather !== 'function') {
      setNote('OFFLINE');
      return;
    }
    const now = Date.now();
    if (now - state.lastRequestMs < CFG.minRequestGapMs) return;
    state.lastRequestMs = now;
    state.pending = true;
    if (!state.loaded) setNote('LOADING');
    api.requestSpaceWeather();
  }

  function setEnabled(on) {
    const wanted = !!on;
    if (!wanted) state.pendingEnable = false;
    if (wanted && !state.viewer) {
      state.pendingEnable = true;
      return;
    }
    if (state.enabled === wanted) {
      if (wanted) {
        request();
        if (!state.dismissed) showCard();
      }
      return;
    }
    state.enabled = wanted;
    const row = document.getElementById('layerAurora');
    if (row) row.setAttribute('aria-pressed', String(wanted));

    if (!wanted) {
      removePrimitive();
      state.dismissed = false;
      hideCard(false);
      setNote('');
      renderToggle();
      log('off');
      return;
    }

    state.dismissed = false;
    showCard();
    if (state.payload) buildPrimitive();
    if (!state.loaded || Date.now() - state.lastRequestMs > CFG.refreshMs) {
      request();
    } else {
      updateCard();
      if (state.ui.pill) state.ui.pill.textContent = pillText();
    }
    renderToggle();
    log('on');
  }

  function setSpaceWeather(payload) {
    state.pending = false;
    if (!payload || typeof payload !== 'object') {
      spaceWeatherFailed();
      return;
    }
    state.payload = payload;
    state.loaded = true;
    state.note = '';
    if (state.enabled) {
      buildPrimitive();
      updateCard();
      if (!state.cardOpen && !state.dismissed) showCard();
      if (state.ui.pill) state.ui.pill.textContent = pillText();
    }
    renderToggle();
  }

  function spaceWeatherFailed() {
    state.pending = false;
    if (!state.loaded) {
      setNote('OFFLINE');
      const peak = document.getElementById('auroraPeak');
      if (peak) peak.textContent = 'NO SPACE WEATHER DATA';
      const time = document.getElementById('auroraTime');
      if (time) time.textContent = 'NOAA SWPC UNREACHABLE';
    }
    renderToggle();
  }

  // ── Start ──────────────────────────────────────────────────────────────────

  function wire() {
    injectUi();
    const row = document.getElementById('layerAurora');
    if (row) row.addEventListener('click', () => setEnabled(!state.enabled));

    window.addEventListener('gev:dismissCards', (event) => {
      if (event.detail === 'aurora') return;
      if (state.cardOpen) hideCard(true);
    });

    state.timer = setInterval(() => {
      if (
        state.enabled &&
        !document.hidden &&
        Date.now() - state.lastRequestMs > CFG.refreshMs
      ) {
        request();
      }
    }, 60_000);

    document.addEventListener('visibilitychange', () => {
      if (!document.hidden && state.enabled) request();
    });

    renderToggle();
  }

  function whenViewerReady(callback) {
    let tries = 0;
    const tick = () => {
      const api = window.GEVLite;
      const viewer = api && typeof api.getViewer === 'function' ? api.getViewer() : null;
      if (viewer && viewer.scene) {
        try {
          callback(viewer);
        } catch (error) {
          log('start failed: ' + (error && error.message));
        }
        return;
      }
      if (++tries > 150) {
        log('gave up waiting for the globe');
        return;
      }
      setTimeout(tick, 400);
    };
    tick();
  }

  function start(viewer) {
    state.viewer = viewer;
    wire();
    if (state.pendingEnable) {
      state.pendingEnable = false;
      setEnabled(true);
    }
    log('layer ready');
  }

  window.GEVLite = window.GEVLite || {};
  window.GEVLite.setSpaceWeather = setSpaceWeather;
  window.GEVLite.spaceWeatherFailed = spaceWeatherFailed;
  window.GEVLite.setAuroraEnabled = setEnabled;
  window.GEVLite.auroraStats = () => {
    const payload = state.payload;
    const cells = payload && Array.isArray(payload.cells) ? payload.cells : [];
    const scales = payload && payload.scales ? payload.scales : null;
    return {
      enabled: state.enabled,
      loaded: state.loaded,
      cells: cells.length,
      kp: payload && Number.isFinite(Number(payload.kp)) ? Number(payload.kp) : null,
      scales: scales ? { g: scales.g, s: scales.s, r: scales.r } : null,
      maxProb: payload && Number.isFinite(Number(payload.maxProb))
        ? Number(payload.maxProb)
        : 0,
      northMax: payload && Number.isFinite(Number(payload.northMax))
        ? Number(payload.northMax)
        : 0,
      southMax: payload && Number.isFinite(Number(payload.southMax))
        ? Number(payload.southMax)
        : 0,
      primitiveShown: !!(state.primitive && state.primitive.show),
      note: state.note,
    };
  };

  whenViewerReady(start);
})();
