---
name: kokoho-ops
description: Operational recipes for Kokoho Hub (staging/prod deploy, reconsider-v2, Seat-006 authenticated API via kokoho_wallet.mjs) and Kokoho Android (fossDebug build, selective cache purge, adb install, taxonomy verification). Use whenever deploying, debugging, triaging issues/bugs, or verifying attribution across Hub and Android.
---

# Kokoho Hub & Android Operations Skill

## 1. Seat-006 Authenticated Hub API (Issues, Bugs, Admin, Witness)
Always use the official DPAPI wallet CLI for authenticated Hub requests (never bypass auth or manually decrypt SRK rows, and never print raw tokens):

```powershell
cd C:\projects\TCO-guests\kokoho-hub
# Production (default: https://kokoho.tucsoncommunity.online)
node tools/kokoho_wallet.mjs request GET "/v1/issues?limit=50"
node tools/kokoho_wallet.mjs request GET "/v1/bugs?status=ALL&limit=50"

# Staging (kokoho-next)
node tools/kokoho_wallet.mjs request GET "/v1/issues?limit=50" --base-url https://kokoho-next.tucsoncommunity.online
node tools/kokoho_wallet.mjs request PATCH "/v1/issues/<ISSUE_ID>" --body '{"status":"CLOSED"}'
node tools/kokoho_wallet.mjs request POST "/v1/bugs/review" --body '{"report_ids":["<BUG_ID>"],"status":"DISMISSED"}'
```

Wallet path: `C:\projects\TCO-guests\kokoho-hub\.secrets\kokoho-agent-seat.json.dpapi` (`seat-006`, `Automation`, `OWNER`).

## 2. VPS Staging Deploy (`kokoho-next` on `15.204.80.63`)
- SSH alias: `ssh 15.204.80.63` (configured in `~/.ssh/config` as `aux-automation` on port `48222`).
- Staging source dir: `/srv/tucsoncommunity/kokoho/hub/next`
- Staging DB: `/var/lib/tucsoncommunity/kokoho/hub/kokoho-next-v2.sqlite3` (owner `tc-kokoho-hub:root`)
- Service: `tucsoncommunity-kokoho-hub-next.service` (`127.0.0.1:18086`)
- Production (untouched unless explicitly releasing): `:18085`, `/var/lib/tucsoncommunity/kokoho/hub/kokoho.sqlite3`

### Static-Only Hot Deploy (~10s)
```powershell
scp static/hub_portal.html 15.204.80.63:/tmp/kh_patch/
ssh 15.204.80.63 'sudo install -o root -g root -m 0644 /tmp/kh_patch/hub_portal.html /srv/tucsoncommunity/kokoho/hub/next/static/hub_portal.html && sudo chcon -t usr_t /srv/tucsoncommunity/kokoho/hub/next/static/hub_portal.html && sudo systemctl restart tucsoncommunity-kokoho-hub-next.service && sleep 2 && systemctl is-active tucsoncommunity-kokoho-hub-next.service'
```

### Rust Binary Build + `reconsider-v2` + SELinux `bin_t` (~3m incremental)
```powershell
ssh 15.204.80.63 'sudo bash -c "cd /srv/tucsoncommunity/kokoho/hub/next && export PATH=\$HOME/.cargo/bin:/usr/local/cargo/bin:\$PATH && cargo build --release --bin kokoho-hub" && sudo chmod a+rx /srv/tucsoncommunity/kokoho/hub/next/target/release/kokoho-hub && sudo chcon -t bin_t /srv/tucsoncommunity/kokoho/hub/next/target/release/kokoho-hub && sudo systemctl stop tucsoncommunity-kokoho-hub-next.service && sudo /srv/tucsoncommunity/kokoho/hub/next/target/release/kokoho-hub reconsider-v2 --data /var/lib/tucsoncommunity/kokoho/hub/kokoho-next-v2.sqlite3 --srk-file /etc/tucsoncommunity/credentials/tc-kokoho-hub-srk-v1 && sudo bash -c "chown tc-kokoho-hub:root /var/lib/tucsoncommunity/kokoho/hub/kokoho-next-v2.sqlite3*" && sudo systemctl start tucsoncommunity-kokoho-hub-next.service && sleep 2 && systemctl is-active tucsoncommunity-kokoho-hub-next.service'
```
- **Always** restore SELinux `chcon -t bin_t` on newly compiled binaries (otherwise systemd fails with `203/EXEC Permission denied`).
- **Always** `chown tc-kokoho-hub:root /var/lib/tucsoncommunity/kokoho/hub/kokoho-next-v2.sqlite3*` after running `reconsider-v2` as root.

## 3. Verification (Always Include `&include_military=1`)
```powershell
ssh 15.204.80.63 'curl -fsS "http://127.0.0.1:18086/v1/trends?hours=168&include_military=1" | python3 -c "import sys,json; d=json.load(sys.stdin); print(len(d.get(\"entities\",[])), len(d.get(\"tracks\",[])), len(d.get(\"heatmap_cells\",[])))"'
```
- Targeted Hub unit tests: `cargo test --offline --bin kokoho-hub -- flight_intel adsb_poller objecthood`

## 4. Android Debug Build, Selective Purge & Install (`C:\projects\Kokoho`)
```powershell
cd C:\projects\Kokoho
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-23'
$env:ANDROID_HOME = 'C:\Users\Kylec\AppData\Local\Android\Sdk'
.\gradlew.bat testFossDebugUnitTest --tests "org.tucsoncommunity.kokoho.posture.KokohoObjecthoodTest" assembleFossDebug --no-daemon

$adb = 'C:\Users\Kylec\AppData\Local\Android\Sdk\platform-tools\adb.exe'
$apk = (Get-ChildItem app\build\outputs\apk\foss\debug\*.apk | Select-Object -First 1).FullName
& $adb -s 39091FDJG000LV install -r $apk
```

### Selective Cache Purge & Resync (Preserves Auth, Trust & Locale Prefs)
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
