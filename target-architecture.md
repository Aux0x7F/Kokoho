# Kokoho Target Architecture & Debug-First Execution Plan

*Updated 2026-12-02 with locked product surface decisions: zero Utilities submenu, automated Sensor Health supervision, Declarative Scan Strategy Table (default first-hit patrol + bounded investigative leases for P25 NAC/RID, Wi-Fi SSID/RID, and mathematically honest TPMS), observer-only posture-colored Monitor Widget (zero buttons, no Quick Settings tile), Settings `Preferences`/`System` split + native Detection Log, by-reference declarative ontology (`kokoho_ontology.json` v3), Constitute-style reactive runtime plumbing, 4-layer `fossDebug` field-testing harness, and elimination of all audited spaghetti dimensions.*

---

## 1. Universal Architectural Units (Every Chunk Maps to Exactly One Unit)

Every file in both repositories belongs to exactly **one** of six universal architectural units, with strict one-way dependency arrows:

```mermaid
flowchart TB
    U1["1. Capture & Sensor Supervision\n(Android ScanForegroundService / Hub ADS-B Poller)\nDeclarative ScanStrategyTable + Pure ScanScheduler\nBLE, Wi-Fi, USB Monitor, RTL-SDR, GPS, ADS-B\n+ Automated SensorHealthSupervisor (self-healing, zero manual RF utilities)"]
    U2["2. Semantic Brain & By-Ref Ontology (crates/kokoho-graph)\nSINGLE OWNER OF TRUTH\nkokoho_ontology.json v3 (What, Who, Evidence Definitions, Field Slots)\nCanonicalEmitterRef, Fusion, Kinematics, ThreatLevel, SpatialResolution,\nCautionPolicy, Witness Reduction, OntologyRef Compilation"]
    U3["3. Reactive Runtime & Transport\nWeb: kokoho-runtime.worker.js (SharedWorker / Worker fallback)\nAndroid: KokohoRuntime (single service-backed CoroutineScope + StateFlow)\nOrthogonal Auth vs ECDH Transport, Single SSE Stream, ScopedSyncMatrix"]
    U4["4. Durable Projection Custody\nHub: Modular SRK-sealed SQLite store/ + versioned migrations\nAndroid: kokoho_v2.db + PriorityVault + 2 pref files (Trust, Settings)\nWeb: IndexedDB Projection Store (zero 20s poll re-fetches)"]
    U5["5. Dumb Definition-Driven Projections (Zero Business Logic)\nGeneric OntologyRef Renderer (~150 LOC per platform)\nAndroid: Monitor | Map | Search | Details | Wizard | Settings | Observer Widget\nWeb: /app PWA | /dashboard Portal | /guide (shared renderer, zero sector_map dup)"]
    U6["6. Proof & Release Harness\nGolden Cross-Language Vectors | 100%-Green Unfiltered Unit Suites\nBuild-Synced Canonical Assets | Hermetic Local E2E (Hub + Playwright + R8 DTO/JNI)"]

    U1 --> U2
    U2 --> U3
    U3 <--> U4
    U3 --> U5
    U6 -.->|"Verifies Every Boundary"| U2
    U6 -.->|"Verifies Every Boundary"| U3
    U6 -.->|"Verifies Every Boundary"| U5
```

### Non-Negotiable Boundary Invariants

1. **Ontology By-Reference, Rendered By Definition (Zero Imperative String Soup)**:
   - Stored and transmitted entities carry **typed `OntologyRef`s + observed structured slots** (e.g. `what_ref: "what:equipped_vehicle"`, `who_ref: "who:dhs_cbp"`, `evidence_refs: [{ ref: "evid:wifi_fleet_router", slots: { ssid: "...", vendor: "Cradlepoint", mac: "...", rssi_dbm: -62 } }]`), NEVER competing platform-specific prose strings.
   - `kokoho_ontology.json` (v3) is the **single definition** for human labels (`en`/`es`), field meaning (why flagged + common benign lookalikes), `primary_slots` (field-decisive facts like Wi-Fi SSID), `missing_slot_policy` (e.g. `"Hidden / not broadcast"`), and `technical_slots` (MAC, MHz, raw hex, RSSI tucked in secondary details).
   - Android, `/app`, and `/dashboard` each run one small generic ontology renderer against the compiled `OntologyRef`s - zero `if (facet.startsWith(...))` string builders in UI code.
2. **Automated Sensor Trust (Zero Manual Utility Crutches)**:
   - Scanning health is supervised automatically by `SensorHealthSupervisor` (`Healthy`, `Degraded(reason)`, `Throttled(reason)`, `Dropped(reason)` with automatic USB/BLE/SDR stall recovery), NOT delegated to users via 8 raw diagnostic utility screens.
3. **Transport Encryption != Seat Authority**:
   - Transport security (`PublicOptional` HTTPS vs `Seated` ECDH AEAD) is orthogonal to route authorization (`Public`, `Responder`, `Validator`, `Intelligence`, `Owner`).
4. **One Runtime Owner, Push-Driven Views (Constitute Parity)**:
   - Web: one `kokoho-runtime.worker.js` (`SharedWorker` on desktop; dedicated `Worker` + `BroadcastChannel` fallback on mobile browsers) + IndexedDB projection store per browser origin.
   - Android: one process-scoped `KokohoRuntime` owned by `ScanForegroundService` exposing `StateFlow<KokohoRuntimeState>` + `SharedFlow<KokohoEvent>` (replacing 18 ad-hoc scopes, 35 main-thread Handlers, 33 raw threads, and 1s UI polling).
5. **Single Canonical Assets (Zero Manual Copies)**:
   - `kokoho_ontology.json`, `kokoho_report_catalog.json`, and `kokoho_signatures.json` live in ONE canonical directory (`crates/kokoho-graph/data/`) and are copied/verified automatically by build scripts + checked byte-identical by the pre-release gate.
6. **One Unfiltered Green Gate Per Repo & 1,500 LOC Ceiling**:
   - `cargo test --workspace` and `./gradlew :app:testFossDebugUnitTest` MUST BOTH pass **100% unfiltered** (`0` failures, `0` skipped legacy tests).
   - No new feature code added to any file >1,500 LOC without extracting its target module first. Target module size: **250 - 900 LOC**.

---

## 2. By-Reference Declarative Ontology Model (`kokoho_ontology.json` v3)

### 2.1 Field-First Display Philosophy
Field users need to answer four questions in 2 seconds without decoding radio jargon:
1. **What is it?** (`what_ref` + make/model + plate/tail)
2. **Who / why flagged?** (`who_ref` + plain-language epistemic basis & common lookalikes)
3. **What immediate clues verify legitimacy right now?** (`primary_slots` declared per `evidence_node` - e.g. Wi-Fi **SSID** right next to router vendor, or explicit `"Hidden / not broadcast"` when absent!)
4. **What are the underlying technical IDs?** (`technical_slots` - MAC, OUI, hex, MHz, RSSI - always preserved and inspectable in a clean secondary section, never cluttering the primary field readout)

### 2.2 Declarative `evidence_nodes` Schema Example

| Evidence Ref | Human Label (`en`) | Primary Field Slots (Displayed First) | Missing-Slot Honesty | Secondary Technical Slots |
|---|---|---|---|---|
| `evid:wifi_fleet_router` | In-Vehicle Wi-Fi Router | `ssid` (Wi-Fi Name), `vendor` | `ssid`: `"Hidden / not broadcast"` | `mac`, `band`, `rssi_dbm` |
| `evid:ble_bodycam` | Body-Worn Camera | `manufacturer`, `device_name`, `proximity` | `device_name`: `"Unnamed beacon"` | `mac`, `company_id`, `rssi_dbm` |
| `evid:uas_remote_id` | Drone Broadcast | `make_model`, `drone_class`, `altitude_agl`, `operator_location` | `operator_location`: `"Not broadcast"` | `serial_id`, `mac` |
| `evid:adsb_transponder` | Aircraft Transponder | `tail_registration`, `make_model`, `registered_owner`, `flight_behavior`, `altitude_msl` | `tail_registration`: `"Obscured / PIA"` | `icao_hex`, `squawk`, `speed_kt` |
| `evid:rf_p25_channel` | Tactical Radio | `channel_label`, `p25_verification` (`NAC Verified` vs `Carrier Only`) | `p25_verification`: `"Unverified carrier"` | `freq_mhz`, `nac_hex`, `snr_db` |
| `evid:tpms_chassis` | Tire Sensor (Make Hint) | `vehicle_make`, `corroboration_note` (`"Supports vehicle make; never alerts alone"`) | - | `sensor_id`, `freq_mhz` |
| `evid:witness_report` | Field Report | `confirmed_agency`, `subject_summary`, `plate_or_id`, `notes` | - | `report_id`, `updated_at` |

**End-to-End Slot Preservation Contract**: Because `evid:wifi_fleet_router` explicitly declares `ssid` as a primary slot, automated tests assert that any captured Wi-Fi SSID survives intact across `Capture -> kokoho-graph -> /v1/room/ingest -> Hub store -> /v1/details -> Android & Web UI` (never silently dropped!).

### 2.3 Declarative Flight Phase & Elevation-Aware Hover Model (Single-Source in `kokoho-graph`)
Replaces duplicated stateless imperative checks (`gs < 15 kt && alt < 3_500 ft MSL` in both `adsb_poller.rs` and `PoliceAircraft.kt`, which silently discarded helicopters hovering below ~850 ft AGL over Tucson's ~2,643 ft MSL elevation and broke at higher-elevation cities like Nogales/Sierra Vista):
- **Declarative Airframe Envelopes** (`crates/kokoho-graph/data/`): `ROTORCRAFT` (`min_flight_gs_kt = 0`, hover-capable), `FIXED_WING` (`min_flight_gs_kt = 35`, cannot hover), and `UNKNOWN`.
- **Elevation & Airfield Apron Table**: Lightweight regional elevation + known airfield/helipad ramp table (TUS, DMA, RYN, AVQ, FHU, OLS, PHX, DVT, FFZ, etc.) to compute `alt_agl_ft` and ramp proximity without hardcoded MSL floors.
- **Stateful `FlightPhase` Reducer** (one Rust reducer feeding Hub `adsb_poller.rs` and Android `PoliceAircraft.kt`):
  - `GROUNDED`: `alt_baro == "ground"` OR fixed-wing `gs < 25 kt` near field elevation OR rotorcraft stationary inside a known airfield/helipad apron at `< 120 ft AGL` with no active airborne track.
  - `HOVERING` (elevated surveillance interest, never discarded): rotorcraft with `gs < 20 kt` AND (`alt_agl >= 150 ft` OR `> 400 m` from any known apron OR transitioned from an airborne track).
  - `ORBITING` / `COMB_GRID` / `LOW_PASS` / `TRANSIT`: drives `evid:adsb_transponder` primary slot `flight_behavior` identically across Android, `/app`, and `/dashboard`.

---

## 3. Declarative Scan Strategy Table (Unit 1: Policy-as-Data, Dumb Radio Drivers)

Replaces ~30 scattered timing constants, ad-hoc imperative callbacks (`shouldQueue806VerifyDwell`, `shouldPriorityIdentifyP25`, `shouldOpportunisticTpmsProbe`, `ADSB_CPR_HOLD_EXTEND_MS`), and duplicated per-driver USB Wi-Fi hop loops with **one declarative `ScanStrategyTable` + one pure deterministic `ScanScheduler` state machine**:

`nextCommand = ScanScheduler.step(strategyTable, activeLeases, sensorHealth, kinematicState, nowMs)`

Every hardware driver (`SdrRadio`, `Rtl8814auMonitor`, `Rtl8822buMonitor`, `Ar9271Monitor`, etc.) becomes a dumb executor that runs `Tune(target, dwellMs, decoderMode)`, flushes cleanly on slice boundaries (preventing USB bulk-RX retune stalls, fixing `iss-1796175246546-a0ba58`), and reports observations + health back to Unit 1.

### 3.1 Tier A - Default Patrol Schedule (First-Hit & Intermittent Signals First)
- **RTL-SDR Default Patrol**:
  - **Tier 1 (Tight Revisit SLA - Intermittent Mobile Bursts)**: `799-815 MHz` mobile uplinks (revisit target `<= 1.5-2.5s`), `162-174 MHz` DHS/federal VHF, `406-420 MHz` federal UHF.
  - **Tier 2 (Regional Public Safety)**: `769-775 MHz` / local tactical bands at lower weight.
  - **Conditional Baseline**: `1090 MHz ADS-B` runs on a light patrol slot ONLY when Hub ADS-B SSE feed is offline/stale (`>30s`) - never burning 50% of SDR duty cycle duplicating live Hub feeds.
  - **Context-Aware TPMS Watchlist Patrol**: `0 ms` when stationary (tire sensors sleep 30-60 min when parked) or when no verified agent TPMS watchlist exists. When rolling (`>10 mph`) AND verified agent TPMS IDs exist in the Hub, runs a weighted moving patrol slot (`3-4s` every `15-20s`, weighted toward known local fleet bands like `433.92 MHz`). If a **2nd RTL-SDR** is attached, the Strategy Table automatically splits roles: SDR #1 runs continuous tactical patrol (`799-815 / VHF / UHF`) while SDR #2 continuously alternates `433.92 / 315 MHz` (50% duty cycle per band). **BLE TPMS** (`Tpms.decodeBle`) stays continuous at `0%` SDR cost.
  - **Zero Baseline Airtime**: `PAGER`, `WEATHER_HZ`, keyfob `FINDER_CENTERS`, and idle `P25` control-channel camping get `0 ms`.
- **USB Wi-Fi Default Patrol** (single table shared across all monitor drivers, fixing `iss-1796175245350-6514fa`):
  - Strictly **US-legal channels** (`1, 6, 11` weighted 3:1 to 4:1 over non-primary 2.4 GHz; active 5 GHz UNII-1/UNII-3; zero ch 12/13; fast `150-250 ms` first-hit dwell). Channel 6 receives high baseline weight for FAA Wi-Fi Beacon/NAN Remote ID (`2437 MHz`).
- **Onboard Wi-Fi / BLE Patrol**:
  - Motion/speed-weighted scan cadence respecting Android Wi-Fi throttle budget; passive BLE 4/5 RID + `NanRemoteId` stay continuous at zero SDR cost.

### 3.2 Tier B - Investigative Follow-Up Plans (Bounded, Priority-Ranked Leases)
Triggered by typed **Cues** from `kokoho-graph` / sensors. Every lease declares hard `max_duration_ms`, per-slot `cooldown_ms`, and `exit_early_when` so patrol can never be starved:

| Trigger Cue | Investigative Plan | Max TTL / Cooldown | Early Exit Condition |
|---|---|---|---|
| `UplinkBurstCue(806-815 MHz, >=28 dB)` | Narrowband P25/TDMA verify on exact peak Hz (NAC + Talkgroup + 24-bit Unit RID) | `1.5s` / `12s` | Decoded P25 NAC / Unit RID or TDMA sync |
| `VhfUhfPriorityBurstCue(162-174 / 406-420 MHz)` | Narrowband P25 NAC / Unit RID identify on exact Hz | `0.8s` / `10s` | Decoded P25 NAC / Unit RID |
| `WifiTargetWithoutSsidCue(mac, ch)` | Micro-park USB Wi-Fi on `ch` | `2.5s` / `30s` | Beacon/ProbeResp **SSID** captured |
| `DroneRidFrameCue(ch=6)` | Hold USB Wi-Fi on Ch 6 (`2437 MHz`) to catch 0.33 Hz Basic ID serial + operator location | `3.5s` / `20s` | Basic ID + Location decoded |
| `CorroboratedVehicleCue` (Fleet Router / BWC / Watchlist while rolling) | **Pulsed TPMS harvest**: `4s` 433.92 -> `2s` fast `799-815 MHz` check -> `4s` 315 MHz loop (jumps wheel capture probability from ~12% to ~70-90% without going blind on uplinks) | `40s` total / `120s` | `>= 2` co-moving non-own wheel IDs locked |
| `UnlocatedAdsbTargetCue` (offline local ADS-B only) | Brief 1090 MHz Even/Odd CPR pair hold | `1.8s` / `30s` | CPR position resolved |

---

## 4. Equivalent Constitute-Style Reactive Plumbing Across Platforms

Mirrored from Constitute's `runtime.worker.js` + `runtime-projection-store.js`:

| Architectural Role | Web (`/app` & `/dashboard`) | Android (Native Service-Backed) |
|---|---|---|
| **Runtime Owner** | `kokoho-runtime.worker.js` (`SharedWorker` on desktop; transparent dedicated `Worker` + `BroadcastChannel` fallback on mobile browsers) | `KokohoRuntime` (single structured `CoroutineScope` owned by `ScanForegroundService`) |
| **Live Ingress** | **One** shared `/v1/stream` SSE + ECDH session + incremental `/v1/trends` cursor per origin | **One** shared `/v1/stream` SSE + onboard BLE/Wi-Fi + USB Wi-Fi/BT + RTL-SDR + GPS streams |
| **Projection Store** | Keyed in-memory map + IndexedDB (`kokoho_projection_v1`); applies typed SSE deltas in `<1 ms` with zero `20s` poll re-fetches | `KokohoDatabaseV2` (`kokoho_v2.db`) + `PriorityVault` fed by `KokohoGraphBridge` (JNI) |
| **Reactive Bus** | Typed `MessagePort` / `BroadcastChannel` protocol (`SUBSCRIBE`, `SNAPSHOT`, `DELTA`, `INTENT`, `HEALTH`) | Hot `StateFlow<KokohoRuntimeState>` (`postureFlow`, `entitiesFlow`, `flightsFlow`, `panicsFlow`, `sensorHealthFlow`, `shareStateFlow`) + `SharedFlow<KokohoEvent>` |
| **View Consumers** | `/app` and `/dashboard` tabs hold zero `EventSource`, zero `setInterval` polls, and use safe DOM templating (replacing `118` raw `innerHTML` sinks) | `MainActivity`, `MapFragment`, `DeviceDetailActivity`, `KokohoAlertDriver`, and observer-only `StatusWidget` collect `StateFlow` slices with zero 1s polling |

---

## 5. Target Product Surface & Spaghetti Elimination Matrix

### 5.1 Core Surfaces (KEEP & HARDEN)
- **Android Activities (4 total, down from 21)**:
  1. `MainActivity` - Hosts `Monitor | Map | Search` tabs, Filter sheet (sole owner of **Caution Level** + Radius + Agency/Window/Military), Navigation Menu (`Monitor`, `Map`, `Search`, `Authorize Web Session`, `Back-sync`, `Settings` - **zero Utilities submenu**), and Share pill.
  2. `DeviceDetailActivity` - Generic ontology-by-ref renderer + mini-map + witness card + `KokohoReportWizard` modal + panic modal.
  3. `SettingsActivity` - Cleanly organized (Caution Level removed):
     - **Privacy & Sharing**: Allow Sharing, Seat/Enrollment status.
     - **Preferences**: Theme, Language, Units, Screen Awake, Audio/Vibration Alerts.
     - **System**: Background Scanning & Battery Exemption, **Sensor Health Summary** (automated BLE/Wi-Fi/USB/SDR/GPS posture), **Detection Log** (native `KokohoDatabaseV2`-backed viewer tapping straight into `DeviceDetailActivity`), Export Diagnostic & Crash Logs, OTA Updates, Clear Cache, Version/Build info.
  4. `UsbAttachActivity` - Silent USB OTG attach trampoline for external Wi-Fi / BT / RTL-SDR hardware.
- **Observer-Only Home Screen Widget (`StatusWidget`)**:
  - Full posture-colored card background (`Green` / `Yellow` / `Orange` / `Red` / `Slate`) reflecting live Monitor state.
  - Headline = current Monitor state; subtitle below = threat count / closest threat details.
  - **Zero buttons** - strictly observer-only; tapping opens Kokoho.
- **Headless Sensing**: Onboard BLE/Wi-Fi + NAN Remote ID, `usb/` (monitor-mode Wi-Fi + USB BT + USB SDR), `sdr/` (headless sweep, P25 verification, ADS-B, TPMS), `PoliceAircraft` ADS-B.
- **Web Surfaces**: `/app` PWA, `/dashboard` Portal, `/guide`, `/issues` (retire duplicate `sector_map.html` once absorbed into shared map module).

### 5.2 Everything to Trim & Consolidate

| Spaghetti Dimension / Baggage | Current State (Proven) | Target Clean State |
|---|---|---|
| **Utilities Submenu & 8 Utility Activities** | `Waterfall`, `AntennaCheck`, `Aircraft`, `WifiAnalyzer`, `Gnss`, `P25`, `Pager`, `DetectionLog` | **Deleted**; replaced by automated `SensorHealthSupervisor` + native `Detection Log` in `Settings -> System`. |
| **Unsupported Upstream Subsystems** | `car/` (2.5k), `nav/` (2.7k), `link/` (3.3k), `esp/` (2.3k), `alpr/` (1.5k), Waze/WiGLE/OpenCellID (3.5k), `probes/`/`whitelist/`/`ouilist/`/`history/`/`data/` legacy stores (2.5k), `ScanTileService`, `ThemeMakerActivity`, `ThreatBubble`, `FloatingMap` | **Deleted** (~28k - 35k LOC main + ~8k - 10k LOC tests removed). |
| **Heavy Unused Gradle Dependencies** | `androidx.room` (+ KSP), `osmdroid`, `androidx.car.app`, `androidx.media`, `protobuf-javalite` (+ `protoc`), `swiperefreshlayout` | **Deleted** from `app/build.gradle.kts` (faster builds, smaller APK, contract-compliant). |
| **Dead APK Assets** | `az_cells.tsv.gz`, 12 legacy country `.json` radio files, `fast_pair.tsv`, `bt_appearance.tsv` | **Deleted**; remaining 3 shared JSON catalogs synced automatically from `crates/kokoho-graph/data/`. |
| **SharedPreferences Sprawl** | `25` separate XML files | **Consolidated to 2** (`kokoho_trust_prefs` for secrets/seat + `kokoho_settings_prefs` for user prefs/filters); all operational state in `kokoho_v2.db`. |
| **Global Singleton & Concurrency Soup** | `213` Kotlin `object` singletons; `18` `CoroutineScope`s, `35` `Handler`s, `33` raw threads | Owned runtime graph under `KokohoRuntime` with explicit lifecycle/constructor injection (cleanly resettable in tests). |
| **`reconsider_v2` Hardcoded Patch Sprawl** | `2,461 LOC` single function with `33` hardcoded incident UUIDs/tails | Versioned one-time DB migrations for historical cleanups + clean ontology-driven `reconsider` pass (~300 LOC). |
| **Four Code Monoliths** | `store.rs` (29k), `web.rs` (15.7k), `hub_portal.html` (12.6k), `KokohoPostureEngine.kt` (10.8k) + `KokohoSignatures.kt` (5.8k) | Modular domain packages (`250 - 900 LOC` per file; hard 1,500 LOC ceiling) + safe DOM builders replacing `118` raw `innerHTML` sinks. |

---

## 6. Debug-Only Field Testing & 4-Layer Verification Harness

All Slices 1 through 6 target **`fossDebug` (`org.tucsoncommunity.kokoho.debug`)** and **`kokoho-next.tucsoncommunity.online`** ONLY. Production (`org.tucsoncommunity.kokoho` v1.4.2 + `kokoho.tucsoncommunity.online` v0.4.2) stays completely untouched until Slice 7 promotion.

1. **Layer 1 - Branch & Package Isolation**:
   - Work happens on a dedicated `next` branch in both repos (`main` stays pinned to live prod).
   - `fossDebug` already builds with `applicationIdSuffix = ".debug"`, `DEFAULT_HUB_URL = "https://kokoho-next.tucsoncommunity.online"`, and `UPDATE_MANIFEST_PATH = "/v1/update/next"`. It installs **side-by-side** next to production `v1.4.2` with its own database, preferences, and seat state.
   - *USB OTG note*: Only one app can claim a plugged-in USB SDR or USB Wi-Fi adapter at a time. When field-driving `fossDebug` with external USB hardware, stop scanning in prod `v1.4.2` so `fossDebug` owns the USB interface cleanly (no uninstall needed).
2. **Layer 2 - Local Hermetic Pre-Deploy Gate (`scripts/verify_release_gate.ps1`)**:
   - Runs locally in `<2.5 min` before ANY APK goes to the phone or VPS:
     - Byte-identical canonical JSON asset check (`crates/kokoho-graph/data/` == Hub == Android).
     - `cargo test --workspace` + deterministic field replay scorecards (`replay_scorecard` + `field_20261129_replay`) proving zero detection/attribution regressions on real recorded drives.
     - `./gradlew :app:testFossDebugUnitTest` **100% unfiltered** (`0` failed, `0` skipped) including deterministic `ScanScheduler` timeline SLA tests and Robolectric UI tests.
     - Cross-language golden JSON vector tests (Rust <-> Kotlin <-> JS).
     - Ephemeral local `kokoho-hub` + Playwright E2E against `/app` & `/dashboard` (`0` console errors, 1 shared `/v1/stream`).
     - **R8 Release-Parity Check**: Compile a minified `fossQa` build (`.debug` appId + `isMinifyEnabled = true` + `proguard-rules.pro`) + automated DTO/JNI reflection round-trip test so release-only ProGuard stripping bugs are caught on Day 1, never on release day.
3. **Layer 3 - `fossDebug` Field-Drive Proof Telemetry (Debug-Only, Stripped in Release)**:
   - Behind `BuildConfig.DEBUG`, `ScanScheduler` and `SensorHealthSupervisor` emit compact structured counters into the diagnostic export & `adb logcat`: actual `799-815 MHz` revisit p50/p95 ms, lease fire/early-exit counts, Wi-Fi SSID capture rate before/after micro-park, TPMS burst/decode yield, and USB/BLE stall recoveries. After a real drive on `fossDebug`, we pull quantitative evidence directly from the phone rather than eyeballing.
4. **Layer 4 - Slice 7 Controlled Promotion**:
   - Only after Slices 1-6 pass Layers 2 & 3 (and real `fossDebug` field drives) do we refresh `kokoho-next` from a clean prod mirror, soak `fossQa` (R8-minified) on-device, and atomically cut prod Hub + `fossRelease` OTA.

---

## 7. Phased Debug-First Execution Plan (7 Coherent Slices)

Every slice is developed, tested, and verified on **`fossDebug`** (local hermetic harness + `kokoho-next` + USB phone) BEFORE any production `fossRelease` cut:

```mermaid
flowchart LR
    P0["Phase 0\nCodify Rules in\nCONTRACT.md"] --> P1["Slice 1 (Debug)\nTrim All Baggage,\nUtilities & Dead Deps\n-> 100% Green Gradle"]
    P1 --> P2["Slice 2 (Local)\nHermetic Gate Script +\nGolden Vectors +\nAsset Sync + R8 QA"]
    P2 --> P3["Slice 3 (Debug)\nObserver Widget +\nSettings/Log +\nSensorHealth +\nScanStrategyTable"]
    P3 --> P4["Slice 4 (Debug/Next)\nConstitute Reactive\nPlumbing (SharedWorker\n+ Android StateFlow)"]
    P4 --> P5["Slice 5 (Core)\nOntology v3 By-Ref\n(SSID/Field-First) +\nGeneric Renderer"]
    P5 --> P6["Slice 6 (Structure)\nSplit 4 Monoliths +\nCollapse Prefs/Objects\n& Clean reconsider"]
    P6 --> P7["Slice 7 (Release)\nReset kokoho-next\nMirror + R8 QA Soak\n-> Prod Cut"]
```

### Concrete Deliverables & Exit Gates

| Slice | Deliverables | Exit Gate (Must Pass Before Moving On) |
|---|---|---|
| **Phase 0: Contract Codification** | Append the 6 invariants (Unfiltered Green Gate, By-Ref Ontology, Transport != Authority, R8 Release Parity, 1,500 LOC Ceiling, Hermetic-First Proof) into `CONTRACT.md` and `.agents/skills/kokoho-ops/SKILL.md`. | Contract updated and clean. |
| **Slice 1 (`fossDebug`): Full Baggage, Utilities & Dependency Trim** | Delete `car/`, `nav/`, `link/`, `esp/`, `alpr/`, Waze/WiGLE/OpenCellID, legacy `data/`/`probes/`/`whitelist/`/`ouilist/`/`history/`, all 8 Utilities Activities + `Utilities` submenu, `ScanTileService`, `ThemeMakerActivity`, `ThreatBubble`, `FloatingMap`, dead APK assets (`az_cells.tsv.gz`, 12 country `.json`s). Remove Room/KSP, `osmdroid`, `car.app`, `media`, `protobuf-javalite`/`protoc`, `swiperefreshlayout`. | `./gradlew :app:testFossDebugUnitTest` passes **100% unfiltered** (`0` failed, `0` skipped); `fossDebug` installs & smoke-tests cleanly on USB phone (`0` crashes). |
| **Slice 2 (Local): Hermetic Pre-Release Gate & Canonical Asset Sync** | Add `scripts/sync_canonical_data.ps1` (single source `crates/kokoho-graph/data/` -> Hub + Android) and `scripts/verify_release_gate.ps1`: (1) byte-identical asset check; (2) Rust `kokoho-graph` + replay scorecards + `kokoho-hub` tests; (3) unfiltered Gradle tests; (4) cross-language golden JSON vectors (Caution, Naming, Witness, Spatial, RouteAuth); (5) ephemeral local `kokoho-hub` + Playwright `/app` & `/dashboard` E2E (`0` console errors); (6) `fossQa` R8-minified DTO/JNI round-trip check. | Single local command exits `0` in `<2.5 min` with zero VPS dependency; intentional ProGuard or auth regression fails red. |
| **Slice 3 (`fossDebug`): Observer Widget, Settings/Log, Sensor Health & Scan Strategy Table** | (1) Upgrade `StatusWidget` to full posture-color background + headline + threat details subtitle (**observer-only, zero buttons**); (2) Remove `Caution Level` from `SettingsActivity`; (3) Split tail into **Preferences** and **System**; (4) Add native `KokohoDatabaseV2`-backed **Detection Log** inside `Settings -> System` tapping straight into `DeviceDetailActivity`; (5) Add `SensorHealthSupervisor` (automated BLE/Wi-Fi/USB/SDR/GPS health + stall auto-recovery + live summary in `Settings -> System`); (6) Implement declarative `ScanStrategyTable` + pure `ScanScheduler` (US-only weighted USB Wi-Fi patrol + Ch 6 RID hold + SSID micro-park, `799-815 MHz` tight revisit + P25 NAC/RID verify lease, pulsed TPMS harvest + moving watchlist + dual-SDR split + serialized retunes fixing `iss-1796175245350-6514fa` & `iss-1796175246546-a0ba58`, plus `BuildConfig.DEBUG` scheduler telemetry counters). | Deterministic `ScanScheduler` timeline tests + Robolectric tests green; live USB `fossDebug` field test verifies widget, Settings/Log, sensor health, and telemetry counters. |
| **Slice 4 (`fossDebug` + `kokoho-next`): Constitute-Style Reactive Plumbing** | **Web**: `kokoho-runtime.worker.js` (`SharedWorker` + dedicated `Worker`/`BroadcastChannel` fallback) + IndexedDB projection store owning the single `/v1/stream` SSE for `/app` and `/dashboard` (deleting per-tab `EventSource` and `20s` polls). **Android**: Service-backed `KokohoRuntime` (`StateFlow`/`SharedFlow`) driving `MainActivity`, `MapFragment`, `KokohoViews`, `StatusWidget`, and `KokohoAlertDriver` (deleting the 1s poll loop and ad-hoc scopes/handlers). | Playwright multi-tab E2E proves 1 shared `/v1/stream` and `<250 ms` SSE-to-DOM updates; Android `fossDebug` live on USB phone with instant Monitor/Map/Widget reactivity. |
| **Slice 5 (Core): By-Reference Ontology v3, Generic Renderer & Declarative Flight Phase** | Upgrade `kokoho_ontology.json` to v3 with `evidence_nodes` (`label_en/es`, `field_meaning_en/es`, `primary_slots`, `missing_slot_policy`, `technical_slots`), move `witness.rs`, `card.rs`, and the declarative `FlightPhase` + airframe-envelope + AGL hover reducer into `crates/kokoho-graph` (replacing duplicated `gs < 15 && alt < 3_500` checks in `adsb_poller.rs` and `PoliceAircraft.kt`), guarantee end-to-end Wi-Fi `ssid` preservation (`"Hidden / not broadcast"` when absent), rebuild JNI, and replace imperative `describeEvidenceOntologically` / fallback card builders with a ~150 LOC generic ontology renderer on Android, `/app`, and `/dashboard`. | Replay scorecards show 0 regressions; end-to-end Wi-Fi SSID, Matrice 30T, and Tucson/Sierra Vista hovering-helicopter vs parked-ramp golden tests pass identically on Rust, Android, and Web; Slice 2 gate 100% green. |
| **Slice 6 (Structure): Break Up Monoliths & Consolidate State** | Split `store.rs` -> `store/*.rs` (extracting historical one-offs into versioned migrations so `reconsider.rs` is clean ~300 LOC), `web.rs` -> `web/*.rs` (declarative `RoutePolicy`), `hub_portal.html` -> `static/portal/*` (safe DOM templating, retiring `sector_map.html` duplication), Android `posture/` -> `capture/`, `graph/`, `sync/`, `storage/`, `runtime/`, and consolidate `25` `SharedPreferences` files down to `2` (`kokoho_trust_prefs` + `kokoho_settings_prefs`). | Behavior-identical; Slice 2 gate 100% green; no core source file >1,500 LOC. |
| **Slice 7 (Staging -> Prod): Disposable `kokoho-next` Mirror + R8 QA -> Release** | Retire the 955 MB divergent `kokoho-next-v2.sqlite3`, replace with a repeatable prod-mirror staging refresh script, soak R8-minified `fossQa` against mirrored `kokoho-next`, then atomically promote verified immutable SHA to prod Hub + `fossRelease` OTA. | Full Slice 2 gate + `kokoho-next` soak + `fossRelease` R8 on-device smoke (`0` crashes) + `auxnet-maintenance inspect` clean. |
