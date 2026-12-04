# Kokoho Engineering & Operational Contract

## 1. Identity & Repository Ownership

Kokoho spans three tightly coupled components with one shared semantic brain:

- **Shared Graph & Ontology Core**: `C:\projects\TCO-guests\kokoho-hub\crates\kokoho-graph` (Rust). Single source of truth for ontology (`kokoho_ontology.json`), emitter normalization, encounter tracking, kinematics, `SpatialResolution`, `ThreatLevel`, and `CautionPolicy`.
- **Kokoho Hub**: `C:\projects\TCO-guests\kokoho-hub` (Rust/Axum + SQLite SRK-sealed store + `/app` & `/dashboard` & `/guide`). Private Gitolite remote `gitolite3@15.204.80.63:kokoho/hub`.
  - Production (`main`): `https://kokoho.tucsoncommunity.online` (`127.0.0.1:18085`, `tucsoncommunity-kokoho-hub.service`, `/srv/tucsoncommunity/kokoho/hub/current`, `kokoho.sqlite3`). Untouched unless explicitly releasing to production.
  - Staging (`next/v*`): `https://kokoho-next.tucsoncommunity.online` (`127.0.0.1:18086`, `tucsoncommunity-kokoho-hub-next.service`, `/srv/tucsoncommunity/kokoho/hub/next`, `kokoho-next-v2.sqlite3`).
- **Kokoho Android**: `C:\projects\Kokoho` (Kotlin + JNI `libkokoho_graph.so` + MapLibre). Staging work lives on `next/v*` locally (do not push staging branches to public GitHub unless explicitly requested).

Host authority, identities, permissions, routes, immutable releases, backups, and proof belong to Tucson Community Online (`C:\projects\tucsoncommunity.online\CONTRACT.md`, `auxnet.json`) under Auxnet (`C:\projects\auxnet\skills\manage-auxnet\SKILL.md`).

## 2. Five Highest-Order Primitives (Non-Negotiable Invariants)

1. **`CanonicalEmitterRef`**:
   - Kit facets use lowercase single subkinds (`hw:kit:printer:`, `hw:kit:bwc:`, `hw:kit:radio:`, `hw:kit:mdt:`, `hw:kit:acc:`, `hw:kit:tpms:`). Normalization is idempotent (zero doubled prefixes, zero bare duplicate MACs alongside `hw:mac:`).
   - Ephemeral telemetry (`uas:alt_ft_agl:*`, `uas:alt_m_agl:*`, `uas:op:*`, `uas:hdg:*`, `air:alt_ft_msl:*`, `air:hdg:*`) is NEVER cataloged as persistent emitter identity in `evidence_catalog`, `location_sightings`, or entity facet sets.
2. **`AttentionEncounter` / `EncounterWindowRef`**:
   - Hub `UUIDv7` is a store-local index ID, NEVER cross-node identity.
   - Hub echoes of local sightings are dropped; overlapping peer detections absorb strictly as `PeerWindowCorroboration` (`0` self-echo clone entities).
3. **Orthogonal Reduced Posture (Reduced Once in `kokoho-graph`, Dumb Projections Elsewhere)**:
   - `ThreatLevel` (`1..=5`: `VERY_LOW`, `LOW`, `MEDIUM`, `HIGH`, `VERY_HIGH`).
   - `SpatialResolution` (`OBSERVER_RING`, `SHIFTED_AREA`, `PINPOINT`). `OBSERVER_RING` MUST render as a translucent puckless ring across Android (`RfMap.kt`), `/app` (`static/app.js`), and Portal (`static/hub_portal.html`) with zero center puck at any zoom. Protocol-GPS sources (`adsb:*`, `witness:*`, `loc:*`, RemoteID `uas:*`) resolve to `PINPOINT`.
   - `CautionPolicy` (`Casual`, `Attentive`, `Paranoid`, global default radius `1.5 mi / 2,414 m`): pure function identical across Rust (`caution.rs`), Kotlin (`CautionPolicy.kt`), and JS (`static/app.js`), verified against golden vectors. `Casual` alerts ONLY on confirmed reports (`threat_level == 5`) within radius while quietly showing `MEDIUM+` (`3..5`) on the map.
4. **`ScopedSyncMatrix` & Public Plates**:
   - Server-side `min_threat` filtering before serialization on `/v1/stream`, `/v1/checkin`, `/v1/state`, and `/v1/trends`, paired with persisted `server_time_ms` incremental cursors.
   - `/v1/sync/p1-plates` and `/v1/sync/tier/1` are public (`EnvelopeMode::PublicOptional`); `Monitor | Map | Search` and `/app` `Search` work without an invite.
5. **Single-Custody Android `kokoho_v2.db`**:
   - Zero legacy Room (`AppDatabase`, `androidx.room`, `TripRecorder`, `TripsActivity`, `SnapshotActivity`, `HistoryActivity`, `DeviceHistoryActivity`) in `app/src/main`.
   - `stationary_clutter` hydrates `FixedRouter` on startup; `location_sightings` writes are throttled (`60 s` / `50 m`) with a `2,500`-row RAM cap; `MapSurfaceLease` tears down MapLibre surfaces deterministically before finalizers can ANR.
6. **Architectural Discipline & Proof Invariants (`v0.5 / v1.5` Target Architecture)**:
   - **One Unfiltered Green Gate Per Repo**: `cargo test --workspace` and `./gradlew :app:testFossDebugUnitTest` MUST pass 100% unfiltered (`0` failures, `0` skipped legacy tests). Never pass `--tests <subset>` to hide broken legacy tests.
   - **By-Reference Declarative Ontology (`kokoho_ontology.json` v3)**: Stored/transmitted facts carry typed `OntologyRef`s + structured observed slots (with explicit `primary_slots`, `missing_slot_policy`, and `technical_slots`), rendered generically by definition across Android, `/app`, and `/dashboard` (zero competing imperative UI string builders).
   - **Transport Encryption != Seat Authority**: Transport mode (`PublicOptional` HTTPS vs `Seated` ECDH AEAD) is orthogonal to route authorization (`Public`, `Responder`, `Validator`, `Intelligence`, `Owner`).
   - **Declarative Scan Strategy Table & Automated Sensor Health**: Radio scheduling (`RTL-SDR`, `USB Wi-Fi`, onboard Wi-Fi/BLE) is driven by a single declarative `ScanStrategyTable` + pure testable `ScanScheduler` (no manual Utilities diagnostic screens; automated `SensorHealthSupervisor` owns sensor trust and stall recovery).
   - **Single Canonical Assets**: Shared JSON catalogs (`kokoho_ontology.json`, `kokoho_report_catalog.json`, `kokoho_signatures.json`) live in ONE canonical directory (`crates/kokoho-graph/data/`), synced automatically and verified byte-identical before any build or deploy.
   - **R8 Release Parity & 1,500 LOC Ceiling**: Every slice passes a minified `fossQa` R8 DTO/JNI parity check locally before release, and no new feature code is added to any file `> 1,500 LOC` without extracting its target module first.

## 3. UI, Sensor & Copy Invariants

- **VPN Notice**: Exact copy `"VPN needed for elevated features"` (Spanish: `"Se requiere VPN para funciones elevadas"`), shown strictly to elevated roles (`VALIDATOR`, `MANAGER`, `ADMIN`, `DEV`, `INTELLIGENCE`, `OWNER`) on local-metro IP; hidden for unseated and `RESPONDER`-only users.
- **Header Sensor Status & USB Audio**: `"Onboard scanning"` | `"USB scanning"` | red `"USB Dropped!"` (`#FF5252` held `10 s`, then `"Onboard scanning"`), removing `"Monitoring · Local private"` / `"Sharing live"`, with synthesized plug-in and unplugged cues.
- **Sensor Resilience**: `BulkRx` `6 s` stall auto-reset / `8 s` drop escalation, `4:1` patrol Wi-Fi hop schedule, `18 s` moving (`30 s` stationary) BLE stall watchdog, `1.5 s` narrowband P25/TDMA verification dwell on `>= 28 dB` `806-815 MHz` bursts.
- **Copy & Privacy Hygiene**: Plain `"Spanish"` (never `"Sonoran Spanish"`), zero em-dashes (`\u2014`) or en-dashes (`\u2013`), `"PCSD"` short form, and never print ADB serials, personal device models, VPN vendor names, or raw tokens.

## 4. Standard Engineering & Release Processes

1. **Quantitative Replay Gate**:
   - Run `cargo test --release --workspace` (including `replay_scorecard`, `field_20261129_replay`, `slice1_recovery_gates`, `benchmark_20261124_harness`, `nov26_playback_validation`) and `node tests/js/caution_policy.test.mjs` in `C:\projects\TCO-guests\kokoho-hub`.
   - Compare Prior vs New across every recorded corpus (`11/24`, `11/22-23` holdout, `11/25`, `11/26`, `11/29`, and future drives). Zero regressions allowed.
2. **Android Native JNI + Unit Tests + Debug APK**:
   - Cross-compile `libkokoho_graph.so` (`arm64-v8a`, `armeabi-v7a`, `x86_64`) and host JVM DLL via `C:\projects\Kokoho\scripts\build_kokoho_graph_jni.ps1`.
   - Run Gradle unit tests (`JAVA_HOME='C:\Program Files\Java\jdk-23'`, `ANDROID_HOME='C:\Users\Kylec\AppData\Local\Android\Sdk'`) and bump `baseVersionCode` + `nextIteration` in `app/build.gradle.kts` before `:app:assembleFossDebug`.
   - Install via `adb install -r`. When Hub data was scrubbed or schema/attribution changed, also run the selective cache purge (`am force-stop`, `rm -f databases/kokoho_v2.db* shared_prefs/kokoho_landed_air.xml`, relaunch) to preserve auth/trust/locale while forcing a clean resync.
3. **Tucson Community Online Staging (`kokoho-next`) Deployment (Auxnet Immutable Release)**:
   - Commit on `next/v*` in `C:\projects\TCO-guests\kokoho-hub` and push to Gitolite `origin` (`kokoho/hub`). Never touch `main`.
   - Create a brand-new immutable release checkout `/srv/tucsoncommunity/kokoho/hub/releases/<40-char-SHA>` from `/var/lib/gitolite3/repositories/kokoho/hub.git` (`root:tc-kokoho`, `0750`). Never mutate an existing release directory in place.
   - Build inside that release with `cargo build --release --locked --bin kokoho-hub`; set `0750` `root:tc-kokoho` and SELinux `chcon -t bin_t` on the binary and `chcon -R -t usr_t` on `static/`.
   - Stop `tucsoncommunity-kokoho-hub-next.service`, stream a compressed backup of `kokoho-next-v2.sqlite3` off-host and DPAPI-seal it to `C:\projects\tucsoncommunity.online\.state\backups\` (zero ad-hoc backup files left on VPS).
   - Run `reconsider-v2` against `kokoho-next-v2.sqlite3` with `--srk-file /etc/tucsoncommunity/credentials/tc-kokoho-hub-srk-v1`, restore `0600 tc-kokoho-hub:root` on `kokoho-next-v2.sqlite3*`.
   - Stage `kokoho-next-debug.apk` and `next.json` (`0600 tc-kokoho-hub:root`) under `/var/lib/tucsoncommunity/kokoho/hub/next/` (leaving production `releases/latest.json` and `releases/kokoho-latest.apk` untouched).
   - Atomically switch `/srv/tucsoncommunity/kokoho/hub/next` -> `/srv/tucsoncommunity/kokoho/hub/releases/<40-char-SHA>`, start `tucsoncommunity-kokoho-hub-next.service`, and verify `NoNewPrivs: 1` and `VmLck: 4 kB`.
   - Execute positive + negative external HTTPS proof (`200` on public/health/trends/plates, `401` unauthenticated on `/v1/update/next`, `/v1/issues`, `/v1/bugs`, `/v1/sync/tier/p2_sector_dir`, `200` via `seat-006` wallet on `/v1/update/next`, untouched production & sibling tenants), run `auxnet-maintenance --mode inspect --instance tucsoncommunity`, and record the proof in `C:\projects\tucsoncommunity.online\CONTRACT.md`.

## 5. Learned Lessons & Living Ledger

Agents MUST append newly discovered failure modes and durable fixes here:

- **2026-11-29 (Immutable Release vs In-Place Patch)**: Never `scp`/`tar` into `/srv/tucsoncommunity/kokoho/hub/next` (which symlinks to an immutable release dir). Always commit + push to Gitolite and build in a fresh `/srv/tucsoncommunity/kokoho/hub/releases/<40-char-SHA>` so rollback remains atomic and intact.
- **2026-11-29 (Honest Reclassification vs Ad-Hoc Scrubbing)**: Fixing live ingest/graph code alone leaves already-persisted collaborative rows in `kokoho-next-v2.sqlite3` and the phone's `kokoho_v2.db` under old determinations. Never maintain a parallel ad-hoc delete list or manual overrides: `reconsider-v2` MUST re-evaluate persisted records (`entities`, `evidence_catalog`, `location_sightings`) through the exact same single-source `kokoho-graph` / `domain.rs` ontology and posture rules used at ingest (backfilling `spatial_resolution` and `threat_level`, reclassifying retail printers, observed transit SSIDs, and consumer vs tactical drones, and stripping non-identity ephemeral telemetry), followed by a selective Android local cache reset so the device resyncs cleanly.
- **2026-11-29 (Real Telemetry Replay)**: `EVAL_PASS.raw_observations` records Hub upload candidates, not all raw graph inputs; debug `GRAPH_INGEST` records capture 1:1 graph inputs for future deterministic field replays.
- **2026-12-01 (Cross-Surface Map Flight Parity & Incremental Trends)**: Never overwrite `latestTrendsTracks` with an incremental `/v1/trends` delta, and never gate Map flight visibility on the user's Monitor alert radius (`1.5 mi`) or legacy Android-only heuristics; Map visibility across Hub, `/app`, and APK must derive from the same single-source `threat_level` / `min_threat` + window + agency/aircraft + military filters, while radius circling and comb/grid CPA approach gates govern Monitor alerts only.
- **2026-12-01 (Silent Catch Masking & Live Visual Verification)**: Never wrap `renderMapLayers()` inside a network `try/catch` that swallows runtime `TypeError`s (which masked `confirmedSets.uuids` crashing `/dashboard` map and sidebar rendering), isolate `/v1/stream` in its own Nginx `limit_conn_zone` so parallel HTTP/2 map tiles never trigger `429`, and always walk full live browser and USB device journeys with inspected screenshots before declaring any release ready.
- **2026-12-01 (Converged Cross-Platform Reporting & Single-Source Catalog)**: Hub (`/dashboard`), `/app`, and Android APK share one canonical `kokoho_report_catalog.json` (`117` vehicles, `35` drones, `176` common ICAO aircraft make/model/version entries) and one 4-section flow (`Confirm / Adjust` + `New Sighting` + `Bug Report`, removing separate `False Positive` forms, `Observed Context`, and `Verification Basis`). Affiliation absorbs `False Positive` (`Civilian`, `Commercial`, `Firefighter/EMS` auto-snap Suspicion Rating to `-1.0`; `Military` auto-snaps to `+1.0` and remains hidden by default via Military visibility gating), raw taxonomy hints (`FED_DHS`, `DHS_AMO`, etc.) must always normalize to human display pills before rendering, catalog autocomplete stays empty until typing starts with custom-pill fallback, and `Cross-streets`/`Address` submissions geocode server-side into `RESOLVED` or `UNRESOLVED` exposed in Hub `Recent` for validators. Always keep both `kokoho-next.apk` and `kokoho-next-debug.apk` synced in `/var/lib/tucsoncommunity/kokoho/hub/next/` when staging debug OTAs.
- **2026-12-01 (Panic Live SSE, Hub Beacon & Persistent False-Alarm Dismissal)**: All four Hub panic mutation routes (`/v1/panic/trigger`, `/upgrade`, `/all-clear`, `/false-alarm`) MUST emit an SSE `panic_alert` control event so `/dashboard` and `/app` update without reload; Hub `/dashboard` pins active `PANIC` cards at the top of `#entity-list` alongside a prominent `.hub-panic-beacon` map pin; and dismissing `"Area panic alert was a false alarm."` MUST persist the dismissed `panic_id` locally (`kokoho_panic_dismissed_fa_v1` on `/app`, `dismissed_false_alarm_ids` in `kokoho_panic_prefs` on Android) so periodic polling never re-opens the banner before server expiry.
- **2026-12-01 (Panic Upgrade Authorization & Details-Only Map Taps)**: `POST /v1/panic/{id}/upgrade` MUST require either a matching `originator_token` (against `originator_token_hash`) or an authenticated seated responder/validator (`403 Forbidden` otherwise). Tapping a panic pin or card on Hub (`/dashboard`), `/app`, or Android (`RfMap.kt`) MUST open read-only Panic Alert Details (`Confirm / Adjust` is exposed inside that details modal strictly to the originator or seated responders).
- **2026-12-01 (Staging OTA `next.json` `apk_url` Invariant)**: Never guess `"apk_url"` in `/var/lib/tucsoncommunity/kokoho/hub/next/next.json`. The exact Hub route is `/v1/update/next/kokoho-next-debug.apk` (and `"version"` is the manifest field read by `update_next_latest`). After staging any OTA build, ALWAYS test `GET /v1/update/next` AND verify `200` on the exact `apk_url` returned in the manifest via `seat-006` (`401` unauthenticated).
- **2026-12-03 (Field Simulation Sandbox, Strict Witness Token Matching & Zero Commercial RF)**: Never use raw substring `.contains("ICE")` for witness/agency categorization (`"POLICE"` matched `"ICE"` and turned TPD sightings into `DHS_ICE`) — use exact-code + word-boundary token matching wired identically into `reconsider-v2`. Never sweep purely commercial VHF/UHF bands on RTL-SDR (`30` tactical-only chunks vs `46`, boosting PCWIN burst PoI to `~97%`), keep intermittent `1090 MHz` ADS-B active even when Hub SSE is online, expire manual ground sightings off Monitor/Notification after `60 min` while keeping them on Map for the selected window, and verify every Wi-Fi/BLE/SDR scheduler or policy change through the physics-/OS-constrained Field Simulation Sandbox (`KokohoFieldSimulationSandboxTest`) to prevent Android `4/120s` Wi-Fi self-starvation and blind windows.

## 6. Open Issues (Tracked Backlog)

- **Staged in `v0.5.0 / v1.5.0-next.1` on `kokoho-next.tucsoncommunity.online` (marked `FIXED`, pending field soak before `VERIFIED_NEXT` -> `CLOSED` on prod release)**:
  - `iss-1796175245350-6514fa` (`HIGH`, `FIXED` in `bf8dcfd`): Shared US-only 4:1 patrol channel schedule (`1/6/11` + active 5 GHz, zero ch 12/13) and bad-CRC RX audit in `Rtl8814auMonitor`.
  - `iss-1796175246546-a0ba58` (`HIGH`, `FIXED` in `bf8dcfd`): Serialized `SdrSliceExecutor` retune/flush (eliminating 60s TPMS bulk-RX stall) + declarative `ScanScheduler` `799-815 MHz` revisit SLA and pulsed 40s TPMS harvest.
  - `iss-1796175247694-82f4df` (`MEDIUM`, `FIXED` in `9728795`): Pass current/dropped GPS coordinates into `KokohoHubClient.submitBugReport` from `KokohoReportWizard`.
  - `iss-1796175248808-a37a94` (`LOW`, `FIXED` in `bf8dcfd`): `SensorHealthSupervisor` detects Android Wi-Fi scan throttling and surfaces a Developer Options hint in `Settings -> System -> Sensor Health Summary`.
- **Previously Closed**:
  - `iss-1796175244180-bb0321` (`CLOSED`, linked `bug-1796169500754-5c0f02` `CLOSED`): Flush USB-only detections on external antenna disconnect and immediately re-evaluate Monitor posture (further hardened by `SensorHealthSupervisor` in `bf8dcfd`).
- **Remaining Minor Web Polish**:
  - `/app` floating `.kp-banner` / panic hint top offset over tab strip while visible, and pre-existing inline-style CSP warnings on `/guide`.
