/**
 * God's Eye Lite — animated precipitation radar layer (RainViewer).
 * Starts off; fetches the latest 6 hash-pathed frames when enabled and
 * caps tile requests at zoom 7 (Cesium upscales smoothly closer in).
 */
(() => {
  'use strict';

  const CFG = {
    refreshMs: 10 * 60 * 1000,
    minRequestGapMs: 30 * 1000,
    frameIntervalMs: 850,
    alpha: 0.62,
    maxZoom: 7,
  };

  const state = {
    viewer: null,
    enabled: false,
    playing: false,
    frames: [],
    layers: [],
    index: 0,
    note: '',
    lastRequestMs: 0,
    playTimer: 0,
    refreshTimer: 0,
    ui: {},
  };

  function bridge() {
    return typeof window.GEVAndroid === 'object' ? window.GEVAndroid : null;
  }

  function log(msg) {
    const api = bridge();
    if (api && typeof api.log === 'function') api.log('radar: ' + msg);
  }

  function renderToggle() {
    const note = document.getElementById('radarStatus');
    if (!note) return;
    note.textContent = !state.enabled
      ? 'OFF'
      : state.note
        ? state.note
        : state.frames.length
          ? 'LIVE'
          : '';
  }

  function setNote(note) {
    if (state.note === note) return;
    state.note = note;
    renderToggle();
  }

  function injectUi() {
    const style = document.createElement('style');
    style.textContent = `
      #radarBar {
        /* 46px clears Cesium's credit strip, which occupies the bottom ~20px. */
        position: fixed; left: 50%; bottom: 46px; transform: translateX(-50%);
        z-index: 4; display: none; align-items: center; gap: 8px;
        padding: 5px 10px; border-radius: 999px;
        background: rgba(8, 10, 15, 0.9); border: 1px solid #35404f;
        color: #e8e8f0; font-family: monospace; font-size: 10px;
      }
      #radarBar.on { display: flex; }
      /* The pill shares the bottom band with every card and panel (the LAYERS
         panel runs to the screen edge) and cockpit mode wants a bare
         windshield, so it hides whenever one of those is on screen. */
      #radarBar.panel-open { display: none; }
      #radarPlay {
        background: rgba(53, 224, 200, 0.14); border: 1px solid #35e0c8;
        color: #35e0c8; border-radius: 999px; padding: 3px 9px;
        font: 700 9px monospace; letter-spacing: 0.8px;
      }
      #radarPlay.playing { background: #35e0c8; color: #071014; }
      #radarTime { min-width: 44px; text-align: center; color: #c8c8d8; }
      #radarDots { display: flex; gap: 4px; align-items: center; }
      #radarDots i {
        display: block; width: 6px; height: 6px; border-radius: 50%;
        background: #35404f; cursor: pointer;
      }
      #radarDots i.on { background: #35e0c8; box-shadow: 0 0 6px rgba(53, 224, 200, 0.8); }
    `;
    document.head.appendChild(style);

    const bar = document.createElement('div');
    bar.id = 'radarBar';
    bar.innerHTML = `
      <button id="radarPlay" type="button">PLAY</button>
      <div id="radarDots"></div>
      <span id="radarTime">--:--</span>`;
    document.body.appendChild(bar);
    state.ui.bar = bar;
    state.ui.play = document.getElementById('radarPlay');
    state.ui.dots = document.getElementById('radarDots');
    state.ui.time = document.getElementById('radarTime');

    // Anything that owns the bottom of the screen: the two panels (toggled via
    // their `hidden` attribute) and the four detail cards (toggled via inline
    // `style.display`). Cards are appended by their own layer during startup,
    // so resolve them by id instead of snapshotting whatever exists right now.
    const COVER_IDS = [
      'layersPanel',
      'serviceWatchPanel',
      'searchPanel',
      'camerasPanel',
      'flightCard',
      'satCard',
      'eventCard',
      'weatherCard',
      'vesselCard',
      'auroraCard',
    ];

    const laidOut = (el) => !el.hidden && getComputedStyle(el).display !== 'none';
    const watched = new Set();

    const sync = () => {
      let covered = document.body.classList.contains('cockpit-active');
      for (const id of COVER_IDS) {
        const el = document.getElementById(id);
        if (!el) continue;
        if (!watched.has(el)) {
          watched.add(el);
          watcher.observe(el, {
            attributes: true,
            attributeFilter: ['hidden', 'style', 'class'],
          });
        }
        if (!covered && laidOut(el)) covered = true;
      }
      bar.classList.toggle('panel-open', covered);
    };

    const watcher = new MutationObserver(sync);
    // Body class carries cockpit mode; body childList picks up a card the first
    // time its layer appends it, before the first style write is observed.
    watcher.observe(document.body, {
      attributes: true,
      attributeFilter: ['class'],
      childList: true,
    });
    // Cards dismiss through this event as well as through their own style
    // write; listening keeps the pill returning the same frame the card closes.
    window.addEventListener('gev:dismissCards', sync);
    sync();

    state.ui.play.addEventListener('click', () => setPlaying(!state.playing));

    const credits = document.getElementById('credits');
    if (credits) credits.appendChild(document.createTextNode(' \u00b7 Radar: RainViewer'));
  }

  function clearLayers() {
    if (!state.viewer) return;
    for (const layer of state.layers) {
      state.viewer.imageryLayers.remove(layer, true);
    }
    state.layers = [];
    state.frames = [];
  }

  function showFrame(idx) {
    if (!state.layers.length) return;
    state.index = ((idx % state.layers.length) + state.layers.length) % state.layers.length;
    for (let i = 0; i < state.layers.length; i++) {
      state.layers[i].show = state.enabled && i === state.index;
    }
    const frame = state.frames[state.index];
    if (frame && state.ui.time) {
      const d = new Date(frame.t * 1000);
      state.ui.time.textContent = d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
    }
    if (state.ui.dots) {
      const dots = state.ui.dots.children;
      for (let i = 0; i < dots.length; i++) dots[i].classList.toggle('on', i === state.index);
    }
  }

  function setPlaying(on) {
    state.playing = !!on && state.enabled && state.layers.length > 1;
    clearInterval(state.playTimer);
    if (state.playing) {
      state.playTimer = setInterval(() => {
        if (!document.hidden && state.enabled) showFrame(state.index + 1);
      }, CFG.frameIntervalMs);
    }
    if (state.ui.play) {
      state.ui.play.textContent = state.playing ? 'PAUSE' : 'PLAY';
      state.ui.play.classList.toggle('playing', state.playing);
    }
  }

  function setRadar(payload) {
    if (!state.viewer || !payload || !Array.isArray(payload.frames)) return;
    const host = String(payload.host || 'https://tilecache.rainviewer.com').replace(/\/+$/, '');
    const wasPlaying = state.playing;
    setPlaying(false);
    clearLayers();

    state.frames = payload.frames.filter((f) => f && f.t && f.p);
    for (const frame of state.frames) {
      const provider = new Cesium.UrlTemplateImageryProvider({
        url: `${host}${frame.p}/256/{z}/{x}/{y}/2/1_1.png`,
        maximumLevel: CFG.maxZoom,
        tileWidth: 256,
        tileHeight: 256,
        credit: 'Radar \u00a9 RainViewer',
      });
      const layer = state.viewer.imageryLayers.addImageryProvider(provider);
      layer.alpha = CFG.alpha;
      layer.show = false;
      state.layers.push(layer);
    }

    if (state.ui.dots) {
      state.ui.dots.replaceChildren();
      state.frames.forEach((_, i) => {
        const dot = document.createElement('i');
        dot.addEventListener('click', () => {
          setPlaying(false);
          showFrame(i);
        });
        state.ui.dots.appendChild(dot);
      });
    }

    setNote('');
    if (state.enabled && state.layers.length) {
      if (state.ui.bar) state.ui.bar.classList.add('on');
      showFrame(state.layers.length - 1);
      if (wasPlaying) setPlaying(true);
    }
    log('loaded ' + state.layers.length + ' radar frames');
  }

  function radarFailed() {
    setNote('OFFLINE');
  }

  function request() {
    if (!state.enabled || document.hidden) return;
    const api = bridge();
    if (!api || typeof api.requestRadar !== 'function') {
      setNote('OFFLINE');
      return;
    }
    const now = Date.now();
    if (now - state.lastRequestMs < CFG.minRequestGapMs) return;
    state.lastRequestMs = now;
    setNote('LOADING');
    api.requestRadar();
  }

  function setEnabled(on) {
    const wanted = !!on;
    if (state.enabled === wanted) {
      if (wanted) request();
      return;
    }
    state.enabled = wanted;
    const row = document.getElementById('layerRadar');
    if (row) row.setAttribute('aria-pressed', String(wanted));

    if (!wanted) {
      setPlaying(false);
      for (const layer of state.layers) layer.show = false;
      if (state.ui.bar) state.ui.bar.classList.remove('on');
      setNote('');
    } else {
      if (state.layers.length) {
        if (state.ui.bar) state.ui.bar.classList.add('on');
        showFrame(state.layers.length - 1);
      }
      if (!state.layers.length || Date.now() - state.lastRequestMs > CFG.refreshMs) request();
    }
    renderToggle();
  }

  function start(viewer) {
    state.viewer = viewer;
    injectUi();
    const row = document.getElementById('layerRadar');
    if (row) row.addEventListener('click', () => setEnabled(!state.enabled));
    renderToggle();

    state.refreshTimer = setInterval(() => {
      if (state.enabled && !document.hidden && Date.now() - state.lastRequestMs > CFG.refreshMs) {
        request();
      }
    }, 60_000);
    document.addEventListener('visibilitychange', () => {
      if (document.hidden) setPlaying(false);
      else if (state.enabled && Date.now() - state.lastRequestMs > CFG.refreshMs) request();
    });
  }

  const wait = () => {
    const v = window.GEVLite && window.GEVLite.getViewer && window.GEVLite.getViewer();
    if (v && v.scene) start(v);
    else setTimeout(wait, 400);
  };

  window.GEVLite = window.GEVLite || {};
  window.GEVLite.setRadar = setRadar;
  window.GEVLite.radarFailed = radarFailed;
  window.GEVLite.setRadarEnabled = setEnabled;
  wait();
})();
