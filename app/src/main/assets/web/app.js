/**
 * God's Eye Lite — globe logic.
 *
 * Rendering strategy:
 *  - Base imagery is keyless (Esri satellite, OSM fallback), so the app shows a
 *    usable globe before any token exists.
 *  - Cesium World Terrain and the 3D buildings come from Cesium ion and need a
 *    token. Photorealistic 3D Tiles (2275207) is tried first because it shows
 *    real buildings; OSM Buildings (96188) is the global fallback.
 *  - Cameras arrive from Kotlin over the bridge and are drawn as a
 *    PointPrimitiveCollection, which is the cheap path for thousands of pins.
 */
(() => {
  'use strict';

  const HOME_VIEW = {
    destination: Cesium.Cartesian3.fromDegrees(-98.0, 39.0, 12_000_000),
    duration: 0,
  };

  const PHOTOREAL_TILESET = 2275207; // Google Photorealistic 3D Tiles (via ion)
  const OSM_BUILDINGS_TILESET = 96188; // Cesium OSM Buildings
  const WORLD_TERRAIN = 1;

  /**
   * Keyless imagery, in preference order.
   *
   * These are plain UrlTemplate providers rather than
   * `ArcGisMapServerImageryProvider.fromBasemapType()`: that call resolves to
   * `ibasemaps-api.arcgis.com`, which now requires an ArcGIS API key and
   * answers 401/404 without one. Worse, it still *succeeds* as a constructor
   * when the service refuses the requests, so a try/catch around it never
   * fires, no fallback runs, and the globe ends up with no imagery at all —
   * which the user sees as a black globe.
   */
  const IMAGERY_SOURCES = [
    {
      label: 'Esri World Imagery',
      credit: 'Imagery \u00a9 Esri',
      tileUrl:
        'https://services.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}',
      probeUrl:
        'https://services.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/0/0/0',
      maximumLevel: 19,
    },
    {
      label: 'OpenStreetMap',
      credit: '\u00a9 OpenStreetMap contributors',
      tileUrl: 'https://tile.openstreetmap.org/{z}/{x}/{y}.png',
      probeUrl: 'https://tile.openstreetmap.org/0/0/0.png',
      maximumLevel: 19,
    },
  ];

  const PACK_COLORS = {
    austin: '#35e0c8',
    calgary: '#ffc24b',
    wsdot: '#7ab8ff',
    tfl: '#ff7ab8',
    finland: '#8be0ff',
    norway: '#b8a6ff',
    hongkong: '#ff9f6b',
    drivebc: '#9ee37d',
    nsw: '#ffe066',
    a22: '#ff8f8f',
    deldot: '#ff6b6b',
    california: '#ffb84d',
    odh: '#8fd6ff',
    iceland: '#9fe8d8',
    singapore: '#ff5f7e',
    nzta: '#c6ff6b',
    oregon: '#ffa94d',
    usgs: '#ff7a45',
    skyline: '#63e6be',
    insecam: '#ff2e93',
    webcamtaxi: '#c78bff',
  };
  const FALLBACK_COLOR = '#c8c8d8';

  /**
   * On-globe camera thumbnails.
   *
   * They are HTML rather than Cesium entities because the still is a plain
   * <img> from the publisher's CDN — verified to load in the WebView without
   * CORS — and DOM text stays crisp at any device density. Only a handful are
   * ever on screen: every card is a full-resolution decode (Austin serves
   * 1920x1080), so the cap is about memory as much as clutter.
   */
  const THUMB = {
    // Above this altitude a city block is a few pixels wide and the cards would
    // cover the planet instead of describing it.
    maxAltitudeM: 45_000,
    maxCards: 6,
    cardWidthPx: 134,
    cardHeightPx: 130, // image + name bar + stem, for the overlap test
    refreshMs: 10_000,
    // Cards only need to move when the camera is still; they are hidden while
    // it moves, so one layout per second is enough for refreshes.
    layoutMs: 1000,
  };

  /**
   * Motion quality profile. Cesium's FXAA is expensive on a phone GPU when the
   * globe fills the screen; keep it for globe scale and drop it at city scale.
   * While the camera is moving, also render at a lower resolution, load fewer
   * globe tiles and hide the thumbnail cards. Stills return to full quality
   * once the camera settles.
   */
  const QUALITY = {
    idleDelayMs: 220,
    fxaaMinAltitudeM: 500_000,
    movingSse: 5,
    idleSse: 3,
    movingResolutionScale: 0.8,
  };

  const state = {
    viewer: null,
    points: null,
    // id -> Cartesian3, filled with the pins so the card layout does not
    // recompute trigonometry for thousands of cameras every frame.
    positions: new Map(),
    // The drawn pins, kept so horizon culling can flip their visibility
    // without rebuilding the whole collection.
    pointRecords: [],
    recordById: new Map(),
    // Flat x,y,z,sq buffers for the cull loop: no allocation per frame.
    cullBuffer: null,
    cullMatch: null,
    cullShown: null,
    pointPrimitives: [],
    thumbs: null,
    cameras: [],
    cameraIds: new Set(),
    packs: [],
    packByKey: new Map(),
    hidden: new Set(),
    favorites: new Set(readFavoriteIds()),
    favoritesOnly: false,
    region: 'world', // world | europe | na | apac | near
    category: 'all', // all | traffic | scenic | weather | nature
    cameraSearch: '',
    near: null, // { lat, lon, radiusKm }
    packCounts: new Map(),
    /** Hidden counts the native side knows and the browser cannot: cameras
     *  the directory could not locate, so they were never sent at all. */
    packHidden: new Map(),
    matchCount: 0,
    visibleCount: 0,
    lastCullMs: 0,
    lastFilterMs: 0,
    camerasOn: true,
    cameraType: 'all', // 'all' | 'still' | 'live'
    planesOn: true,
    satellitesOn: true,
    cameraMoving: false,
    lastCullCamera: null,
    // Shared lock-on/chase state. Target objects are supplied by the flights
    // and satellites layers and expose getCartesian/getHeading/getBack/getUp.
    chase: { active: false, id: null, target: null, listener: null, pointer: null },
    ionToken: '',
    tokenApplied: false,
    /** Ids whose stream refused the native reachability probe. */
    deadCams: new Set(),
    /** Cameras that connected but never painted a frame, hidden for this run. */
    unplayable: new Set(),
  };

  // ── Android bridge ─────────────────────────────────────────────────────────

  function bridge() {
    return typeof window.GEVAndroid === 'object' ? window.GEVAndroid : null;
  }

  function log(message) {
    const api = bridge();
    if (api && typeof api.log === 'function') api.log(String(message));
  }

  function notifyGlobeReady() {
    const api = bridge();
    if (api && typeof api.onGlobeReady === 'function') api.onGlobeReady();
  }

  function colorFor(pack) {
    return PACK_COLORS[pack] || FALLBACK_COLOR;
  }

  function readFavoriteIds() {
    try {
      const parsed = JSON.parse(localStorage.getItem('gev_fav_cams') || '[]');
      return Array.isArray(parsed) ? parsed.filter((id) => typeof id === 'string') : [];
    } catch (error) {
      return [];
    }
  }

  function saveFavoriteIds() {
    try {
      localStorage.setItem('gev_fav_cams', JSON.stringify(Array.from(state.favorites)));
    } catch (error) {
      /* private mode or a quota error: favorites stay session-only */
    }
  }

  function haversineKm(lat1, lon1, lat2, lon2) {
    const rad = Math.PI / 180;
    const dLat = (lat2 - lat1) * rad;
    const dLon = (lon2 - lon1) * rad;
    const a =
      Math.sin(dLat / 2) * Math.sin(dLat / 2) +
      Math.cos(lat1 * rad) * Math.cos(lat2 * rad) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
    return 6371 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
  }

  /** Adds the lower-case haystack and pack metadata once per camera. */
  function decorateCamera(camera) {
    const pack = state.packByKey.get(camera.pack);
    const label = pack ? pack.label : camera.pack;
    camera.searchText = (
      (camera.name || '') + ' ' + (camera.pack || '') + ' ' + label + ' ' + (camera.id || '')
    ).toLowerCase();
    camera._region = camera.region || (pack ? pack.region : '');
    camera._category = camera.category || (pack ? pack.category : '');
  }

  function decorateCameras() {
    for (const camera of state.cameras) decorateCamera(camera);
  }

  function cameraDistanceKm(camera) {
    if (!state.near) return null;
    return haversineKm(state.near.lat, state.near.lon, camera.lat, camera.lon);
  }

  // World packs span several continents. Their cameras are assigned to a
  // region tab by position instead of being visible only under WORLD.
  const REGION_BOUNDS = {
    europe: { minLat: 34, maxLat: 72, minLon: -25, maxLon: 45 },
    na: { minLat: 14, maxLat: 75, minLon: -170, maxLon: -50 },
    apac: { minLat: -50, maxLat: 60, minLon: 65, maxLon: 180 },
  };

  function cameraInRegionBounds(camera, region) {
    const bounds = REGION_BOUNDS[region];
    if (!bounds) return false;
    return (
      camera.lat >= bounds.minLat &&
      camera.lat <= bounds.maxLat &&
      camera.lon >= bounds.minLon &&
      camera.lon <= bounds.maxLon
    );
  }

  /**
   * Whether a camera belongs in the current layer/filter. The drawer, the
   * globe pins, the thumbnails and the counts all reduce the same set, so they
   * cannot disagree. This is intentionally a pure predicate: filters call it
   * in place and never rebuild the PointPrimitiveCollection.
   */
  /**
   * True when a camera is off the globe: either the reachability probe refused
   * it, or opening it proved it cannot paint a frame.
   */
  function isCameraDead(id) {
    return state.deadCams.has(id) || state.unplayable.has(id);
  }

  function cameraMatches(camera) {
    if (!state.camerasOn) return false;
    // A camera the probe could not reach is not offered: tapping it could only
    // ever show OFFLINE. The drawer's count line still reports the totals.
    if (isCameraDead(camera.id)) return false;
    if (state.hidden.has(camera.pack)) return false;
    if (!isFinite(camera.lat) || !isFinite(camera.lon)) return false;
    if (state.region !== 'world' && state.region !== 'near') {
      if (camera._region !== state.region) {
        if (camera._region !== 'world' || !cameraInRegionBounds(camera, state.region)) {
          return false;
        }
      }
    }
    if (state.category !== 'all' && camera._category !== state.category) return false;
    if (state.cameraType === 'live' && !camera.videoUrl) return false;
    if (state.cameraType === 'still' && camera.videoUrl) return false;
    if (state.favoritesOnly && !state.favorites.has(camera.id)) return false;
    if (state.cameraSearch) {
      const text = camera.searchText || String(camera.name || '').toLowerCase();
      if (!text.includes(state.cameraSearch)) return false;
    }
    if (state.near) {
      const distance = cameraDistanceKm(camera);
      if (distance == null || distance > state.near.radiusKm) return false;
    }
    return true;
  }

  // ── Boot ───────────────────────────────────────────────────────────────────

  async function boot() {
    if (typeof Cesium === 'undefined') {
      fail('Cesium failed to load — is this device online?');
      return;
    }

    // The WebView can run this page before its first layout, which hands
    // Cesium a 0×0 canvas. A GL context created at that size comes back with
    // no attachments, and from then on every clear and draw fails: the surface
    // keeps whatever it last held — a flat orange field on the test phone —
    // with only the pieces that drew before it broke. Wait for real pixels.
    const host = document.getElementById('globe');
    for (let waited = 0; waited < 5000; waited += 50) {
      if (host && host.clientWidth > 0 && host.clientHeight > 0) break;
      await new Promise((resolve) => setTimeout(resolve, 50));
    }

    try {
      state.viewer = new Cesium.Viewer('globe', {
        // A token-free default layer: we add imagery ourselves below.
        baseLayer: false,
        baseLayerPicker: false,
        geocoder: false,
        homeButton: false,
        sceneModePicker: false,
        navigationHelpButton: false,
        animation: false,
        timeline: false,
        fullscreenButton: false,
        infoBox: false,
        selectionIndicator: false,
        shouldAnimate: false,
      });
    } catch (error) {
      fail('Could not start the globe: ' + (error && error.message));
      return;
    }

    const viewer = state.viewer;
    // A surface that is torn down anyway (the app is backgrounded, or Android
    // restarts the GPU process) cannot be repaired from here, and Cesium would
    // keep drawing into a dead buffer: reload so the viewer is rebuilt.
    viewer.scene.canvas.addEventListener('webglcontextlost', (event) => {
      event.preventDefault();
      log('webgl context lost — rebuilding the globe');
      setTimeout(() => window.location.reload(), 100);
    });
    viewer.scene.globe.enableLighting = false;
    viewer.scene.skyAtmosphere.show = true;
    // Cesium's ground-atmosphere pass writes gl_FragDepth, and on some Android
    // WebView GPU stacks that makes the whole globe surface fail its depth test:
    // the sphere renders black while stars, pins and the sky atmosphere still
    // draw. Verified causally on an Adreno 660 (Chrome 156 WebView) — with this
    // off the globe draws, with it on the globe disappears. The cost is a little
    // haze near the horizon; the rim seen from space is skyAtmosphere, which stays.
    viewer.scene.globe.showGroundAtmosphere = false;
    // Keep the default imagery resolution reasonable on a phone GPU.
    viewer.scene.globe.maximumScreenSpaceError = 3;
    // The deep space tone shows while tiles are still streaming and through
    // any imagery gaps; the stock mid-blue reads as a loading artifact.
    viewer.scene.globe.baseColor = Cesium.Color.fromCssColorString('#08101c');
    // FXAA is kept for globe scale only; applyQuality() disables it at city
    // scale, where the post-process costs more than it adds on a phone GPU.
    viewer.scene.postProcessStages.fxaa.enabled = true;
    // Cesium's default sun light turns the 3D aircraft into black silhouettes
    // whenever the view is on the night side of the planet. A directional
    // light that follows the camera keeps the models readable at any hour.
    const modelLight = new Cesium.DirectionalLight({
      direction: new Cesium.Cartesian3(0, 0, -1),
    });
    // Replacing scene.light is global. The globe is unlit above, and pinning
    // the atmosphere to its fixed overhead light keeps both independent of the
    // camera light; only the 3D aircraft should use it.
    viewer.scene.globe.dynamicAtmosphereLighting = false;
    viewer.scene.light = modelLight;
    // Cesium's stock zoom is slow at planetary scale: measured on a phone, one
    // pinch from 12,000 km only reached ~3,900 km, so a city took a dozen
    // pinches. At 10 the same pinch reaches ~1,100 km, i.e. about three to a
    // street — still fine-grained enough to control. Scaling this down near the
    // ground was tried and made zoom feel sluggish everywhere, so the fast
    // factor is deliberate; tilting is kept usable by letting the plane card
    // pass touches through instead.
    viewer.scene.screenSpaceCameraController.zoomFactor = 10;
    viewer.camera.setView(HOME_VIEW);

    await addBaseImagery(viewer);
    wirePicking(viewer);
    wireThumbnails(viewer);
    wireHudAutoHide();
    renderLayers();
    wireLayers();
    updateCountLabel();

    // Let the atmosphere glow a little warmer against the dark ocean while
    // keeping the default physical scattering.
    viewer.scene.skyAtmosphere.brightnessShift = 0.05;
    viewer.scene.skyAtmosphere.saturationShift = 0.08;

    const lightDirection = new Cesium.Cartesian3();
    viewer.scene.preRender.addEventListener(() => {
      // Negating the camera position aims the light from the viewer's side of
      // the globe, so the tops of the aircraft are lit from above.
      Cesium.Cartesian3.negate(viewer.camera.positionWC, lightDirection);
      Cesium.Cartesian3.normalize(lightDirection, lightDirection);
      modelLight.direction = lightDirection;
    });

    // Camera motion sets the quality profile: FXAA is skipped at city scale
    // and while moving; tiles and resolution drop only during movement.
    const motion = {
      initialized: false,
      lastPosition: new Cesium.Cartesian3(),
      lastDirection: new Cesium.Cartesian3(),
      lastMoveMs: 0,
    };

    function applyQuality() {
      const scene = viewer.scene;
      const moving = state.cameraMoving;
      const altitude = viewer.camera.positionCartographic.height;
      scene.postProcessStages.fxaa.enabled =
        !moving && altitude > QUALITY.fxaaMinAltitudeM;
      scene.globe.maximumScreenSpaceError = moving
        ? QUALITY.movingSse
        : QUALITY.idleSse;
      viewer.resolutionScale = moving ? QUALITY.movingResolutionScale : 1.0;
      const host = document.getElementById('thumbs');
      if (host) host.classList.toggle('moving', moving);
      if (state.thumbs) state.thumbs.lastLayoutMs = 0;
    }

    applyQuality();

    viewer.scene.preRender.addEventListener(() => {
      const camera = viewer.camera;
      if (!motion.initialized) {
        Cesium.Cartesian3.clone(camera.positionWC, motion.lastPosition);
        Cesium.Cartesian3.clone(camera.directionWC, motion.lastDirection);
        motion.initialized = true;
        return;
      }
      // A chase camera moves every frame by design. Treat it as a still view so
      // the tracked model and the globe around it keep full quality.
      if (state.chase.active) {
        Cesium.Cartesian3.clone(camera.positionWC, motion.lastPosition);
        Cesium.Cartesian3.clone(camera.directionWC, motion.lastDirection);
        if (state.cameraMoving) {
          state.cameraMoving = false;
          applyQuality();
        }
        return;
      }
      const moved =
        !Cesium.Cartesian3.equalsEpsilon(
          camera.positionWC,
          motion.lastPosition,
          0.0,
          0.05,
        ) ||
        !Cesium.Cartesian3.equalsEpsilon(
          camera.directionWC,
          motion.lastDirection,
          1e-7,
          0.0,
        );
      if (moved) {
        Cesium.Cartesian3.clone(camera.positionWC, motion.lastPosition);
        Cesium.Cartesian3.clone(camera.directionWC, motion.lastDirection);
        motion.lastMoveMs = performance.now();
        if (!state.cameraMoving) {
          state.cameraMoving = true;
          applyQuality();
        }
      } else if (
        state.cameraMoving &&
        performance.now() - motion.lastMoveMs >= QUALITY.idleDelayMs
      ) {
        state.cameraMoving = false;
        applyQuality();
      }
    });

    const boot = document.getElementById('boot');
    if (boot) boot.remove();

    notifyGlobeReady();
    log('globe ready');
  }

  /**
   * Adds the first imagery source that can actually serve a tile.
   *
   * Probing first is the whole point: a provider that merely *constructs* can
   * still fail every tile request, and the failure is invisible to JavaScript
   * — the globe simply stays blank, with no exception to catch. Fetching one
   * real tile is the only reliable signal that imagery will work.
   */
  async function addBaseImagery(viewer) {
    for (const source of IMAGERY_SOURCES) {
      try {
        const response = await fetch(source.probeUrl, {
          mode: 'cors',
          cache: 'no-store',
        });
        if (!response.ok) throw new Error('HTTP ' + response.status);
      } catch (error) {
        log('imagery ' + source.label + ' unavailable: ' + (error && error.message));
        continue;
      }

      viewer.imageryLayers.addImageryProvider(
        new Cesium.UrlTemplateImageryProvider({
          url: source.tileUrl,
          credit: source.credit,
          maximumLevel: source.maximumLevel,
        }),
      );
      log('imagery: ' + source.label);
      return source.label;
    }

    log('no imagery source reachable \u2014 the globe will be bare');
    return null;
  }

  /**
   * Applied whenever Kotlin sends a token. Everything here is optional: with no
   * token the globe still works, just without terrain or 3D buildings.
   */
  async function applyIonToken(token) {
    state.ionToken = token || '';
    if (!state.ionToken || state.tokenApplied) return;
    const viewer = state.viewer;
    if (!viewer) return;

    Cesium.Ion.defaultAccessToken = state.ionToken;
    state.tokenApplied = true;

    // Terrain first: it changes how everything else sits on the globe.
    try {
      const terrain = await Cesium.Terrain.fromWorldTerrain();
      viewer.scene.setTerrain(terrain);
      log('world terrain on');
    } catch (error) {
      log('terrain unavailable: ' + (error && error.message));
    }

    // Then the buildings: real photorealistic tiles, else global OSM extrusions.
    for (const assetId of [PHOTOREAL_TILESET, OSM_BUILDINGS_TILESET]) {
      try {
        const resource = await Cesium.IonResource.fromAssetId(assetId);
        const tileset = await Cesium.Cesium3DTileset.fromUrl(resource, {
          maximumScreenSpaceError: 16,
          // Photogrammetry is single-sided: entering a roof makes the walls
          // vanish and the building look flat. Keep the camera on its surface.
          enableCollision: true,
        });
        viewer.scene.primitives.add(tileset);
        log('3D buildings on (asset ' + assetId + ')');
        return;
      } catch (error) {
        log('asset ' + assetId + ' failed: ' + (error && error.message));
      }
    }
    log('no 3D buildings available for this token');
  }

  // ── Camera pins ────────────────────────────────────────────────────────────

  function createPoint(camera, collection) {
    const position = Cesium.Cartesian3.fromDegrees(camera.lon, camera.lat);
    state.positions.set(camera.id, position);
    const isInsecam = camera.pack === 'insecam';
    const pointColor = Cesium.Color.fromCssColorString(colorFor(camera.pack));
    const primitive = collection.add({
      position,
      pixelSize: isInsecam ? 10 : 7,
      // At world view thousands of pins merge into dense clusters. Shrinking
      // them with distance keeps the city-scale view crisp, and a dark shade
      // of each pack's own colour as the outline stops those clusters from
      // turning into black masses.
      scaleByDistance: isInsecam
        ? new Cesium.NearFarScalar(150_000, 1.0, 12_000_000, 0.72)
        : new Cesium.NearFarScalar(150_000, 1.0, 9_000_000, 0.42),
      color: pointColor,
      // Insecam used to get a white outline, which made every dense IP-cam
      // cluster read as a separate white mass once the pins shrank. Same dark
      // shade as the rest keeps the layer legible and visually one family.
      outlineColor: isInsecam
        ? new Cesium.Color(0.48, 0.08, 0.25, 1.0)
        : new Cesium.Color(
            pointColor.red * 0.32,
            pointColor.green * 0.32,
            pointColor.blue * 0.32,
            1.0,
          ),
      outlineWidth: isInsecam ? 2 : 1,
      // Road-level cameras sit under terrain and, once you are close enough
      // for the depth buffer to resolve metres, under photoreal buildings
      // too — which is exactly where the pins used to vanish. Drawing them
      // regardless of depth is the fix; refreshHorizonCulling() then puts the
      // horizon back, since nothing else hides the far hemisphere.
      disableDepthTestDistance: Number.POSITIVE_INFINITY,
      show: false,
      // Picking reads this back to identify which camera was tapped.
      id: camera.id,
    });
    const record = {
      camera,
      primitive,
      position,
      positionSquared: Cesium.Cartesian3.magnitudeSquared(position),
      matchesFilter: false,
      index: state.pointRecords.length,
    };
    state.pointRecords.push(record);
    state.recordById.set(camera.id, record);
    return record;
  }

  /**
   * Builds the one collection that lives for the whole session. Every camera
   * gets a primitive, including filtered-out ones, so changing a filter is a
   * visibility toggle rather than a teardown of tens of thousands of objects.
   */
  function rebuildPoints() {
    const viewer = state.viewer;
    if (!viewer) return;

    if (state.points) {
      viewer.scene.primitives.remove(state.points);
      state.points = null;
    }

    decorateCameras();
    state.positions.clear();
    state.pointRecords = [];
    state.recordById.clear();
    const collection = new Cesium.PointPrimitiveCollection();
    for (const camera of state.cameras) createPoint(camera, collection);
    viewer.scene.primitives.add(collection);
    state.points = collection;
    rebuildCullBuffer();
    applyFilters();
  }

  /**
   * Appends a progressive batch without disturbing existing primitives. This is
   * what makes the first country's cameras visible while later hosts are still
   * connecting.
   */
  function addCameras(cameras) {
    if (!Array.isArray(cameras) || cameras.length === 0) return;
    if (!state.viewer || !state.points) {
      for (const camera of cameras) {
        if (!camera || !camera.id || state.cameraIds.has(camera.id)) continue;
        state.cameraIds.add(camera.id);
        state.cameras.push(camera);
      }
      decorateCameras();
      if (state.viewer) rebuildPoints();
      else applyFilters();
      return;
    }

    const collection = state.points;
    let added = 0;
    for (const camera of cameras) {
      if (!camera || !camera.id || state.cameraIds.has(camera.id)) continue;
      decorateCamera(camera);
      state.cameraIds.add(camera.id);
      state.cameras.push(camera);
      createPoint(camera, collection);
      added++;
    }
    if (added === 0) return;
    rebuildCullBuffer();
    applyFilters();
  }

  function rebuildCullBuffer() {
    const count = state.pointRecords.length;
    const buffer = new Float64Array(count * 4);
    const match = new Uint8Array(count);
    const shown = new Uint8Array(count);
    const primitives = new Array(count);
    for (let i = 0; i < count; i++) {
      const record = state.pointRecords[i];
      record.index = i;
      const offset = i * 4;
      buffer[offset] = record.position.x;
      buffer[offset + 1] = record.position.y;
      buffer[offset + 2] = record.position.z;
      buffer[offset + 3] = record.positionSquared;
      primitives[i] = record.primitive;
      shown[i] = record.primitive.show ? 1 : 0;
    }
    state.cullBuffer = buffer;
    state.cullMatch = match;
    state.cullShown = shown;
    state.pointPrimitives = primitives;
    state.lastCullCamera = null;
  }

  /**
   * Applies every active filter in one pass. No primitives are created or
   * removed here: records flip `matchesFilter`, hidden points stop drawing, and
   * the typed cull buffer restores the horizon. Switching region, category,
   * search or favorite view is therefore O(pins) with no GC churn.
   */
  function applyFilters() {
    const started = performance.now();
    const counts = new Map();
    let shown = 0;
    for (const camera of state.cameras) {
      const key = camera.pack || '';
      let count = counts.get(key);
      if (!count) {
        count = {
          total: 0,
          live: 0,
          still: 0,
          matching: 0,
          liveMatching: 0,
          stillMatching: 0,
          hidden: 0,
        };
        counts.set(key, count);
      }
      // A camera the probe found unreachable is off the globe, so it must not
      // inflate the drawer's totals: the count has to match the pins.
      const offline = isCameraDead(camera.id);
      if (!offline) {
        count.total++;
        if (camera.videoUrl) count.live++;
        else count.still++;
      } else {
        // Counted so the drawer can say how many were held back instead of
        // silently showing a smaller pack than the directory lists.
        count.hidden++;
      }
      const match = cameraMatches(camera);
      if (match) {
        shown++;
        count.matching++;
        if (camera.videoUrl) count.liveMatching++;
        else count.stillMatching++;
      }
      const record = state.recordById.get(camera.id);
      if (record) {
        record.matchesFilter = match;
        if (state.cullMatch) state.cullMatch[record.index] = match ? 1 : 0;
        if (!match) {
          record.primitive.show = false;
          if (state.cullShown) state.cullShown[record.index] = 0;
        }
      }
    }
    state.packCounts = counts;
    state.matchCount = shown;
    state.lastCullCamera = null;
    refreshHorizonCulling(true);
    updateCountLabel();
    updateCameraButton();
    clearThumbs();
    state.lastFilterMs = performance.now() - started;
    dispatchCameras();
  }

  /**
   * Hides the pins that are behind the planet.
   *
   * Only needed because the pins are always-on-top: with the depth test off,
   * London's whole cluster would otherwise shine through the globe from a US
   * viewpoint. The loop reads a flat Float64Array and never allocates, so the
   * 25k–40k pin case stays a small fraction of a frame.
   */
  function refreshHorizonCulling(force = false) {
    const viewer = state.viewer;
    if (!viewer || !state.pointRecords.length || !state.cullBuffer) return;
    const eye = viewer.camera.positionWC;
    if (!force && state.lastCullCamera && Cesium.Cartesian3.equals(eye, state.lastCullCamera)) {
      return;
    }
    state.lastCullCamera = state.lastCullCamera || new Cesium.Cartesian3();
    Cesium.Cartesian3.clone(eye, state.lastCullCamera);

    const started = performance.now();
    const buffer = state.cullBuffer;
    const match = state.cullMatch;
    const shown = state.cullShown;
    const primitives = state.pointPrimitives;
    const count = primitives.length;
    const ex = eye.x;
    const ey = eye.y;
    const ez = eye.z;
    let visible = 0;
    for (let i = 0; i < count; i++) {
      if (!match[i]) {
        if (shown[i]) {
          primitives[i].show = false;
          shown[i] = 0;
        }
        continue;
      }
      const offset = i * 4;
      const inFront = buffer[offset] * ex + buffer[offset + 1] * ey + buffer[offset + 2] * ez >=
        buffer[offset + 3];
      if (inFront) visible++;
      const flag = inFront ? 1 : 0;
      if (shown[i] !== flag) {
        primitives[i].show = inFront;
        shown[i] = flag;
      }
    }
    state.visibleCount = visible;
    state.lastCullMs = performance.now() - started;
  }

  /** Tells the user how many of the loaded cameras are currently drawn. */
  function updateCountLabel() {
    const hint = document.getElementById('hint');
    if (!hint) return;
    // Only cameras that survived the reachability probe count: the header and
    // the drawer already leave the dead ones out, so a denominator that still
    // included them read "21,405 of 23,144" for a globe holding 21,405 pins.
    let total = 0;
    for (const count of state.packCounts.values()) total += count.total;
    const shown = state.matchCount;
    if (state.cameras.length === 0) {
      hint.textContent = 'Loading cameras…';
      return;
    }
    if (total === 0) {
      hint.textContent = 'No cameras reachable right now';
      return;
    }
    if (!state.camerasOn) {
      hint.textContent = 'Cameras hidden';
      return;
    }
    if (shown === 0) {
      hint.textContent = 'No cameras match this filter';
      return;
    }
    const scope =
      state.cameraType === 'live'
        ? ' live cameras'
        : state.cameraType === 'still'
          ? ' still cameras'
          : ' of ' + total + ' cameras';
    hint.textContent = shown + scope + ' shown  ·  tap a dot or thumbnail';
  }

  function formatCount(value) {
    if (value >= 1_000_000) return (value / 1_000_000).toFixed(1) + 'M';
    if (value >= 1000) return (value / 1000).toFixed(1) + 'K';
    return String(value);
  }

  function updateCameraButton() {
    const button = document.getElementById('camerasBtn');
    if (!button) return;
    const count = document.getElementById('camerasBtnCount');
    if (count) count.textContent = formatCount(state.matchCount);
    const narrow =
      state.region !== 'world' ||
      state.category !== 'all' ||
      state.cameraType !== 'all' ||
      !!state.cameraSearch ||
      state.favoritesOnly ||
      !!state.near;
    button.classList.toggle('filtered', narrow);
  }

  function dispatchCameras() {
    try {
      window.dispatchEvent(new CustomEvent('gev:cameras'));
    } catch (error) {
      /* old WebView without CustomEvent */
    }
  }

  function updateCredits() {
    const host = document.getElementById('creditsCamera');
    if (!host) return;
    const seen = new Set();
    const credits = [];
    for (const pack of state.packs) {
      if (!pack.credit || seen.has(pack.credit)) continue;
      seen.add(pack.credit);
      credits.push(pack.credit);
    }
    host.textContent = credits.length ? credits.join('  ·  ') : 'loading camera packs…';
  }

  function wirePicking(viewer) {
    const handler = new Cesium.ScreenSpaceEventHandler(viewer.scene.canvas);
    handler.setInputAction((movement) => {
      // Thumbnail cards first: they sit above their pin, so a tap meant for the
      // card would otherwise pick whatever dot happens to be underneath it.
      const cardId = thumbAt(movement.position);
      if (cardId) {
        const api = bridge();
        if (api && typeof api.openCamera === 'function') api.openCamera(cardId);
        return;
      }

      // A dense cluster puts dozens of pins within a couple of pixels, and
      // scene.pick returns whichever one the GPU happens to report — so tapping
      // a dot could open a camera from a different town. Ask instead which
      // cameras are actually under the finger, and offer them when more than one
      // is: the pin a tap lands on has to be the pin that opens.
      const nearby = camerasNearPoint(movement.position);
      if (nearby.length === 0) {
        hidePickList();
        return;
      }
      if (nearby.length === 1) {
        hidePickList();
        openCameraById(nearby[0].id);
        return;
      }
      showPickList(nearby, movement.position);
    }, Cesium.ScreenSpaceEventType.LEFT_CLICK);
  }

  function openCameraById(id) {
    const api = bridge();
    if (api && typeof api.openCamera === 'function') api.openCamera(id);
  }

  /**
   * Cameras whose pin sits within [radiusPx] of a screen point, nearest first.
   *
   * Screen space on purpose: the question is which dots the finger is on, not
   * which primitive the renderer happened to report for that pixel.
   */
  function camerasNearPoint(position, radiusPx = 14) {
    const scene = state.viewer && state.viewer.scene;
    if (!scene) return [];
    const project =
      Cesium.SceneTransforms.worldToWindowCoordinates ||
      Cesium.SceneTransforms.wgs84ToWindowCoordinates;
    // Without this a tap near the horizon could resolve to a pin on the far
    // side of the planet showing through the globe.
    const occluder = new Cesium.EllipsoidalOccluder(
      Cesium.Ellipsoid.WGS84,
      scene.camera.positionWC,
    );
    const found = [];
    for (const camera of state.cameras) {
      if (!cameraMatches(camera)) continue;
      const cartesian = state.positions.get(camera.id);
      if (!cartesian || !occluder.isPointVisible(cartesian)) continue;
      const point = project(scene, cartesian);
      if (!point) continue;
      const dx = point.x - position.x;
      const dy = point.y - position.y;
      const distance = Math.sqrt(dx * dx + dy * dy);
      if (distance <= radiusPx) found.push({ camera, distance });
    }
    found.sort((a, b) => a.distance - b.distance);
    return found.map((entry) => entry.camera);
  }

  function ensurePickList() {
    let host = document.getElementById('pickList');
    if (!host) {
      host = document.createElement('div');
      host.id = 'pickList';
      host.hidden = true;
      document.body.appendChild(host);
    }
    return host;
  }

  function hidePickList() {
    const host = document.getElementById('pickList');
    if (host) host.hidden = true;
  }

  /** Lists the cameras stacked under one tap so the choice is the user's. */
  function showPickList(cameras, position) {
    const host = ensurePickList();
    host.textContent = '';

    const title = document.createElement('div');
    title.className = 'pick-title';
    title.textContent = cameras.length + ' cameras here';
    host.appendChild(title);

    for (const camera of cameras.slice(0, 10)) {
      const row = document.createElement('button');
      row.type = 'button';
      row.className = 'pick-row';
      row.textContent = camera.name || camera.id;
      row.addEventListener('click', (event) => {
        event.preventDefault();
        event.stopPropagation();
        hidePickList();
        openCameraById(camera.id);
      });
      host.appendChild(row);
    }

    host.hidden = false;
    // Beside the tap, kept inside the screen.
    const rect = host.getBoundingClientRect();
    const left = Math.min(
      Math.max(8, position.x - rect.width / 2),
      window.innerWidth - rect.width - 8,
    );
    const top = Math.min(
      Math.max(120, position.y + 16),
      window.innerHeight - rect.height - 8,
    );
    host.style.left = left + 'px';
    host.style.top = top + 'px';
  }

  // ── Camera thumbnails ──────────────────────────────────────────────────────

  function wireThumbnails(viewer) {
    const host = document.getElementById('thumbs');
    if (!host) return;
    state.thumbs = { host, byId: new Map(), lastLayoutMs: 0, lastCullMs: 0 };
    // postRender, not a timer: the cards have to move with the globe. The
    // horizon cull runs at ~8 Hz so far-side pins cannot shine through while
    // the camera moves; the much more expensive card layout only runs when the
    // camera is still, at 1 Hz.
    viewer.scene.postRender.addEventListener(() => {
      const now = performance.now();
      if (now - state.thumbs.lastCullMs >= 120) {
        state.thumbs.lastCullMs = now;
        // Driven from here rather than camera.moveEnd because flyTo with a
        // zero duration (RESET VIEW, and the test hook) never raises moveEnd,
        // and a stale cull leaves the globe oddly empty.
        refreshHorizonCulling();
      }
      if (state.cameraMoving || state.chase.active) return;
      if (now - state.thumbs.lastLayoutMs < THUMB.layoutMs) return;
      state.thumbs.lastLayoutMs = now;
      layoutThumbnails(viewer, now);
    });
  }

  function clearThumbs() {
    const thumbs = state.thumbs;
    if (!thumbs || thumbs.byId.size === 0) return;
    for (const element of thumbs.byId.values()) element.remove();
    thumbs.byId.clear();
  }

  /**
   * Places a card for each camera worth showing: on screen, on the near side of
   * the planet, and not hidden by a pack toggle. Nearest to the centre of the
   * view wins, and cards that would overlap are dropped rather than stacked.
   */
  function layoutThumbnails(viewer, now) {
    const thumbs = state.thumbs;
    if (!thumbs || state.cameraMoving) return;
    const scene = viewer.scene;

    if (
      state.positions.size === 0 ||
      viewer.camera.positionCartographic.height > THUMB.maxAltitudeM
    ) {
      clearThumbs();
      return;
    }

    const view = viewer.camera.computeViewRectangle();
    if (!view) {
      clearThumbs();
      return;
    }

    const canvas = scene.canvas;
    const width = canvas.clientWidth;
    const height = canvas.clientHeight;
    const centreX = width / 2;
    const centreY = height / 2;
    const occluder = new Cesium.EllipsoidalOccluder(
      Cesium.Ellipsoid.WGS84,
      scene.camera.positionWC,
    );
    // wgs84ToWindowCoordinates is the pre-1.121 name and logs a deprecation.
    const project =
      Cesium.SceneTransforms.worldToWindowCoordinates ||
      Cesium.SceneTransforms.wgs84ToWindowCoordinates;

    const candidates = [];
    for (const camera of state.cameras) {
      if (!cameraMatches(camera)) continue;
      // A card with no still can only show an empty black frame. Insecam ships
      // no image URL (its streams are plain http, which the https page blocks),
      // so those cameras are a pin only rather than a broken-looking card.
      if (!camera.imageUrl) continue;
      const position = state.positions.get(camera.id);
      if (!position) continue;

      const north = Cesium.Math.toRadians(camera.lat);
      const east = Cesium.Math.toRadians(camera.lon);
      if (north > view.north || north < view.south) continue;
      // A view rectangle that crosses the antimeridian has west > east.
      if (view.west <= view.east) {
        if (east < view.west || east > view.east) continue;
      } else if (east < view.west && east > view.east) {
        continue;
      }

      // Otherwise cameras on the far side of the planet would get cards drawn
      // over the near hemisphere.
      if (!occluder.isPointVisible(position)) continue;

      const point = project(scene, position);
      if (!point) continue;
      // The top band belongs to the HUD, however faint it currently is.
      if (point.x < 0 || point.x > width || point.y < 150 || point.y > height) continue;

      // A camera near the edge would otherwise get a card sliced in half by the
      // screen. Only the card body slides inwards; the stem stays on the point
      // so the card is still visibly attached to it.
      const halfCard = THUMB.cardWidthPx / 2;
      const cardX = Cesium.Math.clamp(point.x, halfCard + 4, width - halfCard - 4);

      const dx = point.x - centreX;
      const dy = point.y - centreY;
      candidates.push({ camera, x: point.x, y: point.y, cardX, distance: dx * dx + dy * dy });
    }

    // Cards already up keep their slot: ranking purely by distance makes them
    // flicker between neighbours as the camera drifts.
    candidates.sort((a, b) => {
      const aKept = thumbs.byId.has(a.camera.id) ? 0 : 1;
      const bKept = thumbs.byId.has(b.camera.id) ? 0 : 1;
      return aKept - bKept || a.distance - b.distance;
    });

    const placed = [];
    const keep = new Set();
    for (const candidate of candidates) {
      if (keep.size >= THUMB.maxCards) break;
      const left = candidate.cardX - THUMB.cardWidthPx / 2;
      const box = {
        left,
        right: left + THUMB.cardWidthPx,
        top: candidate.y - THUMB.cardHeightPx,
        bottom: candidate.y,
      };
      if (placed.some((other) => boxesOverlap(box, other))) continue;
      placed.push(box);
      keep.add(candidate.camera.id);

      const element = thumbElement(candidate.camera);
      element.style.transform =
        'translate3d(' + Math.round(candidate.x) + 'px,' + Math.round(candidate.y) + 'px,0)';
      element.style.setProperty(
        '--thumb-dx',
        Math.round(candidate.cardX - candidate.x) + 'px',
      );
      refreshThumb(element, candidate.camera, now);
    }

    for (const [id, element] of thumbs.byId) {
      if (keep.has(id)) continue;
      element.remove();
      thumbs.byId.delete(id);
    }
  }

  /** Id of the card under a canvas-space point, or null. */
  function thumbAt(position) {
    const thumbs = state.thumbs;
    if (!thumbs) return null;
    for (const [id, element] of thumbs.byId) {
      const card = element.firstElementChild;
      if (!card) continue;
      const rect = card.getBoundingClientRect();
      if (
        position.x >= rect.left &&
        position.x <= rect.right &&
        position.y >= rect.top &&
        position.y <= rect.bottom
      ) {
        return id;
      }
    }
    return null;
  }

  function boxesOverlap(a, b) {
    const gap = 6;
    return (
      a.left < b.right + gap &&
      b.left < a.right + gap &&
      a.top < b.bottom + gap &&
      b.top < a.bottom + gap
    );
  }

  function thumbElement(camera) {
    const thumbs = state.thumbs;
    const existing = thumbs.byId.get(camera.id);
    if (existing) return existing;

    const element = document.createElement('div');
    element.className = 'thumb';
    // Parked off-screen until the first layout positions it, so a new card
    // never flashes in the top-left corner.
    element.style.transform = 'translate3d(-9999px,-9999px,0)';

    const card = document.createElement('div');
    card.className = 'thumb-card';

    const image = document.createElement('img');
    image.className = 'thumb-img';
    image.alt = '';
    image.decoding = 'async';
    image.addEventListener('load', () => {
      element.classList.add('loaded');
      element.classList.remove('missing');
    });
    // A camera that is powered off still gets a card: its name is useful, and
    // silently dropping it would look like a bug.
    image.addEventListener('error', () => element.classList.add('missing'));

    const name = document.createElement('div');
    name.className = 'thumb-name';
    name.textContent = camera.name;

    const cornerLeft = document.createElement('span');
    cornerLeft.className = 'thumb-tl';
    const cornerRight = document.createElement('span');
    cornerRight.className = 'thumb-tr';

    card.appendChild(image);
    card.appendChild(name);
    card.appendChild(cornerLeft);
    card.appendChild(cornerRight);

    // DelDOT publishes live video with no still frame, so its card is a name
    // bar with a LIVE badge instead of an empty photo.
    if (camera.videoUrl) {
      card.dataset.live = '1';
      const live = document.createElement('div');
      live.className = 'thumb-live';
      live.textContent = camera.pack === 'insecam' ? 'IP CAM' : 'LIVE';
      if (camera.pack === 'insecam') live.style.background = '#ff2e93';
      card.appendChild(live);
    }

    const stem = document.createElement('div');
    stem.className = 'thumb-stem';

    element.appendChild(card);
    element.appendChild(stem);

    thumbs.host.appendChild(element);
    thumbs.byId.set(camera.id, element);
    return element;
  }

  /** Re-fetches a still once it is due, with a cache-buster so it is not stale. */
  function refreshThumb(element, camera, now) {
    if (!camera.imageUrl) return;
    const loadedAt = Number(element.dataset.loadedAt || 0);
    if (loadedAt && now - loadedAt < THUMB.refreshMs) return;
    element.dataset.loadedAt = String(now);

    const image = element.querySelector('.thumb-img');
    if (!image) return;
    image.src =
      camera.imageUrl +
      (camera.imageUrl.indexOf('?') >= 0 ? '&' : '?') +
      'r=' +
      Math.round(now);
  }

  // ── Overlay ────────────────────────────────────────────────────────────────

  /**
   * Fades the top controls out once the globe sits untouched.
   *
   * Only #hud fades: the camera-data credit lives outside it because those
   * open-data licences require it to stay visible. Any touch, drag or wheel
   * brings the controls straight back.
   */
  /** Set by wireHudAutoHide so the layers panel can keep the HUD awake. */
  let wakeHud = () => {};

  function wireHudAutoHide() {
    const hud = document.getElementById('hud');
    if (!hud) return;

    const IDLE_MS = 4000;
    let timer = 0;

    const wake = () => {
      hud.classList.remove('idle');
      clearTimeout(timer);
      timer = setTimeout(() => {
        const panel = document.getElementById('layersPanel');
        const servicePanel = document.getElementById('serviceWatchPanel');
        const searchPanel = document.getElementById('searchPanel');
        const camerasPanel = document.getElementById('camerasPanel');
        if (
          (panel && !panel.hidden) ||
          (servicePanel && !servicePanel.hidden) ||
          (searchPanel && !searchPanel.hidden) ||
          (camerasPanel && !camerasPanel.hidden)
        ) {
          return;
        }
        hud.classList.add('idle');
      }, IDLE_MS);
    };

    for (const type of ['pointerdown', 'pointermove', 'wheel', 'touchstart', 'keydown']) {
      window.addEventListener(type, wake, { passive: true });
    }
    wakeHud = wake;
    wake();
  }

  function renderLayers() {
    const cameras = document.getElementById('layerCameras');
    const planes = document.getElementById('layerPlanes');
    const satellites = document.getElementById('layerSatellites');
    if (cameras) cameras.setAttribute('aria-pressed', String(state.camerasOn));
    if (planes) planes.setAttribute('aria-pressed', String(state.planesOn));
    if (satellites) satellites.setAttribute('aria-pressed', String(state.satellitesOn));
  }

  function setCamerasOn(on) {
    state.camerasOn = !!on;
    renderLayers();
    applyFilters();
  }

  function setCameraType(type) {
    if (type !== 'all' && type !== 'still' && type !== 'live') return;
    state.cameraType = type;
    state.favoritesOnly = false;
    renderLayers();
    applyFilters();
  }

  function wireLayers() {
    const panel = document.getElementById('layersPanel');
    const button = document.getElementById('layersBtn');
    if (!panel || !button) return;

    const setOpen = (open) => {
      panel.hidden = !open;
      button.setAttribute('aria-expanded', String(open));
      if (open) {
        const servicePanel = document.getElementById('serviceWatchPanel');
        const serviceButton = document.getElementById('serviceWatchBtn');
        if (servicePanel) servicePanel.hidden = true;
        if (serviceButton) serviceButton.setAttribute('aria-expanded', 'false');
        const searchPanel = document.getElementById('searchPanel');
        const searchButton = document.getElementById('searchBtn');
        if (searchPanel) searchPanel.hidden = true;
        if (searchButton) searchButton.setAttribute('aria-expanded', 'false');
        const camerasPanel = document.getElementById('camerasPanel');
        const camerasButton = document.getElementById('camerasBtn');
        if (camerasPanel) camerasPanel.hidden = true;
        if (camerasButton) camerasButton.setAttribute('aria-expanded', 'false');
      }
      wakeHud();
    };

    button.addEventListener('click', () => setOpen(panel.hidden));
    const close = document.getElementById('layersClose');
    if (close) close.addEventListener('click', () => setOpen(false));

    const cameras = document.getElementById('layerCameras');
    if (cameras) cameras.addEventListener('click', () => setCamerasOn(!state.camerasOn));

    const planes = document.getElementById('layerPlanes');
    if (planes) {
      planes.addEventListener('click', () => {
        state.planesOn = !state.planesOn;
        renderLayers();
        const api = window.GEVLite;
        if (api && typeof api.setFlightsEnabled === 'function') {
          api.setFlightsEnabled(state.planesOn);
        }
      });
    }

    const satellites = document.getElementById('layerSatellites');
    if (satellites) {
      satellites.addEventListener('click', () => {
        state.satellitesOn = !state.satellitesOn;
        renderLayers();
        const api = window.GEVLite;
        if (api && typeof api.setSatellitesEnabled === 'function') {
          api.setSatellitesEnabled(state.satellitesOn);
        }
      });
    }

  }

  /**
   * True when the globe still has a drawing buffer to paint into.
   *
   * Android tears the WebView's GPU surface down while the app is in the
   * background, and Cesium's context then comes back at zero size: every clear
   * and draw fails with "framebuffer incomplete", and the canvas keeps whatever
   * the surface last held — a flat orange field on the test phone, with only the
   * pieces that drew before it broke. Nothing in the scene graph can repair
   * that, so reload and let Cesium build a fresh context. One reload per break:
   * a healthy check clears the guard, and a break that survives the reload
   * stays put instead of turning into a reload loop.
   */
  function checkRender() {
    const viewer = state.viewer;
    const canvas = viewer && viewer.scene && viewer.scene.canvas;
    if (!canvas) return true;
    const gl = canvas.getContext('webgl2') || canvas.getContext('webgl');
    if (!gl) return true;
    if (!gl.isContextLost() && gl.drawingBufferWidth > 0 && gl.drawingBufferHeight > 0) {
      try {
        sessionStorage.removeItem('gevRenderReload');
      } catch (error) {
        /* no storage in this WebView: nothing to clear */
      }
      return true;
    }
    let alreadyReloaded = false;
    try {
      alreadyReloaded = sessionStorage.getItem('gevRenderReload') === '1';
      sessionStorage.setItem('gevRenderReload', '1');
    } catch (error) {
      /* without storage one reload is still better than a frozen globe */
    }
    if (alreadyReloaded) return false;
    log('globe surface was lost — rebuilding it');
    setTimeout(() => window.location.reload(), 100);
    return false;
  }

  function fail(message) {
    const boot = document.getElementById('boot');
    if (boot) boot.textContent = message;
    log(message);
  }

  // ── Lock-on / chase ────────────────────────────────────────────────────────

  const chaseScratch = {
    transform: new Cesium.Matrix4(),
    offset: new Cesium.Cartesian3(),
    localDir: new Cesium.Cartesian3(),
    camera: new Cesium.Cartesian3(),
    direction: new Cesium.Cartesian3(),
    right: new Cesium.Cartesian3(),
    up4: new Cesium.Cartesian4(),
    up: new Cesium.Cartesian3(),
  };

  function chaseFrame() {
    const chase = state.chase;
    const target = chase.target;
    if (!chase.active || !target || !state.viewer) return;

    let position = null;
    try {
      position = target.getCartesian ? target.getCartesian() : null;
    } catch (error) {
      position = null;
    }
    if (!Cesium.defined(position)) return;

    const heading = (target.getHeading && target.getHeading()) || 0;
    const back = (target.getBack && target.getBack()) || 0;
    const up = (target.getUp && target.getUp()) || 0;
    const transform = Cesium.Transforms.eastNorthUpToFixedFrame(
      position,
      Cesium.Ellipsoid.WGS84,
      chaseScratch.transform,
    );

    const upWorld = Cesium.Matrix4.getColumn(transform, 2, chaseScratch.up4);
    Cesium.Cartesian3.fromCartesian4(upWorld, chaseScratch.up);
    Cesium.Cartesian3.normalize(chaseScratch.up, chaseScratch.up);

    let cameraPosition;
    let direction;

    if (target.firstPerson) {
      const pitch = (target.getPitch && target.getPitch()) || -0.06;
      const cosPitch = Math.cos(pitch);
      // Sit at the nose (offset along heading by -back, up by up) and look forward.
      chaseScratch.offset.x = -Math.sin(heading) * back;
      chaseScratch.offset.y = -Math.cos(heading) * back;
      chaseScratch.offset.z = up;
      cameraPosition = Cesium.Matrix4.multiplyByPoint(
        transform,
        chaseScratch.offset,
        chaseScratch.camera,
      );
      chaseScratch.localDir.x = Math.sin(heading) * cosPitch;
      chaseScratch.localDir.y = Math.cos(heading) * cosPitch;
      chaseScratch.localDir.z = Math.sin(pitch);
      direction = Cesium.Matrix4.multiplyByPointAsVector(
        transform,
        chaseScratch.localDir,
        chaseScratch.direction,
      );
      Cesium.Cartesian3.normalize(direction, direction);
    } else {
      chaseScratch.offset.x = -Math.sin(heading) * (back || 1000);
      chaseScratch.offset.y = -Math.cos(heading) * (back || 1000);
      chaseScratch.offset.z = up || 300;
      cameraPosition = Cesium.Matrix4.multiplyByPoint(
        transform,
        chaseScratch.offset,
        chaseScratch.camera,
      );
      direction = Cesium.Cartesian3.subtract(
        position,
        cameraPosition,
        chaseScratch.direction,
      );
      Cesium.Cartesian3.normalize(direction, direction);
    }

    const right = Cesium.Cartesian3.cross(direction, chaseScratch.up, chaseScratch.right);
    Cesium.Cartesian3.normalize(right, right);
    const cameraUp = Cesium.Cartesian3.cross(right, direction, chaseScratch.up);
    Cesium.Cartesian3.normalize(cameraUp, cameraUp);
    state.viewer.camera.setView({
      destination: cameraPosition,
      orientation: { direction, up: cameraUp },
    });
  }

  function startChase(target) {
    if (!state.viewer || !target || typeof target.getCartesian !== 'function') return false;
    if (state.chase.active) stopChase();
    state.chase.active = true;
    state.chase.id = target.id || null;
    state.chase.target = target;
    state.chase.listener = chaseFrame;
    state.viewer.scene.preRender.addEventListener(chaseFrame);
    const thumbs = document.getElementById('thumbs');
    if (thumbs) thumbs.classList.add('tracking');
    state.chase.pointer = () => stopChase();
    state.viewer.scene.canvas.addEventListener('pointerdown', state.chase.pointer, {
      capture: true,
      passive: true,
    });
    chaseFrame();
    log('chase: ' + (target.name || target.id || 'target'));
    return true;
  }

  function stopChase() {
    const chase = state.chase;
    if (!chase.active) return;
    const onStop = chase.target && chase.target.onStop;
    if (state.viewer && chase.listener) {
      state.viewer.scene.preRender.removeEventListener(chase.listener);
    }
    if (state.viewer && chase.pointer) {
      state.viewer.scene.canvas.removeEventListener('pointerdown', chase.pointer, {
        capture: true,
      });
    }
    const thumbs = document.getElementById('thumbs');
    if (thumbs) thumbs.classList.remove('tracking');
    chase.active = false;
    chase.id = null;
    chase.target = null;
    chase.listener = null;
    chase.pointer = null;
    if (typeof onStop === 'function') {
      try {
        onStop();
      } catch (error) {
        /* ignore cleanup errors */
      }
    }
  }

  // ── Camera browser support ─────────────────────────────────────────────────

  function setCameraFilters(patch) {
    const next = patch && typeof patch === 'object' ? patch : {};
    if ('region' in next) {
      state.region = ['world', 'europe', 'na', 'apac', 'near'].includes(next.region)
        ? next.region
        : 'world';
      if (state.region !== 'near') state.near = null;
    }
    if ('category' in next) {
      state.category = ['all', 'traffic', 'scenic', 'weather', 'nature'].includes(next.category)
        ? next.category
        : 'all';
    }
    if ('search' in next) {
      state.cameraSearch = String(next.search || '').trim().toLowerCase();
    }
    if ('favoritesOnly' in next) state.favoritesOnly = !!next.favoritesOnly;
    if ('type' in next) {
      state.cameraType = ['all', 'live', 'still'].includes(next.type) ? next.type : 'all';
    }
    if ('near' in next) {
      const near = next.near;
      if (near && isFinite(near.lat) && isFinite(near.lon)) {
        state.near = {
          lat: Number(near.lat),
          lon: Number(near.lon),
          radiusKm: Math.max(1, Number(near.radiusKm) || 100),
        };
        state.region = 'near';
      } else {
        state.near = null;
        if (state.region === 'near') state.region = 'world';
      }
    }
    applyFilters();
    return cameraStats();
  }

  function cameraPacks() {
    return state.packs.map((pack) => {
      const count = state.packCounts.get(pack.key) || {};
      return {
        key: pack.key,
        label: pack.label,
        credit: pack.credit,
        region: pack.region,
        category: pack.category,
        centerLat: pack.centerLat,
        centerLon: pack.centerLon,
        flyHeightM: pack.flyHeightM,
        total: count.total || 0,
        // Under a region tab these counts are the cameras of this pack that
        // fall inside that region, not the pack's world-wide totals.
        live: count.liveMatching || 0,
        still: count.stillMatching || 0,
        matching: count.matching || 0,
        // The HIDDEN figure is world-wide while live/still/matching are scoped
        // to the region tab, so under a region it would claim those cameras
        // were held back inside that region. Only the world view states it.
        // max() rather than a sum: the camera the player found unplayable is
        // also a probe failure, and both sides count it.
        hidden:
          state.region === 'world'
            ? Math.max(count.hidden || 0, state.packHidden.get(pack.key) || 0)
            : 0,
        on: !state.hidden.has(pack.key),
        color: colorFor(pack.key),
      };
    });
  }

  function cameraStats() {
    let live = 0;
    let still = 0;
    let activePacks = 0;
    for (const count of state.packCounts.values()) {
      live += count.live;
      still += count.still;
      if (count.total > 0) activePacks++;
    }
    return {
      // Counted from the cameras that are actually placeable rather than by
      // subtracting a set that also holds ids pruned before they were ever sent.
      total: state.cameras.filter((camera) => !isCameraDead(camera.id)).length,
      shown: state.matchCount,
      visiblePins: state.visibleCount,
      live,
      still,
      packs: state.packs.length,
      activePacks,
      region: state.region,
      category: state.category,
      type: state.cameraType,
      search: state.cameraSearch,
      favoritesOnly: state.favoritesOnly,
      favorites: state.favorites.size,
      near: state.near,
      cullMs: state.lastCullMs,
      filterMs: state.lastFilterMs,
      camerasOn: state.camerasOn,
    };
  }

  function favoriteCameras(limit = 100) {
    const rows = [];
    for (const camera of state.cameras) {
      if (!state.favorites.has(camera.id)) continue;
      if (!cameraMatches(camera)) continue;
      rows.push({
        id: camera.id,
        name: camera.name,
        pack: camera.pack,
        category: camera._category,
        videoUrl: camera.videoUrl || '',
        lat: camera.lat,
        lon: camera.lon,
      });
    }
    return rows.slice(0, Math.max(1, Math.min(300, Number(limit) || 100)));
  }

  function nearbyCameras(limit = 40) {
    if (!state.near) return [];
    const rows = [];
    for (const camera of state.cameras) {
      if (!cameraMatches(camera)) continue;
      rows.push({
        id: camera.id,
        name: camera.name,
        pack: camera.pack,
        category: camera._category,
        videoUrl: camera.videoUrl || '',
        lat: camera.lat,
        lon: camera.lon,
        distanceKm: cameraDistanceKm(camera),
      });
    }
    rows.sort((a, b) => a.distanceKm - b.distanceKm);
    return rows.slice(0, Math.max(1, Math.min(200, Number(limit) || 40)));
  }

  function randomVisibleCamera() {
    const matches = state.cameras.filter((camera) => cameraMatches(camera));
    const preferred = matches.filter(
      (camera) =>
        camera.videoUrl || camera._category === 'scenic' || camera._category === 'nature',
    );
    const pool = preferred.length ? preferred : matches;
    if (!pool.length) return null;
    return pool[Math.floor(Math.random() * pool.length)];
  }

  /**
   * Seed for the native Ops Wall. `current` follows the visible/filtered view;
   * `favs` ignores the active region so FAVS is always a favourites quick-fill;
   * `random` shuffles the current view. The pool lets the wall's per-tile ↻
   * stay inside the same search/region rather than jumping to another pack.
   */
  function opsWallSeed(mode = 'current', currentId = '') {
    const requested = String(mode || 'current');
    let candidates = state.cameras.filter((camera) =>
      requested === 'favs'
        ? state.favorites.has(camera.id)
        : cameraMatches(camera),
    );
    if (requested === 'near' && state.near) {
      candidates = candidates.slice().sort(
        (left, right) => cameraDistanceKm(left) - cameraDistanceKm(right),
      );
    }

    const current = state.cameras.find((camera) => camera.id === currentId);
    if (current && !candidates.includes(current)) candidates = [current, ...candidates];

    const unique = [];
    const seen = new Set();
    for (const camera of candidates) {
      if (seen.has(camera.id)) continue;
      seen.add(camera.id);
      unique.push(camera);
    }

    // Alternate live and still tiles when both exist. This keeps the wall
    // useful as an ops monitor while still allowing the current pinned camera
    // to be a snapshot feed.
    const live = unique.filter((camera) => !!camera.videoUrl);
    const still = unique.filter((camera) => !camera.videoUrl);
    const ordered = [];
    for (let index = 0; index < Math.max(live.length, still.length); index++) {
      if (live[index]) ordered.push(live[index]);
      if (still[index]) ordered.push(still[index]);
    }
    if (requested === 'random') {
      for (let index = ordered.length - 1; index > 0; index--) {
        const swap = Math.floor(Math.random() * (index + 1));
        const value = ordered[index];
        ordered[index] = ordered[swap];
        ordered[swap] = value;
      }
    }

    const ids = [];
    if (current) ids.push(current.id);
    for (const camera of ordered) {
      if (ids.length >= 4) break;
      if (!ids.includes(camera.id)) ids.push(camera.id);
    }
    return {
      ids: ids.slice(0, 4),
      pool: unique.slice(0, 96).map((camera) => camera.id),
    };
  }

  function mapCenter() {
    const viewer = state.viewer;
    if (!viewer) return { lat: 0, lon: 0 };
    const cartographic = viewer.camera.positionCartographic;
    return {
      lat: Cesium.Math.toDegrees(cartographic.latitude),
      lon: Cesium.Math.toDegrees(cartographic.longitude),
    };
  }

  function flyToPack(key) {
    const pack = state.packs.find((entry) => entry.key === key);
    if (!pack || !state.viewer) return false;
    stopChase();
    state.viewer.camera.flyTo({
      destination: Cesium.Cartesian3.fromDegrees(
        pack.centerLon,
        pack.centerLat,
        pack.flyHeightM,
      ),
      duration: 1.8,
    });
    return true;
  }

  function openCameraAndFly(id) {
    const camera = state.cameras.find((entry) => entry.id === id);
    if (!camera) return false;
    stopChase();
    if (state.viewer) {
      state.viewer.camera.flyTo({
        destination: Cesium.Cartesian3.fromDegrees(camera.lon, camera.lat, 2_500),
        duration: 1.2,
      });
    }
    const api = bridge();
    if (api && typeof api.openCamera === 'function') api.openCamera(id);
    return true;
  }

  function sendOpsWallToNative(payload) {
    const api = bridge();
    if (!api || typeof api.openOpsWall !== 'function') return false;
    api.openOpsWall(
      JSON.stringify({
        ids: Array.isArray(payload && payload.ids) ? payload.ids.slice(0, 4) : [],
        pool: Array.isArray(payload && payload.pool) ? payload.pool.slice(0, 96) : [],
      }),
    );
    return true;
  }

  // ── API used by Kotlin ─────────────────────────────────────────────────────

  window.GEVLite = {
    /**
     * Ids the native reachability sweep could not open. They drop off the globe
     * so a pin never advertises a stream that refuses to load.
     */
    setCameraHealth(ids) {
      state.deadCams = new Set(Array.isArray(ids) ? ids.map(String) : []);
      applyFilters();
      return state.deadCams.size;
    },

    /**
     * Hides a camera that connected but never painted a frame. Kept apart from
     * `deadCams` because that set is replaced on every sweep: a camera that
     * failed in front of the user stays hidden for the run, while the native
     * side counts it as a health failure so a repeat offender is deleted.
     */
    markCameraDead(ids) {
      const list = Array.isArray(ids) ? ids : [ids];
      for (const id of list) {
        if (id) state.unplayable.add(String(id));
      }
      applyFilters();
      return state.unplayable.size;
    },

    /** A stream that does paint a frame is not dead after all. */
    clearCameraDead(id) {
      if (state.unplayable.delete(String(id))) applyFilters();
      return state.unplayable.size;
    },
    setIonToken(token) {
      applyIonToken(token);
    },
    setPacks(packs) {
      state.packs = Array.isArray(packs) ? packs : [];
      state.packByKey = new Map(state.packs.map((pack) => [pack.key, pack]));
      decorateCameras();
      updateCredits();
      applyFilters();
    },

    /**
     * Cameras a pack's directory lists but the globe cannot show, for reasons
     * the browser never sees: the native side drops them before they are sent.
     */
    setPackHidden(key, count) {
      if (!key) return 0;
      const hidden = Math.max(0, Number(count) || 0);
      if (hidden) state.packHidden.set(String(key), hidden);
      else state.packHidden.delete(String(key));
      applyFilters();
      return hidden;
    },
    setCameras(cameras) {
      state.cameras = Array.isArray(cameras) ? cameras : [];
      state.cameraIds = new Set(state.cameras.map((camera) => camera.id));
      decorateCameras();
      rebuildPoints();
      log('cameras: ' + state.cameras.length);
    },
    addCameras(cameras) {
      addCameras(cameras);
    },
    setCameraLayer(on) {
      setCamerasOn(!!on);
    },
    setCameraFilter(type) {
      setCameraType(type);
    },
    /** Drawer filters: region, category, search, favoritesOnly, type, near. */
    setCameraFilters(patch) {
      return setCameraFilters(patch);
    },
    cameraPacks() {
      return cameraPacks();
    },
    cameraStats() {
      return cameraStats();
    },
    nearbyCameras(limit) {
      return nearbyCameras(limit);
    },
    favoriteCameras(limit) {
      return favoriteCameras(limit);
    },
    randomCamera() {
      const camera = randomVisibleCamera();
      if (!camera) return null;
      return {
        id: camera.id,
        name: camera.name,
        pack: camera.pack,
        lat: camera.lat,
        lon: camera.lon,
        live: !!camera.videoUrl,
      };
    },
    opsWallSeed(mode, currentId) {
      return opsWallSeed(mode, currentId);
    },
    openOpsWall(payload) {
      return sendOpsWallToNative(payload);
    },
    /** Camera drawer's manual catalogue refresh; native runs the sweep. */
    refreshCameras() {
      const native = bridge();
      if (!native || typeof native.refreshCameras !== 'function') return false;
      native.refreshCameras();
      return true;
    },
    openCamera(id) {
      return openCameraAndFly(id);
    },
    flyToPack(key) {
      return flyToPack(key);
    },
    setPackEnabled(key, on) {
      if (!key) return;
      if (on) state.hidden.delete(key);
      else state.hidden.add(key);
      applyFilters();
    },
    setAllPacks(on) {
      if (on) state.hidden.clear();
      else for (const pack of state.packs) state.hidden.add(pack.key);
      applyFilters();
    },
    onlyPack(key) {
      state.hidden.clear();
      for (const pack of state.packs) {
        if (pack.key !== key) state.hidden.add(pack.key);
      }
      state.cameraType = 'all';
      state.favoritesOnly = false;
      applyFilters();
    },
    isCameraFavorite(id) {
      return state.favorites.has(id);
    },
    toggleCameraFavorite(id) {
      if (!id) return false;
      if (state.favorites.has(id)) state.favorites.delete(id);
      else state.favorites.add(id);
      saveFavoriteIds();
      applyFilters();
      return state.favorites.has(id);
    },
    setCameraFavorites(ids) {
      state.favorites = new Set(
        (Array.isArray(ids) ? ids : []).filter((id) => typeof id === 'string'),
      );
      saveFavoriteIds();
      applyFilters();
    },
    mapCenter() {
      return mapCenter();
    },
    /**
     * Called by the host app when it comes back to the foreground, because
     * that is where Android can hand Cesium a dead drawing buffer.
     */
    checkRender() {
      return checkRender();
    },
    benchmarkHorizon(iterations) {
      const count = Math.max(1, Math.min(200, Number(iterations) || 30));
      const started = performance.now();
      for (let i = 0; i < count; i++) refreshHorizonCulling(true);
      return {
        iterations: count,
        pins: state.pointRecords.length,
        avgMs: (performance.now() - started) / count,
      };
    },
    resetView() {
      stopChase();
      if (!state.viewer) return;
      const camera = state.viewer.camera;
      const p = camera.pitch;
      const h = camera.heading;
      const tilted = Math.abs(p - (-Math.PI / 2)) > 0.01;
      const rotated = Math.abs(h) > 0.01 && Math.abs(h - 2 * Math.PI) > 0.01;
      if (tilted || rotated) {
        camera.flyTo({
          destination: camera.positionWC,
          orientation: {
            heading: 0,
            pitch: -Math.PI / 2,
            roll: 0
          },
          duration: 1.0
        });
      } else {
        camera.flyTo(HOME_VIEW);
      }
    },
    getViewer() {
      return state.viewer;
    },
    isMoving() {
      return state.cameraMoving;
    },
    /** Shared lock-on camera used by the flights and satellites layers. */
    startChase(target) {
      return startChase(target);
    },
    stopChase() {
      stopChase();
    },
    isChasing(id) {
      return !!(state.chase.active && (!id || state.chase.id === id));
    },
    chaseStats() {
      return { active: state.chase.active, id: state.chase.id };
    },
    /** Read-only local camera search used by the command panel. */
    searchCameras(q, limit = 4) {
      const needle = String(q || '').trim().toLowerCase();
      if (needle.length < 2) return [];
      const score = (text) => {
        const value = String(text || '').toLowerCase();
        if (!value.includes(needle)) return -1;
        return value.startsWith(needle) ? 0 : 1;
      };
      const matches = [];
      for (const camera of state.cameras) {
        const byName = score(camera.name);
        const byPack = score(camera.pack);
        if (byName < 0 && byPack < 0) continue;
        matches.push({
          camera,
          rank: Math.min(byName < 0 ? 9 : byName, byPack < 0 ? 9 : byPack),
        });
      }
      matches.sort((a, b) => a.rank - b.rank);
      const max = Math.max(1, Number(limit) || 4);
      return matches.slice(0, max).map(({ camera }) => ({
        id: camera.id,
        name: camera.name || camera.id,
        pack: camera.pack || '',
        lat: camera.lat,
        lon: camera.lon,
        live: !!camera.videoUrl,
      }));
    },
    /**
     * Fly to a point. Not used by the UI — it is the hook the device test does
     * its screenshot checks through, where dragging the globe is impractical.
     */
    flyTo(lat, lon, height) {
      stopChase();
      if (!state.viewer) return false;
      state.viewer.camera.flyTo({
        destination: Cesium.Cartesian3.fromDegrees(lon, lat, height),
        duration: 0,
      });
      return true;
    },
    /** Counts and imagery state, for the host app's logs and for device debugging. */
    stats() {
      const viewer = state.viewer;
      const layers = viewer ? viewer.imageryLayers : null;
      const base = layers && layers.length ? layers.get(0) : null;
      return {
        loaded: state.cameras.length,
        drawn: state.matchCount,
        shown: state.matchCount,
        visiblePins: state.visibleCount,
        packs: state.packs.length,
        hidden: Array.from(state.hidden),
        camerasOn: state.camerasOn,
        cameraType: state.cameraType,
        region: state.region,
        category: state.category,
        near: state.near,
        cullMs: state.lastCullMs,
        filterMs: state.lastFilterMs,
        favorites: state.favorites.size,
        satellitesOn: state.satellitesOn,
        offlineCameras: state.deadCams.size,
        liveCameras: state.cameras.filter(
                    (camera) => !!camera.videoUrl && !isCameraDead(camera.id),
      ).length,
      stillCameras: state.cameras.filter(
        (camera) => !camera.videoUrl && !isCameraDead(camera.id),
      ).length,
        tokenApplied: state.tokenApplied,
        // Imagery diagnostics: a layer that exists but is not attached to the
        // globe is the difference between "tiles load" and "the globe shows them".
        imageryLayers: layers ? layers.length : 0,
        imageryUrl: base && base.imageryProvider ? base.imageryProvider.url : null,
        imageryShow: base ? base.show : null,
        imageryReady: base ? base.ready : null,
        globeTilesLoaded: viewer ? viewer.scene.globe.tilesLoaded : null,
        cameraHeightKm: viewer
          ? Math.round(viewer.camera.positionCartographic.height / 1000)
          : null,
        thumbnails: state.thumbs ? state.thumbs.byId.size : 0,
        chasing: state.chase.active,
        chaseTarget: state.chase.id,
      };
    },
  };

  const resetButton = document.getElementById('reset');
  if (resetButton) resetButton.addEventListener('click', () => window.GEVLite.resetView());

  const creditsButton = document.getElementById('creditsBtn');
  const creditsBox = document.getElementById('credits');
  if (creditsButton && creditsBox) {
    creditsButton.addEventListener('click', () => {
      const open = creditsBox.hidden;
      creditsBox.hidden = !open;
      creditsButton.setAttribute('aria-expanded', String(open));
    });
  }

  const locateButton = document.getElementById('locate');
  if (locateButton) {
    locateButton.addEventListener('click', () => {
      if (!navigator.geolocation) {
        log('geolocation not supported by browser');
        return;
      }
      navigator.geolocation.getCurrentPosition(
        (pos) => {
          if (!state.viewer) return;
          state.viewer.camera.flyTo({
            destination: Cesium.Cartesian3.fromDegrees(
              pos.coords.longitude,
              pos.coords.latitude,
              4000 // A nice height to see the local area
            ),
            orientation: {
              heading: 0.0,
              pitch: -Math.PI / 2.0,
              roll: 0.0
            },
            duration: 1.5
          });
        },
        (err) => {
          log('geolocation error: ' + err.message);
        },
        { enableHighAccuracy: true, timeout: 5000, maximumAge: 0 }
      );
    });
  }

  window.addEventListener('error', (event) => log('js error: ' + event.message));

  boot();
})();
