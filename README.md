# CARO: Continuous Adaptive Route Optimisation

An Android navigation app that compares 3+ genuinely different routes **road segment by road segment**,
predicts each segment for the moment you'll reach it, explains its recommendation, and learns real
travel times from every drive (including drives where you navigate with another app).

- **Android app** (`app/`): Kotlin, Jetpack Compose (Material 3), MapLibre + OpenStreetMap, Room, DataStore, WorkManager.
- **Routing intelligence** (`core/`): pure Kotlin, unit-tested on the JVM: segments, time-dependent prediction,
  scoring, congestion, hysteresis, five evidence layers, driver calibration, alerts, multi-stop ordering.
- **Shared learning** (`supabase/`, `training/`): Supabase (PostgreSQL + PostGIS) inbox and consensus tables with
  row-level security; a nightly GitHub Actions job runs layers 4-5 and LightGBM.

Docs: [architecture, data model, algorithms, API](docs/ARCHITECTURE.md) · [setup for shared learning](docs/SETUP.md)

## Build

GitHub Actions builds a signed release APK on every push (artifact **caro-apk**). Every build is signed with the
same committed key (`app/caro-keystore.jks`), so new versions install over old ones.

Locally: `./gradlew :core:test` (no Android SDK needed) and `./gradlew :app:assembleRelease`.

## Honest status (v0.1.0)

Working in code and covered by tests: everything in `core/` (29 tests) and the server consensus (`training/tests`, 5 tests;
the nightly job was also run end to end against PostgreSQL 16).
Not verified on a phone yet: the app itself (first real-device test pending).
Not built yet: incident reporting UI (table exists), admin web dashboard (use Supabase's table editor and the CSV export for now),
offline map/route download, turn-movement (junction) profiles separate from segment times, speed limits in alerts.
The public OSRM server is a fair-use demo server: fine for personal use, not for many users (self-host OSRM or Valhalla then).
