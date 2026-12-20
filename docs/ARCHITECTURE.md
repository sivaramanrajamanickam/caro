# CARO architecture

## 1. System overview

```
 Phone (Android)                                         Free hosted services
 ┌───────────────────────────────────────────┐          ┌──────────────────────────────┐
 │ UI (Compose)  ─ search, routes, nav, trips │  HTTPS   │ OSRM: routes, /match, /table │
 │ NavigationController ─ live drive          │ ───────► │ Photon: place search          │
 │ RoutingRepository   ─ candidates + scoring │          │ Open-Meteo: weather           │
 │ LearningRepository  ─ layers 2-3 per trip  │          │ OpenFreeMap: map tiles        │
 │ Room: GPS (L1), traversals, stats, places  │          └──────────────────────────────┘
 └──────────────┬────────────────────────────┘
                │ anon key (insert summaries, read weights, live summary)
                ▼
 Supabase (PostgreSQL + PostGIS)                GitHub Actions (nightly, 03:30 MYT)
 segment_observations (inbox, 90 days) ───────► layer 4 corroboration, layer 5 consensus,
 segment_weights (permanent consensus) ◄─────── evaluation, LightGBM, cleanup
```

The phone never trains the shared model. It does per-trip maths (clean GPS, map-match, per-segment times,
personal calibration) and uploads only per-segment summaries. Shared intelligence is computed once, centrally,
so every phone sees the same road knowledge.

## 2. Modules

| Module | Contents |
|---|---|
| `core/geo` | distances, bearings, polyline6, snapping (`MeasuredLine`) |
| `core/osrm` | URL builder + parser: routes, matchings, tables → `CandidateRoute` with directional `RoadSegment`s |
| `core/time` | 15-minute buckets, day keys (Mon..Sun, holiday), weekend rule (Sat-Sun / Fri-Sat), holidays |
| `core/predict` | `BucketStat` (log-space weighted Welford + decay), `SegmentPredictor`, congestion classes and penalties |
| `core/score` | time-dependent `RouteEvaluator`, `RouteRanker` (modes, efficiency score, reasons) |
| `core/route` | `CandidateGenerator` (alternatives, via points, shortcuts, filters), `StopOrder` (multi-stop), `DeviceTier` |
| `core/nav` | `RouteTracker`, `AlertPlanner` (turns, lanes, bends, traffic), `StabilityPolicy`, `RecheckScheduler`, `BendDetector` |
| `core/learn` | five layers, `DriverCalibration`, `LearningPipeline`, `ShortcutDetector`, outcome stats |
| `app/data` | Room entities/DAOs, DataStore settings |
| `app/net` | OSRM, Photon, Open-Meteo, Supabase clients |
| `app/engine` | routing/learning repositories, `NavigationController`, `TrackingService` (foreground GPS), TTS, WorkManager |
| `app/ui` | Compose screens |

Dependency injection is a small manual container (`CaroApp.kt`) rather than Hilt, to keep start-up light on low-RAM phones.

## 3. Screens

1. **Welcome / consent**: what's collected and why; location permission.
2. **Home map**: car position, "Where to?" bar, favourite chips, Record drive, My location.
3. **Search**: saved places (icon + label, Home/Work), recents, live results with distance, "choose on map", star to save.
4. **Route sheet**: Leave now / pick time, Fastest / Balanced / My way, stops list (add, reorder, best order), route cards
   (time, ETA, range, km, efficiency ring, confidence, traffic bar, reasons, per-road segment table), Start.
5. **Navigation**: maneuver banner with lane arrows, "then" chip, pre-alert banners (lane, bend, traffic), faster-route card,
   bottom bar (time left, ETA, km, speed, End), re-check status line.
6. **Recording**: record-only overlay while using another navigation app.
7. **Trips & learning**: predicted vs actual per trip, MAE / % error / within-range, segments learned, calibration.
8. **Settings**: alerts, privacy (share toggle, delete all), calibration, calendar, CSV export, servers.

## 4. Data model

### Phone (Room)

```mermaid
erDiagram
    journeys ||--o{ journey_candidates : "routes compared"
    journeys ||--o{ gps_fixes : "Layer 1 raw"
    journeys ||--o{ segment_traversals : "Layers 2-5 evidence"
    segment_traversals }o--|| segment_stats : "updates (Layer 5)"
    segment_meta ||--o{ segment_stats : describes
    favorite_places
    recent_places
    shortcuts
```

### Server (Supabase)

```mermaid
erDiagram
    road_segments ||--o{ segment_observations : "inbox (partitioned by month)"
    road_segments ||--o{ segment_weights : "consensus per day x 15-min x condition"
    segment_weights ||--o{ segment_weights_history : "versioned snapshots"
    segment_weights ||--o{ segment_drivers : "independent drivers"
    model_versions ||--o{ prediction_evaluations : evaluates
    model_training_history
    incident_reports
```

`segment_weights` has one row per segment × day key × 15-minute slot × condition (`NORMAL`, `WET`, `EXCEPTIONAL`,
`MODEL` = LightGBM weak prior). Rows are updated in place, so it never grows beyond the segment-slots actually driven.

## 5. Routing algorithm

1. **Candidates** (`CandidateGenerator`): OSRM's alternative-path search (contraction hierarchies, legal turns and
   restrictions enforced by the router) → plus driver shortcuts for this origin/destination area → plus via-point routes on
   both sides of the straight line until the wanted count is reached (3 on phones under 3 GB RAM, 4 under 6 GB, else 5).
   Rejected: loops, U-turn at a via point, > 1.6× the quickest router time, > 80% overlap with a kept route.
   Never padded: if only two real alternatives exist, two are shown.
2. **Segments**: each route is cut at physical junctions (3+ ways) and every ~1 km on long roads. Id = `fromNode-toNode`
   (directional OSM node ids), stable across routes.
3. **Time-dependent prediction** (`RouteEvaluator`): walk the segments with a clock; each segment is predicted for the arrival
   time at that segment. `SegmentPredictor` uses hierarchical shrinkage: road-type prior → same slot any day → same slot in
   the day group → same slot on this weekday. Weather: the segment's own wet profile, else a global multiplier.
   Live reports fade with how far ahead the segment is (`exp(-(minutes ahead + age)/20)`).
4. **Cost**: `SegmentCost = predicted + congestion penalty + suitability penalty + uncertainty penalty`, route cost adds a
   per-turn term (mode dependent). Fastest mode ranks by predicted time only.
5. **Efficiency score** = 100 × (quickest free-flow time among the candidates) / (this route's predicted time).
   The History screen tracks predicted vs actual so the score can be checked against reality.
6. **While driving**: re-check 3+ candidates as each junction approaches (≥ 45 s apart) and every 3 min; immediately
   when off route (3 consecutive off-route fixes). Suggest a switch only if it saves ≥ max(2 min, 8%) on two consecutive
   checks, the turn-off is ≥ 150 m ahead, and no switch happened in the last 90 s (hysteresis).
7. **Multi-stop**: OSRM `/table` matrix → exact Held-Karp up to 12 stops (nearest-neighbour + 2-opt above); each leg is
   then planned with full candidate comparison at its own departure time (+5 min per stop).

## 6. Five-layer evidence specification

| Layer | Where | Input → output | Rules |
|---|---|---|---|
| L1 Raw | phone | GPS fix → `gps_fixes` | stored untouched; deleted 7 days after processing |
| L2 Normalise | phone | fixes → `Traversal` | drop accuracy > 35 m, duplicates, jumps > 180 km/h; OSRM map matching; only complete segments (both ends driven, gaps ≤ 45 s); stopped time split out; driver pace removed from moving time |
| L3 Temporal | phone + server | traversal → z-score vs same segment/direction/slot/day/weather | \|z\| < 2 consistent, < 4 unusual, else extreme |
| L4 Corroborate | server (phone: same-driver only) | other drivers ± 30 min, neighbouring segments | the same driver never counts as independent |
| L5 Consensus | phone + server | weighted update of `BucketStat` | weight = quality × plausibility × corroboration ÷ √(repeat trips); extreme + uncorroborated → `EXCEPTIONAL` (kept, never mixed into normal); `WET` separate; 120-day half-life |

Congestion: relative delay = (observed − expected)/expected → free / slight / moderate / heavy / severe / unknown.
Penalty grows with level × independent reports × persistence; one slow car barely moves it. Probable cause is
recorded as recurring / weather / signals / unreported obstruction / unknown, never "accident" from speed alone.

Driver calibration: robust, bounded (0.75-1.25), needs 5+ samples on clear straight roads (≥ 300 m, no stops, dry,
good GPS). Used only to put observations on a shared scale and personalise ETAs; never to suggest faster driving.
Can be disabled or reset.

## 7. API contract (Supabase PostgREST, `/rest/v1`)

All calls send `apikey` and `Authorization: Bearer <anon key>`.

| Call | Purpose | Allowed for anon |
|---|---|---|
| `POST /segment_observations` (array, `Prefer: return=minimal`) | upload per-segment summaries | insert only; entry time within 14 days; checks on every field |
| `GET /segment_weights?segment_id=in.(...)` | download consensus for route segments | read |
| `POST /rpc/live_segments {segment_ids, exclude_driver}` | last-30-minute median ratio per segment from other drivers | aggregates only |
| `GET /road_segments` | segment metadata | read |
| `POST /incident_reports` | optional reports (expire after 24 h) | insert only |

Observation row: `driver_hash` (32 hex, SHA-256 of a random install id), `journey_hash`, `segment_id`, `entry_at`,
`day_key`, `bucket`, `condition`, `observed_s`, `normalised_s`, `stopped_s`, `base_s`, `length_m`, `quality`,
`plausibility`, `z`, `road_name`, `model_version`. Schema versioning: numbered SQL files in `supabase/migrations`,
applied idempotently by the nightly job.

## 8. Privacy

Consent screen before any GPS use; pseudonymous random id (resettable); raw GPS never uploaded; local raw GPS deleted
after 7 days; sharing can be switched off; "delete all my data" in Settings; the admin key exists only as a GitHub
secret. Android's file-based encryption protects the app database at rest (no extra SQLCipher layer, to keep the app
light). Designed with Malaysia's PDPA principles in mind (notice/choice, purpose limitation, retention, security, access).

## 9. Testing and benchmarks

`core` tests cover segment ids, cold start, time-of-day learning, live fading, rain, progressive penalties, per-segment
arrival times, ranking and reasons, history overturning road-type ranking, candidate filtering, loops/U-turns,
tracking/off-route, alert sequencing, lanes, bends, hysteresis, the five layers, calibration bounds, independence,
calendars, shortcuts and multi-stop optimality. `training/tests` cover the server consensus.
The nightly job records MAE / median AE / MAPE against the consensus as it stood before each night (a temporal holdout)
and flags drift. LightGBM is deployed only if it beats plain statistics on the most recent 20% of data.

Still to do for a full benchmark: a recorded set of real Klang Valley trips replayed against shortest-distance,
standard OSRM fastest, history-only and CARO adaptive routing.

## Starting estimates, junctions and driving style (added 2026-12-13)
Before a segment has its own drive history, its prior travel time is
`road-type time x 1.08 x rush-hour factor + expected junction delay`:
- **Rush hour** (`predict/Priors.kt`, `RushHour`): Gaussian bumps at ~7:55 AM and ~6:20 PM on workdays (plus Friday noon),
  strongest on arterials (+45-55%), weaker on expressways and local roads; mild weekend midday bump.
- **Junction delay** (`JunctionModel`): at the junction where the segment ends. Chance of traffic lights from road type,
  number of arms and lanes; signal wait = red^2 / (2 x cycle) for random arrival (cycle 120-150 s; red share 0.45 left,
  0.55 straight, 0.72 right across traffic, 0.8 U-turn), scaled up in peak queues; give-way delay when no lights;
  plus the stop-and-go loss `v/(2a) + v/(2b)` weighted by the chance of stopping.
- **Driving style** (`learn/DrivingProfile.kt`): acceleration a and braking b learned per trip from GPS speed changes
  (75th percentile, blended), used for the stop loss. Stays on the phone.
- Measured history replaces these priors through the existing hierarchical shrinkage, junction by junction.
- **Odds** (`score/Odds.kt`): chance a route is really quicker than the next (normal approximation, shared road reduces
  the variance of the difference). Route suggestions while driving need >= 70% chance as well as the time-saving threshold.

## Offline place search (Overture) (added 2026-12-15)
`places/build_places.py` (monthly workflow `places.yml`) reads Overture Maps Places for the Peninsular Malaysia +
Singapore box straight from the public S3 bucket, keeps open places with confidence >= 0.6 (~576k), and writes a
SQLite file: `places` (name, category id, short address, lat, lon) + contentless FTS4 `places_fts(alt)` where `alt`
is the name with Malaysian short forms expanded. ~75 MB, ~33 MB gzipped, published as release asset `places-latest`.
The app (optional, Settings) downloads it with WorkManager (Wi-Fi only by default), verifies it, swaps it in, and
`AppContainer.searchPlaces` merges it with Photon results ranked by `MalaysianQuery.rank`.

## Display and offline maps (2026-12-17)
- Rotation: Settings > Appearance > Screen rotation (Auto follows the phone's auto-rotate/lock, Upright, Sideways). Sideways nav puts the instruction card left and the trip bar right.
- Picture-in-picture: button in the drive screen, plus automatic when leaving the app while driving (toggle in Settings). PiP shows only next turn, distance, lane hint and time left.
- Offline maps: `engine/OfflineMaps.kt` uses MapLibre offline regions. Area = `core/geo/RouteCorridor` boxes (route + 5 km, one box per 4 km of road), zoom 6–14 (13 for trips over 450 km; OpenFreeMap tiles end at 14). Metadata JSON {name, created, keep}. Non-kept regions are deleted when a drive ends. Rerouting still needs internet; guidance on the current route works offline.
- Flyover / underpass hints: `core/nav/RoadLevels.kt`. As the car comes within 1.2 km of a turn or split, the app reads roads from the loaded OpenMapTiles `transportation` layer (`brunnel`, `layer`) around the next 420 m of route. Walking the route ahead, it finds the road the route follows vs. the nearest parallel road at another level (only when clearly separated, so stacked roads never give a wrong answer) and says "stay on the lower road, don't go up the flyover", "take the flyover", or the underpass versions, at ~350 m and again at ~120 m.
- Unmapped flyovers: when the tiles have no bridge/tunnel tags near a split, `RoadLevels.infer` guesses from road shapes (a road crossed with no shared junction point is at another height; OSRM's route has a point at every junction). Guesses are announced as "Probably a flyover…". After the trip an optional card (fades after 60 s, Settings toggle) asks the driver; answers are kept on the phone (`engine/Structures.kt`, always win) and sent to Supabase `structure_reports` (migration 002); routes load the per-spot majority via `structures_in_box`. No OSM notes are sent (Siva's choice).
- Flyover guess (rev. 18 Dec): branch must go the same way and start at the split (opposite carriageways no longer count); "no junction" uses OSRM's junction list (every at-grade crossing has one), so traffic lights and roundabouts are judged on shape, never skipped. Extra clues: a road cut off beside the route that reappears on the other side, and stacked roads (drawn within 4 m of each other for 40 m+ with no joining junction; the one that keeps the straight line is the flyover). Every guess goes to Supabase `structure_flags`; the nightly job checks the exact OSM data via Overpass (crossing with/without shared node, bridge tags within 50-120 m) and adds a 0.6-weight "no structure" vote for at-grade spots. Driver answers weigh 1.
- Crash reports: `engine/CrashLog.kt` keeps 60 breadcrumbs + app state; on next start the report goes to Supabase `crash_reports`. Build publishes `mapping-<r8 map id>.txt` to release `crash-mappings`; `.github/workflows/crash-triage.yml` (daily 6 AM MYT) decodes with R8 retrace and opens/updates one GitHub issue per crash signature (label `crash`).
- Road reports (18 Dec): Report button (map + drive screen) pins the position on the first tap; second tap picks Jam / Accident / Flood / Police / Speed camera / Hazard. Supabase `road_reports` (48 h), nightly folds jams into `jam_hotspots` (0.001° cells ≈ 100 m, per MYT hour and workday/weekend) and speed cameras into `speed_cameras` (permanent). `core/score/RoadReports.kt` ReportPenalty: reports within 50 m of a candidate add fading delay (accident 7 min, fade 60 min; jam 4 min/40; flood 15 min/6 h; hazard 1.5 min; police/camera 0), ×up to 2 for several drivers; usual jam spots within 100 m add ≤5 min. Announced ahead while driving (AlertKind.REPORT).

## Keeping Supabase inside the free plan (Dec 2026)

- Uploads: values are clamped to the database checks; a refused batch is split in halves until the bad row is found and skipped, so one row can never block all uploads. Settings > Privacy shows the last upload result. Migration 006 relaxed the checks (pieces under 1 s / 1 m are normal).
- Nightly `save_space`: full raw summaries 14 days, then a 1-in-5 sample to 90 days (for LightGBM); weight history: all for 14 days, then Sundays only, 180 days; slots seen on one trip and not again for 60 days are dropped.
- Size alarm: over 350 MB keeps 7 days, history 60 days, prunes harder; over 425 MB drops the sample and warns in the job log. The job prints the size of each table every night.

## Car position, flyover guesses, car icon, search (19 Dec 2026)

- **No snap-back:** while CARO isn't yet sure you've left the route, the car is drawn at your real position instead of being held at the junction. `PuckSmoother` stops the drawn car sliding backwards while moving (held at most ~5 updates; jumps over 150 m and U-turns accepted). Re-routes while driving send your heading to OSRM (`bearings`), so the new route starts on your own road in your direction.
- **Flyover guesses (no bridge tag on the map):** only where the road you're on is a highway/main road (motorway, trunk, primary, secondary); the other branch must also be a main road and not a slip road (`ramp`); it must run 6-40 m beside you for 50 m+; crossings with small roads (minor/service) don't count. A guess then needs the flyover "eye" (the two roads split, run side by side and join again 100-900 m later) or two clues that agree. Satellite height data (SRTM etc.) is ground level only and can't see flyovers, so the 2D shape is used.
- **Car icon:** drawn in code (`CarIcon`), shapes Sedan/Hatchback/SUV/MPV/Pickup or the blue dot, 12 colours; Settings > Appearance.
- **Search:** saved/recent places matched first (work offline); full addresses also searched without the house number, street + town, taman + town; ranking counts words found in the address and the postcode; Nominatim is asked once typing pauses when Photon's answers look weak (1 request/s); a cancelled search no longer shows "needs internet"; one quiet retry; clearer error words; 10 s connect timeout.

## Time remaining, flyover topology, missed-turn cost (19 Dec 2026, later)

- **Time remaining** (`RouteTracker.eta`): the next stretch (what you'd cover in ~2.5 min at your ~20-second average speed) uses that speed; the rest uses the road-by-road prediction scaled by your actual pace on this trip so far (after 90 s and 800 m; 0.6-2.5x). Stopped or crawling: prediction x pace. Smoothed so it doesn't jump. Updates every GPS fix; distance left is route length minus progress.
- **Flyovers, topology first:** shape guesses are no longer announced while driving (only sent for the nightly check, which uses the full OSM road graph: crossing without a shared node = grade separated). Announced: drivers' answers and map bridge/tunnel tags, but a bridge counts only if it passes over another road it isn't joined to (`onlyRoadStructures`): bridges over rivers and drains are ignored.
- **Missed-turn cost:** for the next decision 250 m - 3 km ahead, CARO routes from 50 m down the most confusable other road (OSRM intersection bearings, `Maneuver.wrongBearing`) to the destination and compares. Extra >= 2 km: "Important: ... Missing it adds about N km" (early, at 35-55 s; urgent from 5 km).

## Probability guesses, phone height checks, criticality, bypasses (19 Dec 2026, night)

- **Guesses back, with a probability** (`RoadLevels.guess`): log-odds from road class (motorway/trunk +1.0, primary +0.6), route speed/lanes (up to +0.8), both halves the same main road (+0.3), the "eye" (+1.6), crossing without junction (+1.2, +0.4 if over a main road), stacked (+1.0), cut-off (+0.8), agreeing clues (+0.5), disagreeing (minus), prior -2.2. Kept (database + after-trip question) from 35%, said while driving ("Probably a flyover") from 75%.
- **Height from the phone** (`HeightProfile`, `Barometer`): barometer (or GPS height with stricter limits) along the route. 500 m after a guessed spot a clear climb/dip is sent automatically as a vote (barometer 0.8, GPS 0.3; migration 007); flat readings fall back to the question (flat can't tell "no flyover" from "we stayed below"). Climbing 60-320 m after a firm "stay low" call = went up the flyover by mistake: re-route at once (barometer only).
- **Maneuver criticality** `MCS = 25G + 20B + 15R + 20D + 20T` (grade separation, branches, road hierarchy, missed-turn detour, next turn close). >= 40 earlier far warning (45 s), >= 65 earliest (60 s) plus "Good, you're on the right road" 120-400 m after.
- **Bypass labels** on routes: confirmed by name (Bypass, Jalan Pintas, Lingkaran, Ring Road), probable from network shape (fast non-motorway main road 2 km+, a junction every 1.5 km+ at most).

## Silent offline maps, online dot, stops while driving, trip planner (19 Dec 2026, evening)

- **Offline maps are automatic and hidden:** when a route is chosen (and after every re-route) `OfflineMaps.auto` quietly saves the map 3 km either side; no row, no progress, no toasts. `NetworkMonitor` (validated internet, or 3 failed server requests in a row = weak signal) switches MapLibre to offline instantly (`MapLibre.setConnected`) and back when online. A small green/red dot next to the time left shows which. Guidance keeps running from the route already loaded; only re-routing needs internet. Copies are deleted after the trip (or when a plan is closed); maps saved by hand in Settings stay.
- **Add a stop while driving:** "Stop" button on the driving screen -> search -> CARO routes there now, then on to the destination (later stops unchanged).
- **Trip planner:** "Save trip for later" on the route sheet (name + optional leave time). "My trips" on the main screen opens a saved trip, planned from where you are. With a leave time, a notification 15 min before says the drive time (estimated from where you planned it) and opens the trip.

## Landscape layout, frozen car, offline re-routing (Dec 2026)

- **Frozen car:** after a GPS gap the plausibility gate compared every new fix with a stale last-good fix and rejected
  them all. RouteTracker now resyncs after 2 consistent rejected fixes or 20 s without a good fix. Flyover inference
  runs off the main thread (one job at a time).
- **Landscape:** buttons sit in a column on the right, the trip bar bottom-left under the instruction card, and the
  map camera is padded so the car sits in the free part of the screen.
- **Offline re-routing:** `routing/build_graph.py` (monthly, `road-network.yml`) cuts the car roads into 0.2-degree
  tiles (junction graph, one-way aware, speeds from class/maxspeed, OSM node ids) on the `roadnet-latest` release.
  `engine/OfflineRouting` downloads the tiles 10 km around each route while online (resumes when the signal returns),
  joins them (`RoadGraph.merge`) and `core/route/OfflineRouter` (A*, 2 penalty-based alternatives, server-shaped
  CandidateRoutes with the same segment ids) answers when the server can't be reached. Ranking uses learned history;
  no live traffic, weather or reports offline. Not modelled: turn bans, traffic-light delays, roundabout exits.
- **Map resume:** `OfflineMaps.resume()` continues an unfinished route map at app start and when the signal returns.
- **Road rules (tile format v3):** traffic lights (`highway=traffic_signals`, +12 s each), turn restrictions
  (`type=restriction`, from-way/via-node/to-way, `only_*` expanded into bans) stored as junction triples, roundabouts
  (`junction=roundabout`, exit counting), and `maxspeed` per direction. The on-phone search is edge-based A* so bans and
  turn costs (right turn across traffic 7 s, left 2 s, U-turn 25 s) apply. Online routes come from OSRM, which applies
  the same OSM restrictions itself.
- **Speed limits:** `SpeedLimitProfile.along(route, graph)` matches any route (server or phone) to the road network
  every 30 m; the drive screen shows a limit sign, turns the speed red when 5+ over, and says "Speed limit N" once when
  10+ over for 5 s.
- **Nearby (places):** `routing/build_pois.py` (in `road-network.yml`) writes `pois-my.tsv.gz` (petrol by brand, EV,
  big food / coffee / convenience brands, mosques and surau, R&R) from OpenStreetMap. `engine/PoiStore` keeps it on the
  phone (refreshed monthly). `core/places/Pois.ahead` lists the next places within 1.5 km of the route in the next
  80 km with a detour estimate; `Pois.near` is used when not on a route. The Nearby button (replaces "Stop"; its
  "Other" tile opens search) shows category tiles, then the list; picking one adds it as a stop. Map icons are our own
  (brand colour + category icon), not company logos.
- **Toll prices:** `routing/build_tolls.py` (in `road-network.yml`) reads the MIT-licensed JSON of
  github.com/mohdsyahid/kadar-tol-malaysia (built from the official LLM calculator; we never query LLM ourselves) and
  places each plaza by matching names to OSM toll booths → `tolls-my.json.gz`. `core/score/TollPricing` finds the plazas
  a route passes (booth within 40 m), and per highway prices each entry with the farthest exit that has a rate. Only
  closed-system highways are in that dataset (PLUS, LPT1, LEKAS, SDE, SKVE, WCE); others show "RM x+".

## Motorcycle mode (Dec 2026)

- Settings > Vehicle: Car or Motorcycle (`Settings.vehicle`). Motorcycle shows a rider icon (`CarShape.MOTORCYCLE`).
- Road network format v4 (`routing/build_graph.py`): the class byte's low 4 bits are the road class; 0x10 = no
  motorcycles (motorcycle=no, e.g. SMART tunnel), 0x20 = no cars. Riders also get back lanes (service=alley) and
  paths/tracks tagged motorcycle=yes/designated (class 15, 20 km/h). The phone reads v3 and v4.
- Routing: the public OSRM server is car-only, so motorcycle routes are found on the phone
  (`OfflineRouter.route(..., vehicle = MOTORCYCLE)`) over the tiles around the server's car route
  (`RoutingRepository.prepareCorridor`). Town roads and motorcycle-only ways cost 10% less (filtering past queues).
  If no motorcycle route is found, car routes are shown with a note.
- Learning: rider trips are journeys with mode prefix `MOTO_`; their learned times go to `segment_stats` origin "moto"
  (used only in motorcycle mode) and are never uploaded, so car traffic data stays clean. No calibration/driving
  profile or shortcut learning from rides.
- Tolls: motorcycles are toll-free on Malaysian highways and both Penang bridges (since 2019): route cards say
  "No toll (motorcycle)".
- Rain: in motorcycle mode, weather at the start, middle and end of the best route; a note on the route list and in
  the spoken start ("Rain near your destination. Ride carefully.").

## Toll prices for open-system highways (Dec 2026)

- `routing/build_tolls.py` now also reads LLM's calculator directly for highways with a flat toll per plaza
  (`getTollRate/<highway>/<plaza>/null`, found in LLM's own page script): KESAS, LDP, SMART, DUKE, MEX, NPE, SPRINT,
  AKLEH, SILK, GUTHRIE, LKSA, LATAR, SUKE, DASH, SPE, KL-Karak, Cheras-Kajang, Sungai Besi, SPDH, BKE, BORR,
  Penang bridges, Second Link (73 plazas). Saved copy `routing/llm-open-rates.json` is used if LLM can't be reached
  (refresh with `python routing/build_tolls.py --save-fallback`).
- Output gains `"flat": [[highway, plaza, sen1..sen5]]`; `TollPricing` adds a plaza's flat rate when no entry-exit
  pair prices it. Open plazas are matched to OSM booths only inside a rough area per highway; plazas from two
  highways matching the same booths are left unplaced (route shows "+").
- While driving: `TollPricing.charges` lists each toll with where it is paid (exit plaza for closed systems, the plaza
  for open ones). The plaza alert 1 km ahead says the amount, and the trip bar shows "Toll RM x" still to pay.

## Public data repo (Dec 2026)

So this repo can be private, everything phones download lives in the public repo
github.com/sivaramanrajamanickam/caro-data: releases `roadnet-latest` (road tiles, places, toll prices) and
`places-latest` (offline place search), built there by its own monthly workflows (scripts in its routing/ and
places/). The app's `OfflineRouting.BASE` and `OfflinePlaces.BASE` point there. Crash decoding files stay in this
repo's `crash-mappings` release (crash_triage.py reads them through the API with the job token). Build artifacts
are kept 7 days (private repos get 500 MB of artifact storage on the free plan).
