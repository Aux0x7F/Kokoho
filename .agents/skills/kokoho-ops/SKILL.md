---
name: kokoho-ops
description: Operational recipes for Kokoho Hub (Auxnet immutable-ref staging/prod deploy with fast on-host snapshots decoupled from DR, single-source Stage B model-driven reconsider-v3 reclassification, Seat-006 authenticated API via kokoho_wallet.mjs) and Kokoho Android (JNI cross-compile, fossDebug build, selective cache reset, adb install, taxonomy verification). Use whenever deploying, debugging, triaging issues/bugs, reclassifying persisted collaborative data, or verifying attribution across Hub and Android.
---

# Kokoho Hub & Android Operations Skill

Always follow `C:\projects\Kokoho\CONTRACT.md`, `C:\projects\tucsoncommunity.online\CONTRACT.md`, and `C:\projects\auxnet\skills\manage-auxnet\SKILL.md`.

## 1. Seat-006 Authenticated Hub API (Issues, Bugs, Admin, Witness)
Always use the official DPAPI wallet CLI for authenticated Hub requests (never bypass auth, never manually decrypt SRK rows, and never print raw tokens):

```powershell
cd C:\projects\TCO-guests\kokoho-hub
# Production (default: https://kokoho.tucsoncommunity.online)
node tools/kokoho_wallet.mjs request GET "/v1/issues?limit=50"
node tools/kokoho_wallet.mjs request GET "/v1/bugs?status=ALL&limit=50"

# Staging (kokoho-next)
node tools/kokoho_wallet.mjs request GET "/v1/issues?limit=50" --base-url https://kokoho-next.tucsoncommunity.online
node tools/kokoho_wallet.mjs request GET "/v1/update/next" --base-url https://kokoho-next.tucsoncommunity.online
node tools/kokoho_wallet.mjs request PATCH "/v1/issues/<ISSUE_ID>" --body '{"status":"CLOSED"}'
node tools/kokoho_wallet.mjs request POST "/v1/bugs/review" --body '{"report_ids":["<BUG_ID>"],"status":"DISMISSED"}'
```

Wallet path: `C:\projects\TCO-guests\kokoho-hub\.secrets\kokoho-agent-seat.json.dpapi` (`seat-006`, `Automation`, `OWNER`).

## 2. Auxnet Immutable-Ref Staging Deploy (`kokoho-next` on `15.204.80.63`)
- SSH alias: `ssh 15.204.80.63` (`aux-automation` on port `48222`).
- Gitolite remote: `gitolite3@15.204.80.63:kokoho/hub` (push staging to `next/v*`, NEVER mutate `main`).
- Immutable release root: `/srv/tucsoncommunity/kokoho/hub/releases/<40-char-SHA>` (`root:tc-kokoho`, `0750`).
- Staging symlink: `/srv/tucsoncommunity/kokoho/hub/next` -> `/srv/tucsoncommunity/kokoho/hub/releases/<40-char-SHA>`.
- Staging DB: `/var/lib/tucsoncommunity/kokoho/hub/kokoho-next-v2.sqlite3` (`0600 tc-kokoho-hub:root`).
- Service: `tucsoncommunity-kokoho-hub-next.service` (`127.0.0.1:18086`).
- Production (untouched unless explicitly releasing): `:18085`, `current`, `kokoho.sqlite3`, `releases/latest.json`, `releases/kokoho-latest.apk`.

### Mandatory Sequence (Never Mutate an Existing Release Dir In Place)
1. Commit on `next/v*` and push to Gitolite `origin`. Capture the 40-char `<SHA>`.
2. Archive `<SHA>` from `/var/lib/gitolite3/repositories/kokoho/hub.git` into `/srv/tucsoncommunity/kokoho/hub/releases/<SHA>` (`root:tc-kokoho`, `0750`), build with `CARGO_TARGET_DIR="$HOME/.cache/kokoho-hub-target" cargo build --release --locked --bin kokoho-hub` (cuts incremental host builds from ~8 min to ~20s while keeping each release dir immutable), copy `"$CARGO_TARGET_DIR/release/kokoho-hub"` into `"$REL/target/release/kokoho-hub"`, set `0750 root:tc-kokoho` on the binary, `chcon -t bin_t` on the binary, and `chcon -R -t usr_t` on `static/`.
3. Stop `tucsoncommunity-kokoho-hub-next.service` (or production service during a prod promotion). For **both staging (`kokoho-next`) and production (`kokoho`)** deploys, take a fast local on-host snapshot (`cp --reflink=auto`) into `/var/lib/tucsoncommunity/kokoho/hub/.snapshots/` (`0700 tc-kokoho-hub:root` dir, `0600` snapshot, prune to last 2-3 snapshots) for before/after diffing, optional mergedown, and instant rollback. Off-host DPAPI disaster recovery (`C:\projects\tucsoncommunity.online\.state\backups\`) runs strictly on its own independent DR schedule and is never a blocking build or promotion step (leave zero ad-hoc backups in `/tmp` or state root). Ensure `/var/lib/tucsoncommunity/kokoho/hub/spatial_priors_az.sqlite3` (`0640 tc-kokoho-hub:tc-kokoho`) is present before running `reconsider-v3`.
4. Run `reconsider-v3`:
```bash
sudo /srv/tucsoncommunity/kokoho/hub/releases/<SHA>/target/release/kokoho-hub reconsider-v3 \
  --data /var/lib/tucsoncommunity/kokoho/hub/kokoho-next-v2.sqlite3 \
  --srk-file /etc/tucsoncommunity/credentials/tc-kokoho-hub-srk-v1
sudo bash -c "chown tc-kokoho-hub:root /var/lib/tucsoncommunity/kokoho/hub/kokoho-next-v2.sqlite3* && chmod 0600 /var/lib/tucsoncommunity/kokoho/hub/kokoho-next-v2.sqlite3*"
```
5. Stage debug APK (`kokoho-next-debug.apk`) + valid JSON `next.json` (`0600 tc-kokoho-hub:root`) under `/var/lib/tucsoncommunity/kokoho/hub/releases/` (and mirror under `/var/lib/tucsoncommunity/kokoho/hub/next/`). `next.json` MUST be valid JSON setting `"version"` (not only `"version_name"`) and `"version_code"`, and MUST either omit `"apk_url"` (letting Hub default cleanly) or set the exact canonical route `"apk_url": "https://kokoho-next.tucsoncommunity.online/v1/update/next/kokoho-next-debug.apk"` (NEVER `/v1/update/next.apk` and NEVER touch `releases/latest.json` or `releases/kokoho-latest.apk`).
6. Atomically flip `/srv/tucsoncommunity/kokoho/hub/next` -> `/srv/tucsoncommunity/kokoho/hub/releases/<SHA>` (`ln -sfn`, `chown -h root:tc-kokoho`), start `tucsoncommunity-kokoho-hub-next.service`, and verify `active`, `NoNewPrivs: 1`, and `VmLck: 4 kB`.
7. Record proof in `C:\projects\tucsoncommunity.online\CONTRACT.md`.

## 3. Verification (Positive, Negative, Data & Host Hygiene)
- Always include `&include_military=1` when checking `/v1/trends`.
- **Retroactive `reconsider-v3` Parity & Persisted-Entity Proof**: Every newly learned dedup, spatial, or classification fix MUST be wired into `reconsider-v3` so past persisted records are redetermined honestly (no "future-only" fixes). After running `reconsider-v3` on `kokoho-next`, explicitly query live `/v1/trends` for the exact motivating persisted entity UUIDs (confirming ghosts disappeared and inflated radii shrank), AND after USB install + selective cache reset, verify both the phone's resynced `kokoho_v2.db` and real screen render (`adb screencap`) before declaring fixed.
- Verify `200` on `kokoho-next` `/`, `/healthz`, `/guide`, `/v1/sync/p1-plates`, `/v1/trends?hours=168&include_military=1` (plus `min_threat=4` filter and `spatial_resolution`/`threat_level` coverage).
- Verify `401` unauthenticated on `/v1/update/next`, `/v1/update/next/kokoho-next-debug.apk`, `/v1/issues`, `/v1/bugs`, `/v1/sync/tier/p2_sector_dir`, AND verify `200` with `seat-006` wallet on BOTH `GET /v1/update/next` (confirming `"version"` and `"version_code"`) AND `HEAD` on the exact `apk_url` returned in that JSON payload.
- Verify `200` on untouched production `kokoho.tucsoncommunity.online` and sibling tenants (`tucsoncommunity.online`, `foodarmy.tucsoncommunity.online/privacy`, `kindragon.tucsoncommunity.online`).
- Run `sudo /usr/local/libexec/tucsoncommunity/auxnet-maintenance --mode inspect --instance tucsoncommunity` and confirm `selinux: "Enforcing"`, `localPermissiveTypes: []`, `adHocBackupCount: 0`, `worldAccessibleCount: 0`, `failedUnits: []`.

## 4. Android JNI Cross-Compile, Debug Build, Install & Selective Cache Purge (`C:\projects\Kokoho`)
```powershell
# 1. Rebuild Android JNI libraries + host JVM DLL whenever crates/kokoho-graph changes
& 'C:\projects\Kokoho\scripts\build_kokoho_graph_jni.ps1'

# 2. Bump baseVersionCode + nextIteration in app/build.gradle.kts, run 100% unfiltered unit suite (incl. KokohoFieldSimulationSandboxTest and end-to-end Robolectric Activity/Dialog UI surface tests fed with real Hub JSON for every UI/prefill/detail expectation), and assemble fossDebug
cd C:\projects\Kokoho
$env:JAVA_HOME = if (Test-Path 'C:\Program Files\Java\jdk-23') { 'C:\Program Files\Java\jdk-23' } else { 'C:\Program Files\Java\jdk-19' }
$env:ANDROID_HOME = 'C:\Users\Kylec\AppData\Local\Android\Sdk'
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
.\gradlew.bat :app:testFossDebugUnitTest :app:assembleFossDebug --no-daemon

# 2b. Full local hermetic verification gate (canonical asset check + Rust + Gradle + golden vectors + Playwright + R8 QA)
& 'C:\projects\Kokoho\scripts\verify_release_gate.ps1'

# 3. Install to USB-connected device
$adb = 'C:\Users\Kylec\AppData\Local\Android\Sdk\platform-tools\adb.exe'
$apk = (Get-ChildItem app\build\outputs\apk\foss\debug\*.apk | Sort-Object LastWriteTime -Descending | Select-Object -First 1).FullName
& $adb install -r $apk
```

### Selective Cache Purge & Clean Resync (Preserves Auth, Trust & Locale Prefs)
Run after any Hub `reconsider-v3` data scrub or DB schema/attribution fix so stale device cache is replaced cleanly:
```powershell
$adb = 'C:\Users\Kylec\AppData\Local\Android\Sdk\platform-tools\adb.exe'
& $adb shell am force-stop org.tucsoncommunity.kokoho.debug
& $adb shell 'run-as org.tucsoncommunity.kokoho.debug sh -c "rm -f databases/kokoho_v2.db* shared_prefs/kokoho_landed_air.xml"'
& $adb shell monkey -p org.tucsoncommunity.kokoho.debug -c android.intent.category.LAUNCHER 1
```

## 5. Canonical 20-Code Agency Taxonomy (Ontology v2)
Shared 1:1 across `kokoho_ontology.json` (`2.0.0`), Hub `src/domain.rs::AgencyCategory`, Hub `static/kokoho_taxonomy.js`, and Android `KokohoSignatures.kt::KokohoAgency`:
`DHS_CBP`, `DHS_ICE`, `DHS_HSI`, `DHS_AMO`, `DHS_FPS`, `DHS_INTEROP`, `FBI`, `DEA`, `USMS`, `DOJ`, `FEDERAL`, `STATE_POLICE`, `COUNTY_SHERIFF`, `CITY_POLICE`, `DRONE`, `FIRE`, `SAR`, `MILITARY`, `SUSPICIOUS`, `UNKNOWN`.
- Never coerce unrecognized or military codes into `DHS_INTEROP`, `DHS_CBP`, `DHS_ICE`, or `CITY_POLICE`.
