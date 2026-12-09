# Analyze Sub-Skill: Field-Return Analysis (`analyze-field-return`)

Triggered whenever the user says `"I've returned from field testing / please analyze"` (or equivalent) with a connected USB phone or freshly recorded field drive.

## Hard Rules
1. **Minimize User Tether Time (Pull First, Unplug Immediately)**:
   - Step 1 is ALWAYS `python C:\projects\TCO-guests\kokoho-hub\tools\pull_phone_fast.py` (pulls `field_telemetry_*.jsonl`, `kokoho_v2.db*`, `crash_log.txt`, and `*.log` in a single atomic `adb exec-out` tar stream into `C:\projects\kokoho-world-lake\raw\phone\<stamp>\`).
   - If `adb` reports `unauthorized`, stop immediately and ask the user to tap Allow USB debugging (never print the device serial).
   - The instant `pull_phone_fast.py` prints `STATUS: OK_SAFE_TO_UNPLUG`, **immediately notify the user they can unplug their phone** before running any slower ingestion, Hub queries, or analysis.
2. **Strictly Read-Only First**:
   - NEVER edit repository source code, trigger Gradle/Cargo release builds, or deploy during `analyze-field-return`.
   - Finish the full ingestion + cross-drive analysis + root-cause report and wait for the user to choose what to hypothesize/execute next.
3. **Zero Presupposing**:
   - Always inspect the actual pulled `field_telemetry_YYYYMMDD.jsonl` and `kokoho_v2.db` for every reported location/time window before stating what the phone heard or dropped.

## Exact Procedure
1. **Fast USB Pull & Release User**:
   ```powershell
   python C:\projects\TCO-guests\kokoho-hub\tools\pull_phone_fast.py --lake C:\projects\kokoho-world-lake
   ```
   Notify user immediately once `STATUS: OK_SAFE_TO_UNPLUG` prints.
2. **Ingest Device + Hub (`next` + `prod` read-only) Into World Lake**:
   ```powershell
   python C:\projects\TCO-guests\kokoho-hub\tools\ingest_world_lake.py --lake C:\projects\kokoho-world-lake --phone-dir <CAPTURE_DIR> --hub
   ```
3. **Run Field-Return Architectural Analyzer**:
   ```powershell
   python C:\projects\TCO-guests\kokoho-hub\tools\analyze_world_lake.py --lake C:\projects\kokoho-world-lake --mode field-return
   ```
4. **Report Format (Present to User)**:
   - **Drive & Sensor Health Summary**: newly ingested drives, duration, modalities, Wi-Fi scan throttling, USB/SDR stalls, crash/StrictMode hits.
   - **Findings Grouped by Common Highest-Order Architectural Root Cause**:
     - Separated cleanly into **Smart Model Direction (Competences 1-3)** vs **Direct Plumbing / UI / Schema Bugs**.
     - Cross-referenced against exact raw telemetry timestamps/MACs/RSSI and open Hub bugs/issues/witness reports.
   - **Insights, Blind Spots & Emergent Patterns**: things nobody filed a bug on (recurring unattributed OUIs across `>= 2` drives, emerging multi-AP office clusters, empirical adapter RSSI offsets, silent blind windows, unfiled live anomalies).
   - **Recommended Next Hypotheses**: ranked by architectural leverage vs certification cost.
