/**
 * Camera browser drawer.
 *
 * All filtering runs in app.js against the already-built PointPrimitive
 * collection, so this file is only DOM: no camera positions, no Cesium work.
 * Favorites are stored by app.js under gev_fav_cams so the native panel and
 * this drawer share one list.
 */
(() => {
  'use strict';

  const api = () => window.GEVLite;

  const state = {
    region: 'world',
    category: 'all',
    feed: 'all',
    search: '',
    nearOrigin: null,
    nearRadius: 100,
    nearLabel: 'FROM MAP CENTRE',
    nearBusy: false,
    renderTimer: 0,
  };

  const el = {};
  let listBound = false;

  function $(id) {
    return document.getElementById(id);
  }

  function formatCount(value) {
    const number = Number(value) || 0;
    if (number >= 1_000_000) return (number / 1_000_000).toFixed(1) + 'M';
    if (number >= 1000) return (number / 1000).toFixed(1) + 'K';
    return String(number);
  }

  function closeOtherPanels() {
    for (const [panelId, buttonId] of [
      ['layersPanel', 'layersBtn'],
      ['serviceWatchPanel', 'serviceWatchBtn'],
      ['searchPanel', 'searchBtn'],
    ]) {
      const panel = $(panelId);
      const button = $(buttonId);
      if (panel) panel.hidden = true;
      if (button) button.setAttribute('aria-expanded', 'false');
    }
  }

  function setOpen(open) {
    if (!el.panel || !el.button) return;
    if (open) {
      closeOtherPanels();
      document.getElementById('hud')?.classList.remove('idle');
    }
    el.panel.hidden = !open;
    el.button.setAttribute('aria-expanded', String(open));
    if (open) render();
  }

  function queueRender() {
    if (state.renderTimer) return;
    state.renderTimer = window.setTimeout(() => {
      state.renderTimer = 0;
      render();
    }, 100);
  }

  function feedPills() {
    for (const button of el.feedPills.querySelectorAll('button')) {
      const on = button.dataset.feed === state.feed;
      button.classList.toggle('on', on);
      button.setAttribute('aria-pressed', String(on));
    }
  }

  function categoryPills() {
    for (const button of el.categoryPills.querySelectorAll('button')) {
      const on = button.dataset.category === state.category;
      button.classList.toggle('on', on);
      button.setAttribute('aria-pressed', String(on));
    }
  }

  function regionTabs() {
    for (const button of el.regionTabs.querySelectorAll('button')) {
      const on = button.dataset.region === state.region;
      button.classList.toggle('on', on);
      button.setAttribute('aria-pressed', String(on));
    }
    el.nearControls.hidden = state.region !== 'near';
  }

  function setFeed(feed) {
    state.feed = feed;
    if (feed === 'fav') {
      api().setCameraFilters({ type: 'all', favoritesOnly: true });
    } else {
      const type = feed === 'live' ? 'live' : feed === 'still' ? 'still' : 'all';
      api().setCameraFilters({ type, favoritesOnly: false });
    }
    feedPills();
    queueRender();
  }

  function setCategory(category) {
    state.category = category;
    api().setCameraFilters({ category });
    categoryPills();
    queueRender();
  }

  function applyNear() {
    if (!state.nearOrigin) return;
    api().setCameraFilters({
      region: 'near',
      near: {
        lat: state.nearOrigin.lat,
        lon: state.nearOrigin.lon,
        radiusKm: state.nearRadius,
      },
    });
    queueRender();
  }

  function useNearOrigin(lat, lon, label) {
    state.nearOrigin = { lat, lon };
    state.nearLabel = label;
    state.nearBusy = false;
    applyNear();
  }

  function locateNear() {
    if (state.nearBusy) return;
    state.nearBusy = true;
    el.nearFrom.textContent = 'LOCATING…';

    if (!navigator.geolocation) {
      const center = api().mapCenter();
      useNearOrigin(center.lat, center.lon, 'FROM MAP CENTRE');
      return;
    }

    navigator.geolocation.getCurrentPosition(
      (position) => {
        if (state.region !== 'near') return;
        useNearOrigin(
          position.coords.latitude,
          position.coords.longitude,
          'FROM ME',
        );
      },
      () => {
        if (state.region !== 'near') return;
        const center = api().mapCenter();
        useNearOrigin(center.lat, center.lon, 'FROM MAP CENTRE');
      },
      { enableHighAccuracy: false, timeout: 4500, maximumAge: 60_000 },
    );
  }

  function enterNear() {
    state.region = 'near';
    regionTabs();
    if (state.nearOrigin) {
      applyNear();
    } else {
      locateNear();
    }
  }

  function setRegion(region) {
    state.region = region;
    if (region === 'near') {
      enterNear();
      return;
    }
    state.nearOrigin = null;
    state.nearBusy = false;
    api().setCameraFilters({ region, near: null });
    regionTabs();
    queueRender();
  }

  function packLabel(key) {
    const packs = api().cameraPacks();
    const pack = packs.find((entry) => entry.key === key);
    return pack ? pack.label : key;
  }

  function cameraRow(camera, metaText) {
    const row = document.createElement('button');
    row.type = 'button';
    row.className = 'cam-near-item';
    row.dataset.id = camera.id;

    const title = document.createElement('span');
    title.textContent = camera.name || camera.id;
    row.appendChild(title);

    const meta = document.createElement('span');
    meta.className = 'cam-near-meta';
    meta.textContent = metaText;
    row.appendChild(meta);
    return row;
  }

  function nearRow(camera) {
    return cameraRow(
      camera,
      packLabel(camera.pack) +
        '  ·  ' +
        Math.round(camera.distanceKm) +
        ' KM' +
        (camera.videoUrl ? '  ·  LIVE' : ''),
    );
  }

  function renderFavorites(stats) {
    el.packList.hidden = true;
    el.nearList.hidden = false;
    el.nearList.textContent = '';
    el.hint.textContent = 'FAV ★';
    el.nearFrom.textContent = 'FAVORITES  ·  ' + formatCount(stats.favorites);
    const cameras = api().favoriteCameras(120);
    if (!cameras.length) {
      const empty = document.createElement('div');
      empty.className = 'cam-foot';
      empty.textContent = 'NO FAVORITES YET  ·  OPEN A CAMERA AND TAP ★';
      el.nearList.appendChild(empty);
      return;
    }
    for (const camera of cameras) {
      el.nearList.appendChild(
        cameraRow(
          camera,
          packLabel(camera.pack) +
            '  ·  ' +
            (camera.category || 'camera').toUpperCase() +
            (camera.videoUrl ? '  ·  LIVE' : ''),
        ),
      );
    }
  }

  function renderNear(stats) {
    el.nearList.textContent = '';
    el.nearList.hidden = false;
    el.packList.hidden = true;
    el.nearFrom.textContent =
      state.nearLabel + '  ·  ' + formatCount(stats.shown) + ' WITHIN ' + state.nearRadius + ' KM';
    const cameras = api().nearbyCameras(40);
    el.hint.textContent = 'NEAR';
    if (!cameras.length) {
      const empty = document.createElement('div');
      empty.className = 'cam-foot';
      empty.textContent =
        'NO CAMERAS WITHIN ' + state.nearRadius + ' KM  ·  TRY A WIDER RADIUS';
      el.nearList.appendChild(empty);
      return;
    }
    for (const camera of cameras) el.nearList.appendChild(nearRow(camera));
  }

  function packRow(pack) {
    const row = document.createElement('div');
    row.className = 'cam-pack';
    row.dataset.key = pack.key;

    const dot = document.createElement('span');
    dot.className = 'dot';
    dot.style.background = pack.color;
    row.appendChild(dot);

    const name = document.createElement('span');
    name.className = 'cam-pack-name';
    name.textContent = pack.label;
    const category = document.createElement('span');
    category.className = 'cam-pack-cat';
    category.textContent = '  ' + pack.category;
    name.appendChild(category);
    row.appendChild(name);

    const toggle = document.createElement('button');
    toggle.type = 'button';
    toggle.className = 'cam-switch' + (pack.on ? ' on' : '');
    toggle.dataset.action = 'toggle';
    toggle.setAttribute('aria-label', (pack.on ? 'Hide ' : 'Show ') + pack.label);
    toggle.setAttribute('aria-pressed', String(pack.on));
    row.appendChild(toggle);

    const sub = document.createElement('div');
    sub.className = 'cam-pack-sub';
    const counts = document.createElement('span');
    counts.textContent =
      formatCount(pack.live) +
      ' LIVE · ' +
      formatCount(pack.still) +
      ' STILL' +
      // Cameras this pack lists but the globe holds back: unreachable, or
      // pinned on a coordinate the directory cannot locate.
      (pack.hidden ? ' · ' + formatCount(pack.hidden) + ' HIDDEN' : '') +
      (pack.matching !== pack.total ? ' · ' + formatCount(pack.matching) + ' SHOWN' : '');
    sub.appendChild(counts);

    const actions = document.createElement('div');
    actions.className = 'cam-pack-actions';
    const only = document.createElement('button');
    only.type = 'button';
    only.className = 'cam-mini';
    only.dataset.action = 'only';
    only.textContent = 'ONLY';
    actions.appendChild(only);
    const fly = document.createElement('button');
    fly.type = 'button';
    fly.className = 'cam-mini fly';
    fly.dataset.action = 'fly';
    fly.textContent = 'FLY ↗';
    actions.appendChild(fly);
    // Only the catalogs that discover cameras at runtime can be refreshed.
    if (pack.key === 'insecam' || pack.key === 'opentopia') {
      const refresh = document.createElement('button');
      refresh.type = 'button';
      refresh.className = 'cam-mini';
      refresh.dataset.action = 'refresh';
      refresh.textContent = 'REFRESH';
      actions.appendChild(refresh);
    }
    sub.appendChild(actions);
    row.appendChild(sub);
    return row;
  }

  /**
   * A pack that is switched on but has no camera under the current feed pill is
   * dropped from the list. On its own that reads as "the pack is gone" — which
   * is exactly how a still-only pack looks while LIVE is selected. This note is
   * the one tap back to the packs that are being hidden.
   */
  function appendFilteredNote(packs, stats) {
    if (!packs.length) return;
    const foot = document.createElement('div');
    foot.className = 'cam-foot';
    const label =
      packs.length === 1
        ? '1 PACK HIDDEN BY ' + stats.type.toUpperCase()
        : packs.length + ' PACKS HIDDEN BY ' + stats.type.toUpperCase();
    foot.appendChild(document.createTextNode(label + '  '));
    const reveal = document.createElement('button');
    reveal.type = 'button';
    reveal.className = 'cam-mini';
    reveal.dataset.action = 'revealAll';
    reveal.textContent = 'SHOW ALL';
    reveal.title = packs.map((pack) => pack.label).join(', ');
    foot.appendChild(reveal);
    el.packList.appendChild(foot);
  }

  function renderPacks(stats) {
    el.packList.textContent = '';
    el.packList.hidden = false;
    el.nearList.hidden = true;

    const packs = api().cameraPacks();
    const needle = state.search.trim().toLowerCase();
    const narrow =
      stats.favoritesOnly || stats.type !== 'all' || !!stats.search || !!needle;
    // Scope is what the user picked explicitly: region, category, search. The
    // feed pill is kept separate below so its effect can be reported.
    const inScope = (pack) => {
      if (pack.total <= 0) return false;
      if (
        stats.region !== 'world' &&
        pack.region !== stats.region &&
        pack.region !== 'world'
      ) {
        return false;
      }
      if (state.category !== 'all' && pack.category !== state.category) return false;
      if (needle && pack.matching === 0 && !pack.label.toLowerCase().includes(needle)) {
        return false;
      }
      return true;
    };
    const list = packs.filter(
      (pack) => inScope(pack) && !(narrow && pack.on && pack.matching === 0),
    );
    const filteredOut =
      stats.type === 'all' || stats.favoritesOnly
        ? []
        : packs.filter((pack) => inScope(pack) && pack.on && pack.matching === 0);

    if (!list.length) {
      const empty = document.createElement('div');
      empty.className = 'cam-foot';
      empty.textContent = 'NO PACKS MATCH THIS FILTER';
      el.packList.appendChild(empty);
      appendFilteredNote(filteredOut, stats);
      return;
    }

    for (const pack of list) el.packList.appendChild(packRow(pack));
    appendFilteredNote(filteredOut, stats);
    el.hint.textContent =
      (state.category === 'all' ? '' : state.category.toUpperCase() + ' ') +
      (stats.region === 'world' ? 'WORLD' : stats.region.toUpperCase());
  }

  function render() {
    if (!el.panel || el.panel.hidden) return;
    const instance = api();
    if (!instance) return;

    const stats = instance.cameraStats();
    state.region = stats.region;
    state.category = stats.category;
    if (stats.favoritesOnly && state.feed !== 'fav') state.feed = 'fav';
    if (!stats.favoritesOnly && state.feed === 'fav') state.feed = 'all';

    el.counter.textContent = formatCount(stats.shown) + ' / ' + formatCount(stats.total);
    feedPills();
    categoryPills();
    regionTabs();

    if (stats.region === 'near') {
      el.nearControls.hidden = false;
      renderNear(stats);
    } else if (stats.favoritesOnly) {
      el.nearControls.hidden = true;
      renderFavorites(stats);
    } else {
      el.nearControls.hidden = true;
      renderPacks(stats);
    }
  }

  function handlePackClick(event) {
    const button = event.target.closest('button');
    if (!button) return;
    // The "hidden by filter" note is not a pack row: it clears the feed pill.
    if (button.dataset.action === 'revealAll') {
      if (api().setCameraFilter) api().setCameraFilter('all');
      state.feed = 'all';
      queueRender();
      return;
    }
    const row = button.closest('.cam-pack');
    if (!row) return;
    const key = row.dataset.key;
    if (!key) return;
    const action = button.dataset.action;
    if (action === 'toggle') {
      const pack = api().cameraPacks().find((entry) => entry.key === key);
      api().setPackEnabled(key, !(pack && pack.on));
    } else if (action === 'only') {
      api().onlyPack(key);
    } else if (action === 'fly') {
      api().flyToPack(key);
      setOpen(false);
      return;
    } else if (action === 'refresh') {
      if (!api().refreshCameras || !api().refreshCameras()) {
        el.hint.textContent = 'REFRESH UNAVAILABLE';
        return;
      }
      el.hint.textContent = 'REFRESHING CAMS';
      return;
    }
    queueRender();
  }

  function handleNearClick(event) {
    const row = event.target.closest('.cam-near-item');
    if (!row || !row.dataset.id) return;
    api().openCamera(row.dataset.id);
    setOpen(false);
  }

  function wire() {
    el.panel = $('camerasPanel');
    el.button = $('camerasBtn');
    el.counter = $('camCounter');
    el.random = $('camRandom');
    el.wall = $('camWall');
    el.close = $('camClose');
    el.search = $('camFilterSearch');
    el.feedPills = $('camFeedPills');
    el.categoryPills = $('camCategoryPills');
    el.regionTabs = $('camRegionTabs');
    el.nearControls = $('camNearControls');
    el.nearFrom = $('camNearFrom');
    el.nearRadius = $('camNearRadius');
    el.quick = $('camQuickRow');
    el.packList = $('camPackList');
    el.nearList = $('camNearList');
    el.hint = $('camHint');
    if (!el.panel || !el.button) return;

    el.button.addEventListener('click', () => setOpen(el.panel.hidden));
    el.close.addEventListener('click', () => setOpen(false));
    el.random.addEventListener('click', () => {
      const camera = api().randomCamera();
      if (!camera) {
        el.hint.textContent = 'NO VISIBLE CAMERAS';
        return;
      }
      api().openCamera(camera.id);
      setOpen(false);
    });
    el.wall?.addEventListener('click', () => {
      const payload = api().opsWallSeed ? api().opsWallSeed('current') : null;
      if (!payload || !payload.ids || !payload.ids.length) {
        el.hint.textContent = 'NO VISIBLE CAMERAS';
        return;
      }
      if (!api().openOpsWall || !api().openOpsWall(payload)) {
        el.hint.textContent = 'OPS WALL UNAVAILABLE';
        return;
      }
      setOpen(false);
    });

    let searchTimer = 0;
    el.search.addEventListener('input', () => {
      state.search = el.search.value;
      window.clearTimeout(searchTimer);
      searchTimer = window.setTimeout(() => {
        api().setCameraFilters({ search: state.search });
        queueRender();
      }, 120);
    });

    el.feedPills.addEventListener('click', (event) => {
      const button = event.target.closest('button');
      if (button && button.dataset.feed) setFeed(button.dataset.feed);
    });
    el.categoryPills.addEventListener('click', (event) => {
      const button = event.target.closest('button');
      if (button && button.dataset.category) setCategory(button.dataset.category);
    });
    el.regionTabs.addEventListener('click', (event) => {
      const button = event.target.closest('button');
      if (button && button.dataset.region) setRegion(button.dataset.region);
    });
    el.nearRadius.addEventListener('click', (event) => {
      const button = event.target.closest('button');
      if (!button) return;
      state.nearRadius = Number(button.dataset.km) || 100;
      for (const other of el.nearRadius.querySelectorAll('button')) {
        const on = other === button;
        other.classList.toggle('on', on);
        other.setAttribute('aria-pressed', String(on));
      }
      applyNear();
    });
    el.quick.addEventListener('click', (event) => {
      const button = event.target.closest('button');
      if (!button) return;
      if (button.dataset.quick === 'all') {
        api().setAllPacks(true);
      } else if (button.dataset.quick === 'none') {
        api().setAllPacks(false);
      } else if (button.dataset.quick === 'live') {
        api().setAllPacks(true);
        state.feed = 'live';
        api().setCameraFilters({ type: 'live', favoritesOnly: false });
      }
      queueRender();
    });
    if (!listBound) {
      el.packList.addEventListener('click', handlePackClick);
      el.nearList.addEventListener('click', handleNearClick);
      listBound = true;
    }

    for (const id of ['layersBtn', 'serviceWatchBtn', 'searchBtn']) {
      const button = $(id);
      if (button) button.addEventListener('click', () => setOpen(false));
    }
    window.addEventListener('gev:cameras', queueRender);
    window.addEventListener('resize', queueRender);
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', wire, { once: true });
  } else {
    wire();
  }
})();
