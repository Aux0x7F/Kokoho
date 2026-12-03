# Kokoho Current Architecture (`v0.4.2` / `v1.4.2`)

*Snapshot date: 2026-12-02. Grounded in direct source census of `C:\projects\Kokoho` (`eaa6453`) and `C:\projects\TCO-guests\kokoho-hub` (`e606140`). Framed using `architectural-systems-thinking`.*

---

## 1. Executive Summary & Visible False Posture

Kokoho has a **clean intended architecture** (declared in `CONTRACT.md`): one shared Rust semantic brain (`crates/kokoho-graph`) feeding thin, dumb projections across Hub, `/app` PWA, `/dashboard` Portal, and Android.

**The actual codebase does not match that contract.** Today Kokoho is a **272,000 LOC hybrid** formed by bolting a clean Rust graph core onto:
1. A heavily forked upstream Android app (`FlockYou` / `RF Sentinel`) carrying ~25,000+ LOC of unsupported subsystems (Android Auto, turn-by-turn GPS navigation, Waze protobuf, WiGLE, OSM speed/CCTV cameras, Sentinel Link/Meshtastic relay, ESP32 Marauder/OUI-SPY) and 199 unit test files (many broken on Windows because they test unused upstream firmware/features).
2. Four extreme monoliths (`store.rs` 29,018 LOC, `web.rs` 15,692 LOC, `hub_portal.html` 12,609 LOC, `KokohoPostureEngine.kt` 10,819 LOC) that duplicate semantic rules across 4 languages/layers.
3. A `next` vs `release` environment pair where `kokoho-next` drifted into a second stateful 955 MB field database instead of an ephemeral test harness, and where `debug` builds skip R8 minification while `release` builds enable aggressive R8 obfuscation (`-repackageclasses 'o'`).

### Visible False Posture (What Looks True vs What Is Actually True)

| Claim / Surface | Visible Posture | Actual Reality (Proven) |
|---|---|---|
| Single semantic brain (`kokoho-graph`) | `CONTRACT.md` declares `kokoho-graph` as single source of truth | Naming, attribution, witness overrides, and card derivation are duplicated across `kokoho-graph` (15.8k LOC), Hub `domain.rs` + `store.rs::reconsider_v2` (34.5k LOC), Android `KokohoPostureEngine.kt` + `KokohoSignatures.kt` + `DeviceDetailActivity.kt` (18.8k LOC), and Web `hub_portal.html` + `app.js` (16.8k LOC). |
| Zero Room in Android (`CONTRACT.md` §2.5) | `AppDatabase` deleted from `app/src/main` | `app/build.gradle.kts` still compiles `androidx.room:room-runtime`, `room-ktx`, and `ksp(room-compiler)` on every build, plus `osmdroid`, `androidx.car.app`, `androidx.media`, and `protobuf-javalite`. |
| Green Android unit tests | Targeted `--tests` commands pass | Full `:app:testFossDebugUnitTest` (199 files / 35,691 LOC) is permanently red (~18 legacy upstream failures), forcing manual test filtering and allowing silent regressions. |
| Staging (`kokoho-next`) catches release bugs | Testing happens on `fossDebug` against `kokoho-next` | `fossDebug` disables R8 (`isMinifyEnabled = false`), while `fossRelease` enables aggressive R8 (`-repackageclasses 'o'`). Release-only Gson/R8 crashes (e.g. `CellTowerStore$Tower`) never reproduce on `fossDebug`. |
| `next` is a disposable staging environment | `kokoho-next-v2.sqlite3` is labeled staging | `kokoho-next-v2.sqlite3` grew to **955 MB** (vs prod's **125 MB**) and accumulated unique field sightings that had to be merged back into prod via `merge-from`. |
| Web `/app` and `/dashboard` are real-time reactive | Both open SSE `/v1/stream` | Zero `SharedWorker` / IndexedDB projection store. `app_sw.js` is a 64-line passthrough; every tab opens its own `EventSource` + its own `20s` `setInterval` poll, and `/dashboard` SSE events trigger full HTTP re-fetches (`scheduleHubStreamFetch`). |
| Utilities submenu provides transparency | 8 raw diagnostic screens live under `Menu -> Utilities` | Raw RF tools (`Waterfall`, `Antenna Check`, `Wi-Fi Spectrum`, `Satellites`, `Aircraft`, `Logs`, `P25`, `Pager`) exist as a manual crutch for missing automated sensor-health supervision, training users to distrust scanning rather than letting the runtime self-verify. |

---

## 2. Current System Topology

```mermaid
flowchart TB
    subgraph Android["Kokoho Android APK (126,129 LOC / 371 files)"]
        direction TB
        Sensors["Hardware & Sensors\nBLE/Wi-Fi + USB Wi-Fi (11.7k) + RTL-SDR (10.9k)\n+ Legacy ESP32/Link/Nav/ALPR/Waze"]
        ScanSvc["ScanForegroundService.kt (2,406 LOC)\nRaw radio ingestion & legacy sidecars"]
        Posture["KokohoPostureEngine.kt (10,819 LOC)\n+ KokohoSignatures.kt (5,788 LOC)\nDuplicates fusion, naming, witness & cards"]
        JNI["KokohoGraphBridge -> libkokoho_graph.so\n(Rust kokoho-graph via JNI)"]
        DB2["KokohoDatabaseV2.kt (1,741 LOC)\n+ PriorityVault.kt (1,240 LOC)"]
        HubCli["KokohoHubClient.kt (2,710 LOC)\n+ DeviceTrustManager.kt (2,303 LOC)"]
        UI["UI Layer (31,521 LOC / 21 Activities)\nMapFragment + RfMap + DeviceDetailActivity\n+ MainActivity + ReportWizard + Search"]
        Car["Android Auto car/ (2,548 LOC)\n+ Nav nav/ (2,723 LOC) [UNUSED]"]

        Sensors --> ScanSvc --> Posture
        Posture <--> JNI
        Posture <--> DB2
        Posture <--> HubCli
        Posture --> UI
        ScanSvc -.-> Car
    end

    subgraph Hub["Kokoho Hub VPS (145,961 LOC total)"]
        direction TB
        Nginx["Nginx TLS (:443)\naccess_log off | rate/conn limits"]
        Web["src/web.rs (15,692 LOC)\nAxum Router + ECDH Envelope + 70+ Routes"]
        Domain["src/domain.rs (5,493 LOC)\n+ objecthood.rs + flight_intel.rs + adsb_poller.rs"]
        Graph["crates/kokoho-graph (15,840 LOC)\ngraph.rs (9,798) + ontology + naming + caution"]
        Store["src/store.rs (29,018 LOC)\nSRK-sealed SQLite + reconsider-v2 + merge-from"]
        Harness["src/harness.rs (1,869 LOC)\nSelective reverse-delegate + driver-tap"]
        Static["static/ (41,599 LOC)\nhub_portal.html (12,609) + app.js (4,235)\n+ app_report.js + app_panic.js + taxonomy.js"]

        Nginx --> Web
        Web --> Domain --> Graph
        Web --> Store
        Domain --> Store
        Web --> Static
        Harness -.-> Web
    end

    HubCli <-->|"HTTPS JSON / ECDH AEAD / SSE"| Nginx
```

---

## 3. Quantitative Codebase Census

### 3.1 Repository Totals

| Component | Files | Lines of Code (LOC) | Notes |
|---|---:|---:|---|
| Android `app/src/main` | 371 | 126,129 | Kotlin/Java across 22 packages, 21 Activities, 5 Services |
| Android `app/src/test` | 199 | 35,691 | Mixed Kokoho + ~150+ legacy upstream test files |
| Hub Rust `src/` | 19 | 69,197 | Includes ~20k+ LOC of inline `#[cfg(test)]` inside `store.rs` and `web.rs` |
| Shared Core `crates/kokoho-graph/src` | 13 | 15,840 | Shared between Hub and Android JNI |
| Shared Core `crates/kokoho-graph/tests` | 10 | 10,643 | Deterministic field replay scorecards & gates |
| Hub Web `static/` (excl. vendored maplibre) | 30 | 41,599 | `/dashboard`, `/app`, `/guide`, catalogs, signatures |
| Hub JS tests `tests/` | 11 | 8,682 | Includes `e2e_journeys.mjs` (2,052 LOC) & `caution_policy.test.mjs` |
| **Grand Total** | **653** | **307,781** | |

### 3.2 Top Monolithic Hotspots (The Gravity Wells)

| File | LOC | Multiple Responsibilities Packed Inside One File |
|---|---:|---|
| `kokoho-hub/src/store.rs` | 29,018 | SQLite DDL/migrations, SRK encryption, 15+ domain repositories, `reconsider-v2` (~2k LOC), `merge-from`, heatmap rollups, seat/plate/witness/issue/bug/panic CRUD, AND inline unit tests |
| `kokoho-hub/src/web.rs` | 15,692 | Axum router, auth & role guards, ECDH envelope middleware, 70+ handlers across 12 capabilities, SSE fanout, OTA serving, AND inline HTTP tests |
| `kokoho-hub/static/hub_portal.html` | 12,609 | HTML + inline CSS + inline JS for the entire `/dashboard` portal (map, sidebar, witness review, issues, bugs, seats, directory, guide) |
| `Kokoho/.../posture/KokohoPostureEngine.kt` | 10,819 | Local RF/BLE/Wi-Fi fusion, JNI bridge marshaling, witness overrides, fallback `DerivedEntityCard`, flight alerts, transient pass-by filtering, Monitor posture, caching |
| `kokoho-graph/src/graph.rs` | 9,798 | Graph state, spatiotemporal clustering, plate-swapping, attribution, disconfirmation, encounter sealing, export, AND tests |
| `Kokoho/.../posture/KokohoSignatures.kt` | 5,788 | Agency taxonomy, OUI/SSID/BLE/RF/TPMS catalogs, title formatting, evidence descriptors, sharing/caution prefs, suspicion feedback store |
| `kokoho-hub/src/domain.rs` | 5,493 | Hub-side correlator, agency taxonomy mirror, threat-level derivation, spatial resolution helpers, public/responder/intel projections |
| `kokoho-hub/static/app.js` | 4,235 | Entire `/app` PWA map, tabs, SSE sync, search, details, settings, caution policy mirror |
| `Kokoho/.../ui/RfMap.kt` | 3,119 | MapLibre sources/layers, puck/ring rendering, 3D drone dome, hit-testing, legacy camera/CCTV/WiGLE/Waze hooks |
| `Kokoho/.../posture/KokohoHubClient.kt` | 2,710 | HTTP/SSE transport, sync cursors, trends/state/flights/witness/bugs/panics/back-sync, investigative hotspot flush |
| `Kokoho/.../ui/MapFragment.kt` | 2,669 | Map host fragment, control stack, filter chips, legacy trace/camera/nav hooks |
| `Kokoho/.../service/ScanForegroundService.kt` | 2,406 | Foreground lifecycle, BLE/Wi-Fi/USB/SDR orchestration, GPS ring buffer, legacy ESP32/Mesh/ALPR/Bubble/Widget hooks |
| `Kokoho/.../posture/DeviceTrustManager.kt` | 2,303 | Seat enrollment, Keystore Ed25519 signing, P-256 ECDH AEAD envelopes, revocation handling, web QR grant |
| `Kokoho/.../ui/DeviceDetailActivity.kt` | 2,193 | Entity/Device/Location/Person detail views, fallback entity card builder, mini-map, witness card |

### 3.3 Android Package Breakdown: Core vs Legacy Baggage

| Package | Main Files | Main LOC | Test Files | Test LOC | Current Status |
|---|---:|---:|---:|---:|---|
| `posture/` | 25 | 34,574 | 20 | 14,798 | **CORE** (needs modularization & de-duplication vs `kokoho-graph`) |
| `ui/` | 87 | 31,521 | 24 | 1,943 | **MIXED** (~40% core Kokoho UI; ~60% legacy FlockYou screens, visual widgets, map dialogs, theme maker, Waze/Sentinel/Probe views) |
| `usb/` | 32 | 11,749 | 20 | 2,042 | **CORE** (external USB Wi-Fi monitor mode + USB BT + USB SDR) |
| `sdr/` | 45 | 10,936 | 34 | 3,681 | **CORE** (RTL-SDR sweep, P25, ADS-B, TPMS, Waterfall, Antenna Check; evaluate `PagerActivity`/POCSAG) |
| `online/` | 25 | 5,302 | 13 | 1,902 | **MIXED** (`PoliceAircraft` ADS-B is CORE; Waze, WiGLE, OpenCellID, AmbientThreats are BAGGAGE) |
| `util/` | 27 | 5,071 | 17 | 1,071 | **MIXED** (Alerts/Permissions/Prefs are CORE; Prefs carries dozens of legacy switches) |
| `service/` | 11 | 4,594 | 5 | 297 | **CORE** (`ScanForegroundService`, `DeviceRegistry`, BLE/Wi-Fi engines; needs legacy sidecar stripping) |
| `detect/` | 19 | 3,915 | 23 | 2,706 | **MIXED** (802.11/BLE/RemoteID/TPMS parsers are CORE; legacy `SignatureEngine`/tracker heuristics overlap with `kokoho-graph`) |
| `link/` | 11 | 3,348 | 3 | 495 | **BAGGAGE** (Sentinel Link BT + Meshtastic/MeshCore relay) |
| `nav/` | 20 | 2,723 | 11 | 2,176 | **BAGGAGE** (Turn-by-turn navigation, OSRM routing, `NavigationService`, `NavSearchActivity`) |
| `car/` | 20 | 2,548 | 3 | 684 | **BAGGAGE** (Android Auto `CarAppService` + `KokohoMediaService` + `osmdroid` car map) |
| `esp/` | 10 | 2,314 | 8 | 832 | **BAGGAGE** (ESP32 Marauder / GhostESP / OUI-SPY serial + firmware blobs) |
| `<root>` | 2 | 1,823 | 3 | 2,011 | **MIXED** (`MainActivity.kt` 1,658 LOC still carries legacy device-list/Waze/filter scaffolding) |
| `alpr/` | 7 | 1,538 | 4 | 368 | **BAGGAGE** (OSM speed/ALPR cameras, CCTV cones; already suppressed on Kokoho map) |
| `data/` | 14 | 1,288 | 6 | 392 | **MOSTLY BAGGAGE** (Legacy JSON stores: `ProbeBook`, `TrackerMutes`, `TrustRules`, `TrustedNetworks`, `AlertLog`, `FalseAlerts`, `WhitelistEntity`) |
| `settings/` | 1 | 758 | 0 | 0 | **CORE** (Kokoho settings; XML still has dead legacy layout blocks) |
| `probes/` | 2 | 699 | 0 | 0 | **BAGGAGE** (`ProbeListActivity`) |
| `oui/` | 3 | 497 | 4 | 238 | **CORE** (OUI lookup helper; check overlap with `kokoho-graph`) |
| `receiver/` | 5 | 343 | 0 | 0 | **CORE** (Boot/USB/Alert action receivers; trim Car/Nav actions) |
| `whitelist/` | 2 | 261 | 0 | 0 | **BAGGAGE** (`WhitelistActivity` legacy UI) |
| `ouilist/` | 2 | 232 | 0 | 0 | **BAGGAGE** (`OuiListActivity` legacy UI) |
| `history/` | 1 | 95 | 1 | 55 | **BAGGAGE** (Legacy history stub) |

**Baggage summary**: Removing clearly unsupported upstream subsystems (`car/`, `nav/`, `link/`, `esp/`, `alpr/`, `probes/`, `whitelist/`, `ouilist/`, `history/`, Waze/WiGLE/OpenCellID in `online/`, legacy JSON stores in `data/`, orphaned Activities like `ThemeMakerActivity` and `WazeStatusActivity`, plus `androidx.room`, `osmdroid`, `androidx.car.app`, `androidx.media`, `protobuf-javalite`) immediately cuts **~20,000-28,000 LOC of main code, ~7,000+ LOC of broken/irrelevant tests, 5 heavy Gradle libraries (including KSP Room compilation), and ~10 unused Activities/Services**.

---

## 4. Architectural Failure Analysis (Diagnostic Semantic Layers)

Using `modeling-and-boundaries.md`'s 9 diagnostic layers, here is where the current system breaks down:

1. **Residence / Build Artifact Layer**:
   - `fossDebug` disables R8 while `fossRelease` enables aggressive R8 (`-repackageclasses 'o'`). Release builds are therefore a *different binary runtime* from what debug tests exercise.
   - Hub release binaries are compiled directly on the VPS over SSH (~7.5 min per build), creating high friction that discourages disciplined iteration.
2. **Transport / Carrier Layer vs Authority Layer (Conflated)**:
   - `DeviceTrustManager` historically coupled **ECDH transport encryption** with **seat authentication**, causing unseated users to silently drop all public reads and public sharing (`bug-1796249969737-ca25a4`).
3. **Processing / Reduction Layer (4-Way Split Brain)**:
   - `kokoho-graph` reduces observations into `DerivedEntityCard`, `ThreatLevel`, `SpatialResolution`, and `WhatClass`/`WhoClass`.
   - Yet Hub `domain.rs` + `store.rs::reconsider_v2`, Android `KokohoPostureEngine.kt` + `KokohoSignatures.kt` + `DeviceDetailActivity.kt`, and Web `hub_portal.html` + `app.js` each contain **fallback reducers** that re-compute titles, agency overrides, make/model splits, and subject kinds.
   - Whenever a rule changes (like the Jacobs Park Matrice 30T witness/naming fix), 4-5 files across 3 languages must be patched in lockstep or one surface disagrees with the others.
4. **Storage & Lifecycle Layer (`next` vs `release` Drift)**:
   - `kokoho-next-v2.sqlite3` (955 MB) accumulated real field data and diverges structurally/temporally from `kokoho.sqlite3` (125 MB). It is neither a clean test fixture nor an isolated disposable staging clone.
   - `reconsider-v2` in `store.rs` has grown into a ~2,000 LOC accumulation of historical one-off patches (`nov18_poisoned_tpms`, `01a21a28`, `8fb495fe`, etc.) interleaved with ontology re-evaluation.
5. **Proof / Test Ontology Layer (Why Regressions Escape to Users)**:
   - **No single green baseline command on Android**: `:app:testFossDebugUnitTest` fails on legacy upstream tests, so regressions in untouched Kokoho classes go unnoticed unless manually named.
   - **Zero R8 release smoke automation**: No test executes Gson deserialization, JNI bridge calls, or Activity startup against the R8-minified release classes before shipping.
   - **Unwired E2E harness**: `src/harness.rs` and `tests/e2e_journeys.mjs` exist, but there is no single local pre-release command that spins up an ephemeral Hub against a sanitized copy of the prod schema/corpus, runs API + Web Playwright + Android contract checks, and gates promotion.

---

## 5. Epistemic Ledger (Current State)

- **Proven**:
  - Exact file counts, LOC, monolith sizes, manifest component counts, and Gradle dependencies measured directly from `C:\projects\Kokoho` (`eaa6453`) and `C:\projects\TCO-guests\kokoho-hub` (`e606140`).
  - `kokoho-next-v2.sqlite3` is 955 MB vs `kokoho.sqlite3` 125 MB on VPS (`du -sh` measured 2026-12-02).
  - `app/build.gradle.kts` still includes `androidx.room`, `osmdroid`, `androidx.car.app`, `androidx.media`, and `protobuf-javalite`.
  - All 5 recent production bugs (`df34f7fe` 30T, `bug-1796249969737-ca25a4` unseated sync, Cell Towers R8 crash, `/dashboard` `confirmedSets.uuids` crash, `next.json` `apk_url` mismatch) map directly to split-brain projections, dead legacy code, or missing proof strata.
- **Inferred**:
  - Trimming the unsupported upstream packages and fixing the remaining test baseline will cut Android build/test times significantly (removing KSP Room + protoc + ~25k LOC) and make a 100%-green single-command Android test gate feasible.
- **Resolved Product Decisions (2026-12-02)**:
  - **Utilities**: Remove the entire `Utilities` submenu and all standalone utility Activities (`WaterfallActivity`, `AntennaCheckActivity`, `AircraftActivity`, `WifiAnalyzerActivity`, `GnssActivity`, `P25Activity`, `PagerActivity`, `DetectionLogActivity`). Replace manual hardware checking with automated sensor-health supervision in the service runtime, and re-implement a clean `KokohoDatabaseV2`-backed **Detection Log** inside `Settings -> System`.
  - **Widget**: Upgrade `StatusWidget` into a color-background Monitor posture widget with a **Share toggle** (replacing the Start/Stop scan button).
  - **Settings**: Remove `Caution Level` from Settings (single owner: Map Filters), and split the tail section cleanly into `Preferences` and `System`.
  - **Reactivity**: Adopt Constitute-style single-runtime reactive plumbing across Web (`SharedWorker` + dedicated `Worker` fallback + IndexedDB projection store) and Android (service-backed `KokohoRuntime` + `StateFlow` / `SharedFlow`).
  - **Rollout order**: Prove everything on **`fossDebug`** first (local harness + `kokoho-next` + USB phone) before any `fossRelease` cut.
- **Remaining Open Unknowns**:
  - None blocking Slice 1 (`ScanTileService` confirmed dropped; `StatusWidget` confirmed observer-only with zero buttons).

---

## 6. Hidden Spaghetti Dimensions (Proven Structural Audit)

Beyond the four file-size monoliths, six systemic tangles compound maintenance and regression risk:

1. **Global Singleton Soup (`213` top-level Kotlin `object`s)**: Almost every Android component mutates global static state with no lifecycle container or dependency injection, causing Robolectric cross-test bleed and hidden teardown races.
2. **Uncoordinated Concurrency (`86` primitives on Android)**: `18` ad-hoc `CoroutineScope(...)`, `35` `Handler(Looper.getMainLooper())`, and `33` raw `Thread`/`Executors` instances with no unified cancellation or backpressure owner.
3. **Preference File Sprawl (`25` `SharedPreferences` XML files)**: `16+` legacy pref files (`alert_log`, `custom_themes`, `floating_map`, `ignored_cameras`, `sentinel_link`, `threat_bubble`, `tracker_mutes`, `trust_rules`, `trusted_networks`, `rf_sentinel_prefs`, etc.) alongside `7` separate `kokoho_*_prefs` files.
4. **Imperative String-Soup Ontology & Manual Asset Copies**: `kokoho_ontology.json`, `kokoho_report_catalog.json`, and `kokoho_signatures.json` are manually duplicated across `crates/kokoho-graph`, `kokoho-hub/static`, and `Kokoho/app/src/main/assets`; meanwhile `describeEvidenceOntologically` + UI code build nerd-jargon prose imperatively instead of rendering field-critical ontology slots (such as Wi-Fi SSID) by reference. Also `13+` dead upstream assets (`az_cells.tsv.gz`, 12 country `.json` radio files) still ship inside the APK.
5. **One-Off Patch Accretion in `reconsider_v2`**: `run_v2_reconsideration_pass` is `2,461 LOC` in one function containing `33` hardcoded incident/UUID/tail literals (`01a21a28`, `5140d671`, `7400 N Oracle`, `N332FX`, `N898CA`, etc.) instead of declarative ontology rules + versioned one-time migrations.
6. **Triplicated Web Maps & Raw DOM Mutation**: `hub_portal.html` (`12,609 LOC`, `84` `innerHTML`), `app.js` (`4,235 LOC`, `15` `innerHTML`), and `sector_map.html` (`2,170 LOC`, `9` `innerHTML`) duplicate map rendering and data fetching across `118` raw `innerHTML` sinks.
