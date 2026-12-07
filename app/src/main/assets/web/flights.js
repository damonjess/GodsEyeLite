/**
 * God's Eye Lite — live flights layer.
 *
 * Loaded after app.js. It needs one thing from it: GEVLite.getViewer().
 *
 *  - Kotlin owns the network (FlightRepository.kt). This file asks for a fetch
 *    around whatever the camera is looking at via GEVAndroid.requestFlights(),
 *    and receives the result in GEVLite.setFlights().
 *  - Aircraft are drawn at their real altitude (Cesium positions take metres).
 *    Far away they are shape-specific icons (a BillboardCollection) tinted by
 *    height: green low -> blue -> violet high. Near the camera, fixed-wing
 *    aircraft swap to a detailed 3D airliner model (plane.glb) and helicopters
 *    swap to a rotorcraft model (helicopter.glb) whose blades are animated.
 *  - High jets leave a thin contrail behind them, so the air layer reads as
 *    traffic rather than a field of dots.
 *  - Between polls each plane is dead-reckoned along its heading, so it glides
 *    instead of jumping every ten seconds.
 *  - The nearest planes get tags: an airline chip plus callsign and altitude.
 *  - Tapping a plane shows an info card (airline, aircraft photo, route), a drop
 *    line to the ground, and a ribbon trail built from positions seen while
 *    you were watching. Photo and route are fetched by Kotlin on demand.
 *
 * Everything here is wrapped so that a failure logs and disables the layer
 * rather than taking the camera pins down with it.
 */
(() => {
  'use strict';

  const CFG = {
    pollMs: 10_000,
    minGapMs: 4_000,
    moveDebounceMs: 800,
    // Above this camera height a query would cover most of a continent and the
    // aggregator caps radius at 400 nm anyway, so ask the user to zoom in.
    maxViewHeightM: 6_000_000,
    minRadiusNm: 30,
    maxRadiusNm: 400,
    maxDeadReckonS: 30,
    stepMs: 200,
    trailMax: 60,
    iconPx: 36,
    iconCanvasPx: 128,
    // Tags (airline chip + callsign/altitude label) go on the nearest planes
    // only, and only when the camera is low enough for them to be readable.
    tagMax: 30,
    tagMaxViewM: 700_000,
    // Airports and local traffic matter most below the boundary layer. The LOW
    // filter uses 5,000 ft, not the 10,000 ft altitude where flight levels start.
    lowAltitudeM: 1524,
    // 3D model level of detail. Separate small pools are re-assigned to the
    // nearest fixed-wing aircraft and helicopters, so cost stays flat however
    // many aircraft are in range. Models are authored at real-world metres;
    // the scale here gives them a little extra presence on a phone screen.
    modelUrl: 'plane.glb',
    modelScale: 2.4,
    // Fixed pool sizes: sticky assignment means a pan no longer needs a
    // shrunken pool, and every slot is warmed before it can be used.
    modelMax: 24,
    modelRangeM: 100_000,
    modelMinPixels: 64,
    heliModelUrl: 'helicopter.glb',
    heliModelScale: 2.2,
    heliModelMax: 10,
    heliModelRangeM: 100_000,
    heliModelMinPixels: 80,
    fighterModelUrl: 'fighter.glb',
    fighterModelScale: 2.8,
    fighterModelMax: 6,
    policeHeliUrl: 'heli_police.glb',
    medevacHeliUrl: 'heli_medevac.glb',
    serviceHeliScale: 2.3,
    serviceHeliMax: 4,
    // Contrail: only high, fast jets. The line is dead-reckoned backwards from
    // the current position, so it follows the plane between polls.
    contrailMinAltM: 7600,
    contrailMinSpeedMs: 60,
    contrailMax: 70,
    contrailPoints: 9,
    contrailSeconds: 110,
    contrailCoreSeconds: 38,
    // Both models face +Z (glTF's front). Cesium renders that along the local
    // east axis at heading 0, hence -90 degrees. If aircraft fly sideways or
    // backwards on a device, this is the one number to change (try 0, PI/2, PI).
    modelHeadingOffset: -Math.PI / 2,
  };

  const EARTH_R = 6_371_000;
  const FT = 0.3048;
  const KT = 0.514444;

  const state = {
    viewer: null,
    enabled: true,
    filter: 'all', // 'all' | 'military' | 'emergency' | 'heli' | 'low'
    search: '',
    watch: {
      radiusKm: 25,
      origin: 'map',
      location: null,
      geoStatus: 'idle',
      geoRequest: 0,
      alertsState: 'off',
      alertsMessage: '',
      alertRoles: ['MEDEVAC', 'POLICE', 'FIRE', 'RESCUE', 'OTHER'],
      history: [],
    },
    billboards: null,
    contrails: null,
    contrailEntries: new Map(),
    contrailMaterials: null,
    byHex: new Map(),
    selectedHex: null,
    cockpitHex: null,
    trailPrimitive: null,
    wallPrimitive: null,
    dropLines: null,
    dropLine: null,
    pool: [],
    heliPool: [],
    fighterPool: [],
    policeHeliPool: [],
    medevacHeliPool: [],
    chips: null,
    labels: null,
    details: new Map(),
    lastReqMs: 0,
    lastStepMs: 0,
    warmQueue: [],
    warming: null,
    warmFrames: 0,
    stepError: '',
    pollTimer: null,
    moveTimer: null,
    statusNote: '',
    ui: {},
  };

  const scratch = new Cesium.Cartesian3();

  function bridge() {
    return typeof window.GEVAndroid === 'object' ? window.GEVAndroid : null;
  }

  /** OFAC lookup for an airframe, cached per hex so a card update is free. */
  const sanctionsCache = new Map();

  function sanctionsHit(rec) {
    if (!rec) return null;
    const reg = String(rec.reg || '');
    if (!reg) return null;
    if (sanctionsCache.has(rec.hex)) return sanctionsCache.get(rec.hex);
    let hit = null;
    try {
      const native = bridge();
      if (native && typeof native.checkSanctions === 'function') {
        const raw = native.checkSanctions(JSON.stringify({ reg }));
        // Empty means the index is still loading; ask again on the next update.
        if (!raw) return null;
        const parsed = JSON.parse(raw);
        if (parsed && parsed.hit) hit = parsed;
      }
    } catch (err) {
      hit = null;
    }
    sanctionsCache.set(rec.hex, hit);
    return hit;
  }

  function log(message) {
    const api = bridge();
    if (api && typeof api.log === 'function') api.log('flights: ' + message);
  }

  // ── Airlines, aircraft types, formatting ───────────────────────────────────

  // ICAO airline code (first three letters of the callsign) -> name, short chip
  // text, brand-ish colour. Plain text chips: no logos are fetched or bundled.
  const AIRLINES = {
    BAW: ['British Airways', 'British', '#1d3f8f'], CFE: ['BA CityFlyer', 'CityFlyer', '#1d3f8f'],
    EZY: ['easyJet', 'easyJet', '#ff6600'], EJU: ['easyJet Europe', 'easyJet', '#ff6600'],
    EZS: ['easyJet Switzerland', 'easyJet', '#ff6600'], RYR: ['Ryanair', 'Ryanair', '#073590'],
    RUK: ['Ryanair UK', 'Ryanair', '#073590'], VIR: ['Virgin Atlantic', 'Virgin', '#c8102e'],
    EXS: ['Jet2', 'Jet2', '#d5192a'], TOM: ['TUI Airways', 'TUI', '#d40e14'],
    LOG: ['Loganair', 'Loganair', '#1b5faa'], EIN: ['Aer Lingus', 'Aer Lingus', '#008a5e'],
    UAL: ['United Airlines', 'United', '#1f4aa8'], AAL: ['American Airlines', 'American', '#0078d2'],
    DAL: ['Delta Air Lines', 'Delta', '#c01933'], SWA: ['Southwest Airlines', 'Southwest', '#304cb2'],
    JBU: ['JetBlue', 'JetBlue', '#0a4aa0'], ASA: ['Alaska Airlines', 'Alaska', '#01426a'],
    ACA: ['Air Canada', 'Air Canada', '#d2232a'], WJA: ['WestJet', 'WestJet', '#00a3ad'],
    DLH: ['Lufthansa', 'Lufthansa', '#0c1e5b'], AFR: ['Air France', 'Air France', '#1a2f66'],
    KLM: ['KLM', 'KLM', '#00a1de'], SWR: ['SWISS', 'Swiss', '#d52b1e'],
    AUA: ['Austrian', 'Austrian', '#d6001c'], BEL: ['Brussels Airlines', 'Brussels', '#0a2f6a'],
    IBE: ['Iberia', 'Iberia', '#d7192d'], VLG: ['Vueling', 'Vueling', '#ffcc00'],
    TAP: ['TAP Air Portugal', 'TAP', '#d4003a'], ITY: ['ITA Airways', 'ITA', '#0066b3'],
    WZZ: ['Wizz Air', 'Wizz Air', '#c6007e'], NAX: ['Norwegian', 'Norwegian', '#d81939'],
    SAS: ['SAS', 'SAS', '#1d2b6e'], FIN: ['Finnair', 'Finnair', '#0b1560'],
    LOT: ['LOT Polish', 'LOT', '#0b2a6f'], AEE: ['Aegean', 'Aegean', '#0a2a5e'],
    ICE: ['Icelandair', 'Icelandair', '#0f4c81'], CSA: ['Czech Airlines', 'Czech', '#d6001c'],
    THY: ['Turkish Airlines', 'Turkish', '#c8102e'], UAE: ['Emirates', 'Emirates', '#d71920'],
    QTR: ['Qatar Airways', 'Qatar', '#5c0632'], ETD: ['Etihad', 'Etihad', '#b08d57'],
    SVA: ['Saudia', 'Saudia', '#006c35'], ELY: ['El Al', 'El Al', '#0c5faa'],
    MSR: ['EgyptAir', 'EgyptAir', '#1b3a8a'], ETH: ['Ethiopian', 'Ethiopian', '#0b7a3b'],
    AIC: ['Air India', 'Air India', '#d71920'], SIA: ['Singapore Airlines', 'Singapore', '#f2a900'],
    CPA: ['Cathay Pacific', 'Cathay', '#00685a'], QFA: ['Qantas', 'Qantas', '#e0001b'],
    ANA: ['ANA', 'ANA', '#1b3a9a'], JAL: ['Japan Airlines', 'JAL', '#c8102e'],
    KAL: ['Korean Air', 'Korean Air', '#0079c1'], CCA: ['Air China', 'Air China', '#d4001a'],
    CES: ['China Eastern', 'China Eastern', '#1c3f94'], CSN: ['China Southern', 'China Southern', '#0f6db3'],
    FDX: ['FedEx', 'FedEx', '#4d148c'], UPS: ['UPS', 'UPS', '#351c15'],
    DHK: ['DHL', 'DHL', '#ffcc00'], BCS: ['DHL (EAT)', 'DHL', '#ffcc00'],
    CLX: ['Cargolux', 'Cargolux', '#0a3a7a'], GTI: ['Atlas Air', 'Atlas', '#1f3b6b'],
    RRR: ['Royal Air Force', 'RAF', '#1b3a6b'],
  };
  const MIL_CHIP = ['Military', 'MIL', '#b3202a'];
  const MILITARY_BADGE = { n: 'Military', s: 'MIL', c: '#6e7b68' };

  function emergencyColor(reason) {
    const r = String(reason || '').trim().toUpperCase();
    if (r === 'RESCUE') return '#e6a100'; // Yellow
    if (r === 'POLICE') return '#1e88e5'; // Blue
    if (r === 'FIRE') return '#ff7300';   // Orange
    if (r === 'MEDICAL') return '#e53935'; // Red
    return '#d92b2b';                      // General Emergency Red
  }

  function emergencyBadge(rec) {
    const reason = String(rec.emergencyReason || '').trim().toUpperCase();
    const c = emergencyColor(reason);
    let s = 'EMERG';
    let n = 'Emergency';

    if (reason === 'RESCUE') {
      s = 'RESCUE';
      n = 'Rescue Service';
    } else if (reason === 'POLICE') {
      s = 'POLICE';
      n = 'Police Air Support';
    } else if (reason === 'FIRE') {
      s = 'FIRE';
      n = 'Fire Rescue';
    } else if (reason === 'MEDICAL') {
      s = 'MEDEVAC';
      n = 'Air Ambulance';
    } else if (reason) {
      s = reason;
      n = 'Emergency (' + reason + ')';
    }
    return { n, s, c };
  }

  /** Airline entry {n, s, c} for a callsign like "BAW123", or null. */
  function airlineOf(callsign, military) {
    const m = /^([A-Z]{3})\d/.exec(callsign || '');
    const hit = m && AIRLINES[m[1]];
    const entry = hit || (military ? MIL_CHIP : null);
    return entry ? { n: entry[0], s: entry[1], c: entry[2] } : null;
  }

  const TYPES = {
    A318: 'Airbus A318', A319: 'Airbus A319', A320: 'Airbus A320', A321: 'Airbus A321',
    A20N: 'Airbus A320neo', A21N: 'Airbus A321neo', A19N: 'Airbus A319neo',
    A332: 'Airbus A330-200', A333: 'Airbus A330-300', A338: 'Airbus A330-800', A339: 'Airbus A330-900',
    A343: 'Airbus A340-300', A346: 'Airbus A340-600', A359: 'Airbus A350-900', A35K: 'Airbus A350-1000',
    A388: 'Airbus A380-800', B712: 'Boeing 717', B737: 'Boeing 737', B738: 'Boeing 737-800',
    B739: 'Boeing 737-900', B37M: 'Boeing 737 MAX 7', B38M: 'Boeing 737 MAX 8', B39M: 'Boeing 737 MAX 9',
    B744: 'Boeing 747-400', B748: 'Boeing 747-8', B752: 'Boeing 757-200', B753: 'Boeing 757-300',
    B763: 'Boeing 767-300', B764: 'Boeing 767-400', B772: 'Boeing 777-200', B77L: 'Boeing 777-200LR',
    B77W: 'Boeing 777-300ER', B788: 'Boeing 787-8', B789: 'Boeing 787-9', B78X: 'Boeing 787-10',
    E170: 'Embraer 170', E75L: 'Embraer 175', E75S: 'Embraer 175', E190: 'Embraer 190', E195: 'Embraer 195',
    E290: 'Embraer E190-E2', E295: 'Embraer E195-E2', CRJ7: 'CRJ-700', CRJ9: 'CRJ-900', CRJX: 'CRJ-1000',
    DH8D: 'Dash 8 Q400', AT72: 'ATR 72', AT76: 'ATR 72-600', AT45: 'ATR 42', SF34: 'Saab 340',
    BCS1: 'Airbus A220-100', BCS3: 'Airbus A220-300', C172: 'Cessna 172', C25A: 'Citation CJ2',
    PC12: 'Pilatus PC-12', GLF6: 'Gulfstream G650', H25B: 'Hawker 800', A400: 'Airbus A400M',
    C130: 'C-130 Hercules', C17: 'C-17 Globemaster', EUFI: 'Eurofighter Typhoon', F35: 'F-35 Lightning II',
  };
  const typeName = (code) => TYPES[code] || code || '';

  /** FL for high altitudes, feet below that. Compact: used by the on-globe tags. */
  function altText(meters) {
    const ft = meters / FT;
    return ft >= 10000
      ? 'FL' + String(Math.round(ft / 100)).padStart(3, '0')
      : (Math.round(ft / 100) * 100).toLocaleString() + ' ft';
  }

  /**
   * Altitude for the info card. Tags can afford the compact "FL362" reading,
   * but in the card that looks like a truncated number, so spell it out.
   */
  function altFeetText(meters) {
    return Math.round(meters / FT).toLocaleString() + ' ft';
  }

  function greatCircleM(lat1, lon1, lat2, lon2) {
    const rad = Math.PI / 180;
    const a =
      Math.sin(((lat2 - lat1) * rad) / 2) ** 2 +
      Math.cos(lat1 * rad) * Math.cos(lat2 * rad) * Math.sin(((lon2 - lon1) * rad) / 2) ** 2;
    return 2 * EARTH_R * Math.asin(Math.min(1, Math.sqrt(a)));
  }

  function textColorOn(hex) {
    const n = parseInt(hex.slice(1), 16);
    const lum = (0.299 * (n >> 16) + 0.587 * ((n >> 8) & 255) + 0.114 * (n & 255)) / 255;
    return lum > 0.62 ? '#111111' : '#ffffff';
  }

  // ── Altitude colour ramp ───────────────────────────────────────────────────

  const ALT_STOPS = [
    { m: 0, c: Cesium.Color.fromCssColorString('#3ddc84') },
    { m: 3000, c: Cesium.Color.fromCssColorString('#27d3c3') },
    { m: 7000, c: Cesium.Color.fromCssColorString('#3d8bff') },
    { m: 11000, c: Cesium.Color.fromCssColorString('#a64dff') },
  ];

  function altColor(meters) {
    if (meters <= ALT_STOPS[0].m) return ALT_STOPS[0].c.clone();
    for (let i = 1; i < ALT_STOPS.length; i++) {
      if (meters <= ALT_STOPS[i].m) {
        const a = ALT_STOPS[i - 1];
        const b = ALT_STOPS[i];
        return Cesium.Color.lerp(a.c, b.c, (meters - a.m) / (b.m - a.m), new Cesium.Color());
      }
    }
    return ALT_STOPS[ALT_STOPS.length - 1].c.clone();
  }

  // ── Detailed top-down aircraft icons (Plane Finder style) ─────────────────

  const iconCache = new Map();
  const QUAD_TYPES = new Set(['A388', 'B744', 'B748', 'A343', 'A346', 'C17', 'A400', 'C130']);
  const PROP_TYPES = new Set(['DH8D', 'AT72', 'AT76', 'AT45', 'SF34', 'C172', 'PC12']);
  const FIGHTER_TYPES = new Set([
    'EUFI', 'F35', 'F15', 'F16', 'F18', 'FA18', 'F22', 'HAWK', 'T38', 'TOR', 'RFAL', 'GRIP',
  ]);

  // Rotorcraft designators cover the common civil and military types, including
  // the AW169 in the screenshot. ADS-B category A7 is the authoritative signal;
  // the type list covers feeds that omit the category.
  const HELI_TYPES = new Set([
    'A109', 'A119', 'A139', 'A169', 'A189', 'AS32', 'AS33', 'AS50', 'AS55', 'AS65',
    'AW09', 'AW101', 'AW109', 'AW119', 'AW139', 'AW169', 'AW189', 'EH10',
    'EC20', 'EC25', 'EC30', 'EC35', 'EC45', 'EC55', 'EC75', 'H90', 'H125', 'H130',
    'H135', 'H145', 'H155', 'H160', 'H175', 'H215', 'H225', 'NH90',
    'B06', 'B06T', 'B105', 'B117', 'B206', 'B212', 'B407', 'B412', 'B429', 'B430',
    'B505', 'B525', 'MD52', 'MD60', 'H369', 'H500',
    'R22', 'R44', 'R66', 'S61', 'S64', 'S70', 'S76', 'S92',
    'UH1', 'UH1H', 'UH60', 'H60', 'CH46', 'CH47', 'CH53', 'AH1', 'AH6', 'AH64',
    'V22', 'CV22', 'MV22', 'MI8', 'MI17', 'MI24', 'MI26', 'KA27', 'KA32', 'LYNX', 'WILDCAT',
  ]);

  /** True for rotorcraft, using ADS-B's A7 category or a known type code. */
  function isHelicopter(rec) {
    const category = String(rec.category || '').trim().toUpperCase();
    if (category === 'A7' || category === '7') return true;
    const type = String(rec.type || '').trim().toUpperCase();
    return HELI_TYPES.has(type);
  }

  function shapeKindOf(type) {
    if (FIGHTER_TYPES.has(type)) return 'fighter';
    if (QUAD_TYPES.has(type)) return 'quad';
    if (PROP_TYPES.has(type)) return 'prop';
    return 'twin';
  }

  function traceSymmetric(g, rightPts) {
    const pts = rightPts.concat(rightPts.slice(1, -1).reverse().map(([x, y]) => [-x, y]));
    g.beginPath();
    pts.forEach(([x, y], i) => (i ? g.lineTo(x, y) : g.moveTo(x, y)));
    g.closePath();
  }

  function drawEngineNacelle(g, x, y, w, h) {
    for (const s of [-1, 1]) {
      const cx = s * x;
      // Engine pylon shadow/connector
      g.fillStyle = '#5c6675';
      g.fillRect(cx - w * 0.28, y + h * 0.2, w * 0.56, h * 0.65);

      // Metallic nacelle cowling
      const grad = g.createLinearGradient(cx - w / 2, y, cx + w / 2, y);
      grad.addColorStop(0, '#6a7484');
      grad.addColorStop(0.42, '#eef2f7');
      grad.addColorStop(0.65, '#c4cdd9');
      grad.addColorStop(1, '#596373');
      g.fillStyle = grad;
      g.strokeStyle = 'rgba(15, 20, 28, 0.85)';
      g.lineWidth = 1.4;
      g.beginPath();
      if (g.roundRect) {
        g.roundRect(cx - w / 2, y - h / 2, w, h, w * 0.38);
      } else {
        g.rect(cx - w / 2, y - h / 2, w, h);
      }
      g.fill();
      g.stroke();

      // Dark turbofan intake lip at the leading edge
      g.fillStyle = '#1b222c';
      g.fillRect(cx - w * 0.36, y - h / 2 + 0.8, w * 0.72, 2.6);
    }
  }

  /** A dashed colored ring around emergency aircraft, visible even at icon size. */
  function drawEmergencyRing(g, color = 'rgba(255, 59, 48, 0.95)') {
    g.save();
    g.strokeStyle = color;
    g.lineWidth = 3;
    g.setLineDash([7, 4]);
    g.beginPath();
    g.arc(0, 0, 57, 0, Math.PI * 2);
    g.stroke();
    g.restore();
  }

  function makePlaneIcon(kind, accent, selected, emergency) {
    const key = `${kind}:${accent}:${selected ? 1 : 0}:${emergency ? 1 : 0}`;
    if (iconCache.has(key)) return iconCache.get(key);

    const size = CFG.iconCanvasPx;
    const canvas = document.createElement('canvas');
    canvas.width = size;
    canvas.height = size;
    const g = canvas.getContext('2d');
    g.translate(size / 2, size / 2);
    g.lineJoin = 'round';
    g.lineCap = 'round';

    // Subtle selection halo so a tapped aircraft stands out without recolouring it.
    if (selected) {
      const halo = g.createRadialGradient(0, 0, 14, 0, 0, 58);
      halo.addColorStop(0, 'rgba(53, 224, 200, 0.38)');
      halo.addColorStop(0.75, 'rgba(53, 224, 200, 0.14)');
      halo.addColorStop(1, 'rgba(53, 224, 200, 0)');
      g.fillStyle = halo;
      g.beginPath();
      g.arc(0, 0, 58, 0, Math.PI * 2);
      g.fill();
    }

    // Geometry profiles by aircraft family
    const isQuad = kind === 'quad';
    const isProp = kind === 'prop';
    const isFighter = kind === 'fighter';

    const wingRight = isFighter
      ? [
          [0, -18], [6, -12], [40, 16], [40, 25], [10, 22], [0, 24],
        ]
      : isProp
        ? [
            [0, -10], [48, -6], [50, -3], [50, 3], [48, 5], [14, 7], [0, 9],
          ]
        : isQuad
          ? [
              [0, -18], [16, -9], [56, 17], [58, 25], [55, 26], [22, 11], [7, 11], [0, 14],
            ]
          : [
              [0, -14], [14, -6], [52, 15], [54, 22], [51, 23], [20, 9], [6, 9], [0, 12],
            ];

    const tailRight = isFighter
      ? [
          [0, 24], [8, 28], [18, 42], [18, 47], [6, 44], [0, 45],
        ]
      : [
          [0, 31], [5, 34], [21, 45], [21, 50], [5, 46], [0, 47],
        ];

    const bodyRight = isFighter
      ? [
          [0, -50], [2.2, -42], [4.5, -26], [6.2, -6], [6.5, 22], [5.2, 42], [2.8, 48], [0, 50],
        ]
      : isQuad
        ? [
            [0, -54], [3.2, -51], [6.2, -42], [7.2, -26], [7.2, 16], [5.8, 36], [3.0, 49], [0, 53],
          ]
        : [
            [0, -52], [2.8, -49], [5.4, -40], [6.0, -24], [6.0, 16], [4.8, 35], [2.4, 48], [0, 52],
          ];

    // 1. Soft drop shadow underneath the whole aircraft so it separates from satellite imagery
    g.save();
    g.shadowColor = 'rgba(0, 0, 0, 0.65)';
    g.shadowBlur = 6;
    g.shadowOffsetY = 2;
    g.fillStyle = 'rgba(0, 0, 0, 0.35)';
    traceSymmetric(g, wingRight);
    g.fill();
    traceSymmetric(g, tailRight);
    g.fill();
    traceSymmetric(g, bodyRight);
    g.fill();
    g.restore();

    // 2. Under-wing turbofan engine nacelles
    if (!isFighter) {
      if (isQuad) {
        drawEngineNacelle(g, 19, -4, 7.2, 15);
        drawEngineNacelle(g, 35, 6, 6.6, 13.5);
      } else if (isProp) {
        drawEngineNacelle(g, 18, -4, 6.0, 14);
        // Subtle propeller disc blur at the nose of each turboprop nacelle
        g.strokeStyle = 'rgba(220, 230, 242, 0.55)';
        g.lineWidth = 1.6;
        for (const s of [-1, 1]) {
          g.beginPath();
          g.moveTo(s * 18 - 6, -12);
          g.lineTo(s * 18 + 6, -12);
          g.stroke();
        }
      } else {
        drawEngineNacelle(g, 19, -2, 7.4, 15);
      }
    }

    // 3. Swept main wings + control surface / flap panel lines
    const wingGrad = g.createLinearGradient(0, -18, 0, 26);
    wingGrad.addColorStop(0, '#eef2f7');
    wingGrad.addColorStop(0.45, '#d5dde8');
    wingGrad.addColorStop(1, '#aeb8c7');
    traceSymmetric(g, wingRight);
    g.fillStyle = wingGrad;
    g.fill();
    g.lineWidth = 1.8;
    g.strokeStyle = 'rgba(15, 22, 32, 0.88)';
    g.stroke();

    // Wing interior panel lines (leading-edge slats + trailing-edge flaps + spoiler boxes)
    if (!isFighter) {
      g.strokeStyle = 'rgba(55, 70, 92, 0.45)';
      g.lineWidth = 1.1;
      for (const s of [-1, 1]) {
        // Leading-edge slat seam
        g.beginPath();
        if (isProp) {
          g.moveTo(s * 8, -7);
          g.lineTo(s * 46, -3.5);
        } else {
          g.moveTo(s * 9, -6);
          g.lineTo(s * (isQuad ? 52 : 48), isQuad ? 17.5 : 15.5);
        }
        g.stroke();

        // Trailing-edge flap seam & flap track fairings
        g.beginPath();
        if (isProp) {
          g.moveTo(s * 8, 4);
          g.lineTo(s * 45, 2);
        } else {
          g.moveTo(s * 8, 6.5);
          g.lineTo(s * 21, 6.8);
          g.lineTo(s * (isQuad ? 51 : 47), isQuad ? 21 : 19);
        }
        g.stroke();

        // Flap track fairing ticks along trailing edge
        if (!isProp) {
          for (const [fx, fy] of [[14, 8.5], [25, 11.5], [36, 16]]) {
            g.beginPath();
            g.moveTo(s * fx, fy - 2.5);
            g.lineTo(s * fx, fy + 2.2);
            g.stroke();
          }
        }
      }

      // Livery-coloured winglets / sharklets at the wingtips
      g.fillStyle = accent;
      for (const s of [-1, 1]) {
        const tipX = isProp ? 48 : isQuad ? 55 : 51;
        const tipY = isProp ? -5 : isQuad ? 16.5 : 14.5;
        const tipH = isProp ? 8 : 8.5;
        g.beginPath();
        g.moveTo(s * tipX, tipY);
        g.lineTo(s * (tipX + 3), tipY + 2);
        g.lineTo(s * (tipX + 2), tipY + tipH);
        g.lineTo(s * (tipX - 1.5), tipY + tipH - 1.5);
        g.closePath();
        g.fill();
      }
    }

    // 4. Horizontal tailplanes + elevator seam line
    traceSymmetric(g, tailRight);
    g.fillStyle = wingGrad;
    g.fill();
    g.lineWidth = 1.6;
    g.strokeStyle = 'rgba(15, 22, 32, 0.88)';
    g.stroke();

    g.strokeStyle = 'rgba(55, 70, 92, 0.45)';
    g.lineWidth = 1.0;
    for (const s of [-1, 1]) {
      g.beginPath();
      g.moveTo(s * 4, 42);
      g.lineTo(s * 18, 46.5);
      g.stroke();
    }

    // 5. Cylindrical 3D-shaded fuselage
    const bodyW = isQuad ? 7.5 : 6.2;
    const bodyGrad = g.createLinearGradient(-bodyW, 0, bodyW, 0);
    bodyGrad.addColorStop(0, '#aeb9c8');
    bodyGrad.addColorStop(0.22, '#eef2f8');
    bodyGrad.addColorStop(0.45, '#ffffff');
    bodyGrad.addColorStop(0.72, '#e3e9f2');
    bodyGrad.addColorStop(1, '#9aa6b8');

    traceSymmetric(g, bodyRight);
    g.fillStyle = bodyGrad;
    g.fill();
    g.lineWidth = 1.8;
    g.strokeStyle = 'rgba(15, 22, 32, 0.9)';
    g.stroke();

    // Subtle wing-root fairing seams along the fuselage sides
    g.strokeStyle = 'rgba(120, 135, 155, 0.45)';
    g.lineWidth = 0.9;
    for (const s of [-1, 1]) {
      g.beginPath();
      g.moveTo(s * (bodyW - 1.2), -14);
      g.lineTo(s * (bodyW - 0.8), 12);
      g.stroke();
    }

    // Nose radome tip cap
    g.strokeStyle = 'rgba(80, 95, 115, 0.5)';
    g.lineWidth = 1.0;
    g.beginPath();
    g.arc(0, -47, 2.8, 0.15 * Math.PI, 0.85 * Math.PI);
    g.stroke();

    // 6. Multi-pane dark cockpit windscreen + glass highlight
    g.fillStyle = '#141e2b';
    g.beginPath();
    if (isFighter) {
      g.ellipse(0, -28, 2.3, 7.5, 0, 0, Math.PI * 2);
    } else {
      const cw = isQuad ? 4.6 : 4.0;
      const cy = isQuad ? -43 : -41;
      g.moveTo(0, cy - 3.2);
      g.quadraticCurveTo(cw, cy - 2.2, cw + 0.5, cy + 2.2);
      g.quadraticCurveTo(cw * 0.5, cy + 1.0, 0, cy + 1.3);
      g.quadraticCurveTo(-cw * 0.5, cy + 1.0, -(cw + 0.5), cy + 2.2);
      g.quadraticCurveTo(-cw, cy - 2.2, 0, cy - 3.2);
    }
    g.closePath();
    g.fill();

    // Cockpit center post & glass glint
    g.strokeStyle = 'rgba(210, 228, 248, 0.65)';
    g.lineWidth = 0.9;
    g.beginPath();
    g.moveTo(0, isQuad ? -46.2 : -44.2);
    g.lineTo(0, isQuad ? -41.5 : -39.5);
    g.stroke();

    // 7. Vertical tail fin spine (dorsal fairing) in airline livery colour
    const finGrad = g.createLinearGradient(-2.5, 28, 2.5, 28);
    finGrad.addColorStop(0, accent);
    finGrad.addColorStop(0.5, '#ffffff');
    finGrad.addColorStop(1, accent);

    g.fillStyle = accent;
    g.strokeStyle = 'rgba(15, 20, 28, 0.8)';
    g.lineWidth = 1.1;
    g.beginPath();
    g.moveTo(0, 26);
    g.lineTo(2.1, 33);
    g.lineTo(1.7, 50);
    g.lineTo(0, 52);
    g.lineTo(-1.7, 50);
    g.lineTo(-2.1, 33);
    g.closePath();
    g.fill();
    g.stroke();

    // Bright dorsal ridge highlight along the top of the tail fin
    g.strokeStyle = 'rgba(255, 255, 255, 0.65)';
    g.lineWidth = 0.9;
    g.beginPath();
    g.moveTo(0, 28);
    g.lineTo(0, 49);
    g.stroke();

    if (emergency) drawEmergencyRing(g, accent);

    const url = canvas.toDataURL('image/png');
    iconCache.set(key, url);
    return url;
  }

  function makeHelicopterIcon(accent, selected, emergency) {
    const key = `heli:${accent}:${selected ? 1 : 0}:${emergency ? 1 : 0}`;
    if (iconCache.has(key)) return iconCache.get(key);

    const size = CFG.iconCanvasPx;
    const canvas = document.createElement('canvas');
    canvas.width = size;
    canvas.height = size;
    const g = canvas.getContext('2d');
    g.translate(size / 2, size / 2);
    g.lineJoin = 'round';
    g.lineCap = 'round';

    if (selected) {
      const halo = g.createRadialGradient(0, 0, 14, 0, 0, 58);
      halo.addColorStop(0, 'rgba(53, 224, 200, 0.38)');
      halo.addColorStop(0.75, 'rgba(53, 224, 200, 0.14)');
      halo.addColorStop(1, 'rgba(53, 224, 200, 0)');
      g.fillStyle = halo;
      g.beginPath();
      g.arc(0, 0, 58, 0, Math.PI * 2);
      g.fill();
    }

    // 1. Main rotor: four blades and a faint disc, behind the fuselage.
    g.save();
    g.fillStyle = 'rgba(215, 230, 245, 0.07)';
    g.beginPath();
    g.arc(0, -4, 53, 0, Math.PI * 2);
    g.fill();
    g.strokeStyle = 'rgba(215, 230, 245, 0.22)';
    g.lineWidth = 1.2;
    g.setLineDash([4, 6]);
    g.beginPath();
    g.arc(0, -4, 51, 0, Math.PI * 2);
    g.stroke();
    g.setLineDash([]);
    for (const angle of [Math.PI / 4, -Math.PI / 4]) {
      g.save();
      g.translate(0, -4);
      g.rotate(angle);
      const bladeGrad = g.createLinearGradient(-3, 0, 3, 0);
      bladeGrad.addColorStop(0, '#111923');
      bladeGrad.addColorStop(0.5, '#3b4858');
      bladeGrad.addColorStop(1, '#111923');
      g.fillStyle = bladeGrad;
      g.strokeStyle = 'rgba(5, 9, 14, 0.9)';
      g.lineWidth = 1.2;
      g.beginPath();
      if (g.roundRect) g.roundRect(-3.2, -53, 6.4, 106, 3.2);
      else g.rect(-3.2, -53, 6.4, 106);
      g.fill();
      g.stroke();
      g.strokeStyle = 'rgba(220, 232, 245, 0.42)';
      g.lineWidth = 0.9;
      g.beginPath();
      g.moveTo(-0.7, -49);
      g.lineTo(-0.7, -7);
      g.stroke();
      g.restore();
    }
    g.restore();

    // 2. Skids, tailplane and tail rotor are behind the fuselage.
    g.save();
    g.strokeStyle = '#1c2632';
    g.lineWidth = 2.8;
    for (const s of [-1, 1]) {
      g.beginPath();
      g.moveTo(s * 17, -3);
      g.lineTo(s * 17, 15);
      g.stroke();
      g.lineWidth = 1.6;
      g.beginPath();
      g.moveTo(s * 17, -1);
      g.lineTo(s * 9, -5);
      g.stroke();
      g.beginPath();
      g.moveTo(s * 17, 11);
      g.lineTo(s * 7, 9);
      g.stroke();
      g.lineWidth = 2.8;
    }
    g.restore();

    g.save();
    g.fillStyle = '#c5ceda';
    g.strokeStyle = 'rgba(15, 22, 32, 0.85)';
    g.lineWidth = 1.1;
    g.beginPath();
    g.moveTo(0, 34);
    g.lineTo(14, 40);
    g.lineTo(14, 44);
    g.lineTo(0, 42);
    g.lineTo(-14, 44);
    g.lineTo(-14, 40);
    g.closePath();
    g.fill();
    g.stroke();
    g.restore();

    g.save();
    g.translate(7, 48);
    g.strokeStyle = 'rgba(210, 228, 248, 0.35)';
    g.lineWidth = 0.9;
    g.beginPath();
    g.arc(0, 0, 9, 0, Math.PI * 2);
    g.stroke();
    g.fillStyle = '#26313e';
    for (const angle of [0, Math.PI / 2]) {
      g.save();
      g.rotate(angle);
      g.fillRect(-1.1, -9, 2.2, 18);
      g.restore();
    }
    g.restore();

    // 3. Shadow-under-body and fuselage/tail-boom silhouette.
    const bodyPath = () => {
      g.beginPath();
      g.moveTo(0, -38);
      g.bezierCurveTo(9, -34, 13, -22, 13, -7);
      g.bezierCurveTo(13, 5, 10, 13, 5, 18);
      g.lineTo(4, 34);
      g.lineTo(3.2, 51);
      g.lineTo(-3.2, 51);
      g.lineTo(-4, 34);
      g.lineTo(-5, 18);
      g.bezierCurveTo(-10, 13, -13, 5, -13, -7);
      g.bezierCurveTo(-13, -22, -9, -34, 0, -38);
      g.closePath();
    };
    g.save();
    g.shadowColor = 'rgba(0, 0, 0, 0.7)';
    g.shadowBlur = 6;
    g.shadowOffsetY = 2;
    g.fillStyle = 'rgba(0, 0, 0, 0.38)';
    bodyPath();
    g.fill();
    g.restore();

    const bodyGrad = g.createLinearGradient(-13, 0, 13, 0);
    bodyGrad.addColorStop(0, '#aeb9c8');
    bodyGrad.addColorStop(0.2, '#eef2f8');
    bodyGrad.addColorStop(0.45, '#ffffff');
    bodyGrad.addColorStop(0.72, '#e3e9f2');
    bodyGrad.addColorStop(1, '#9aa6b8');
    bodyPath();
    g.fillStyle = bodyGrad;
    g.fill();
    g.lineWidth = 1.8;
    g.strokeStyle = 'rgba(15, 22, 32, 0.9)';
    g.stroke();

    g.strokeStyle = 'rgba(120, 135, 155, 0.42)';
    g.lineWidth = 0.8;
    g.beginPath();
    g.moveTo(0, 17);
    g.lineTo(0, 42);
    g.stroke();

    // 4. Tail fin in the aircraft's accent colour.
    g.fillStyle = accent;
    g.strokeStyle = 'rgba(15, 20, 28, 0.85)';
    g.lineWidth = 1.1;
    g.beginPath();
    g.moveTo(0, 34);
    g.lineTo(4.5, 43);
    g.lineTo(3.0, 52);
    g.lineTo(0, 54);
    g.lineTo(-3.0, 52);
    g.lineTo(-4.5, 43);
    g.closePath();
    g.fill();
    g.stroke();
    g.strokeStyle = 'rgba(255, 255, 255, 0.62)';
    g.lineWidth = 0.9;
    g.beginPath();
    g.moveTo(0, 37);
    g.lineTo(0, 51);
    g.stroke();

    // 5. Cabin windows and door seams.
    g.fillStyle = '#142333';
    g.beginPath();
    g.moveTo(0, -31);
    g.bezierCurveTo(8, -28, 8, -19, 4, -16);
    g.lineTo(-4, -16);
    g.bezierCurveTo(-8, -19, -8, -28, 0, -31);
    g.closePath();
    g.fill();
    g.strokeStyle = 'rgba(190, 215, 240, 0.7)';
    g.lineWidth = 0.9;
    g.beginPath();
    g.moveTo(0, -30);
    g.lineTo(0, -17);
    g.stroke();
    g.beginPath();
    g.moveTo(-4, -25);
    g.lineTo(4, -25);
    g.stroke();

    g.strokeStyle = 'rgba(70, 85, 103, 0.55)';
    g.lineWidth = 1.0;
    g.beginPath();
    g.moveTo(-9, -12);
    g.lineTo(-9, 12);
    g.stroke();
    g.beginPath();
    g.moveTo(9, -11);
    g.lineTo(9, 13);
    g.stroke();

    // 6. Accent chevron on the tail boom.
    g.fillStyle = accent;
    g.beginPath();
    g.moveTo(-3.5, 31);
    g.lineTo(0, 26);
    g.lineTo(3.5, 31);
    g.lineTo(3.5, 35);
    g.lineTo(0, 30);
    g.lineTo(-3.5, 35);
    g.closePath();
    g.fill();

    // 7. Main-rotor hub, above the fuselage.
    g.fillStyle = '#17212c';
    g.strokeStyle = 'rgba(225, 236, 248, 0.65)';
    g.lineWidth = 1.1;
    g.beginPath();
    g.arc(0, -4, 5.2, 0, Math.PI * 2);
    g.fill();
    g.stroke();
    g.fillStyle = '#9aa8ba';
    g.beginPath();
    g.arc(0, -4, 2.1, 0, Math.PI * 2);
    g.fill();

    if (emergency) drawEmergencyRing(g, accent);

    const url = canvas.toDataURL('image/png');
    iconCache.set(key, url);
    return url;
  }

  function iconFor(rec, selected) {
    const accent = rec.emergency
      ? emergencyColor(rec.emergencyReason)
      : rec.military
        ? '#6e7b68'
        : rec.airline
          ? rec.airline.c
          : '#d62828';
    if (isHelicopter(rec)) return makeHelicopterIcon(accent, selected, rec.emergency);
    const kind = rec.military && FIGHTER_TYPES.has(rec.type) ? 'fighter' : shapeKindOf(rec.type);
    return makePlaneIcon(kind, accent, selected, rec.emergency);
  }

  // ── UI (injected, so index.html only needs the script tag) ─────────────────

  function injectUi() {
    const style = document.createElement('style');
    style.textContent = `
      #flightCard {
        position: absolute; left: 12px; right: 12px; bottom: 34px; max-width: 440px;
        display: none; z-index: 5; pointer-events: none;
        background: rgba(10, 12, 18, 0.92); border: 1px solid #35404f; border-left: 4px solid #35404f;
        border-radius: 10px; padding: 10px 12px; color: #e8e8f0;
        font-family: monospace; font-size: 11px;
      }
      #flightCard button, #flightCard a { pointer-events: auto; }
      #flightCard .fc-main { display: flex; gap: 10px; align-items: flex-start; }
      #flightCard .fc-text { flex: 1; min-width: 0; }
      #flightCard .fc-head { display: flex; align-items: baseline; gap: 8px; }
      #flightCard .fc-call { font-size: 17px; font-weight: 700; letter-spacing: 1px; }
      #flightCard .fc-mil { color: #ff7a7a; font-weight: 700; }
      #flightCard .fc-emergency { color: #ff5a4f; font-weight: 700; letter-spacing: 1px; }
      #flightCard .fc-airline { font-size: 12px; margin-top: 1px; }
      #flightCard .fc-sub { color: #9a9ab0; margin-top: 2px; }
      #flightCard .fc-photo { display: none; flex: none; text-align: right; cursor: pointer; }
      #flightCard .fc-photo img {
        display: block; height: 70px; max-width: 150px; border-radius: 8px; object-fit: cover;
      }
      #flightCard .fc-credit { color: #8a8aa0; font-size: 8px; margin-top: 2px; max-width: 150px; }
      #flightCard .fc-close {
        background: none; border: 0; color: #9a9ab0; font-size: 22px; line-height: 1; padding: 0 2px;
      }
      #flightCard .fc-route { display: none; margin-top: 9px; }
      #flightCard .fc-codes { display: flex; justify-content: space-between; align-items: baseline; }
      #flightCard .fc-codes b { font-size: 16px; }
      #flightCard .fc-city { color: #9a9ab0; font-size: 9px; }
      #flightCard .fc-bar { height: 4px; background: #2b3340; border-radius: 2px; margin: 4px 0; overflow: hidden; }
      #flightCard .fc-bar i { display: block; height: 100%; width: 0; background: #ff6a4d; }
      #flightCard .fc-stats { display: flex; justify-content: space-between; margin-top: 9px; }
      #flightCard .fc-stats b { display: block; font-size: 13px; }
      #flightCard .fc-stats span { color: #9a9ab0; font-size: 9px; }
      #flightCard .fc-actions { display: flex; justify-content: flex-end; gap: 6px; margin-top: 8px; }
      #flightCard .fc-chase {
        pointer-events: auto; background: rgba(17, 24, 32, 0.94); border: 1px solid #35e0c8;
        color: #35e0c8; border-radius: 5px; padding: 5px 10px; font: 700 10px monospace;
        letter-spacing: 1px;
      }
      #flightCard .fc-chase.on { background: #35e0c8; color: #071014; }
      #cockpitHud {
        position: absolute; inset: 0; display: none; pointer-events: none; z-index: 4;
        font-family: monospace; color: #39ff9e;
        text-shadow: 0 0 6px rgba(57, 255, 158, 0.45), 0 1px 2px rgba(0, 0, 0, 0.9);
      }
      #cockpitHud .ch-hdg {
        position: absolute; top: 14px; left: 50%; transform: translateX(-50%);
        padding: 3px 10px; border: 1px solid rgba(57, 255, 158, 0.65);
        background: rgba(4, 14, 10, 0.55); font-size: 12px; font-weight: 700; letter-spacing: 1.5px;
      }
      #cockpitHud .ch-center {
        position: absolute; left: 50%; top: 46%; width: 150px; height: 90px;
        transform: translate(-50%, -50%); overflow: hidden;
      }
      #cockpitHud .ch-horizon {
        position: absolute; left: 0; right: 0; top: 50%; height: 1px;
        background: linear-gradient(90deg, rgba(57,255,158,0.7) 0 34%, transparent 34% 66%, rgba(57,255,158,0.7) 66% 100%);
        transition: transform 80ms linear;
      }
      #cockpitHud .ch-bore {
        position: absolute; left: 50%; top: 50%; width: 18px; height: 10px;
        transform: translate(-50%, -50%);
        border-bottom: 2px solid #39ff9e; border-left: 2px solid #39ff9e; border-right: 2px solid #39ff9e;
      }
      #cockpitHud .ch-box {
        position: absolute; top: 46%; transform: translateY(-50%);
        padding: 5px 8px; border: 1px solid rgba(57, 255, 158, 0.6);
        background: rgba(4, 14, 10, 0.42); min-width: 72px;
      }
      #cockpitHud .ch-spd { left: 16px; border-left: 3px solid #39ff9e; }
      #cockpitHud .ch-alt { right: 16px; text-align: right; border-right: 3px solid #39ff9e; }
      #cockpitHud .ch-val { font-size: 14px; font-weight: 700; }
      #cockpitHud .ch-lbl { font-size: 8px; opacity: 0.8; letter-spacing: 1px; }
      #cockpitHud .ch-vsi { font-size: 9px; margin-top: 2px; opacity: 0.9; }
      /* Cockpit mode strips the chrome back to the windshield: the pack chips
         behind #hud and the flight card would otherwise cover the sky, and the
         heading chip used to collide with the chips row. */
      body.cockpit-active #hud {
        opacity: 0 !important;
        pointer-events: none !important;
        visibility: hidden !important;
      }
      /* Chips and buttons set pointer-events: auto themselves, so hiding the
         container is not enough: an invisible row would still eat taps meant
         for the sky (and the tap-to-exit gesture). */
      body.cockpit-active #hud * {
        pointer-events: none !important;
        visibility: hidden !important;
      }
      body.cockpit-active #flightCard {
        display: none !important;
      }
      #cockpitHud .ch-exit {
        position: absolute; left: 50%; bottom: 26px; transform: translateX(-50%);
        pointer-events: auto;
        background: rgba(4, 14, 10, 0.72); border: 1px solid rgba(57, 255, 158, 0.8);
        color: #39ff9e; border-radius: 5px; padding: 6px 14px;
        font: 700 10px monospace; letter-spacing: 1.2px;
      }
    `;
    document.head.appendChild(style);

    // The Layers panel owns the planes switch; this layer only reports its
    // status into that row.

    const card = document.createElement('div');
    card.id = 'flightCard';
    card.innerHTML = `
      <div class="fc-main">
        <div class="fc-text">
          <div class="fc-head"><span class="fc-call" id="fcCall"></span><span class="fc-emergency" id="fcEmergency"></span><span class="fc-mil" id="fcMil"></span></div>
          <div class="fc-airline" id="fcAirline"></div>
          <div class="fc-sub" id="fcSub"></div>
        </div>
        <div class="fc-photo" id="fcPhotoBox">
          <img id="fcPhoto" alt="">
          <div class="fc-credit" id="fcCredit"></div>
        </div>
        <button class="fc-close" id="fcClose" aria-label="Close">&times;</button>
      </div>
      <div class="fc-route" id="fcRoute">
        <div class="fc-codes">
          <div><b id="fcFrom"></b><div class="fc-city" id="fcFromCity"></div></div>
          <div style="text-align:right"><b id="fcTo"></b><div class="fc-city" id="fcToCity"></div></div>
        </div>
        <div class="fc-bar"><i id="fcBar"></i></div>
        <div class="fc-city" id="fcLeft"></div>
      </div>
      <div class="fc-stats">
        <div><b id="fcAlt"></b><span>ALTITUDE</span></div>
        <div><b id="fcSpd"></b><span>SPEED</span></div>
        <div><b id="fcHdg"></b><span>HEADING</span></div>
        <div><b id="fcVs"></b><span>CLIMB</span></div>
      </div>
      <div class="fc-actions">
        <button class="fc-chase" id="fcCockpit" type="button">COCKPIT</button>
        <button class="fc-chase" id="fcChase" type="button">CHASE</button>
      </div>`;
    document.body.appendChild(card);
    state.ui.card = card;
    document.getElementById('fcClose').addEventListener('click', clearSelection);
    document.getElementById('fcChase').addEventListener('click', toggleChase);
    document.getElementById('fcCockpit').addEventListener('click', toggleCockpit);

    const hud = document.createElement('div');
    hud.id = 'cockpitHud';
    hud.innerHTML = `
      <div class="ch-hdg" id="chHdg">HDG 000°</div>
      <div class="ch-box ch-spd">
        <div class="ch-lbl">IAS / GS</div>
        <div class="ch-val" id="chSpd">0 KT</div>
      </div>
      <div class="ch-center">
        <div class="ch-horizon" id="chHorizon"></div>
        <div class="ch-bore"></div>
      </div>
      <div class="ch-box ch-alt">
        <div class="ch-lbl">ALTITUDE</div>
        <div class="ch-val" id="chAlt">0 FT</div>
        <div class="ch-vsi" id="chVsi">0 FPM</div>
      </div>
      <button class="ch-exit" id="chExit" type="button">EXIT COCKPIT</button>`;
    document.body.appendChild(hud);
    state.ui.cockpitHud = hud;
    document.getElementById('chExit').addEventListener('click', () => {
      const api = window.GEVLite;
      if (api && typeof api.stopChase === 'function') api.stopChase();
    });
    // Planespotters asks that the photo links to its page. The link opens in
    // the phone's browser (Kotlin checks the host), never inside the globe.
    document.getElementById('fcPhotoBox').addEventListener('click', (event) => {
      const link = event.currentTarget.dataset.link;
      const api = bridge();
      if (link && api && typeof api.openLink === 'function') api.openLink(link);
    });

    const credits = document.getElementById('credits');
    if (credits) credits.appendChild(document.createTextNode(' \u00b7 Flights: adsb.lol / adsb.one \u00b7 Metadata: ADSBdb'));

    wireFilterUi();
    renderFilterUi();
    renderToggle();
  }

  function renderToggle() {
    const note = document.getElementById('flightsStatus');
    if (!note) return;
    const total = state.byHex.size;
    const visible = [...state.byHex.values()].filter((rec) => rec.visible).length;
    const narrowed = state.filter !== 'all' || !!state.search.trim();
    note.textContent = !state.enabled
      ? 'OFF'
      : state.statusNote
        ? state.statusNote
        : total
          ? narrowed
            ? `${visible}/${total}`
            : String(total)
          : '';
  }

  function setNote(note) {
    if (state.statusNote === note) return;
    state.statusNote = note;
    renderToggle();
    refreshServiceWatch();
  }

  // ── Aircraft filters and search ────────────────────────────────────────────

  function matchesFilter(rec) {
    switch (state.filter) {
      case 'military':
        return !!rec.military;
      case 'emergency':
        return !!rec.emergency;
      case 'heli':
        return !!rec.heli;
      case 'low':
        return (rec.altM || 0) <= CFG.lowAltitudeM;
      default:
        return true;
    }
  }

  function matchesSearch(rec) {
    const query = state.search.trim().toLowerCase();
    if (!query) return true;
    return [rec.callsign, rec.reg, rec.type, rec.hex, rec.emergencyReason]
      .some((value) => String(value || '').toLowerCase().includes(query));
  }

  function matches(rec) {
    return matchesFilter(rec) && matchesSearch(rec);
  }

  function applyVisibility() {
    for (const rec of state.byHex.values()) {
      const isSelected = rec.hex === state.selectedHex;
      const visible = matches(rec) || isSelected;
      rec.visible = visible;
      if (!visible) {
        releaseModel(rec.hex);
        dropTags(rec);
        rec.bb.show = false;
        if (isSelected) clearSelection();
      } else {
        // Do not resurrect the 2D icon over an aircraft that is currently
        // represented by a 3D model. applyVisibility() runs on every poll, and
        // without this guard the icon reappeared over the model every 10 s.
        rec.bb.show = !rec.hasModel && rec.hex !== state.cockpitHex;
      }
    }
    renderFilterUi();
    renderToggle();
  }

  function refreshFilterView() {
    applyVisibility();
    if (state.viewer) stepPositions(performance.now());
  }

  function setFilter(filter) {
    if (!['all', 'military', 'emergency', 'heli', 'low'].includes(filter)) return;
    state.filter = filter;
    refreshFilterView();
  }

  function setSearch(text) {
    state.search = String(text || '');
    refreshFilterView();
  }

  function renderFilterUi() {
    for (const button of document.querySelectorAll('#flightFilter button')) {
      const active = button.dataset.filter === state.filter;
      button.classList.toggle('on', active);
      button.setAttribute('aria-pressed', String(active));
    }
    const search = document.getElementById('flightSearch');
    if (search && search.value !== state.search) search.value = state.search;
  }

  function wireFilterUi() {
    const group = document.getElementById('flightFilter');
    if (!group) return;
    for (const button of group.querySelectorAll('button')) {
      button.addEventListener('click', () => setFilter(button.dataset.filter));
    }
    const search = document.getElementById('flightSearch');
    if (!search) return;
    let timer = 0;
    search.addEventListener('input', () => {
      clearTimeout(timer);
      timer = setTimeout(() => setSearch(search.value), 120);
    });
  }

  // ── Service Watch ──────────────────────────────────────────────────────────

  const WATCH_RADII = [10, 25, 50];
  const ALERT_ROLES = ['MEDEVAC', 'POLICE', 'FIRE', 'RESCUE', 'OTHER'];
  const WATCH_COMPASS = ['N', 'NE', 'E', 'SE', 'S', 'SW', 'W', 'NW'];

  function watchEl(tag, className, text) {
    const element = document.createElement(tag);
    if (className) element.className = className;
    if (text != null) element.textContent = text;
    return element;
  }

  function watchDistance(metres) {
    if (metres < 1000) return Math.round(metres) + ' m';
    if (metres < 10_000) return (metres / 1000).toFixed(1) + ' km';
    return Math.round(metres / 1000) + ' km';
  }

  function watchBearing(lat1, lon1, lat2, lon2) {
    const rad = Math.PI / 180;
    const dLon = (lon2 - lon1) * rad;
    const y = Math.sin(dLon) * Math.cos(lat2 * rad);
    const x =
      Math.cos(lat1 * rad) * Math.sin(lat2 * rad) -
      Math.sin(lat1 * rad) * Math.cos(lat2 * rad) * Math.cos(dLon);
    const degrees = (Math.atan2(y, x) / rad + 360) % 360;
    return WATCH_COMPASS[Math.round(degrees / 45) % 8];
  }

  function setWatchOpen(open) {
    const panel = document.getElementById('serviceWatchPanel');
    if (!panel) return;
    panel.hidden = !open;
    const button = document.getElementById('serviceWatchBtn');
    if (button) button.setAttribute('aria-expanded', String(open));

    if (open) {
      // Keep one panel's worth of vertical space available on a phone.
      const layersPanel = document.getElementById('layersPanel');
      const layersButton = document.getElementById('layersBtn');
      if (layersPanel) layersPanel.hidden = true;
      if (layersButton) layersButton.setAttribute('aria-expanded', 'false');
      const searchPanel = document.getElementById('searchPanel');
      const searchButton = document.getElementById('searchBtn');
      if (searchPanel) searchPanel.hidden = true;
      if (searchButton) searchButton.setAttribute('aria-expanded', 'false');
      const camerasPanel = document.getElementById('camerasPanel');
      const camerasButton = document.getElementById('camerasBtn');
      if (camerasPanel) camerasPanel.hidden = true;
      if (camerasButton) camerasButton.setAttribute('aria-expanded', 'false');
      refreshServiceWatch();
    }
  }

  function watchLocationFailed(requestId) {
    if (requestId !== state.watch.geoRequest) return;
    state.watch.location = null;
    state.watch.origin = 'map';
    state.watch.geoStatus = 'error';
    refreshServiceWatch();
  }

  function requestWatchLocation() {
    const requestId = ++state.watch.geoRequest;
    state.watch.alertsMessage = '';
    if (!navigator.geolocation) {
      watchLocationFailed(requestId);
      return;
    }
    state.watch.geoStatus = 'loading';
    refreshServiceWatch();

    navigator.geolocation.getCurrentPosition(
      (position) => {
        if (requestId !== state.watch.geoRequest) return;
        const lat = Number(position.coords.latitude);
        const lon = Number(position.coords.longitude);
        if (!Number.isFinite(lat) || !Number.isFinite(lon)) {
          watchLocationFailed(requestId);
          return;
        }
        state.watch.location = { lat, lon };
        state.watch.geoStatus = 'ready';
        refreshServiceWatch();
      },
      () => watchLocationFailed(requestId),
      { enableHighAccuracy: false, timeout: 10_000, maximumAge: 120_000 },
    );
  }

  function setWatchOrigin(origin) {
    if (origin !== 'map' && origin !== 'me') return;
    if (state.watch.alertsState !== 'off') return;
    state.watch.alertsMessage = '';
    if (origin === 'map') {
      state.watch.geoRequest += 1;
      state.watch.origin = 'map';
      state.watch.location = null;
      state.watch.geoStatus = 'idle';
      refreshServiceWatch();
      return;
    }
    if (state.watch.origin === 'me') return;
    state.watch.origin = 'me';
    requestWatchLocation();
  }

  function setWatchAlertRole(role) {
    if (state.watch.alertsState !== 'off') return;
    if (!ALERT_ROLES.includes(role)) return;
    const selected = new Set(state.watch.alertRoles);
    if (selected.has(role)) selected.delete(role);
    else selected.add(role);
    state.watch.alertRoles = ALERT_ROLES.filter((item) => selected.has(item));
    state.watch.alertsMessage = '';
    refreshServiceWatch();
  }

  function watchHistoryTime(atMs) {
    const date = new Date(atMs);
    if (!Number.isFinite(date.getTime())) return '';
    const now = new Date();
    const time = date.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
    if (date.toDateString() === now.toDateString()) return time;
    return date.toLocaleDateString([], { month: 'short', day: 'numeric' }) + ' ' + time;
  }

  function renderWatchAlertHistory() {
    const list = document.getElementById('serviceWatchHistoryList');
    const count = document.getElementById('serviceWatchHistoryCount');
    const clear = document.getElementById('serviceWatchHistoryClear');
    if (!list || !count || !clear) return;

    const entries = state.watch.history;
    count.textContent = String(entries.length);
    clear.hidden = entries.length === 0;
    list.hidden = entries.length === 0;
    list.replaceChildren();

    for (const entry of entries) {
      const row = watchEl('div', 'sw-history-row');
      row.appendChild(watchEl('span', 'sw-history-time', watchHistoryTime(entry.atMs)));
      const role = watchEl('span', 'sw-history-role', entry.role);
      role.dataset.role = entry.role;
      row.appendChild(role);
      row.appendChild(watchEl('span', 'sw-history-call', entry.identity));
      row.appendChild(watchEl('span', 'sw-history-dist', watchDistance(entry.distanceM)));
      row.title = `${entry.role} \u00b7 ${entry.identity} \u00b7 ${watchDistance(entry.distanceM)}`;
      list.appendChild(row);
    }
  }

  /** Called by Kotlin after the service posts an alert, or when the app resumes. */
  function setServiceWatchAlertHistory(history) {
    if (!Array.isArray(history)) return;
    state.watch.history = history
      .map((item) => {
        if (!item || typeof item !== 'object') return null;
        const hex = String(item.hex || '').trim();
        const atMs = Number(item.atMs);
        const distanceM = Number(item.distanceM);
        if (!hex || !Number.isFinite(atMs) || !Number.isFinite(distanceM)) return null;
        return {
          atMs,
          hex,
          identity: String(item.identity || hex.toUpperCase()),
          role: ALERT_ROLES.includes(item.role) ? item.role : 'OTHER',
          distanceM,
        };
      })
      .filter(Boolean)
      .sort((a, b) => b.atMs - a.atMs)
      .slice(0, 30);
    refreshServiceWatch();
  }

  function clearServiceWatchAlertHistory() {
    state.watch.history = [];
    refreshServiceWatch();
    const api = bridge();
    if (api && typeof api.clearServiceWatchAlertHistory === 'function') {
      try {
        api.clearServiceWatchAlertHistory();
      } catch (error) {
        log('alert history clear failed: ' + (error && error.message));
      }
    }
  }

  /** Called by Kotlin when the service starts, stops, or the page is restored. */
  function setServiceWatchAlertsState(on, message, config) {
    const active = !!on;
    state.watch.alertsState = active ? 'on' : 'off';
    state.watch.alertsMessage = active ? '' : String(message || '');
    if (active && config) {
      const lat = Number(config.lat);
      const lon = Number(config.lon);
      const radiusKm = Number(config.radiusKm);
      if (Number.isFinite(lat) && Number.isFinite(lon)) {
        state.watch.origin = 'me';
        state.watch.geoStatus = 'ready';
        state.watch.location = { lat, lon };
        state.watch.geoRequest += 1; // A late fix must not replace the locked area.
      }
      if (WATCH_RADII.includes(radiusKm)) state.watch.radiusKm = radiusKm;
      const roles = Array.isArray(config.roles)
        ? ALERT_ROLES.filter((role) => config.roles.includes(role))
        : [];
      if (roles.length) state.watch.alertRoles = roles;
    }
    refreshServiceWatch();
  }

  function setWatchAlerts(on) {
    if (!on) {
      if (state.watch.alertsState === 'off') return;
      state.watch.alertsState = 'off';
      state.watch.alertsMessage = '';
      refreshServiceWatch();
      const api = bridge();
      if (api && typeof api.stopServiceWatchAlerts === 'function') {
        try {
          api.stopServiceWatchAlerts();
        } catch (error) {
          log('service watch stop failed: ' + (error && error.message));
        }
      }
      return;
    }

    if (state.watch.alertsState !== 'off') return;
    if (!state.watch.alertRoles.length) {
      state.watch.alertsMessage = 'PICK ROLE';
      refreshServiceWatch();
      return;
    }
    if (state.watch.origin !== 'me' || !state.watch.location) {
      state.watch.alertsMessage = 'USE ME';
      refreshServiceWatch();
      return;
    }
    const api = bridge();
    if (!api || typeof api.startServiceWatchAlerts !== 'function') {
      state.watch.alertsMessage = 'UNAVAILABLE';
      refreshServiceWatch();
      return;
    }

    const centre = state.watch.location;
    state.watch.alertsMessage = '';
    state.watch.alertsState = 'starting';
    refreshServiceWatch();
    try {
      api.startServiceWatchAlerts(
        centre.lat,
        centre.lon,
        state.watch.radiusKm,
        state.watch.alertRoles.join(','),
      );
    } catch (error) {
      state.watch.alertsState = 'off';
      state.watch.alertsMessage = 'ERROR';
      refreshServiceWatch();
    }
  }

  function refreshServiceWatch() {
    const panel = document.getElementById('serviceWatchPanel');
    const list = document.getElementById('serviceWatchList');
    const button = document.getElementById('serviceWatchBtn');
    const count = document.getElementById('serviceWatchCount');
    const summary = document.getElementById('serviceWatchSummary');
    const foot = document.getElementById('serviceWatchFoot');
    const alertsButton = document.getElementById('serviceWatchAlerts');
    const alertsStatus = document.getElementById('serviceWatchAlertsStatus');
    const rolesGroup = document.getElementById('serviceWatchRoles');
    if (
      !panel ||
      !list ||
      !button ||
      !count ||
      !summary ||
      !foot ||
      !alertsButton ||
      !alertsStatus ||
      !rolesGroup
    ) {
      return;
    }

    const alertsOn = state.watch.alertsState === 'on';
    const alertsStarting = state.watch.alertsState === 'starting';
    const controlsLocked = alertsOn || alertsStarting;
    const radius = state.watch.radiusKm;
    for (const radiusButton of panel.querySelectorAll('#serviceWatchRadius button')) {
      const active = Number(radiusButton.dataset.km) === radius;
      radiusButton.classList.toggle('on', active);
      radiusButton.setAttribute('aria-pressed', String(active));
      radiusButton.disabled = controlsLocked;
    }
    for (const originButton of panel.querySelectorAll('#serviceWatchOrigin button')) {
      const active = originButton.dataset.origin === state.watch.origin;
      originButton.classList.toggle('on', active);
      originButton.setAttribute('aria-pressed', String(active));
      originButton.disabled = controlsLocked;
    }
    for (const roleButton of rolesGroup.querySelectorAll('button')) {
      const active = state.watch.alertRoles.includes(roleButton.dataset.role);
      roleButton.classList.toggle('on', active);
      roleButton.setAttribute('aria-pressed', String(active));
      roleButton.disabled = controlsLocked;
    }
    alertsButton.setAttribute('aria-pressed', String(alertsOn));
    alertsButton.setAttribute('aria-busy', String(alertsStarting));
    alertsButton.title = alertsOn
      ? 'Tap to turn off background alerts'
      : alertsStarting
        ? 'Tap to cancel background alerts'
        : state.watch.alertRoles.length
          ? 'Start optional background alerts for this location and radius'
          : 'Select at least one alert role';
    alertsStatus.textContent = alertsStarting
      ? 'STARTING'
      : alertsOn
        ? 'ON'
        : state.watch.alertsMessage ||
          (!state.watch.alertRoles.length ? 'PICK ROLE' : 'OFF');

    renderWatchAlertHistory();

    const locating = state.watch.origin === 'me' && state.watch.geoStatus === 'loading';
    const locationFix = state.watch.origin === 'me' ? state.watch.location : null;
    if (alertsStarting) {
      foot.textContent = 'Starting background alerts\u2026';
    } else if (alertsOn) {
      foot.textContent = 'Background alerts on \u00b7 watch area locked';
    } else if (!state.watch.alertRoles.length) {
      foot.textContent = 'Choose at least one alert role';
    } else if (locating) {
      foot.textContent = 'Finding your location\u2026';
    } else if (state.watch.geoStatus === 'error') {
      foot.textContent = 'Location unavailable \u00b7 using map centre';
    } else if (locationFix) {
      foot.textContent = 'Distances from your location \u00b7 updates with flights';
    } else {
      foot.textContent = 'Distances from map centre \u00b7 updates with flights';
    }

    const showWatchState = (countText, summaryText) => {
      count.textContent = countText;
      button.classList.remove('has-service');
      summary.classList.remove('has-service');
      summary.textContent = summaryText;
      list.replaceChildren();
    };

    if (!state.enabled) {
      showWatchState('0', 'PLANES OFF');
      return;
    }

    if (!state.viewer) {
      showWatchState('0', 'FLIGHTS LOADING');
      return;
    }

    if (locating) {
      showWatchState('...', 'LOCATING...');
      return;
    }

    const centre = locationFix || viewCenter();
    const now = performance.now();
    const rows = [];
    for (const rec of state.byHex.values()) {
      if (!rec.emergency) continue;
      const pos = rec.now || { lat: rec.lat, lon: rec.lon, alt: rec.altM };
      if (!Number.isFinite(pos.lat) || !Number.isFinite(pos.lon)) continue;
      const distanceM = greatCircleM(centre.lat, centre.lon, pos.lat, pos.lon);
      if (distanceM <= radius * 1000) rows.push({ rec, pos, distanceM });
    }
    rows.sort((a, b) => a.distanceM - b.distanceM);

    count.textContent = String(rows.length);
    button.classList.toggle('has-service', rows.length > 0);
    summary.classList.toggle('has-service', rows.length > 0);
    summary.textContent = state.statusNote
      ? state.statusNote
      : rows.length
        ? `${rows.length} SERVICE AIRCRAFT \u00b7 ${radius} KM`
        : `NO SERVICE AIRCRAFT WITHIN ${radius} KM`;

    if (panel.hidden) return;
    list.replaceChildren();
    if (!rows.length) {
      list.appendChild(
        watchEl('div', 'sw-empty', 'No emergency or service flights are currently loaded in this radius.'),
      );
      return;
    }

    for (const { rec, pos, distanceM } of rows) {
      const badge = emergencyBadge(rec);
      const ageS = Number.isFinite(rec.t0) ? Math.max(0, Math.round((now - rec.t0) / 1000)) : 0;
      const identity = rec.callsign || rec.reg || rec.hex.toUpperCase();
      const bearing = distanceM < 100 ? '' : watchBearing(centre.lat, centre.lon, pos.lat, pos.lon);
      const distance = watchDistance(distanceM);
      const meta = [
        typeName(rec.type) || (rec.heli ? 'Helicopter' : 'Aircraft'),
        rec.reg && rec.reg !== identity ? rec.reg : '',
        distance + (bearing ? ' ' + bearing : ''),
        altText(pos.alt || 0),
      ]
        .filter(Boolean)
        .join(' \u00b7 ');

      const row = document.createElement('button');
      row.type = 'button';
      row.className = 'sw-row';
      row.dataset.hex = rec.hex;
      row.title = badge.n + (rec.emergencyReason ? ' (' + rec.emergencyReason + ')' : '');
      row.setAttribute(
        'aria-label',
        `${identity}, ${badge.n}, ${distance}${bearing ? ', ' + bearing : ''}`,
      );
      row.style.setProperty('--sw-color', badge.c);

      const dot = watchEl('span', 'sw-dot');
      dot.style.background = badge.c;

      const body = watchEl('span', 'sw-body');
      const title = watchEl('span', 'sw-title');
      title.appendChild(watchEl('span', 'sw-call', identity));
      const badgeEl = watchEl('span', 'sw-badge', badge.s);
      badgeEl.style.background = badge.c;
      badgeEl.style.color = textColorOn(badge.c);
      title.appendChild(badgeEl);
      body.appendChild(title);
      body.appendChild(watchEl('span', 'sw-meta', meta));

      row.appendChild(dot);
      row.appendChild(body);
      row.appendChild(watchEl('span', 'sw-age', ageS <= 15 ? 'LIVE' : ageS + 's'));
      list.appendChild(row);
    }
  }

  function wireServiceWatch() {
    const panel = document.getElementById('serviceWatchPanel');
    const button = document.getElementById('serviceWatchBtn');
    if (!panel || !button) return;

    button.addEventListener('click', () => setWatchOpen(panel.hidden));
    const close = document.getElementById('serviceWatchClose');
    if (close) close.addEventListener('click', () => setWatchOpen(false));

    const list = document.getElementById('serviceWatchList');
    if (list) {
      list.addEventListener('click', (event) => {
        const target = event.target;
        if (!(target instanceof Element)) return;
        const row = target.closest('.sw-row');
        if (!row) return;
        const hex = row.dataset.hex;
        setWatchOpen(false);
        select(hex, true);
      });
    }

    for (const radiusButton of panel.querySelectorAll('#serviceWatchRadius button')) {
      radiusButton.addEventListener('click', () => {
        if (state.watch.alertsState !== 'off') return;
        const km = Number(radiusButton.dataset.km);
        if (!WATCH_RADII.includes(km)) return;
        state.watch.radiusKm = km;
        state.watch.alertsMessage = '';
        refreshServiceWatch();
      });
    }

    for (const originButton of panel.querySelectorAll('#serviceWatchOrigin button')) {
      originButton.addEventListener('click', () => setWatchOrigin(originButton.dataset.origin));
    }

    const rolesGroup = document.getElementById('serviceWatchRoles');
    if (rolesGroup) {
      for (const roleButton of rolesGroup.querySelectorAll('button')) {
        roleButton.addEventListener('click', () => setWatchAlertRole(roleButton.dataset.role));
      }
    }

    const historyClear = document.getElementById('serviceWatchHistoryClear');
    if (historyClear) {
      historyClear.addEventListener('click', clearServiceWatchAlertHistory);
    }

    const alertsButton = document.getElementById('serviceWatchAlerts');
    if (alertsButton) {
      alertsButton.addEventListener('click', () => {
        setWatchAlerts(state.watch.alertsState === 'off');
      });
    }

    refreshServiceWatch();
  }

  // ── Requesting data ────────────────────────────────────────────────────────

  function viewCenter() {
    const viewer = state.viewer;
    const camera = viewer.camera;
    const canvas = viewer.scene.canvas;
    const centre = new Cesium.Cartesian2(canvas.clientWidth / 2, canvas.clientHeight / 2);
    const hit = camera.pickEllipsoid(centre, viewer.scene.globe.ellipsoid);
    const carto = hit ? Cesium.Cartographic.fromCartesian(hit) : camera.positionCartographic;
    return {
      lat: Cesium.Math.toDegrees(carto.latitude),
      lon: Cesium.Math.toDegrees(carto.longitude),
      heightM: camera.positionCartographic.height,
    };
  }

  function request(force) {
    if (!state.viewer || !state.enabled || document.hidden) return;
    const api = bridge();
    if (!api || typeof api.requestFlights !== 'function') return;

    const now = performance.now();
    if (now - state.lastReqMs < CFG.minGapMs) {
      if (force) {
        clearTimeout(state.moveTimer);
        state.moveTimer = setTimeout(() => request(true), CFG.minGapMs - (now - state.lastReqMs));
      }
      return;
    }

    const view = viewCenter();
    if (view.heightM > CFG.maxViewHeightM) {
      clearAll();
      setNote('ZOOM IN');
      return;
    }
    setNote('');
    state.lastReqMs = now;
    const radius = Math.min(
      CFG.maxRadiusNm,
      Math.max(CFG.minRadiusNm, Math.round((view.heightM / 1852) * 1.2)),
    );
    api.requestFlights(view.lat, view.lon, radius);
  }

  // ── Receiving data ─────────────────────────────────────────────────────────

  function setFlights(list) {
    if (!state.viewer || !state.billboards || !Array.isArray(list)) return;
    if (!state.enabled) return;
    setNote('');

    const now = performance.now();
    const seen = new Set();

    for (const f of list) {
      if (!f || typeof f.h !== 'string' || !isFinite(f.la) || !isFinite(f.lo)) continue;
      seen.add(f.h);

      let rec = state.byHex.get(f.h);
      if (!rec) {
        rec = {
          hex: f.h,
          visible: true,
          hasModel: false,
          emergency: false,
          emergencyReason: '',
          trail: [],
          bb: state.billboards.add({
            position: Cesium.Cartesian3.fromDegrees(f.lo, f.la, f.a || 0),
            scale: CFG.iconPx / CFG.iconCanvasPx,
            verticalOrigin: Cesium.VerticalOrigin.CENTER,
            scaleByDistance: new Cesium.NearFarScalar(1.5e5, 1.0, 2e6, 0.6),
            id: 'flight:' + f.h,
          }),
        };
        state.byHex.set(f.h, rec);
      }

      rec.callsign = f.c || f.h.toUpperCase();
      rec.reg = f.r || '';
      rec.type = f.t || '';
      rec.category = f.g || '';
      rec.military = !!f.m;
      rec.emergency = !!f.e;
      rec.emergencyReason = f.q || '';
      rec.heli = isHelicopter(rec);
      rec.airline = airlineOf(rec.callsign, rec.military);
      rec.lat = f.la;
      rec.lon = f.lo;
      rec.altM = f.a || 0;
      rec.speedMs = f.s || 0;
      rec.track = f.k || 0;
      rec.climb = f.v || 0;
      rec.t0 = now;
      rec.bb.image = iconFor(rec, state.selectedHex === rec.hex);
      rec.bb.color = Cesium.Color.WHITE;

      const last = rec.trail[rec.trail.length - 1];
      if (!last || last.lon !== rec.lon || last.lat !== rec.lat || last.alt !== rec.altM) {
        rec.trail.push({ lon: rec.lon, lat: rec.lat, alt: rec.altM });
        if (rec.trail.length > CFG.trailMax) rec.trail.shift();
      }
    }

    for (const [hex, rec] of state.byHex) {
      if (seen.has(hex)) continue;
      if (state.selectedHex === hex) continue; // Protect selected aircraft from transient dropouts
      releaseModel(hex);
      dropTags(rec);
      state.billboards.remove(rec.bb);
      state.byHex.delete(hex);
    }

    applyVisibility();
    stepPositions(now);
    if (state.selectedHex) {
      rebuildTrail();
      updateCard();
    }
    renderToggle();
    refreshServiceWatch();
  }

  function flightsFailed() {
    setNote('OFFLINE');
  }

  // ── Motion ─────────────────────────────────────────────────────────────────

  /** Dead-reckons one plane to `now`; fills rec.now and rec.cart. */
  function advance(rec, now) {
    const dt = Math.min(Math.max((now - rec.t0) / 1000, 0), CFG.maxDeadReckonS);
    const dist = rec.speedMs * dt;
    const trk = (rec.track * Math.PI) / 180;
    const cosLat = Math.max(Math.cos((rec.lat * Math.PI) / 180), 0.01);
    const lat = rec.lat + ((dist * Math.cos(trk)) / EARTH_R) * (180 / Math.PI);
    const lon = rec.lon + ((dist * Math.sin(trk)) / (EARTH_R * cosLat)) * (180 / Math.PI);
    const alt = Math.max(rec.altM + rec.climb * dt, 0);
    if (!rec.now) rec.now = { lat, lon, alt };
    else { rec.now.lat = lat; rec.now.lon = lon; rec.now.alt = alt; }
    rec.cart = Cesium.Cartesian3.fromDegrees(lon, lat, alt, Cesium.Ellipsoid.WGS84, rec.cart);
    return trk;
  }

  function stepPositions(now) {
    const ranked = rankByDistance();
    assignModels(ranked);
    assignTags(ranked);
    updateContrails(ranked);
    updateCard();
  }

  // ── Contrails ──────────────────────────────────────────────────────────────

  /**
   * A short line of dead-reckoned positions behind a high jet. One line per
   * aircraft would be a draw call each; a PolylineCollection batches them all
   * into one, so the whole layer stays cheap.
   */
  function contrailPositions(rec, count, seconds) {
    if (!rec.now || !(rec.speedMs > 0)) return [];
    const track = (rec.track * Math.PI) / 180;
    const cosLat = Math.max(Math.cos((rec.now.lat * Math.PI) / 180), 0.01);
    const positions = [];
    for (let i = 0; i < count; i++) {
      const age = (seconds * i) / Math.max(count - 1, 1);
      const dist = rec.speedMs * age;
      const lat = rec.now.lat - (dist * Math.cos(track)) / EARTH_R * (180 / Math.PI);
      const lon = rec.now.lon - (dist * Math.sin(track)) / (EARTH_R * cosLat) * (180 / Math.PI);
      positions.push(Cesium.Cartesian3.fromDegrees(lon, lat, rec.now.alt));
    }
    return positions;
  }

  function updateContrails(ranked) {
    const collection = state.contrails;
    const materials = state.contrailMaterials;
    if (!collection || !materials) return;

    const keep = new Set();
    let count = 0;
    for (const item of ranked) {
      if (count >= CFG.contrailMax) break;
      const rec = item.rec;
      if (rec.heli || rec.hex === state.selectedHex) continue;
      if ((rec.altM || 0) < CFG.contrailMinAltM) continue;
      if ((rec.speedMs || 0) < CFG.contrailMinSpeedMs) continue;

      const all = contrailPositions(rec, CFG.contrailPoints, CFG.contrailSeconds);
      if (all.length < 2) continue;
      keep.add(rec.hex);
      count++;

      let trail = state.contrailEntries.get(rec.hex);
      if (!trail) {
        trail = {
          core: collection.add({
            positions: [],
            width: 2.2,
            material: Cesium.Material.fromType('Color', { color: materials.core }),
          }),
          haze: collection.add({
            positions: [],
            width: 5.5,
            material: Cesium.Material.fromType('Color', { color: materials.haze }),
          }),
        };
        state.contrailEntries.set(rec.hex, trail);
      }
      const corePoints = Math.max(
        2,
        Math.round((CFG.contrailPoints * CFG.contrailCoreSeconds) / CFG.contrailSeconds),
      );
      trail.core.positions = all.slice(0, corePoints);
      trail.haze.positions = all;
    }

    for (const [hex, trail] of state.contrailEntries) {
      if (keep.has(hex)) continue;
      collection.remove(trail.core);
      collection.remove(trail.haze);
      state.contrailEntries.delete(hex);
    }
  }

  // ── 3D model level of detail ───────────────────────────────────────────────

  const hpr = new Cesium.HeadingPitchRoll();
  const modelMatrix = new Cesium.Matrix4();

  function loadModelPool(pool, url, count, scale, minimumPixelSize, label, animate) {
    for (let i = 0; i < count; i++) {
      Cesium.Model.fromGltfAsync({
        url,
        // Never hidden after load: toggling show makes Cesium relink the
        // model's shader program, which blocks the main thread for hundreds
        // of milliseconds. Unused slots are parked inside the globe instead.
        show: true,
        scale,
        minimumPixelSize,
        // Keep each model's own livery (white/red helicopter, white airliner)
        // without tinting it by altitude colour.
        colorBlendMode: Cesium.ColorBlendMode.MIX,
        colorBlendAmount: 0.0,
        // The camera-following light is a headlight; 7x keeps the white
        // livery readable against the imagery. 1x was tested on-device and
        // reads gray, so this is a calibrated exposure, not a sun substitute.
        lightColor: new Cesium.Cartesian3(7.0, 7.0, 7.0),
      })
        .then((model) => {
          if (!state.viewer) return;
          state.viewer.scene.primitives.add(model);
          if (animate && model.activeAnimations) {
            // fromGltfAsync resolves before ready when animations still have to
            // be parsed; addAll throws until Model.ready is true, so wait for it.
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
            const entry = { model, hex: null, matrix: null, warmed: false };
            pool.push(entry);
            state.warmQueue.push(entry);
          };
          // fromGltfAsync can resolve before the model is ready, and a model
          // has no draw commands to warm until it is.
          if (model.ready) enqueue();
          else model.readyEvent.addEventListener(enqueue);
        })
        .catch((error) => {
          if (i === 0) log(`${label} 3D model unavailable, using icons only: ` + (error && error.message));
        });
    }
  }

  function allPools() {
    return [
      state.pool,
      state.heliPool,
      state.fighterPool,
      state.policeHeliPool,
      state.medevacHeliPool,
    ];
  }

  function isFighterModel(rec) {
    return !rec.heli && FIGHTER_TYPES.has(String(rec.type || '').toUpperCase());
  }

  function isPoliceHeli(rec) {
    return !!rec.heli && String(rec.emergencyReason || '').toUpperCase() === 'POLICE';
  }

  function isMedevacHeli(rec) {
    return !!rec.heli && String(rec.emergencyReason || '').toUpperCase() === 'MEDICAL';
  }

  function initModelPool() {
    loadModelPool(
      state.pool, CFG.modelUrl, CFG.modelMax, CFG.modelScale, CFG.modelMinPixels, 'plane', false,
    );
    loadModelPool(
      state.heliPool, CFG.heliModelUrl, CFG.heliModelMax, CFG.heliModelScale, CFG.heliModelMinPixels,
      'helicopter', true,
    );
    loadModelPool(
      state.fighterPool, CFG.fighterModelUrl, CFG.fighterModelMax, CFG.fighterModelScale,
      CFG.modelMinPixels, 'fighter', true,
    );
    loadModelPool(
      state.policeHeliPool, CFG.policeHeliUrl, CFG.serviceHeliMax, CFG.serviceHeliScale,
      CFG.heliModelMinPixels, 'police heli', true,
    );
    loadModelPool(
      state.medevacHeliPool, CFG.medevacHeliUrl, CFG.serviceHeliMax, CFG.serviceHeliScale,
      CFG.heliModelMinPixels, 'medevac heli', true,
    );
  }

  const aircraftCullSphere = new Cesium.BoundingSphere();

  function rankByDistance() {
    const camera = state.viewer.camera;
    const eye = camera.positionWC;
    const cullingVolume = camera.frustum.computeCullingVolume(
      eye,
      camera.directionWC,
      camera.upWC,
    );
    const ranked = [];
    for (const rec of state.byHex.values()) {
      if (!rec.visible || !rec.cart) continue;
      // Do not spend 3D models or tags on aircraft outside the view. This is
      // a wide 2 km margin so a model does not pop in right at the screen edge.
      aircraftCullSphere.center = rec.cart;
      aircraftCullSphere.radius = 2000;
      if (
        cullingVolume.computeVisibility(aircraftCullSphere) ===
        Cesium.Intersect.OUTSIDE
      ) {
        continue;
      }
      ranked.push({ rec, d: Cesium.Cartesian3.distance(eye, rec.cart) });
    }
    ranked.sort((a, b) => a.d - b.d);
    return ranked;
  }

  // A slot is kept until its aircraft drifts this far past the model range,
  // so boundary jitter does not swap models and force a shader rebuild.
  const KEEP_RANGE_FACTOR = 1.15;

  /**
   * Gives each pool's models to aircraft and keeps them there. Everyone in
   * `ranked` is on screen and passes the filter, so losing an entry means the
   * aircraft disappeared, was filtered out or entered the cockpit.
   */
  function assignModelsToPool(pool, ranked, matching, rangeM) {
    if (!pool.length) return;
    const eye = state.viewer.camera.positionWC;
    const eligible = new Map();
    for (const item of ranked) {
      if (item.rec.hex === state.cockpitHex) continue;
      if (!matching(item.rec)) continue;
      eligible.set(item.rec.hex, item.d);
    }

    // Retention is deliberately not tied to the view. An aircraft that slides
    // off the screen edge is still near and still banded, and releasing it
    // would park and re-show a model every time the camera pans, which is the
    // shader relink this whole pool exists to avoid.
    for (const entry of pool) {
      if (!entry.hex) continue;
      const rec = state.byHex.get(entry.hex);
      let distance = Infinity;
      if (rec && rec.cart) distance = Cesium.Cartesian3.distance(eye, rec.cart);
      const keep =
        rec &&
        rec.visible &&
        matching(rec) &&
        rec.hex !== state.cockpitHex &&
        distance <= rangeM * KEEP_RANGE_FACTOR;
      if (!keep) releaseEntry(entry);
    }

    const free = pool.filter((entry) => !entry.hex && entry.warmed);
    if (!free.length) return;
    for (const item of ranked) {
      if (!free.length) break;
      const rec = item.rec;
      if (!eligible.has(rec.hex) || item.d > rangeM) continue;
      if (rec.hasModel || rec.hex === state.cockpitHex) continue;
      const entry = free.shift();
      entry.hex = rec.hex;
      rec.hasModel = true;
      rec.bb.show = false;
    }
  }

  function assignModels(ranked) {
    const hasFighters = state.fighterPool.length > 0;
    const hasPolice = state.policeHeliPool.length > 0;
    const hasMedevac = state.medevacHeliPool.length > 0;

    assignModelsToPool(
      state.fighterPool,
      ranked,
      (rec) => isFighterModel(rec),
      CFG.modelRangeM,
    );
    assignModelsToPool(
      state.pool,
      ranked,
      (rec) => !rec.heli && (!hasFighters || !isFighterModel(rec)),
      CFG.modelRangeM,
    );
    assignModelsToPool(
      state.policeHeliPool,
      ranked,
      (rec) => isPoliceHeli(rec),
      CFG.heliModelRangeM,
    );
    assignModelsToPool(
      state.medevacHeliPool,
      ranked,
      (rec) => isMedevacHeli(rec),
      CFG.heliModelRangeM,
    );
    assignModelsToPool(
      state.heliPool,
      ranked,
      (rec) =>
        !!rec.heli &&
        (!hasPolice || !isPoliceHeli(rec)) &&
        (!hasMedevac || !isMedevacHeli(rec)),
      CFG.heliModelRangeM,
    );
  }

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
        if (!candidate.warmed && !candidate.hex) { entry = candidate; break; }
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

  function releaseEntry(entry) {
    const rec = entry.hex ? state.byHex.get(entry.hex) : null;
    if (rec) {
      rec.hasModel = false;
      rec.bb.show = rec.visible && rec.hex !== state.cockpitHex;
    }
    entry.hex = null;
    parkEntry(entry);
  }

  function releaseModel(hex) {
    for (const pool of allPools()) {
      for (const entry of pool) if (entry.hex === hex) releaseEntry(entry);
    }
  }

  /** Every frame: smooth movement for all visible entities. */
  function updateSmooth(now) {
    const heading = state.viewer.camera.heading;
    for (const rec of state.byHex.values()) {
      const trk = advance(rec, now);
      rec.bb.position = rec.cart;
      rec.bb.rotation = heading - trk;

      if (rec.chip) rec.chip.position = rec.cart;
      if (rec.label) rec.label.position = rec.cart;
    }
    if (state.selectedHex) updateDropLine();

    for (const pool of allPools()) {
      for (const entry of pool) {
        if (!entry.hex) continue;
        const rec = state.byHex.get(entry.hex);
        if (!rec) {
          releaseEntry(entry);
          continue;
        }
        const trk = (rec.track * Math.PI) / 180;
        hpr.heading = trk + CFG.modelHeadingOffset;
        hpr.pitch = Math.max(-0.26, Math.min(0.26, Math.atan2(rec.climb, Math.max(rec.speedMs, 50))));
        hpr.roll = 0;
        if (!entry.matrix) entry.matrix = new Cesium.Matrix4();
        Cesium.Transforms.headingPitchRollToFixedFrame(
          rec.cart,
          hpr,
          Cesium.Ellipsoid.WGS84,
          Cesium.Transforms.eastNorthUpToFixedFrame,
          entry.matrix,
        );
        entry.model.modelMatrix = entry.matrix;
      }
    }
    if (state.cockpitHex) {
      const cockpitRec = state.byHex.get(state.cockpitHex);
      if (cockpitRec) updateCockpitHud(cockpitRec);
    }
  }

  // ── Tags: airline chip + callsign/altitude label on the nearest planes ──────

  const chipCache = new Map();

  /** Rounded pill in the airline's colour. Drawn once per airline, at 2x. */
  function chipImage(airline) {
    const key = airline.s + airline.c;
    if (chipCache.has(key)) return chipCache.get(key);
    const canvas = document.createElement('canvas');
    const g = canvas.getContext('2d');
    const font = '700 20px sans-serif';
    g.font = font;
    const text = airline.s.toUpperCase();
    const w = Math.ceil(g.measureText(text).width) + 22;
    canvas.width = w;
    canvas.height = 32;
    g.font = font;
    g.fillStyle = airline.c;
    g.beginPath();
    g.roundRect ? g.roundRect(0, 0, w, 32, 16) : g.rect(0, 0, w, 32);
    g.fill();
    g.lineWidth = 2;
    g.strokeStyle = 'rgba(255,255,255,0.55)';
    g.stroke();
    g.fillStyle = textColorOn(airline.c);
    g.textBaseline = 'middle';
    g.textAlign = 'center';
    g.fillText(text, w / 2, 17);
    const url = canvas.toDataURL('image/png');
    chipCache.set(key, url);
    return url;
  }

  function assignTags(ranked) {
    const low = state.viewer.camera.positionCartographic.height <= CFG.tagMaxViewM;
    const want = new Set();
    if (low) for (const n of ranked.slice(0, CFG.tagMax)) want.add(n.rec.hex);
    if (state.selectedHex) want.add(state.selectedHex);
    if (state.cockpitHex) want.delete(state.cockpitHex);
    for (const rec of state.byHex.values()) {
      if (want.has(rec.hex)) tagPlane(rec);
      else dropTags(rec);
    }
  }

  function tagPlane(rec) {
    if (!rec.cart || !rec.now) return;
    // Planes drawn as 3D models are bigger on screen, so the tags sit further out.
    const big = !rec.bb.show;
    const chipOffset = new Cesium.Cartesian2(0, big ? -30 : -15);
    const labelOffset = new Cesium.Cartesian2(0, big ? 30 : 15);
    const fade = new Cesium.NearFarScalar(1.5e5, 1.0, 1.5e6, 0.7);
    // Emergency wins over military, which wins over the normal airline chip.
    const badge = rec.emergency
      ? emergencyBadge(rec)
      : rec.military
        ? MILITARY_BADGE
        : rec.airline;

    if (badge) {
      if (!rec.chip) {
        rec.chip = state.chips.add({
          image: chipImage(badge),
          scale: 0.5,
          verticalOrigin: Cesium.VerticalOrigin.BOTTOM,
          scaleByDistance: fade,
          id: 'flight:' + rec.hex,
        });
      }
      rec.chip.image = chipImage(badge);
      rec.chip.position = rec.cart;
      rec.chip.pixelOffset = chipOffset;
    } else if (rec.chip) {
      state.chips.remove(rec.chip);
      rec.chip = null;
    }

    const text = rec.callsign + '\n' + altText(rec.now.alt) + ' \u00b7 ' + Math.round(rec.speedMs / KT) + ' kt';
    if (!rec.label) {
      rec.label = state.labels.add({
        text,
        font: '600 11px monospace',
        fillColor: Cesium.Color.WHITE,
        outlineColor: Cesium.Color.BLACK.withAlpha(0.9),
        outlineWidth: 3,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        horizontalOrigin: Cesium.HorizontalOrigin.CENTER,
        verticalOrigin: Cesium.VerticalOrigin.TOP,
        scaleByDistance: fade,
        id: 'flight:' + rec.hex,
      });
    }
    rec.label.text = text;
    rec.label.position = rec.cart;
    rec.label.pixelOffset = labelOffset;
  }

  function dropTags(rec) {
    if (rec.chip) {
      state.chips.remove(rec.chip);
      rec.chip = null;
    }
    if (rec.label) {
      state.labels.remove(rec.label);
      rec.label = null;
    }
  }

  // ── Selection: card, drop line, trail ──────────────────────────────────────

  function select(hex, reveal = false) {
    const rec = state.byHex.get(hex);
    if (!rec) return;
    if (!rec.visible && reveal) {
      setFilter('all');
      setSearch('');
    }
    if (!rec.visible) return;
    window.dispatchEvent(new CustomEvent('gev:dismissCards', { detail: 'flight' }));
    clearSelection();
    state.selectedHex = hex;
    rec.bb.scale = (CFG.iconPx * 1.45) / CFG.iconCanvasPx;
    rec.bb.image = iconFor(rec, true);
    state.ui.card.style.display = 'block';

    if (!state.dropLines) {
      state.dropLines = new Cesium.PolylineCollection();
      state.viewer.scene.primitives.add(state.dropLines);
    }
    state.dropLine = state.dropLines.add({
      positions: [Cesium.Cartesian3.ZERO, Cesium.Cartesian3.ZERO],
      width: 1.5,
      material: Cesium.Material.fromType('Color', {
        uniforms: { color: Cesium.Color.WHITE.withAlpha(0.7) },
      }),
    });
    updateDropLine();
    rebuildTrail();
    updateCard();
    requestDetails(rec);
  }

  /** The shared chase controller lives in app.js; this supplies the plane. */
  function toggleChase() {
    const rec = state.selectedHex ? state.byHex.get(state.selectedHex) : null;
    const api = window.GEVLite;
    if (!rec || !api) return;
    const id = 'flight:' + rec.hex;
    if (typeof api.isChasing === 'function' && api.isChasing(id)) {
      if (typeof api.stopChase === 'function') api.stopChase();
    } else if (typeof api.startChase === 'function') {
      api.startChase({
        id,
        kind: 'aircraft',
        name: rec.callsign || rec.hex,
        getCartesian: () =>
          rec.cart ||
          (rec.now
            ? Cesium.Cartesian3.fromDegrees(rec.now.lon, rec.now.lat, rec.now.alt)
            : null),
        getHeading: () => Cesium.Math.toRadians(rec.track || 0),
        getBack: () => 650,
        getUp: () => 190,
      });
    }
    updateCard();
  }

  function updateCockpitHud(rec) {
    if (!state.ui.cockpitHud || !rec || !rec.now) return;
    const hdg = String(Math.round(rec.track || 0) % 360).padStart(3, '0');
    const spd = Math.round((rec.speedMs || 0) / KT);
    const alt = Math.round((rec.now.alt || 0) / FT).toLocaleString();
    const fpm = Math.round((rec.climb || 0) / 0.00508 / 50) * 50;
    const pitchRad = Math.atan2(rec.climb || 0, Math.max(rec.speedMs || 0, 50));
    const pitchPx = Math.max(-32, Math.min(32, Math.round(pitchRad * 140)));

    const hdgEl = document.getElementById('chHdg');
    const spdEl = document.getElementById('chSpd');
    const altEl = document.getElementById('chAlt');
    const vsiEl = document.getElementById('chVsi');
    const horEl = document.getElementById('chHorizon');
    if (hdgEl) hdgEl.textContent = `${rec.callsign || rec.hex.toUpperCase()} · HDG ${hdg}°`;
    if (spdEl) spdEl.textContent = `${spd} KT`;
    if (altEl) altEl.textContent = `${alt} FT`;
    if (vsiEl) vsiEl.textContent = `${fpm > 0 ? '+' : ''}${fpm} FPM`;
    if (horEl) horEl.style.transform = `translateY(${pitchPx}px)`;
  }

  function exitCockpit() {
    const prevHex = state.cockpitHex;
    state.cockpitHex = null;
    if (state.ui.cockpitHud) state.ui.cockpitHud.style.display = 'none';
    document.body.classList.remove('cockpit-active');
    if (state.dropLine) state.dropLine.show = true;
    if (prevHex) {
      const rec = state.byHex.get(prevHex);
      if (rec && rec.visible && !rec.hasModel) rec.bb.show = true;
    }
    updateCard();
  }

  function toggleCockpit() {
    const rec = state.selectedHex ? state.byHex.get(state.selectedHex) : null;
    const api = window.GEVLite;
    if (!rec || !api) return;
    const id = 'cockpit:' + rec.hex;
    if (typeof api.isChasing === 'function' && api.isChasing(id)) {
      if (typeof api.stopChase === 'function') api.stopChase();
      return;
    }
    if (typeof api.startChase === 'function') {
      const started = api.startChase({
        id,
        kind: 'cockpit',
        firstPerson: true,
        name: rec.callsign || rec.hex,
        getCartesian: () =>
          rec.cart ||
          (rec.now
            ? Cesium.Cartesian3.fromDegrees(rec.now.lon, rec.now.lat, rec.now.alt)
            : null),
        getHeading: () => Cesium.Math.toRadians(rec.track || 0),
        getPitch: () => {
          const climbPitch = Math.atan2(rec.climb || 0, Math.max(rec.speedMs || 0, 50));
          return Math.max(-0.35, Math.min(0.25, climbPitch - 0.06));
        },
        getBack: () => 0,
        getUp: () => 2,
        onStop: exitCockpit,
      });
      if (started) {
        state.cockpitHex = rec.hex;
        releaseModel(rec.hex);
        rec.bb.show = false;
        dropTags(rec);
        if (state.dropLine) state.dropLine.show = false;
        if (state.ui.cockpitHud) state.ui.cockpitHud.style.display = 'block';
        document.body.classList.add('cockpit-active');
        updateCockpitHud(rec);
      }
    }
    updateCard();
  }

  function requestDetails(rec) {
    const seen = state.details.get(rec.hex);
    if (seen && seen.requested) return;
    state.details.set(rec.hex, Object.assign(seen || {}, { requested: true }));
    if (state.details.size > 200) state.details.delete(state.details.keys().next().value);
    const api = bridge();
    if (api && typeof api.requestFlightDetails === 'function') {
      api.requestFlightDetails(rec.hex, rec.callsign || '', rec.lat, rec.lon);
    }
  }

  /** Called by Kotlin with {photo} and/or {route}; merges and redraws the card. */
  function setFlightDetails(hex, part) {
    if (typeof hex !== 'string' || !part) return;
    const merged = Object.assign(state.details.get(hex) || {}, part);
    state.details.set(hex, merged);
    if (hex === state.selectedHex) updateCard();
  }

  function clearSelection() {
    const rec = state.selectedHex ? state.byHex.get(state.selectedHex) : null;
    const api = window.GEVLite;
    if (
      api &&
      typeof api.isChasing === 'function' &&
      (api.isChasing('flight:' + state.selectedHex) || api.isChasing('cockpit:' + state.selectedHex))
    ) {
      if (typeof api.stopChase === 'function') api.stopChase();
    }
    if (rec) {
      rec.bb.scale = CFG.iconPx / CFG.iconCanvasPx;
      rec.bb.image = iconFor(rec, false);
    }
    state.selectedHex = null;
    if (state.ui.card) state.ui.card.style.display = 'none';
    if (state.dropLines) state.dropLines.removeAll();
    state.dropLine = null;
    removeTrail();
  }

  function updateDropLine() {
    if (!state.dropLine || !state.selectedHex) return;
    const rec = state.byHex.get(state.selectedHex);
    if (!rec || !rec.now) return;
    state.dropLine.positions = [
      Cesium.Cartesian3.fromDegrees(rec.now.lon, rec.now.lat, rec.now.alt),
      Cesium.Cartesian3.fromDegrees(rec.now.lon, rec.now.lat, 0),
    ];
  }

  function removeTrail() {
    const prims = state.viewer ? state.viewer.scene.primitives : null;
    if (prims && state.trailPrimitive) prims.remove(state.trailPrimitive);
    if (prims && state.wallPrimitive) prims.remove(state.wallPrimitive);
    state.trailPrimitive = null;
    state.wallPrimitive = null;
  }

  /**
   * Trail = the positions reported while you have been watching, coloured by
   * the altitude at each point, plus a translucent curtain down to the ground.
   * It starts short and grows; nothing is invented for the time before.
   */
  function rebuildTrail() {
    removeTrail();
    const rec = state.selectedHex ? state.byHex.get(state.selectedHex) : null;
    if (!rec) return;

    // Drop consecutive duplicates: Cesium rejects zero-length segments.
    const pts = [];
    for (const p of rec.trail) {
      const prev = pts[pts.length - 1];
      if (!prev || prev.lon !== p.lon || prev.lat !== p.lat || prev.alt !== p.alt) pts.push(p);
    }
    if (pts.length < 2) return;

    try {
      const positions = pts.map((p) => Cesium.Cartesian3.fromDegrees(p.lon, p.lat, p.alt));
      const colors = pts.map((p) => altColor(p.alt).withAlpha(0.95));
      const lastAlt = pts[pts.length - 1].alt;

      state.trailPrimitive = state.viewer.scene.primitives.add(
        new Cesium.Primitive({
          geometryInstances: new Cesium.GeometryInstance({
            geometry: new Cesium.PolylineGeometry({
              positions,
              width: 4,
              vertexFormat: Cesium.PolylineColorAppearance.VERTEX_FORMAT,
              colors,
              colorsPerVertex: true,
            }),
          }),
          appearance: new Cesium.PolylineColorAppearance({ translucent: true }),
          asynchronous: false,
        }),
      );

      state.wallPrimitive = state.viewer.scene.primitives.add(
        new Cesium.Primitive({
          geometryInstances: new Cesium.GeometryInstance({
            geometry: new Cesium.WallGeometry({
              positions,
              vertexFormat: Cesium.PerInstanceColorAppearance.VERTEX_FORMAT,
            }),
            attributes: {
              color: Cesium.ColorGeometryInstanceAttribute.fromColor(
                altColor(lastAlt).withAlpha(0.28),
              ),
            },
          }),
          appearance: new Cesium.PerInstanceColorAppearance({ translucent: true, closed: false }),
          asynchronous: false,
        }),
      );
    } catch (error) {
      log('trail failed: ' + (error && error.message));
      removeTrail();
    }
  }

  function updateCard() {
    const rec = state.selectedHex ? state.byHex.get(state.selectedHex) : null;
    if (!rec || !rec.now) return;
    const $ = (id) => document.getElementById(id);
    const set = (id, text) => {
      const el = $(id);
      if (el && el.textContent !== text) el.textContent = text;
    };
    const details = state.details.get(rec.hex) || {};

    const emergBadge = rec.emergency ? emergencyBadge(rec) : null;
    set('fcCall', rec.callsign);
    set('fcEmergency', emergBadge ? emergBadge.s : '');
    const fcEmergencyEl = $('fcEmergency');
    if (fcEmergencyEl && emergBadge) fcEmergencyEl.style.color = emergBadge.c;
    set('fcMil', rec.military ? 'MIL' : '');
    set(
      'fcAirline',
      rec.emergency
        ? (emergBadge ? emergBadge.n : 'Emergency') + (rec.emergencyReason ? ' \u00b7 ' + rec.emergencyReason : '')
        : rec.military
          ? 'Military'
          : rec.airline
            ? rec.airline.n
            : '',
    );
    const sdn = sanctionsHit(rec);
    const subBits = [rec.reg, typeName(rec.type)].filter(Boolean).join(' \u00b7 ') || rec.hex.toUpperCase();
    set('fcSub', sdn ? subBits + '  \u00b7  SANCTIONED: ' + sdn.name : subBits);
    set('fcMil', sdn ? 'OFAC SDN' : rec.military ? 'MIL' : '');
    state.ui.card.style.borderLeftColor = emergBadge
      ? emergBadge.c
      : rec.military
        ? '#6e7b68'
        : rec.airline
          ? rec.airline.c
          : '#35404f';

    set('fcAlt', altFeetText(rec.now.alt));
    set('fcSpd', Math.round(rec.speedMs / KT) + ' kts');
    set('fcHdg', Math.round(rec.track) + '\u00b0');
    const fpm = Math.round(rec.climb / 0.00508 / 50) * 50;
    set('fcVs', (fpm > 0 ? '+' : '') + fpm + ' fpm');

    const chaseButton = $('fcChase');
    if (chaseButton) {
      const api = window.GEVLite;
      const chasing =
        !!api &&
        typeof api.isChasing === 'function' &&
        api.isChasing('flight:' + rec.hex);
      const label = chasing ? 'RELEASE' : 'CHASE';
      if (chaseButton.textContent !== label) chaseButton.textContent = label;
      chaseButton.classList.toggle('on', chasing);
    }

    const cockpitButton = $('fcCockpit');
    if (cockpitButton) {
      const api = window.GEVLite;
      const inCockpit =
        !!api &&
        typeof api.isChasing === 'function' &&
        api.isChasing('cockpit:' + rec.hex);
      const label = inCockpit ? 'EXIT COCKPIT' : 'COCKPIT';
      if (cockpitButton.textContent !== label) cockpitButton.textContent = label;
      cockpitButton.classList.toggle('on', inCockpit);
    }

    // Aircraft photo (Planespotters). Credit and link are required by its terms.
    const box = $('fcPhotoBox');
    const photo = details.photo;
    if (photo && photo.src) {
      const img = $('fcPhoto');
      if (img.dataset.src !== photo.src) {
        img.dataset.src = photo.src;
        img.src = photo.src;
      }
      box.dataset.link = photo.link || '';
      set('fcCredit', 'Photo: ' + (photo.by || 'unknown') + ' \u00b7 Planespotters.net');
      box.style.display = 'block';
    } else {
      box.style.display = 'none';
    }

    // Route, when the callsign resolves to one.
    const routeEl = $('fcRoute');
    const route = details.route;
    if (route && route.from && route.to) {
      set('fcFrom', route.from.code);
      set('fcTo', route.to.code);
      set('fcFromCity', route.from.city || '');
      set('fcToCity', route.to.city || '');
      let progress = null;
      if ([route.from.lat, route.from.lon, route.to.lat, route.to.lon].every(Number.isFinite)) {
        const done = greatCircleM(route.from.lat, route.from.lon, rec.now.lat, rec.now.lon);
        const left = greatCircleM(rec.now.lat, rec.now.lon, route.to.lat, route.to.lon);
        if (done + left > 0) progress = done / (done + left);
        set('fcLeft', Math.round(left / 1609.34).toLocaleString() + ' mi to go');
      } else {
        set('fcLeft', '');
      }
      $('fcBar').style.width = progress == null ? '0%' : Math.round(progress * 100) + '%';
      routeEl.style.display = 'block';
    } else {
      routeEl.style.display = 'none';
    }
  }

  // ── Clearing / toggling ────────────────────────────────────────────────────

  function clearContrails() {
    if (state.contrails) state.contrails.removeAll();
    state.contrailEntries.clear();
  }

  function clearAll() {
    clearSelection();
    clearContrails();
    for (const pool of allPools()) {
      for (const entry of pool) {
        entry.hex = null;
        parkEntry(entry);
      }
    }
    if (state.billboards) state.billboards.removeAll();
    if (state.chips) state.chips.removeAll();
    if (state.labels) state.labels.removeAll();
    for (const rec of state.byHex.values()) {
      rec.chip = null;
      rec.label = null;
    }
    state.byHex.clear();
    renderToggle();
    refreshServiceWatch();
  }

  function setEnabled(on) {
    state.enabled = !!on;
    if (!state.enabled) {
      clearAll();
      setNote('');
    } else {
      request(true);
    }
    renderToggle();
    refreshServiceWatch();
  }

  // ── Wiring ─────────────────────────────────────────────────────────────────

  function start(viewer) {
    state.viewer = viewer;
    // A toggle before this script finished loading is reflected on the row.
    const planesRow = document.getElementById('layerPlanes');
    if (planesRow && planesRow.getAttribute('aria-pressed') === 'false') state.enabled = false;
    state.billboards = viewer.scene.primitives.add(new Cesium.BillboardCollection());
    state.chips = viewer.scene.primitives.add(new Cesium.BillboardCollection());
    state.labels = viewer.scene.primitives.add(new Cesium.LabelCollection());
    state.contrails = viewer.scene.primitives.add(new Cesium.PolylineCollection());
    window.addEventListener('gev:dismissCards', (event) => {
      if (event.detail !== 'flight') clearSelection();
    });
    // Colours are shared, materials are not: Polyline#_destroy() destroys its
    // material, so a shared instance would break every other contrail as soon
    // as one aircraft left the view.
    state.contrailMaterials = {
      core: Cesium.Color.fromCssColorString('#e9f2fc').withAlpha(0.34),
      haze: Cesium.Color.fromCssColorString('#cfe0f2').withAlpha(0.09),
    };
    injectUi();
    wireServiceWatch();

    initModelPool();

    viewer.scene.preRender.addEventListener(() => {
      try {
        warmNextModel();
        if (state.enabled && state.byHex.size > 0) {
          const now = performance.now();
          updateSmooth(now);
          // Ranking every aircraft, rewriting tags and refreshing the card is
          // expensive, and preRender fires at display rate. 5 Hz is invisible
          // for a feed that only polls every 10 s; positions still update
          // every frame above.
          if (now - state.lastStepMs >= CFG.stepMs) {
            state.lastStepMs = now;
            stepPositions(now);
          }
        }
      } catch (error) {
        // A thrown preRender frame stops Cesium's render loop for good, so
        // report it once and keep the globe rendering.
        if (!state.stepError) {
          state.stepError = String((error && error.message) || error);
          log('step failed: ' + state.stepError);
        }
      }
    });

    // Re-query after the camera settles somewhere new.
    viewer.camera.moveEnd.addEventListener(() => {
      clearTimeout(state.moveTimer);
      state.moveTimer = setTimeout(() => request(true), CFG.moveDebounceMs);
    });

    const handler = new Cesium.ScreenSpaceEventHandler(viewer.scene.canvas);
    handler.setInputAction((movement) => {
      const picked = viewer.scene.pick(movement.position);
      if (!Cesium.defined(picked)) return;
      let id = null;
      if (typeof picked.id === 'string') id = picked.id;
      else if (picked.id && typeof picked.id.id === 'string') id = picked.id.id;
      else if (picked.primitive && typeof picked.primitive.id === 'string') id = picked.primitive.id;
      else if (picked.primitive && picked.primitive.id && typeof picked.primitive.id.id === 'string') id = picked.primitive.id.id;
      if (id && id.startsWith('flight:')) {
        select(id.slice(7));
        return;
      }
      // Pooled 3D aircraft carry no pick id of their own (rewriting one makes
      // Cesium rebuild the model), so map the primitive back to its slot.
      if (picked.primitive instanceof Cesium.Model) {
        for (const pool of allPools()) {
          const entry = pool.find(
            (candidate) => candidate.model === picked.primitive && candidate.hex,
          );
          if (entry) {
            select(entry.hex);
            return;
          }
        }
      }
    }, Cesium.ScreenSpaceEventType.LEFT_CLICK);

    state.pollTimer = setInterval(() => request(false), CFG.pollMs);
    // Distances and last-seen ages move even when no fresh poll has arrived.
    state.watchTimer = setInterval(refreshServiceWatch, 2000);
    document.addEventListener('visibilitychange', () => {
      if (!document.hidden) request(true);
    });

    request(true);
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
        log('gave up waiting for the globe (is GEVLite.getViewer added to app.js?)');
        return;
      }
      setTimeout(tick, 400);
    };
    tick();
  }

  // ── API used by Kotlin ─────────────────────────────────────────────────────

  window.GEVLite = window.GEVLite || {};
  window.GEVLite.setFlights = setFlights;
  window.GEVLite.flightsFailed = flightsFailed;
  window.GEVLite.setFlightDetails = setFlightDetails;
  window.GEVLite.setFlightsEnabled = setEnabled;
  window.GEVLite.flightsEnabled = () => state.enabled;
  window.GEVLite.setServiceWatchAlertsState = setServiceWatchAlertsState;
  window.GEVLite.setServiceWatchAlertHistory = setServiceWatchAlertHistory;
  window.GEVLite.serviceWatchStats = () => ({
    open: !!document.getElementById('serviceWatchPanel') && !document.getElementById('serviceWatchPanel').hidden,
    radiusKm: state.watch.radiusKm,
    origin: state.watch.origin,
    geoStatus: state.watch.geoStatus,
    hasLocation: !!state.watch.location,
    alertsState: state.watch.alertsState,
    alertsMessage: state.watch.alertsMessage,
    alertsStatus: document.getElementById('serviceWatchAlertsStatus')?.textContent || '',
    alertRoles: state.watch.alertRoles.slice(),
    alertsLocked:
      !!document.querySelector('#serviceWatchRadius button')?.disabled &&
      !!document.querySelector('#serviceWatchOrigin button')?.disabled,
    rolesLocked: !!document.querySelector('#serviceWatchRoles button')?.disabled,
    historyCount: state.watch.history.length,
    historyRows: document.querySelectorAll('#serviceWatchHistoryList .sw-history-row').length,
    rows: document.querySelectorAll('#serviceWatchList .sw-row').length,
    emergencyLoaded: [...state.byHex.values()].filter((rec) => rec.emergency).length,
  });
  /** Read-only local flight search used by the command panel. */
  window.GEVLite.searchFlights = (q, limit = 4) => {
    const needle = String(q || '').trim().toLowerCase();
    if (needle.length < 2) return [];
    const fields = (rec) =>
      [rec.callsign, rec.reg, rec.type, rec.hex, rec.emergencyReason].map((value) =>
        String(value || '').toLowerCase(),
      );
    const matches = [];
    for (const rec of state.byHex.values()) {
      const values = fields(rec);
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
      hex: rec.hex,
      callsign: rec.callsign || '',
      reg: rec.reg || '',
      type: rec.type || '',
      lat: rec.now ? rec.now.lat : rec.lat,
      lon: rec.now ? rec.now.lon : rec.lon,
      altM: rec.now ? rec.now.alt : rec.altM,
      emergency: rec.emergencyReason || '',
    }));
  };
  /** Opens a flight card and frames it from above. */
  window.GEVLite.focusFlight = (hex) => {
    const rec = state.byHex.get(String(hex || '').trim().toLowerCase());
    if (!rec) return false;
    if (!state.enabled) setEnabled(true);
    select(rec.hex, true);
    const viewer = state.viewer;
    if (!viewer) return true;
    const pos = rec.now || { lat: rec.lat, lon: rec.lon, alt: rec.altM };
    if (!Number.isFinite(pos.lat) || !Number.isFinite(pos.lon)) return true;
    const api = window.GEVLite;
    if (api && typeof api.stopChase === 'function') api.stopChase();
    viewer.camera.flyTo({
      destination: Cesium.Cartesian3.fromDegrees(
        pos.lon,
        pos.lat,
        Math.max((Number(pos.alt) || 0) + 12_000, 18_000),
      ),
      duration: 1.4,
    });
    return true;
  };
  // Programmatic selection hook for tests and future deep links.
  window.GEVLite.selectNearestFlight = () => {
    if (!state.enabled || !state.viewer) return null;
    const eye = state.viewer.camera.positionWC;
    let best = null;
    let bestDistance = Infinity;
    for (const rec of state.byHex.values()) {
      if (!rec.visible || !rec.cart) continue;
      const distance = Cesium.Cartesian3.distanceSquared(eye, rec.cart);
      if (distance < bestDistance) {
        bestDistance = distance;
        best = rec;
      }
    }
    if (!best) return null;
    select(best.hex);
    return { hex: best.hex, callsign: best.callsign || '' };
  };
  window.GEVLite.flightStats = () => ({
    enabled: state.enabled,
    drawn: state.byHex.size,
    visible: [...state.byHex.values()].filter((rec) => rec.visible).length,
    filter: state.filter,
    search: state.search,
    military: [...state.byHex.values()].filter((rec) => rec.military).length,
    emergency: [...state.byHex.values()].filter((rec) => rec.emergency).length,
    selected: state.selectedHex,
    note: state.statusNote,
    models: allPools().reduce((n, pool) => n + pool.length, 0),
    modelsWarmed: allPools().reduce((n, pool) => n + pool.filter((e) => e.warmed).length, 0),
    modelsInUse: allPools().reduce((n, pool) => n + pool.filter((e) => e.hex).length, 0),
    heliModels: state.heliPool.length,
    heliModelsInUse: state.heliPool.filter((e) => e.hex).length,
    tagged: [...state.byHex.values()].filter((r) => r.label).length,
    contrails: state.contrailEntries.size,
  });

  whenViewerReady(start);
})();
