/**
 * God's Eye Lite — Command Search & Quick-Jump.
 *
 * One input over everything the app already knows: direct lat/lon, the loaded
 * flights/vessels/satellites/cameras/events (answered synchronously against
 * their in-memory maps) and keyless global places, which Kotlin fetches from
 * Photon with an Open-Meteo fallback.
 *
 * Local search never touches the network. Place search is debounced and every
 * request carries a monotonic id, so a slow answer for an older query can
 * never overwrite the results of a newer one.
 */
(() => {
  'use strict';

  const CFG = {
    debounceMs: 550,
    minLocalChars: 2,
    minPlaceChars: 3,
    maxPerGroup: 4,
    coordinateHeightM: 12_000,
    pingMs: 6_000,
  };

  const state = {
    open: false,
    query: '',
    coords: null,
    places: [],
    placeRequest: 0,
    placeSeq: 0,
    placePending: false,
    placeNote: '',
    timer: 0,
    ping: null,
  };

  const $ = (id) => document.getElementById(id);
  const api = () => window.GEVLite || {};
  const bridge = () =>
    typeof window.GEVAndroid === 'object' && window.GEVAndroid ? window.GEVAndroid : null;

  // ── Quick jumps ────────────────────────────────────────────────────────────

  const CHIPS = [
    {
      label: 'HELSINKI SHIPS',
      run: () => {
        const g = api();
        if (typeof g.setVesselsEnabled === 'function') g.setVesselsEnabled(true);
        jump(60.15, 24.95, 18_000, 'Helsinki harbour');
      },
    },
    { label: 'LONDON', run: () => jump(51.507, -0.127, 15_000, 'London') },
    { label: 'AUSTIN', run: () => jump(30.267, -97.743, 18_000, 'Austin') },
    { label: 'CALIFORNIA', run: () => jump(34.05, -118.24, 35_000, 'California') },
    { label: 'HONG KONG', run: () => jump(22.3, 114.17, 18_000, 'Hong Kong') },
    {
      label: 'ISS',
      // The satellite catalog loads asynchronously at startup, so a tap made
      // before it lands retries briefly instead of doing nothing.
      run: () => findIss(0),
    },
  ];

  // ── Commands ───────────────────────────────────────────────────────────────

  function findIss(attempt) {
    const g = api();
    const found = typeof g.focusSatellite === 'function' ? g.focusSatellite('25544', true) : false;
    if (!found && attempt < 12) setTimeout(() => findIss(attempt + 1), 400);
  }

  function parseCoords(text) {
    const match = /^\s*(-?\d+(?:\.\d+)?)\s*(?:,|\s)\s*(-?\d+(?:\.\d+)?)\s*$/.exec(
      String(text || ''),
    );
    if (!match) return null;
    const lat = Number(match[1]);
    const lon = Number(match[2]);
    if (!Number.isFinite(lat) || !Number.isFinite(lon)) return null;
    if (lat < -90 || lat > 90 || lon < -180 || lon > 180) return null;
    return { lat, lon };
  }

  function jump(lat, lon, height, label) {
    const g = api();
    const viewer = typeof g.getViewer === 'function' ? g.getViewer() : null;
    if (!viewer) return false;
    if (typeof g.stopChase === 'function') g.stopChase();
    viewer.camera.flyTo({
      destination: Cesium.Cartesian3.fromDegrees(lon, lat, height),
      duration: 1.4,
    });
    dropPing(lat, lon, label);
    return true;
  }

  /**
   * Temporary cyan target so the searched spot is obvious for a few seconds.
   * Lives in viewer.entities, which every layer leaves alone, and is removed
   * on a timer or replaced by the next jump.
   */
  function dropPing(lat, lon, label) {
    const g = api();
    const viewer = typeof g.getViewer === 'function' ? g.getViewer() : null;
    if (!viewer || !viewer.entities) return;
    clearPing();

    const started = performance.now();
    const radius = () => {
      const phase = ((performance.now() - started) % 1600) / 1600;
      return 9 + phase * 34;
    };
    const ring = new Cesium.CallbackProperty(radius, false);
    const entity = viewer.entities.add({
      position: Cesium.Cartesian3.fromDegrees(lon, lat, 3_000),
      point: {
        pixelSize: ring,
        color: Cesium.Color.fromCssColorString('#35e0c8'),
        outlineColor: Cesium.Color.fromCssColorString('#35e0c8').withAlpha(0.35),
        outlineWidth: 5,
        disableDepthTestDistance: Number.POSITIVE_INFINITY,
      },
      label: {
        text: label || 'TARGET',
        font: '600 11px monospace',
        fillColor: Cesium.Color.WHITE,
        outlineColor: Cesium.Color.BLACK.withAlpha(0.9),
        outlineWidth: 3,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        verticalOrigin: Cesium.VerticalOrigin.BOTTOM,
        pixelOffset: new Cesium.Cartesian2(0, -20),
        showBackground: true,
        backgroundColor: Cesium.Color.fromCssColorString('#080a0f').withAlpha(0.78),
        backgroundPadding: new Cesium.Cartesian2(6, 4),
        disableDepthTestDistance: Number.POSITIVE_INFINITY,
      },
    });

    state.ping = {
      entity,
      timer: setTimeout(clearPing, CFG.pingMs),
    };
  }

  function clearPing() {
    if (!state.ping) return;
    clearTimeout(state.ping.timer);
    const g = api();
    const viewer = typeof g.getViewer === 'function' ? g.getViewer() : null;
    if (viewer && viewer.entities) viewer.entities.remove(state.ping.entity);
    state.ping = null;
  }

  // ── Panel lifecycle ────────────────────────────────────────────────────────

  function hidePanel(panelId, buttonId) {
    const panel = $(panelId);
    const button = $(buttonId);
    if (panel) panel.hidden = true;
    if (button) button.setAttribute('aria-expanded', 'false');
  }

  function setOpen(open) {
    const panel = $('searchPanel');
    const button = $('searchBtn');
    if (!panel || !button) return;
    panel.hidden = !open;
    button.setAttribute('aria-expanded', String(open));
    state.open = open;
    if (!open) return;

    // One panel at a time on a phone-width screen.
    hidePanel('layersPanel', 'layersBtn');
    hidePanel('serviceWatchPanel', 'serviceWatchBtn');
    hidePanel('camerasPanel', 'camerasBtn');
    // Opening from a chip/tap already wakes the HUD through pointerdown; this
    // covers programmatic opens so the panel never sits under an idle HUD.
    window.dispatchEvent(new Event('pointerdown'));
    render();
    const input = $('cmdSearchInput');
    if (input) setTimeout(() => input.focus(), 30);
  }

  function close() {
    setOpen(false);
  }

  function clearInput() {
    const input = $('cmdSearchInput');
    if (input) input.value = '';
    state.query = '';
    state.coords = null;
    state.places = [];
    state.placePending = false;
    state.placeNote = '';
    // Invalidate anything already on the wire for the old text.
    state.placeRequest = ++state.placeSeq;
    clearTimeout(state.timer);
    render();
    if (input) input.focus();
  }

  // ── Global places ──────────────────────────────────────────────────────────

  function requestPlaces(query) {
    const android = bridge();
    if (!android || typeof android.searchPlaces !== 'function') {
      state.placePending = false;
      state.places = [];
      state.placeNote = 'GLOBAL SEARCH UNAVAILABLE';
      render();
      return;
    }
    const requestId = ++state.placeSeq;
    state.placeRequest = requestId;
    state.placePending = true;
    state.placeNote = '';
    android.searchPlaces(query, requestId);
    render();
  }

  /** Called by Kotlin with the normalized JSON for a request id. */
  window.GEVLite = window.GEVLite || {};
  window.GEVLite.setPlaceSearchResults = (requestId, payload) => {
    if (requestId !== state.placeRequest) return; // stale answer
    state.placePending = false;
    let list = payload;
    if (typeof payload === 'string') {
      try {
        list = JSON.parse(payload);
      } catch (_) {
        list = [];
      }
    }
    state.places = Array.isArray(list) ? list : [];
    state.placeNote = state.places.length ? '' : 'NO PLACES FOUND';
    render();
  };

  // ── Rendering ──────────────────────────────────────────────────────────────

  function makeSection(title) {
    const section = document.createElement('div');
    section.className = 'cs-section';
    section.textContent = title;
    return section;
  }

  function makeRow(tag, tone, primary, meta, onClick) {
    const row = document.createElement('button');
    row.type = 'button';
    row.className = 'cs-row';

    const badge = document.createElement('span');
    badge.className = 'cs-tag cs-tag-' + tone;
    badge.textContent = tag;

    const label = document.createElement('span');
    label.className = 'cs-primary';
    label.textContent = primary;

    row.appendChild(badge);
    row.appendChild(label);
    if (meta) {
      const detail = document.createElement('span');
      detail.className = 'cs-meta';
      detail.textContent = meta;
      row.appendChild(detail);
    }
    row.addEventListener('click', onClick);
    return row;
  }

  function makeEmpty(text) {
    const empty = document.createElement('div');
    empty.className = 'cs-empty';
    empty.textContent = text;
    return empty;
  }

  function localGroups(query) {
    const g = api();
    const groups = [];

    const flights =
      typeof g.searchFlights === 'function' ? g.searchFlights(query, CFG.maxPerGroup) : [];
    if (flights.length) {
      groups.push({
        title: 'FLIGHTS',
        rows: flights.map((item) => ({
          tag: 'FLIGHT',
          tone: 'flight',
          primary: item.callsign || item.reg || String(item.hex).toUpperCase(),
          meta: item.emergency ? item.emergency : String(item.type || '').toUpperCase(),
          run: () => {
            close();
            if (typeof g.focusFlight === 'function') g.focusFlight(item.hex);
          },
        })),
      });
    }

    const vessels =
      typeof g.searchVessels === 'function' ? g.searchVessels(query, CFG.maxPerGroup) : [];
    if (vessels.length) {
      groups.push({
        title: 'SHIPS',
        rows: vessels.map((item) => ({
          tag: 'SHIP',
          tone: 'ship',
          primary: item.name || String(item.mmsi),
          meta: String(item.mmsi),
          run: () => {
            close();
            if (typeof g.focusVessel === 'function') g.focusVessel(item.mmsi);
          },
        })),
      });
    }

    const satellites =
      typeof g.searchSatellites === 'function'
        ? g.searchSatellites(query, CFG.maxPerGroup)
        : [];
    if (satellites.length) {
      groups.push({
        title: 'SATELLITES',
        rows: satellites.map((item) => ({
          tag: 'SAT',
          tone: 'sat',
          primary: item.name || String(item.id),
          meta: String(item.category || '').toUpperCase(),
          run: () => {
            close();
            if (typeof g.focusSatellite === 'function') g.focusSatellite(item.id, false);
          },
        })),
      });
    }

    const cameras =
      typeof g.searchCameras === 'function' ? g.searchCameras(query, CFG.maxPerGroup) : [];
    if (cameras.length) {
      groups.push({
        title: 'CAMERAS',
        rows: cameras.map((item) => ({
          tag: 'CAM',
          tone: 'cam',
          primary: item.name || String(item.id),
          meta: [String(item.pack || '').toUpperCase(), item.live ? 'LIVE' : '']
            .filter(Boolean)
            .join(' · '),
          run: () => focusCamera(item),
        })),
      });
    }

    const events = typeof g.searchEvents === 'function' ? g.searchEvents(query, CFG.maxPerGroup) : [];
    if (events.length) {
      groups.push({
        title: 'EVENTS',
        rows: events.map((item) => ({
          tag: 'EVENT',
          tone: 'event',
          primary: item.title,
          meta: String(item.kind || '').toUpperCase(),
          run: () => {
            close();
            if (typeof g.selectEvent === 'function') g.selectEvent(item.id);
            jump(item.lat, item.lon, 400_000, item.title);
          },
        })),
      });
    }

    return groups;
  }

  function focusCamera(camera) {
    close();
    const g = api();
    if (typeof g.stopChase === 'function') g.stopChase();
    jump(camera.lat, camera.lon, 1_800, camera.name);
    const android = bridge();
    if (android && typeof android.openCamera === 'function') android.openCamera(camera.id);
  }

  function renderChips(host) {
    const chips = $('searchChips');
    if (!chips) return;
    const showChips = state.query.trim().length === 0;
    chips.hidden = !showChips;
    chips.textContent = '';
    if (!showChips) return;

    for (const chip of CHIPS) {
      const button = document.createElement('button');
      button.type = 'button';
      button.className = 'cs-chip';
      button.textContent = chip.label;
      button.addEventListener('click', () => {
        close();
        chip.run();
      });
      chips.appendChild(button);
    }

    const note = document.createElement('div');
    note.className = 'cs-empty';
    note.textContent =
      'Search loaded flights, ships, satellites, cameras and events, or type a place or lat, lon like 51.507, -0.127.';
    host.appendChild(note);
  }

  function render() {
    const host = $('searchResults');
    const status = $('searchStatus');
    const clear = $('cmdSearchClear');
    if (!host) return;
    host.textContent = '';
    if (clear) clear.hidden = state.query.length === 0;

    if (state.query.trim().length === 0) {
      renderChips(host);
      if (status) status.textContent = '';
      return;
    }

    const chips = $('searchChips');
    if (chips) {
      chips.hidden = true;
      chips.textContent = '';
    }

    if (state.coords) {
      host.appendChild(makeSection('COORDINATES'));
      host.appendChild(
        makeRow(
          'COORD',
          'coord',
          `${state.coords.lat.toFixed(4)}, ${state.coords.lon.toFixed(4)}`,
          `${Math.round(CFG.coordinateHeightM / 1000)} KM`,
          () => {
            close();
            jump(state.coords.lat, state.coords.lon, CFG.coordinateHeightM, 'COORDINATES');
          },
        ),
      );
    }

    const query = state.query.trim();
    if (query.length >= CFG.minLocalChars) {
      const groups = localGroups(query);
      for (const group of groups) {
        host.appendChild(makeSection(group.title));
        for (const row of group.rows) {
          host.appendChild(makeRow(row.tag, row.tone, row.primary, row.meta, row.run));
        }
      }
      if (!groups.length && !state.coords) {
        host.appendChild(makeEmpty('No loaded flights, ships, satellites, cameras or events match.'));
      }
    } else if (!state.coords) {
      host.appendChild(makeEmpty('Type at least 2 characters.'));
    }

    if (state.places.length) {
      host.appendChild(makeSection('PLACES'));
      for (const place of state.places) {
        const lat = Number(place.lat);
        const lon = Number(place.lon);
        if (!Number.isFinite(lat) || !Number.isFinite(lon)) continue;
        host.appendChild(
          makeRow(
            'PLACE',
            'place',
            String(place.name || 'Unnamed place'),
            String(place.subtitle || String(place.kind || '').toUpperCase()),
            () => {
              close();
              const height = Number(place.heightM) || 12_000;
              jump(lat, lon, height, String(place.name || 'TARGET'));
            },
          ),
        );
      }
    }

    if (status) {
      if (state.placePending) status.textContent = 'SEARCHING PLACES…';
      else if (state.placeNote) status.textContent = state.placeNote;
      else status.textContent = '';
    }
  }

  // ── Wiring ─────────────────────────────────────────────────────────────────

  function wire() {
    const panel = $('searchPanel');
    const button = $('searchBtn');
    if (!panel || !button) return;

    button.addEventListener('click', () => setOpen(panel.hidden));
    const closeButton = $('searchClose');
    if (closeButton) closeButton.addEventListener('click', close);

    const input = $('cmdSearchInput');
    const form = $('searchForm');
    const clear = $('cmdSearchClear');

    if (input) {
      input.addEventListener('input', () => {
        state.query = input.value;
        state.coords = parseCoords(state.query);
        state.places = [];
        state.placePending = false;
        state.placeNote = '';
        clearTimeout(state.timer);

        const query = state.query.trim();
        if (state.coords) {
          // Coordinates are answered locally; a place lookup would only race it.
          state.placeRequest = ++state.placeSeq;
        } else if (query.length >= CFG.minPlaceChars) {
          state.timer = setTimeout(() => requestPlaces(query), CFG.debounceMs);
        } else {
          state.placeRequest = ++state.placeSeq;
        }
        render();
      });
    }

    if (form) {
      form.addEventListener('submit', (event) => {
        event.preventDefault();
        const query = state.query.trim();
        if (state.coords) {
          close();
          jump(state.coords.lat, state.coords.lon, CFG.coordinateHeightM, 'COORDINATES');
          return;
        }
        if (query.length >= CFG.minPlaceChars) {
          clearTimeout(state.timer);
          state.places = [];
          requestPlaces(query);
        }
      });
    }

    if (clear) clear.addEventListener('click', clearInput);

    render();
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', wire);
  } else {
    wire();
  }
})();
