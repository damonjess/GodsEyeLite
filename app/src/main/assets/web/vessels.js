/**
 * God's Eye Lite — live ships (AIS) layer.
 *
 * Loaded after app.js; like every other layer it only needs GEVLite.getViewer().
 *
 *  - Kotlin owns the network (VesselRepository.kt): it joins Digitraffic's
 *    locations feed with the vessel metadata catalog and pushes compact JSON
 *    into GEVLite.setVessels(). This layer starts OFF, so a user who never
 *    turns ships on downloads nothing.
 *  - Between the 30-second polls each vessel is dead-reckoned along course and
 *    speed, so the traffic glides instead of teleporting.
 *  - Vessels are sharp 128 px top-down silhouettes tinted by AIS category, with
 *    a white V-wake behind anything moving faster than 3 kt.
 *  - Inside 60 km the nearest 10 hulls swap to pooled 3D models: the container
 *    ship for everything merchant and the SAR cutter for 50-59 service craft.
 *  - Tapping a hull opens a card with name, category, MMSI, destination, speed
 *    and course, plus CHASE and FLY TO buttons on the shared chase controller.
 */
(() => {
  'use strict';

  const CFG = {
    pollMs: 30_000,
    minGapMs: 10_000,
    // Hulls move at most ~15 m/s, so 8 Hz is smooth and leaves the render
    // thread to the globe. This used to run at display rate for all 800 ships.
    stepMs: 120,
    // Off-screen hulls are culled twice a second; a 1 km pad hides the join.
    cullMs: 500,
    // A details request that failed is retried rather than blocked for the
    // whole session.
    detailsRetryMs: 60_000,
    maxDeadReckonS: 45,
    iconPx: 30,
    iconCanvasPx: 128,
    // 3 kt: below this a hull is manoeuvring or moored and a wake looks wrong.
    wakeMinMs: 3 * 0.514444,
    wakeSeconds: 16,
    // Every wake is its own polyline and material; 160 of them cost more than
    // they add once the view is busy, so only the nearest movers keep one.
    wakeMax: 80,
    modelRangeM: 60_000,
    // Each 3D hull is a multi-material draw; 10 is plenty of foreground detail.
    modelMax: 10,
    modelStepMs: 1_000,
    wakeStepMs: 2_000,
    // The SDN index is native and already parsed, so this is only a set lookup;
    // a slow tick keeps it off the frame budget while pins stream in.
    sdnStepMs: 5_000,
    modelScale: 1.0,
    modelMinPixels: 56,
    cargoModelUrl: 'ship_cargo.glb',
    sarModelUrl: 'ship_sar.glb',
    // Exactly as many hulls as modelMax: every pooled model is shown (and its
    // shader compiled) in the first seconds, so a pan never hits a cold one.
    cargoModelCount: 8,
    sarModelCount: 2,
    // Ships are modelled bow = -Y, up = +Z, exactly like the aircraft fleet, so
    // the glTF export puts the bow on +Z and the same -90 degree offset applies.
    modelHeadingOffset: -Math.PI / 2,
  };

  const KT = 0.514444;
  const DEG = Math.PI / 180;

  const COLORS = {
    cargo: '#f5a524',
    tanker: '#ef5350',
    passenger: '#4f8cff',
    sar: '#ff7a1a',
    fishing: '#57d68d',
    other: '#aab4c3',
  };

  const LABELS = {
    cargo: 'CARGO',
    tanker: 'TANKER',
    passenger: 'PASSENGER',
    sar: 'SAR / SERVICE',
    fishing: 'FISHING',
    other: 'OTHER',
  };

  const state = {
    viewer: null,
    enabled: false,
    filter: 'all',
    billboards: null,
    wakes: null,
    halos: null,
    // IMO numbers on the OFAC list, as strings. Empty until the native index
    // answers, which is why the halo pass retries instead of caching a miss.
    sanctioned: new Set(),
    sanctionedLoaded: false,
    lastSdnMs: 0,
    byMmsi: new Map(),
    selectedMmsi: null,
    details: new Map(),
    detailsPending: new Set(),
    // MMSI -> ms when the lookup failed, so it can be retried later.
    detailsFailed: new Map(),
    pools: { cargo: [], sar: [] },
    lastReqMs: 0,
    lastStepMs: 0,
    warmQueue: [],
    warming: null,
    warmFrames: 0,
    lastCullMs: 0,
    lastModelMs: 0,
    lastWakeMs: 0,
    cullRect: null,
    cullCarto: null,
    pollTimer: 0,
    statusNote: 'OFF',
    ui: {},
  };

  function bridge() {
    return typeof window.GEVAndroid === 'object' ? window.GEVAndroid : null;
  }

  /**
   * One OFAC lookup, cached per IMO. The native index is already in memory, so
   * this is a cheap synchronous call, but it is wrapped because a WebView
   * bridge can be absent (desktop preview) or throw.
   */
  const sanctionsCache = new Map();

  function sanctionsHit(subject) {
    const imo = Number(subject && subject.imo) || 0;
    const name = String((subject && subject.name) || '');
    if (!imo && !name) return null;
    const key = imo ? 'imo:' + imo : 'name:' + name;
    if (sanctionsCache.has(key)) return sanctionsCache.get(key);
    let hit = null;
    try {
      const native = bridge();
      if (native && typeof native.checkSanctions === 'function') {
        const raw = native.checkSanctions(JSON.stringify({ imo, name }));
        // An empty answer means the index is still loading. Do not cache it,
        // or a tap made during startup would never show its badge.
        if (!raw) return null;
        const parsed = JSON.parse(raw);
        if (parsed && parsed.hit) hit = parsed;
      }
    } catch (err) {
      hit = null;
    }
    sanctionsCache.set(key, hit);
    return hit;
  }

  function log(msg) {
    const api = bridge();
    if (api && typeof api.log === 'function') api.log('ships: ' + msg);
  }

  const CATEGORY_LABEL = (category) => LABELS[category] || LABELS.other;

  // Only used as a fallback when the Kotlin push predates the decoded field.
  const NAV_TEXT = [
    'UNDER WAY', 'AT ANCHOR', 'NOT UNDER COMMAND', 'RESTRICTED MANOEUVRABILITY',
    'CONSTRAINED BY DRAUGHT', 'MOORED', 'AGROUND', 'FISHING',
    'UNDER SAIL', 'HIGH-SPEED CRAFT', 'WING IN GROUND', 'RESERVED',
    'RESERVED', 'RESERVED', 'AIS-SART', 'UNDEFINED',
  ];

  function navTextFor(navStat) {
    if (!Number.isFinite(navStat) || navStat < 0) return '';
    return NAV_TEXT[navStat] || '';
  }

  // ── Icons ──────────────────────────────────────────────────────────────────

  const iconCache = new Map();

  /** Top-down hull pointing up, tinted by category; selected gets a halo. */
  function vesselIcon(category, selected) {
    const key = category + (selected ? ':s' : '');
    const cached = iconCache.get(key);
    if (cached) return cached;

    const size = CFG.iconCanvasPx;
    const canvas = document.createElement('canvas');
    canvas.width = size;
    canvas.height = size;
    const g = canvas.getContext('2d');
    const color = COLORS[category] || COLORS.other;

    g.translate(size / 2, size / 2);

    // Hull silhouette: fine bow at the top, square transom at the bottom.
    g.beginPath();
    g.moveTo(0, -54);
    g.bezierCurveTo(11, -42, 17, -16, 17, 6);
    g.lineTo(15, 44);
    g.lineTo(-15, 44);
    g.lineTo(-17, 6);
    g.bezierCurveTo(-17, -16, -11, -42, 0, -54);
    g.closePath();
    g.fillStyle = color;
    g.fill();
    g.lineWidth = selected ? 5 : 3.5;
    g.strokeStyle = selected ? '#ffffff' : 'rgba(5, 9, 14, 0.85)';
    g.stroke();

    // Deck hatch and bow notch: enough internal contrast to read at 30 px.
    g.fillStyle = 'rgba(5, 9, 14, 0.34)';
    g.fillRect(-7, -8, 14, 42);
    g.fillStyle = 'rgba(255, 255, 255, 0.6)';
    g.beginPath();
    g.moveTo(0, -42);
    g.lineTo(7, -24);
    g.lineTo(-7, -24);
    g.closePath();
    g.fill();

    const url = canvas.toDataURL('image/png');
    iconCache.set(key, url);
    return url;
  }

  function iconScale(rec) {
    return ((rec.mmsi === state.selectedMmsi ? CFG.iconPx * 1.45 : CFG.iconPx)) / CFG.iconCanvasPx;
  }

  function applyIcon(rec) {
    if (!rec.bb) return;
    rec.bb.image = vesselIcon(rec.category, rec.mmsi === state.selectedMmsi);
    rec.bb.scale = iconScale(rec);
  }

  // ── Geometry helpers ───────────────────────────────────────────────────────

  /** Moves a lat/lon by `metres` along a bearing (radians, clockwise from N). */
  function offsetLatLon(lat, lon, metres, bearing) {
    const dLat = (metres * Math.cos(bearing)) / 111_320;
    const cosLat = Math.max(0.05, Math.cos(lat * DEG));
    const dLon = (metres * Math.sin(bearing)) / (111_320 * cosLat);
    return [lat + dLat, lon + dLon];
  }

  /**
   * Advances a vessel from its last poll along course and speed. Capped so a
   * stalled feed cannot send ships sailing off the planet.
   */
  function advance(rec, nowMs) {
    if (!rec || !Number.isFinite(rec.baseLat)) return rec ? rec.cart : null;
    if (!rec.cart) rec.cart = Cesium.Cartesian3.fromDegrees(rec.baseLon, rec.baseLat, 2);
    if (rec.speedMs <= 0.05) return rec.cart;

    const dt = Math.min(Math.max(0, (nowMs - rec.baseMs) / 1000), CFG.maxDeadReckonS);
    if (dt <= 0) return rec.cart;

    const [lat, lon] = offsetLatLon(rec.baseLat, rec.baseLon, rec.speedMs * dt, rec.courseDeg * DEG);
    rec.lat = lat;
    rec.lon = lon;
    rec.cart = Cesium.Cartesian3.fromDegrees(lon, lat, 2, Cesium.Ellipsoid.WGS84, rec.cart);
    return rec.cart;
  }

  // ── Toggle / filter UI ─────────────────────────────────────────────────────

  function setNote(text) {
    state.statusNote = text;
    const note = document.getElementById('shipsStatus');
    if (note) note.textContent = text;
    const row = document.getElementById('layerShips');
    if (row) row.setAttribute('aria-pressed', String(state.enabled));
  }

  function renderToggle() {
    const row = document.getElementById('layerShips');
    if (row) row.setAttribute('aria-pressed', String(state.enabled));
    const filters = document.getElementById('shipFilters');
    if (filters) filters.hidden = !state.enabled;
    setNote(state.statusNote);
    if (!state.enabled) {
      const note = document.getElementById('shipsStatus');
      if (note) note.textContent = 'OFF';
    }
  }

  function matches(rec) {
    if (state.filter === 'all') return true;
    if (state.filter === 'pass') return rec.category === 'passenger';
    return rec.category === state.filter;
  }

  function setFilter(filter) {
    state.filter = filter;
    for (const button of document.querySelectorAll('#shipFilter button')) {
      button.classList.toggle('on', button.dataset.ship === filter);
    }
    if (state.selectedMmsi) {
      const rec = state.byMmsi.get(state.selectedMmsi);
      if (rec && !matches(rec)) clearSelection();
    }
    for (const rec of state.byMmsi.values()) {
      const visible = state.enabled && matches(rec);
      rec.visible = visible;
      if (rec.bb) rec.bb.show = visible && rec.inView !== false && !rec.hasModel;
      if (rec.wake) rec.wake.show = visible && rec.inView !== false && rec.speedMs > CFG.wakeMinMs;
    }
  }

  // ── Data from Kotlin ───────────────────────────────────────────────────────

  function setVessels(list) {
    if (!state.viewer || !state.billboards || !Array.isArray(list)) return;

    const nowMs = Date.now();
    const seen = new Set();
    for (const entry of list) {
      if (!entry || !Number.isFinite(entry.la) || !Number.isFinite(entry.lo)) continue;
      const mmsi = entry.m;
      if (!mmsi) continue;
      seen.add(mmsi);

      const existing = state.byMmsi.get(mmsi);
      const category = COLORS[entry.k] ? entry.k : 'other';
      if (existing) {
        // A fresh fix resets the dead-reckoning origin.
        existing.name = entry.n || existing.name;
        existing.baseLat = entry.la;
        existing.baseLon = entry.lo;
        existing.lat = entry.la;
        existing.lon = entry.lo;
        existing.baseMs = nowMs;
        existing.speedMs = Number(entry.s) || 0;
        existing.courseDeg = Number(entry.c) || 0;
        existing.headingDeg = Number(entry.h) || existing.courseDeg;
        existing.destination = entry.d || existing.destination;
        existing.shipType = entry.t || 0;
        existing.callSign = entry.cs || '';
        existing.navStat = Number.isFinite(entry.ns) ? entry.ns : -1;
        existing.navText = entry.nst || existing.navText || navTextFor(existing.navStat);
        existing.imo = entry.im || 0;
        existing.draughtM = Number(entry.dr) || 0;
        existing.lengthM = Number(entry.ln) || 0;
        existing.beamM = Number(entry.bm) || 0;
        existing.etaText = entry.et || '';
        existing.rotDeg = Number(entry.rot) || 0;
        existing.flag = entry.ct || existing.flag || '';
        existing.flagCode = entry.cc || existing.flagCode || '';
        existing.category = category;
        existing.visible = state.enabled && matches(existing);
        existing.cart = Cesium.Cartesian3.fromDegrees(entry.lo, entry.la, 2, Cesium.Ellipsoid.WGS84, existing.cart);
        existing.bb.position = existing.cart;
        existing.bbRotation = null;
        applyIcon(existing);
        existing.bb.show = existing.visible && !existing.hasModel;
        continue;
      }

      const rec = {
        mmsi,
        name: entry.n || '',
        baseLat: entry.la,
        baseLon: entry.lo,
        lat: entry.la,
        lon: entry.lo,
        baseMs: nowMs,
        speedMs: Number(entry.s) || 0,
        courseDeg: Number(entry.c) || 0,
        headingDeg: Number(entry.h) || Number(entry.c) || 0,
        destination: entry.d || '',
        shipType: entry.t || 0,
        callSign: entry.cs || '',
        navStat: Number.isFinite(entry.ns) ? entry.ns : -1,
        navText: entry.nst || navTextFor(Number.isFinite(entry.ns) ? entry.ns : -1),
        imo: entry.im || 0,
        draughtM: Number(entry.dr) || 0,
        lengthM: Number(entry.ln) || 0,
        beamM: Number(entry.bm) || 0,
        etaText: entry.et || '',
        rotDeg: Number(entry.rot) || 0,
        flag: entry.ct || '',
        flagCode: entry.cc || '',
        category,
        visible: false,
        inView: true,
        hasModel: false,
        bb: null,
        wake: null,
        cart: Cesium.Cartesian3.fromDegrees(entry.lo, entry.la, 2),
      };
      rec.visible = state.enabled && matches(rec);
      rec.bb = state.billboards.add({
        image: vesselIcon(rec.category, false),
        scale: iconScale(rec),
        verticalOrigin: Cesium.VerticalOrigin.CENTER,
        horizontalOrigin: Cesium.HorizontalOrigin.CENTER,
        position: rec.cart,
        show: rec.visible,
        id: 'ship:' + mmsi,
        // Icons stay readable when zoomed out over the Gulf, then give way to
        // the 3D hull inside 60 km.
        scaleByDistance: new Cesium.NearFarScalar(2e4, 1.0, 1.2e6, 0.75),
      });
      state.byMmsi.set(mmsi, rec);
    }

    for (const [mmsi, rec] of [...state.byMmsi]) {
      if (seen.has(mmsi)) continue;
      if (rec.bb) state.billboards.remove(rec.bb);
      if (rec.wake) state.wakes.remove(rec.wake);
      if (rec.halo) state.halos.remove(rec.halo);
      state.byMmsi.delete(mmsi);
      if (state.selectedMmsi === mmsi) clearSelection();
    }

    if (state.enabled) {
      setNote(state.byMmsi.size ? 'LIVE \u00b7 ' + state.byMmsi.size : 'NO DATA');
      state.lastDataMs = nowMs;
    } else {
      for (const rec of state.byMmsi.values()) {
        rec.bb.show = false;
        if (rec.wake) rec.wake.show = false;
      }
    }
  }

  function vesselsFailed() {
    if (!state.enabled) return;
    setNote('OFFLINE');
  }

  // ── Polling ────────────────────────────────────────────────────────────────

  function request(force = false) {
    if (!state.enabled) return;
    const now = Date.now();
    if (!force && now - state.lastReqMs < CFG.minGapMs) return;
    state.lastReqMs = now;
    setNote(state.byMmsi.size ? 'LIVE \u00b7 ' + state.byMmsi.size : 'LOADING');
    const api = bridge();
    if (api && typeof api.requestVessels === 'function') api.requestVessels();
  }

  function setEnabled(on) {
    const wanted = !!on;
    if (state.enabled === wanted) {
      if (wanted) request();
      return;
    }
    state.enabled = wanted;
    const row = document.getElementById('layerShips');
    if (row) row.setAttribute('aria-pressed', String(wanted));

    if (!wanted) {
      for (const rec of state.byMmsi.values()) {
        rec.bb.show = false;
        if (rec.wake) rec.wake.show = false;
      }
      clearSelection();
      for (const pool of Object.values(state.pools)) {
        for (const entry of pool) {
          entry.mmsi = null;
          entry.model.modelMatrix = Cesium.Matrix4.IDENTITY;
        }
      }
      for (const rec of state.byMmsi.values()) rec.hasModel = false;
      state.statusNote = 'OFF';
    } else {
      for (const rec of state.byMmsi.values()) {
        rec.visible = matches(rec);
        rec.bb.show = rec.visible && rec.inView !== false && !rec.hasModel;
        if (rec.wake) {
          rec.wake.show = rec.visible && rec.inView !== false && rec.speedMs > CFG.wakeMinMs;
        }
      }
      if (state.byMmsi.size) {
        state.statusNote = 'LIVE \u00b7 ' + state.byMmsi.size;
        state.lastReqMs = 0;
      }
    }
    renderToggle();
    if (wanted) request(true);
  }

  // ── 3D model level of detail ───────────────────────────────────────────────

  const hpr = new Cesium.HeadingPitchRoll();
  const modelMatrix = new Cesium.Matrix4();
  const warmPosition = new Cesium.Cartesian3();
  const warmMatrix = new Cesium.Matrix4();
  const warmScale = new Cesium.Cartesian3(0.0001, 0.0001, 0.0001);

  /** Parked inside the globe: invisible, but never hidden (show toggles relink). */
  function parkEntry(entry) {
    entry.model.modelMatrix = Cesium.Matrix4.IDENTITY;
  }

  /**
   * Builds one parked model's draw commands and WebGL program up front so the
   * first real assignment cannot stall a pan. The model sits 500 m ahead of
   * the camera at 1/10000 scale with minimumPixelSize temporarily zero, so it
   * can never be seen, and is held there for two rendered frames.
   */
  function warmNextModel() {
    const viewer = state.viewer;
    if (!viewer) return;
    let entry = state.warming;
    if (!entry) {
      while (state.warmQueue.length) {
        const candidate = state.warmQueue.shift();
        if (!candidate.warmed && candidate.mmsi === null) { entry = candidate; break; }
      }
      if (!entry) return;
      if (!entry.model.ready) { state.warmQueue.push(entry); return; }
      state.warming = entry;
      state.warmFrames = 0;
      entry.savedMinPixels = entry.model.minimumPixelSize;
      entry.model.minimumPixelSize = 0;
      const camera = viewer.camera;
      Cesium.Cartesian3.multiplyByScalar(camera.directionWC, 500, warmPosition);
      Cesium.Cartesian3.add(camera.positionWC, warmPosition, warmPosition);
      Cesium.Matrix4.fromTranslation(warmPosition, warmMatrix);
      Cesium.Matrix4.multiplyByScale(warmMatrix, warmScale, entry.model.modelMatrix);
      return;
    }
    state.warmFrames++;
    if (state.warmFrames < 2) return;
    entry.model.minimumPixelSize = entry.savedMinPixels;
    parkEntry(entry);
    entry.warmed = true;
    state.warming = null;
  }

  function loadModelPool(pool, url, count, label, animate) {
    for (let i = 0; i < count; i++) {
      Cesium.Model.fromGltfAsync({
        url,
        // Shown from the start at the earth's centre: hiding a pooled model
        // and showing it again makes Cesium relink its shader program, which
        // blocks the main thread for a fifth of a second mid-pan.
        show: true,
        scale: CFG.modelScale,
        minimumPixelSize: CFG.modelMinPixels,
        colorBlendMode: Cesium.ColorBlendMode.MIX,
        colorBlendAmount: 0.0,
        // Same calibrated headlight as the aircraft fleet: Cesium has no IBL,
        // so a 1x camera light reads the hull almost black.
        lightColor: new Cesium.Cartesian3(7.0, 7.0, 7.0),
      })
        .then((model) => {
          if (!state.viewer) return;
          state.viewer.scene.primitives.add(model);
          if (animate && model.activeAnimations) {
            const play = () => {
              try {
                model.activeAnimations.addAll({ loop: Cesium.ModelAnimationLoop.REPEAT });
              } catch (error) {
                log(`${label} animation unavailable: ` + (error && error.message));
              }
            };
            if (model.ready) play();
            else model.readyEvent.addEventListener(play);
          }
          const enqueue = () => {
            const entry = { model, mmsi: null, matrix: null, warmed: false };
            pool.push(entry);
            state.warmQueue.push(entry);
          };
          // fromGltfAsync can resolve before the model is ready, and a model
          // has no draw commands to warm until it is.
          if (model.ready) enqueue();
          else model.readyEvent.addEventListener(enqueue);
        })
        .catch((error) => {
          if (i === 0) log(`${label} 3D model unavailable, icons only: ` + (error && error.message));
        });
    }
  }

  function initModelPools() {
    loadModelPool(state.pools.cargo, CFG.cargoModelUrl, CFG.cargoModelCount, 'ship_cargo', false);
    loadModelPool(state.pools.sar, CFG.sarModelUrl, CFG.sarModelCount, 'ship_sar', true);
  }

  function poolFor(rec) {
    return rec.category === 'sar' ? state.pools.sar : state.pools.cargo;
  }

  /**
   * Assigns the nearest hulls inside 60 km to pooled models. Re-running this is
   * cheap: entries are just pointers, so there is no asset reload when the
   * nearest set changes as the camera moves.
   */
  /**
   * Keeps pooled models on the same hulls while they stay in range. Swapping
   * a hull's model makes Cesium rebuild and relink that model's shader
   * program, which blocks the main thread for up to half a second; with a
   * city-scale view the nearest-10 set changes constantly, so a slot is only
   * freed when its hull is really gone (out of range or filtered out).
   */
  function assignModels() {
    const eye = state.viewer.camera.positionWC;
    let assigned = 0;

    for (const pool of Object.values(state.pools)) {
      for (const entry of pool) {
        if (entry.mmsi === null) continue;
        const rec = state.byMmsi.get(entry.mmsi);
        const keep =
          rec &&
          rec.visible &&
          rec.cart &&
          Cesium.Cartesian3.distance(eye, rec.cart) <= CFG.modelRangeM;
        if (keep) {
          assigned++;
          continue;
        }
        if (rec) {
          rec.hasModel = false;
          rec.bb.show = rec.visible && rec.inView !== false;
        }
        entry.mmsi = null;
        // Park it inside the globe rather than hiding it.
        entry.model.modelMatrix = Cesium.Matrix4.IDENTITY;
      }
    }

    if (assigned >= CFG.modelMax) return;
    const ranked = [];
    for (const rec of state.byMmsi.values()) {
      if (!rec.visible || !rec.inView || rec.hasModel || !rec.cart) continue;
      const distance = Cesium.Cartesian3.distance(eye, rec.cart);
      if (distance > CFG.modelRangeM) continue;
      ranked.push({ rec, distance });
    }
    ranked.sort((a, b) => a.distance - b.distance);

    for (const { rec } of ranked) {
      if (assigned >= CFG.modelMax) break;
      const pool = poolFor(rec);
      const free = pool.find((entry) => entry.mmsi === null && entry.warmed);
      if (!free) continue;
      free.mmsi = rec.mmsi;
      rec.hasModel = true;
      rec.bb.show = false;
      assigned++;
    }
  }

  function releaseModels() {
    for (const pool of Object.values(state.pools)) {
      for (const entry of pool) {
        entry.mmsi = null;
        parkEntry(entry);
      }
    }
    for (const rec of state.byMmsi.values()) {
      if (!rec.hasModel) continue;
      rec.hasModel = false;
      rec.bb.show = rec.visible && rec.inView !== false;
    }
  }

  // ── Wakes ──────────────────────────────────────────────────────────────────

  const WAKE_COLOR = Cesium.Color.fromCssColorString('#eaf4ff').withAlpha(0.32);

  function wakePositions(rec) {
    const back = 10 + rec.speedMs * CFG.wakeSeconds;
    const spread = 4 + back * 0.42;
    const astern = rec.courseDeg * DEG + Math.PI;
    const [sLat, sLon] = offsetLatLon(rec.lat, rec.lon, back * 0.35, astern);
    const [lLat, lLon] = offsetLatLon(sLat, sLon, spread, astern + 0.34);
    const [rLat, rLon] = offsetLatLon(sLat, sLon, spread, astern - 0.34);
    return [
      Cesium.Cartesian3.fromDegrees(lLon, lLat, 1),
      Cesium.Cartesian3.fromDegrees(sLon, sLat, 1),
      Cesium.Cartesian3.fromDegrees(rLon, rLat, 1),
    ];
  }

  function rebuildWakes() {
    if (!state.wakes) return;
    let count = 0;
    for (const rec of state.byMmsi.values()) {
      const wants =
        state.enabled && rec.visible && rec.inView !== false && rec.speedMs > CFG.wakeMinMs;
      if (!wants) {
        if (rec.wake) rec.wake.show = false;
        continue;
      }
      if (!rec.wake) {
        if (count >= CFG.wakeMax) continue;
        rec.wake = state.wakes.add({
          positions: wakePositions(rec),
          width: 1.4,
          material: Cesium.Material.fromType('Color', { uniforms: { color: WAKE_COLOR } }),
          show: true,
        });
      } else {
        rec.wake.positions = wakePositions(rec);
        rec.wake.show = true;
      }
      count++;
    }
  }

  // ── Sanctions halos ────────────────────────────────────────────────────────

  const HALO_COLOR = '#ff8a6a';
  let haloImage = '';

  /** A ring, not a tint: the hull icon keeps its own category colour. */
  function sanctionedHaloImage() {
    if (haloImage) return haloImage;
    const size = 128;
    const canvas = document.createElement('canvas');
    canvas.width = size;
    canvas.height = size;
    const g = canvas.getContext('2d');
    const centre = size / 2;
    g.beginPath();
    g.arc(centre, centre, 52, 0, Math.PI * 2);
    g.strokeStyle = HALO_COLOR;
    g.lineWidth = 7;
    g.stroke();
    g.beginPath();
    g.arc(centre, centre, 40, 0, Math.PI * 2);
    g.strokeStyle = 'rgba(255, 138, 106, 0.38)';
    g.lineWidth = 4;
    g.stroke();
    haloImage = canvas.toDataURL('image/png');
    return haloImage;
  }

  /**
   * Pulls the SDN IMO list once. An empty answer means the native index is
   * still loading, so `sanctionedLoaded` stays false and the next tick asks
   * again rather than marking the whole globe clean for the session.
   */
  function applySanctionIndex() {
    if (state.sanctionedLoaded) return;
    const native = bridge();
    if (!native || typeof native.sanctionedImos !== 'function') return;
    try {
      const raw = native.sanctionedImos();
      if (!raw) return;
      const list = JSON.parse(raw);
      if (!Array.isArray(list)) return;
      state.sanctioned = new Set(list.map(String));
      state.sanctionedLoaded = true;
      log('SDN: ' + state.sanctioned.size + ' sanctioned hulls indexed');
    } catch (error) {
      log('SDN index failed: ' + ((error && error.message) || error));
    }
  }

  /**
   * Adds or removes one ring per sanctioned hull. This is a set lookup against
   * an index that is already in memory, so it never touches the network.
   */
  function refreshSanctionHalos() {
    applySanctionIndex();
    if (!state.halos || !state.sanctioned.size) return;
    for (const rec of state.byMmsi.values()) {
      const listed = !!rec.imo && state.sanctioned.has(String(rec.imo));
      if (listed === !!rec.halo) continue;
      if (!listed) {
        state.halos.remove(rec.halo);
        rec.halo = null;
        continue;
      }
      rec.halo = state.halos.add({
        image: sanctionedHaloImage(),
        scale: 0.62,
        verticalOrigin: Cesium.VerticalOrigin.CENTER,
        horizontalOrigin: Cesium.HorizontalOrigin.CENTER,
        position: rec.cart,
        show: state.enabled && rec.visible && rec.inView !== false,
        scaleByDistance: new Cesium.NearFarScalar(2e4, 0.85, 1.2e6, 0.4),
        id: 'sdn:' + rec.mmsi,
      });
    }
  }

  // ── Frame loop ─────────────────────────────────────────────────────────────

  /**
   * Marks which hulls are on screen. Cesium walks every billboard and this
   * layer dead-reckons every hull each tick, so without a cull a city-scale
   * pan pays for all 800 ships even when only a handful are visible.
   */
  function cullToViewport() {
    const camera = state.viewer.camera;
    const view = camera.computeViewRectangle(Cesium.Ellipsoid.WGS84);
    let rect = null;
    if (view) {
      if (!state.cullRect) state.cullRect = new Cesium.Rectangle();
      // A small pad keeps a hull that is about to slide in from popping late.
      const pad = 0.01;
      const out = state.cullRect;
      out.west = view.west - pad;
      out.east = view.east + pad;
      out.south = Math.max(view.south - pad, -Cesium.Math.PI_OVER_TWO);
      out.north = Math.min(view.north + pad, Cesium.Math.PI_OVER_TWO);
      // computeViewRectangle returns the whole globe when zoomed far out; the
      // padded copy must not run past the valid longitude range.
      if (out.east - out.west >= Cesium.Math.TWO_PI) {
        out.west = -Math.PI;
        out.east = Math.PI;
      } else if (view.west <= view.east) {
        out.west = Math.max(out.west, -Math.PI);
        out.east = Math.min(out.east, Math.PI);
      }
      rect = out;
    }
    if (!state.cullCarto) state.cullCarto = new Cesium.Cartographic();
    const carto = state.cullCarto;
    const occluder = new Cesium.EllipsoidalOccluder(
      Cesium.Ellipsoid.WGS84,
      camera.positionWC,
    );
    for (const rec of state.byMmsi.values()) {
      let inView = true;
      if (rect) {
        carto.longitude = rec.lon * DEG;
        carto.latitude = rec.lat * DEG;
        inView = Cesium.Rectangle.contains(rect, carto) && occluder.isPointVisible(rec.cart);
      }
      rec.inView = inView;
      rec.bb.show = state.enabled && rec.visible && inView && !rec.hasModel;
      if (rec.halo) rec.halo.show = state.enabled && rec.visible && inView;
      if (rec.wake) {
        rec.wake.show =
          state.enabled && rec.visible && inView && rec.speedMs > CFG.wakeMinMs;
      }
    }
  }

  function step(nowMs) {
    const now = performance.now();
    if (now - state.lastCullMs >= CFG.cullMs) {
      state.lastCullMs = now;
      cullToViewport();
    }
    if (now - state.lastModelMs >= CFG.modelStepMs) {
      state.lastModelMs = now;
      assignModels();
    }
    if (now - state.lastWakeMs >= CFG.wakeStepMs) {
      state.lastWakeMs = now;
      rebuildWakes();
    }
    if (now - state.lastSdnMs >= CFG.sdnStepMs) {
      state.lastSdnMs = now;
      refreshSanctionHalos();
    }

    const cameraHeading = state.viewer.camera.heading;
    for (const rec of state.byMmsi.values()) {
      const haloOn = !!(rec.halo && rec.halo.show);
      // bb.show accounts for the filter, the viewport cull and the 3D-model
      // hand-off; the halo is independent of that hand-off, so it is the other
      // reason a hull may still need its position moved this tick.
      if (!rec.bb.show && !haloOn) continue;
      const cart = rec.speedMs > 0.05 ? advance(rec, nowMs) : rec.cart;
      if (rec.bb.show) rec.bb.position = cart;
      if (haloOn) rec.halo.position = cart;
      if (!rec.bb.show) continue;
      const rotation = cameraHeading - rec.courseDeg * DEG;
      if (rec.bbRotation !== rotation) {
        rec.bb.rotation = rotation;
        rec.bbRotation = rotation;
      }
    }

    for (const pool of Object.values(state.pools)) {
      for (const entry of pool) {
        if (entry.mmsi === null) continue;
        const rec = state.byMmsi.get(entry.mmsi);
        if (!rec || !rec.visible) {
          entry.mmsi = null;
          entry.model.modelMatrix = Cesium.Matrix4.IDENTITY;
          // Hand the hull back to its icon immediately, otherwise a ship
          // re-entering the view stays invisible until the next assignment.
          if (rec) {
            rec.hasModel = false;
            rec.bb.show = rec.visible && rec.inView;
          }
          continue;
        }
        const cart = advance(rec, nowMs);
        hpr.heading = rec.courseDeg * DEG + CFG.modelHeadingOffset;
        hpr.pitch = 0;
        hpr.roll = 0;
        if (!entry.matrix) entry.matrix = new Cesium.Matrix4();
        Cesium.Transforms.headingPitchRollToFixedFrame(
          cart,
          hpr,
          Cesium.Ellipsoid.WGS84,
          Cesium.Transforms.eastNorthUpToFixedFrame,
          entry.matrix,
        );
        entry.model.modelMatrix = entry.matrix;
      }
    }

    if (state.selectedMmsi) {
      // The global wake rebuild is throttled to 2 s for performance; keep the
      // one hull under the camera attached at full rate or it visibly detaches
      // while chasing.
      const selected = state.byMmsi.get(state.selectedMmsi);
      if (selected && selected.wake && selected.wake.show && selected.speedMs > CFG.wakeMinMs) {
        selected.wake.positions = wakePositions(selected);
      }
      updateLiveCard();
    }
  }

  // ── Card and selection ─────────────────────────────────────────────────────

  function fmt(value, fallback) {
    return value === null || value === undefined || value === '' ? fallback : value;
  }

  function esc(value) {
    return String(value)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  /** ISO country code -> regional-indicator flag, when the font has it. */
  function flagEmoji(code) {
    if (!code || code.length !== 2) return '';
    const base = 0x1f1e6;
    return String.fromCodePoint(
      base + code.charCodeAt(0) - 65,
      base + code.charCodeAt(1) - 65,
    );
  }

  const knots = (ms) => Math.round(ms / KT);

  function paintChase(rec) {
    const api = window.GEVLite;
    const chasing = api && typeof api.isChasing === 'function' && api.isChasing('ship:' + rec.mmsi);
    const label = chasing ? 'RELEASE' : 'CHASE';
    if (state.ui.chase.textContent !== label) state.ui.chase.textContent = label;
  }

  /** Per-frame telemetry only; the full card is rebuilt on select/details. */
  function updateLiveCard() {
    if (!state.selectedMmsi) return;
    const rec = state.byMmsi.get(state.selectedMmsi);
    if (!rec || !state.ui.card || state.ui.card.style.display === 'none') return;
    const speed = knots(rec.speedMs) + ' kt';
    const course = String(Math.round(rec.courseDeg) % 360).padStart(3, '0') + '\u00b0';
    const heading = String(Math.round(rec.headingDeg) % 360).padStart(3, '0') + '\u00b0';
    if (state.ui.speed.textContent !== speed) state.ui.speed.textContent = speed;
    if (state.ui.course.textContent !== course) state.ui.course.textContent = course;
    if (state.ui.heading.textContent !== heading) state.ui.heading.textContent = heading;
    paintChase(rec);
  }

  function specRow(label, value) {
    if (!value) return '';
    return `<div class="vc-spec"><span>${esc(label)}</span><b>${esc(value)}</b></div>`;
  }

  function updateCard() {
    if (!state.selectedMmsi || !state.ui.card) return;
    const rec = state.byMmsi.get(state.selectedMmsi);
    if (!rec) {
      clearSelection();
      return;
    }
    const key = String(rec.mmsi);
    const d = state.details.get(key) || null;
    const pn = d && d.portnet ? d.portnet : {};
    const wiki = d && d.wiki ? d.wiki : {};
    const photo = d && d.photo ? d.photo : null;

    const name = fmt(rec.name, 'MMSI ' + rec.mmsi);
    state.ui.name.textContent = name;

    const color = COLORS[rec.category] || COLORS.other;
    state.ui.card.style.borderLeftColor = color;
    state.ui.badge.textContent = CATEGORY_LABEL(rec.category);
    state.ui.badge.style.color = color;
    state.ui.badge.style.borderColor = color + '88';

    const flagCode = rec.flagCode || pn.flag || '';
    const flagText = [flagEmoji(flagCode), rec.flag || flagCode].filter(Boolean).join(' ').trim();
    state.ui.flag.hidden = !flagText;
    state.ui.flag.textContent = flagText;
    state.ui.nav.hidden = !rec.navText;
    state.ui.nav.textContent = rec.navText || '';

    const idBits = ['MMSI ' + rec.mmsi];
    if (rec.imo) idBits.unshift('IMO ' + rec.imo);
    if (rec.callSign) idBits.push('CALLSIGN ' + rec.callSign);
    state.ui.sub.textContent = idBits.join(' \u00b7 ');

    // OFAC cross-check: an exact IMO is a firm identifier, so the badge states
    // which field matched. Nothing is shown when the index has no entry.
    const sdn = sanctionsHit({ imo: rec.imo || 0, name: rec.name || '' });
    if (sdn) {
      // The pill is narrow: keep the badge short and put the SDN name, which
      // is what actually identifies the listing, on the id line.
      state.ui.badge.textContent = 'OFAC SDN';
      state.ui.badge.style.color = '#ff8a6a';
      state.ui.badge.style.borderColor = '#ff8a6a88';
      state.ui.card.style.borderLeftColor = '#ff8a6a';
      state.ui.sub.textContent =
        idBits.join(' \u00b7 ') + '  \u00b7  OFAC SDN: ' + sdn.name;
    }

    // Photo: credit sits on the image, so it can never push the card taller.
    if (photo && photo.src) {
      state.ui.photo.alt = name;
      state.ui.photo.classList.remove('loaded');
      state.ui.photo.src = photo.src;
      if (state.ui.photo.complete && state.ui.photo.naturalWidth > 0) {
        state.ui.photo.classList.add('loaded');
      }
      state.ui.photoBox.hidden = false;
      state.ui.photo.dataset.link = photo.link || '';
      const credit = [photo.by, photo.license].filter(Boolean).join(' \u00b7 ');
      state.ui.credit.textContent = credit ? '\u00a9 ' + credit : '';
      state.ui.credit.hidden = !credit;
    } else {
      state.ui.photoBox.hidden = true;
    }

    // Voyage: official Portnet call first, AIS destination as the fallback.
    const hasVoyage = !!(pn.prev || pn.port || pn.next || rec.destination);
    state.ui.voyage.hidden = !hasVoyage;
    if (hasVoyage) {
      // A Portnet call gives a real route; AIS alone only has a destination,
      // which reads better as a labelled value than as "— → DEST".
      const official = !!(pn.port || pn.prev || pn.next);
      state.ui.routeLabel.hidden = official;
      state.ui.prev.hidden = !official || !pn.prev;
      state.ui.arrow.hidden = !official || !pn.prev;
      state.ui.prev.textContent = pn.prev || '';
      state.ui.port.textContent = pn.port || rec.destination || '\u2014';
      // Berth and next port get their own row: three long port names on one
      // line just ellipsised all of them on a phone.
      const showBerth = official && !!(pn.berth || pn.next);
      state.ui.berthRow.hidden = !showBerth;
      if (showBerth) {
        state.ui.berth.textContent = pn.berth || '\u2014';
        state.ui.next.textContent = pn.next || '\u2014';
      }
      const times = [];
      if (pn.eta) times.push('ETA ' + pn.eta);
      if (pn.ata) times.push('ATA ' + pn.ata);
      if (pn.etd) times.push('ETD ' + pn.etd);
      if (!times.length && rec.etaText) times.push('ETA ' + rec.etaText);
      state.ui.times.textContent = times.join('  \u00b7  ');
      state.ui.times.hidden = times.length === 0;
    }

    state.ui.speed.textContent = knots(rec.speedMs) + ' kt';
    state.ui.course.textContent = String(Math.round(rec.courseDeg) % 360).padStart(3, '0') + '\u00b0';
    state.ui.heading.textContent = String(Math.round(rec.headingDeg) % 360).padStart(3, '0') + '\u00b0';
    state.ui.draught.textContent = rec.draughtM > 0 ? rec.draughtM.toFixed(1) + ' m' : '\u2014';

    const loa = rec.lengthM || (pn.loa ? Math.round(parseFloat(pn.loa)) : 0);
    const beam = rec.beamM || (pn.beam ? Math.round(parseFloat(pn.beam)) : 0);
    const dims = loa > 0
      ? (beam > 0 ? loa + ' m \u00d7 ' + beam + ' m' : loa + ' m')
      : '';
    const tonnage = [pn.gt ? pn.gt + ' GT' : '', pn.dwt ? pn.dwt + ' DWT' : '']
      .filter(Boolean)
      .join(' \u00b7 ');
    const built = [wiki.built, wiki.shipyard].filter(Boolean).join(' \u00b7 ');
    const capacity = wiki.capacity && !isNaN(Number(wiki.capacity))
      ? Number(wiki.capacity).toLocaleString('en-US')
      : wiki.capacity;

    state.ui.specs.innerHTML = [
      specRow('DIMENSIONS', dims),
      specRow('TONNAGE', tonnage),
      specRow('ICE CLASS', pn.ice),
      specRow('BUILT', built),
      specRow('OPERATOR', wiki.operator),
      specRow('OWNER', wiki.owner),
      specRow('CAPACITY', capacity),
      specRow('HOME PORT', wiki.homePort),
      specRow('REGISTRY', pn.registry),
      specRow('AGENT', pn.agent),
    ].filter(Boolean).join('');

    const pending = state.detailsPending.has(key);
    state.ui.more.hidden = !!d || detailsRetryBlocked(key) || !pending;
    state.ui.more.textContent = pending ? 'LOADING REGISTRY\u2026' : '';

    const wikiUrl = wiki.url && wiki.url.startsWith('https://') ? wiki.url : '';
    state.ui.wiki.hidden = !wikiUrl;
    state.ui.wiki.dataset.link = wikiUrl;
    paintChase(rec);
  }

  /**
   * True while a failed lookup is still cooling down. After that the next tap
   * asks again, so a source that was briefly unavailable does not leave the
   * card without a photo for the rest of the session.
   */
  function detailsRetryBlocked(key) {
    const failedAt = state.detailsFailed.get(key);
    if (!failedAt) return false;
    if (Date.now() - failedAt < CFG.detailsRetryMs) return true;
    state.detailsFailed.delete(key);
    return false;
  }

  function ensureDetails(rec) {
    const key = String(rec.mmsi);
    if (state.details.has(key) || state.detailsPending.has(key) || detailsRetryBlocked(key)) return;
    const api = bridge();
    if (!api || typeof api.requestVesselDetails !== 'function') return;
    state.detailsPending.add(key);
    api.requestVesselDetails(key, rec.imo || 0, rec.name || '');
    updateCard();
  }

  function setVesselDetails(mmsi, payload) {
    const key = String(mmsi);
    state.detailsPending.delete(key);
    state.detailsFailed.delete(key);
    state.details.set(key, payload || {});
    if (state.selectedMmsi === Number(mmsi)) updateCard();
  }

  function vesselDetailsFailed(mmsi) {
    const key = String(mmsi);
    state.detailsPending.delete(key);
    state.detailsFailed.set(key, Date.now());
    if (state.selectedMmsi === Number(mmsi)) updateCard();
  }

  function select(mmsi) {
    const rec = state.byMmsi.get(mmsi);
    if (!rec || !rec.visible) return;
    window.dispatchEvent(new CustomEvent('gev:dismissCards', { detail: 'ships' }));
    clearSelection();
    state.selectedMmsi = mmsi;
    applyIcon(rec);
    state.ui.card.style.display = 'flex';
    updateCard();
    ensureDetails(rec);
  }

  function clearSelection() {
    const rec = state.selectedMmsi ? state.byMmsi.get(state.selectedMmsi) : null;
    // Clear first: applyIcon decides the tint from state.selectedMmsi.
    state.selectedMmsi = null;
    if (rec) {
      rec.bb.scale = CFG.iconPx / CFG.iconCanvasPx;
      applyIcon(rec);
    }
    if (state.ui.card) state.ui.card.style.display = 'none';
  }

  function chaseSelected(high) {
    const rec = state.selectedMmsi ? state.byMmsi.get(state.selectedMmsi) : null;
    const api = window.GEVLite;
    if (!rec || !api || typeof api.startChase !== 'function') return;
    const id = 'ship:' + rec.mmsi;
    if (typeof api.isChasing === 'function' && api.isChasing(id)) {
      if (typeof api.stopChase === 'function') api.stopChase();
      return;
    }
    api.startChase({
      id,
      kind: 'vessel',
      name: rec.name || String(rec.mmsi),
      getCartesian: () => rec.cart,
      getHeading: () => Cesium.Math.toRadians(rec.headingDeg || rec.courseDeg),
      // CHASE rides just above the stern; FLY TO pulls back and up so the
      // whole hull and its wake sit in frame.
      getBack: () => (high ? 1600 : 420),
      getUp: () => (high ? 900 : 150),
    });
    paintChase(rec);
  }

  // ── UI injection ───────────────────────────────────────────────────────────

  function injectUi() {
    const style = document.createElement('style');
    style.textContent = `
      #vesselCard {
        position: absolute; left: 12px; right: 12px; bottom: 34px; max-width: 440px;
        display: none; flex-direction: column; max-height: 52vh;
        z-index: 9; pointer-events: none;
        background: rgba(8, 12, 18, 0.95); border: 1px solid #35404f;
        border-left: 4px solid #f5a524; border-radius: 7px;
        padding: 8px 10px 9px; color: #e8ecf2; font-family: monospace;
        box-shadow: 0 6px 22px rgba(0, 0, 0, 0.45);
      }
      #vesselCard .vc-top { display: flex; gap: 8px; align-items: flex-start; }
      #vesselCard .vc-id { flex: 1; min-width: 0; }
      #vesselCard .vc-head { display: flex; align-items: center; gap: 6px; pointer-events: auto; }
      #vesselCard .vc-name {
        min-width: 0; font-size: 13px; font-weight: 700; letter-spacing: 0.3px;
        overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
      }
      #vesselCard .vc-badge {
        flex: none; font-size: 8px; font-weight: 700; letter-spacing: 0.8px;
        border: 1px solid currentColor; border-radius: 3px; padding: 2px 5px;
      }
      #vesselCard .vc-close {
        margin-left: auto; pointer-events: auto; background: none; border: 0;
        color: #9aa4b2; font-size: 18px; line-height: 1; padding: 0 2px;
      }
      #vesselCard .vc-chips { display: flex; flex-wrap: wrap; gap: 4px; margin-top: 4px; }
      #vesselCard .vc-chip {
        font-size: 8px; letter-spacing: 0.5px; color: #aab4c3;
        border: 1px solid #35404f; border-radius: 3px; padding: 1px 4px; white-space: nowrap;
      }
      #vesselCard .vc-chip.nav { color: #39ff9e; border-color: #2c6a52; }
      #vesselCard .vc-sub {
        margin-top: 4px; font-size: 9px; color: #9aa4b2; line-height: 1.45;
        white-space: normal; overflow-wrap: anywhere;
      }
      #vesselCard .vc-photo {
        position: relative; flex: none; width: 132px; height: 76px; border-radius: 8px;
        overflow: hidden; background: #10161f; pointer-events: auto;
      }
      #vesselCard .vc-photo[hidden] { display: none; }
      #vesselCard .vc-photo img {
        width: 100%; height: 100%; object-fit: cover; display: block;
        opacity: 0; transition: opacity 250ms ease;
      }
      #vesselCard .vc-photo img.loaded { opacity: 1; }
      #vesselCard .vc-credit {
        position: absolute; left: 0; right: 0; bottom: 0; padding: 1px 3px;
        background: rgba(0, 0, 0, 0.62); font-size: 7px; color: #d8dee8;
        white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
      }
      #vesselCard .vc-voyage {
        margin-top: 7px; padding-top: 6px; border-top: 1px solid #232c38;
      }
      #vesselCard .vc-ports {
        display: flex; align-items: center; gap: 4px; font-size: 9px; color: #8f99a8;
        white-space: nowrap; overflow: hidden;
      }
      #vesselCard .vc-ports b {
        min-width: 0; max-width: 47%; color: #e8ecf2; font-weight: 700;
        overflow: hidden; text-overflow: ellipsis;
      }
      #vesselCard .vc-ports i { color: #5d6a7a; font-style: normal; flex: none; }
      #vesselCard .vc-berth {
        display: flex; align-items: baseline; gap: 4px; margin-top: 3px;
        font-size: 8px; color: #8f99a8; white-space: nowrap; overflow: hidden;
      }
      /* display:flex overrides the UA [hidden] rule, so restate it. */
      #vesselCard .vc-berth[hidden] { display: none; }
      #vesselCard .vc-route-label { flex: none; letter-spacing: 0.5px; color: #8f99a8; }
      #vesselCard .vc-route-label[hidden] { display: none; }
      #vesselCard .vc-berth span { flex: none; letter-spacing: 0.5px; }
      #vesselCard .vc-berth b {
        min-width: 0; color: #c8d2de; font-weight: 600;
        overflow: hidden; text-overflow: ellipsis;
      }
      #vesselCard .vc-berth .vc-next-label { margin-left: auto; }
      #vesselCard .vc-times { margin-top: 3px; font-size: 8px; color: #8f99a8; }
      #vesselCard .vc-stats { display: flex; justify-content: space-between; margin-top: 8px; }
      #vesselCard .vc-stats b { display: block; font-size: 12px; }
      #vesselCard .vc-stats span { color: #9a9ab0; font-size: 8px; }
      #vesselCard .vc-scroll {
        margin-top: 6px; max-height: 20vh; overflow-y: auto;
        pointer-events: auto; -webkit-overflow-scrolling: touch;
      }
      #vesselCard .vc-spec {
        display: flex; justify-content: space-between; gap: 8px;
        padding: 2px 0; font-size: 9px; border-bottom: 1px dashed rgba(53, 64, 79, 0.45);
      }
      #vesselCard .vc-spec:last-child { border-bottom: 0; }
      #vesselCard .vc-spec span { flex: none; color: #8f99a8; letter-spacing: 0.6px; }
      #vesselCard .vc-spec b {
        min-width: 0; color: #dfe6ef; font-weight: 600; text-align: right;
        overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
      }
      #vesselCard .vc-more { margin-top: 3px; font-size: 8px; color: #7d8ea3; }
      #vesselCard .vc-actions { display: flex; gap: 6px; margin-top: 8px; }
      #vesselCard .vc-action {
        pointer-events: auto; background: rgba(17, 24, 32, 0.94);
        border: 1px solid #35e0c8; color: #35e0c8; border-radius: 5px;
        padding: 5px 10px; font: 700 10px monospace; letter-spacing: 1px;
      }
      #vesselCard .vc-wiki { margin-right: auto; border-color: #7d8ea3; color: #b9c6d6; }
    `;
    document.head.appendChild(style);

    const card = document.createElement('div');
    card.id = 'vesselCard';
    card.innerHTML = `
      <div class="vc-top">
        <div class="vc-id">
          <div class="vc-head">
            <span class="vc-name" id="vcName"></span>
            <span class="vc-badge" id="vcBadge"></span>
            <button class="vc-close" id="vcClose" aria-label="Close">&times;</button>
          </div>
          <div class="vc-chips">
            <span class="vc-chip" id="vcFlag" hidden></span>
            <span class="vc-chip nav" id="vcNav" hidden></span>
          </div>
          <div class="vc-sub" id="vcSub"></div>
        </div>
        <div class="vc-photo" id="vcPhotoBox" hidden>
          <img id="vcPhoto" alt="">
          <div class="vc-credit" id="vcCredit" hidden></div>
        </div>
      </div>
      <div class="vc-voyage" id="vcVoyage" hidden>
        <div class="vc-ports">
          <span class="vc-route-label" id="vcRouteLabel" hidden>DESTINATION</span>
          <b id="vcPrev"></b><i id="vcArrow">&rarr;</i><b id="vcPort"></b>
        </div>
        <div class="vc-berth" id="vcBerthRow" hidden>
          <span>BERTH</span><b id="vcBerth"></b>
          <span class="vc-next-label">NEXT</span><b id="vcNext"></b>
        </div>
        <div class="vc-times" id="vcTimes" hidden></div>
      </div>
      <div class="vc-stats">
        <div><b id="vcSpeed"></b><span>SPEED</span></div>
        <div><b id="vcCourse"></b><span>COURSE</span></div>
        <div><b id="vcHeading"></b><span>HEADING</span></div>
        <div><b id="vcDraught"></b><span>DRAUGHT</span></div>
      </div>
      <div class="vc-scroll">
        <div id="vcSpecs"></div>
        <div class="vc-more" id="vcMore" hidden></div>
      </div>
      <div class="vc-actions">
        <button class="vc-action vc-wiki" id="vcWiki" type="button" hidden>WIKI</button>
        <button class="vc-action" id="vcFly" type="button">FLY TO</button>
        <button class="vc-action" id="vcChase" type="button">CHASE</button>
      </div>`;
    document.body.appendChild(card);

    state.ui.card = card;
    state.ui.name = document.getElementById('vcName');
    state.ui.badge = document.getElementById('vcBadge');
    state.ui.flag = document.getElementById('vcFlag');
    state.ui.nav = document.getElementById('vcNav');
    state.ui.sub = document.getElementById('vcSub');
    state.ui.photoBox = document.getElementById('vcPhotoBox');
    state.ui.photo = document.getElementById('vcPhoto');
    state.ui.credit = document.getElementById('vcCredit');
    state.ui.voyage = document.getElementById('vcVoyage');
    state.ui.routeLabel = document.getElementById('vcRouteLabel');
    state.ui.prev = document.getElementById('vcPrev');
    state.ui.arrow = document.getElementById('vcArrow');
    state.ui.port = document.getElementById('vcPort');
    state.ui.berthRow = document.getElementById('vcBerthRow');
    state.ui.berth = document.getElementById('vcBerth');
    state.ui.next = document.getElementById('vcNext');
    state.ui.times = document.getElementById('vcTimes');
    state.ui.speed = document.getElementById('vcSpeed');
    state.ui.course = document.getElementById('vcCourse');
    state.ui.heading = document.getElementById('vcHeading');
    state.ui.draught = document.getElementById('vcDraught');
    state.ui.specs = document.getElementById('vcSpecs');
    state.ui.more = document.getElementById('vcMore');
    state.ui.wiki = document.getElementById('vcWiki');
    state.ui.chase = document.getElementById('vcChase');

    document.getElementById('vcClose').addEventListener('click', clearSelection);
    document.getElementById('vcChase').addEventListener('click', () => chaseSelected(false));
    document.getElementById('vcFly').addEventListener('click', () => chaseSelected(true));
    state.ui.photo.addEventListener('load', () => state.ui.photo.classList.add('loaded'));
    state.ui.photo.addEventListener('error', () => { state.ui.photoBox.hidden = true; });
    state.ui.wiki.addEventListener('click', () => {
      const link = state.ui.wiki.dataset.link || '';
      const api = bridge();
      if (link && api && typeof api.openLink === 'function') api.openLink(link);
    });
    // The photo credit is also the licence link.
    state.ui.photoBox.addEventListener('click', () => {
      const link = state.ui.photo.dataset.link || '';
      const api = bridge();
      if (link && api && typeof api.openLink === 'function') api.openLink(link);
    });

    const row = document.getElementById('layerShips');
    if (row) {
      row.addEventListener('click', () => setEnabled(!state.enabled));
      if (row.getAttribute('aria-pressed') === 'true') state.enabled = true;
      row.setAttribute('aria-pressed', String(state.enabled));
    }

    const filterGroup = document.getElementById('shipFilter');
    if (filterGroup) {
      for (const button of filterGroup.querySelectorAll('button')) {
        button.addEventListener('click', () => setFilter(button.dataset.ship || 'all'));
      }
    }
    const filters = document.getElementById('shipFilters');
    if (filters) filters.hidden = !state.enabled;

    const credits = document.getElementById('credits');
    if (credits) {
      credits.appendChild(document.createTextNode(' \u00b7 Ships: Fintraffic Digitraffic (CC BY 4.0)'));
    }
    renderToggle();
  }

  // ── Start ──────────────────────────────────────────────────────────────────

  function start(viewer) {
    state.viewer = viewer;
    const row = document.getElementById('layerShips');
    // Starts OFF, so the row is the source of truth for a toggle made before
    // this script finished loading.
    state.enabled = !!row && row.getAttribute('aria-pressed') === 'true';

    state.billboards = viewer.scene.primitives.add(new Cesium.BillboardCollection());
    state.wakes = viewer.scene.primitives.add(new Cesium.PolylineCollection());
    // Separate collection: a halo must survive the hand-off to a 3D hull, and
    // sharing the billboard collection would tie it to that hide/show logic.
    state.halos = viewer.scene.primitives.add(new Cesium.BillboardCollection());

    injectUi();
    initModelPools();

    window.addEventListener('gev:dismissCards', (event) => {
      if (event.detail !== 'ships') clearSelection();
    });

    viewer.scene.preRender.addEventListener(() => {
      try {
        warmNextModel();
      } catch (error) {
        if (!state.warmError) {
          state.warmError = String((error && error.message) || error);
          log('warm failed: ' + state.warmError);
        }
      }
      if (!state.enabled || state.byMmsi.size === 0) return;
      const now = performance.now();
      if (now - state.lastStepMs < CFG.stepMs) return;
      state.lastStepMs = now;
      try {
        step(Date.now());
      } catch (error) {
        // Cesium shuts its render loop down on a thrown frame, so one bad step
        // would freeze the whole globe. Report it once and keep rendering.
        if (!state.stepError) {
          state.stepError = String((error && error.message) || error);
          log('step failed: ' + state.stepError);
        }
      }
    });

    const handler = new Cesium.ScreenSpaceEventHandler(viewer.scene.canvas);
    handler.setInputAction((movement) => {
      const picked = viewer.scene.pick(movement.position);
      if (!Cesium.defined(picked)) return;
      let id = null;
      if (typeof picked.id === 'string') id = picked.id;
      else if (picked.id && typeof picked.id.id === 'string') id = picked.id.id;
      if (id && id.startsWith('ship:')) {
        select(Number(id.slice(5)));
        return;
      }
      // Pooled 3D hulls carry no pick id of their own (rewriting one makes
      // Cesium rebuild the model), so map the primitive back to its entry.
      for (const pool of Object.values(state.pools)) {
        const entry = pool.find((candidate) => candidate.model === picked.primitive);
        if (entry && entry.mmsi !== null) {
          select(entry.mmsi);
          return;
        }
      }
    }, Cesium.ScreenSpaceEventType.LEFT_CLICK);

    state.pollTimer = setInterval(() => {
      if (!document.hidden) request(false);
    }, CFG.pollMs);
    document.addEventListener('visibilitychange', () => {
      if (!document.hidden && state.enabled) request(true);
    });

    if (state.enabled) request(true);
    log('layer ready');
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

  // ── API used by Kotlin / tests ─────────────────────────────────────────────

  window.GEVLite = window.GEVLite || {};
  window.GEVLite.setVessels = setVessels;
  window.GEVLite.vesselsFailed = vesselsFailed;
  window.GEVLite.setVesselDetails = setVesselDetails;
  window.GEVLite.vesselDetailsFailed = vesselDetailsFailed;
  window.GEVLite.setVesselsEnabled = setEnabled;
  window.GEVLite.vesselsEnabled = () => state.enabled;
  window.GEVLite.selectNearestVessel = () => {
    if (!state.enabled || !state.viewer) return null;
    const eye = state.viewer.camera.positionWC;
    let best = null;
    let bestDistance = Infinity;
    for (const rec of state.byMmsi.values()) {
      if (!rec.visible || !rec.cart) continue;
      const distance = Cesium.Cartesian3.distanceSquared(eye, rec.cart);
      if (distance < bestDistance) {
        bestDistance = distance;
        best = rec;
      }
    }
    if (!best) return null;
    select(best.mmsi);
    return { mmsi: best.mmsi, name: best.name };
  };
  /** Read-only local vessel search used by the command panel. */
  window.GEVLite.searchVessels = (q, limit = 4) => {
    const needle = String(q || '').trim().toLowerCase();
    if (needle.length < 2) return [];
    const matches = [];
    for (const rec of state.byMmsi.values()) {
      const values = [rec.name, String(rec.mmsi), String(rec.imo), rec.callSign, rec.destination]
        .map((value) => String(value || '').toLowerCase())
        .filter((value) => value.length > 0);
      let rank = -1;
      for (let i = 0; i < values.length; i++) {
        const index = values[i].indexOf(needle);
        if (index < 0) continue;
        const score = index === 0 ? i : i + 9;
        if (rank < 0 || score < rank) rank = score;
      }
      if (rank < 0) continue;
      matches.push({ rec, rank });
    }
    matches.sort((a, b) => a.rank - b.rank);
    const max = Math.max(1, Number(limit) || 4);
    return matches.slice(0, max).map(({ rec }) => ({
      mmsi: rec.mmsi,
      name: rec.name || String(rec.mmsi),
      imo: rec.imo || 0,
      callSign: rec.callSign || '',
      destination: rec.destination || '',
      lat: rec.lat,
      lon: rec.lon,
    }));
  };
  /** Opens a vessel card and frames the hull. */
  window.GEVLite.focusVessel = (mmsi) => {
    const rec = state.byMmsi.get(Number(mmsi));
    if (!rec) return false;
    if (!state.enabled) setEnabled(true);
    select(rec.mmsi);
    const viewer = state.viewer;
    if (!viewer) return true;
    if (!Number.isFinite(rec.lat) || !Number.isFinite(rec.lon)) return true;
    const api = window.GEVLite;
    if (api && typeof api.stopChase === 'function') api.stopChase();
    viewer.camera.flyTo({
      destination: Cesium.Cartesian3.fromDegrees(rec.lon, rec.lat, 6_000),
      duration: 1.4,
    });
    return true;
  };
  // Programmatic selection hook for tests and future deep links.
  window.GEVLite.selectVessel = (mmsi) => {
    const rec = state.byMmsi.get(Number(mmsi));
    if (!rec || !rec.visible) return false;
    select(rec.mmsi);
    return true;
  };
  window.GEVLite.vesselStats = () => ({
    enabled: state.enabled,
    drawn: state.byMmsi.size,
    visible: [...state.byMmsi.values()].filter((rec) => rec.visible).length,
    inView: [...state.byMmsi.values()].filter((rec) => rec.inView).length,
    filter: state.filter,
    selected: state.selectedMmsi,
    note: state.statusNote,
    wakes: [...state.byMmsi.values()].filter((rec) => rec.wake).length,
    models: state.pools.cargo.length + state.pools.sar.length,
    modelsWarmed:
      state.pools.cargo.filter((entry) => entry.warmed).length +
      state.pools.sar.filter((entry) => entry.warmed).length,
    modelsInUse:
      state.pools.cargo.filter((entry) => entry.mmsi !== null).length +
      state.pools.sar.filter((entry) => entry.mmsi !== null).length,
    categories: [...state.byMmsi.values()].reduce((acc, rec) => {
      acc[rec.category] = (acc[rec.category] || 0) + 1;
      return acc;
    }, {}),
  });

  whenViewerReady(start);
})();
