---
name: kokoho-engineering
description: Master theory of practice for Kokoho engineering across kokoho-graph, Kokoho Hub, and Kokoho Android. Orchestrates the Hypothesize -> Test -> Analyze -> Promote | Hypothesize loop, the 3-Layer Competence Stack (C1 Tracking, C2 Identification, C3 Policy), the Anti-Poisoning Ground-Truth Taxonomy, the Unified World Lake (C:\projects\kokoho-world-lake\), treed Analyze sub-skills (analyze-field-return and analyze-backlog with SolutionCandidate tracking), and the Progressive Certification Ladder (Tier 0-3) plus Evolutionary Lab.
---

# Kokoho Engineering Theory of Practice

Every engineering cycle across `kokoho-graph`, Kokoho Hub (`C:\projects\TCO-guests\kokoho-hub`), and Kokoho Android (`C:\projects\Kokoho`) follows one disciplined loop:

```text
Hypothesize -> Test (Tier 0 -> 1 -> 2) -> Analyze -> Promote (Tier 3) | Hypothesize
```

This master skill orchestrates three companion authorities:
1. `C:\projects\skills\architectural-systems-thinking\SKILL.md`: highest-order primitives, single-source semantic ownership, no parallel projections or band-aid patches.
2. `C:\projects\tucsoncommunity.online` + `C:\projects\auxnet\skills\manage-auxnet\SKILL.md`: immutable releases, host boundaries, staging (`kokoho-next`) vs production (`kokoho`).
3. `.agents/skills/kokoho-ops/SKILL.md` + `.agents/rules/kokoho-copy.md`: operational recipes, JNI builds, `reconsider-v3`, `seat-006` wallet, copy hygiene (zero em-dashes or en-dashes).

---

## Core Conceptual Framework

### 1. The 3-Layer Competence Stack (Causal Stack + Orthogonal Eval Dimensions)

Model design and World Lake evaluation are decomposed into three stacked competences, always scored orthogonally so a policy flaw cannot hide a tracking flaw (or vice versa):

1. **Competence 1 (C1) - Physical Entity & Geometry Tracking (ALL emitters, including civilian)**:
   - Objecthood, multi-band/multi-radio clustering, 2D RF + GIS spatial posterior, kinematic hypothesis comparison (`H_building` vs `H_parked` vs `H_moving`), non-destructive derived association graphs.
   - Metrics: cluster purity/fragmentation, spatial `p50`/`p90` error, kinematic accuracy, single-pass 1D honesty violations (`== 0`).
2. **Competence 2 (C2) - Semantic Identification (`What` + `Who`)**:
   - Hierarchical `What` (vehicle, facility, fixed infra, commercial router, civilian consumer, aircraft, drone) and `Who` (agency, ISP/commercial, civilian, unknown), using additive catalogs (`kokoho_ontology.json`, `kokoho_signatures.json`, FAA/FCC references) as soft "training wheels" rather than brittle substring traps.
   - Metrics: hierarchical `What` F1, hierarchical `Who` F1, commercial/civilian disconfirmation precision.
3. **Competence 3 (C3) - Epistemic & Risk / Salience Policy**:
   - Calibrated `threat_level`/posture for transient tactical assets; epistemic status (`SUSPECTED -> CONFIRMED -> DISMISSED`, never `threat_level`) for facilities; silent reinforcement for known facilities; quiet background tracking for normal civilian devices.
   - Metrics: Brier score, ECE calibration, false-alert rate per driving hour, confirmed-facility reinforcement rate, hard contract violations (`== 0`).

### 2. Anti-Poisoning Ground-Truth Taxonomy & Label Provenance

Legacy filters that suppressed real signals (such as blocking facility APs before upload) must NEVER poison future training data.

- **Immutable Raw Layer**: Every `raw_graph_ingest` / `raw_eval_pass` / sensor-health capture is stored verbatim in `C:\projects\kokoho-world-lake\world_lake.sqlite3`, strictly decoupled from what version `1.x` chose to surface or suppress.
- **Explicit Ground-Truth Outcome Classes** (never binary "kept vs dropped"):
  - `TRUE_KNOWN_FACILITY_REINFORCEMENT`: Real RF/Wi-Fi belonging to an already-known confirmed facility (e.g., `7400 N Oracle`, TPD HQ). Correct behavior: reinforce `last_observed_ms` and `evidence_facets` quietly without spawning a vehicle alert or moving the confirmed pin.
  - `TRUE_UNKNOWN_FACILITY_EMERGENCE`: Real RF/Wi-Fi belonging to an uncataloged facility (e.g., Broadway HSI suspected office). Correct behavior: accumulate unattributed `emitter_solver_obs` across passes, converge 2D spatial posterior, surface as `SUSPECTED` facility.
  - `TRUE_CIVILIAN_BACKGROUND`: Ordinary real devices (POS/business routers, `For2Fi`, `Fantasy Comics TPD`, bystander Hyundai TPMS, civilian/skydiving/bizjet aircraft). Correct behavior: track cleanly in C1, classify accurately in C2, stay quiet in C3.
  - `TRUE_TRANSIENT_DETECTION`: Genuine tactical/LE/military mobile unit.
  - `ARTIFACT_OR_CORRUPT_SIGNAL`: Hardware/protocol glitches (bad-checksum frames, USB bulk stalls, phantom disambiguation keys).
- **Strict 3-Tier Label Provenance (`label_tier`)**:
  - `SELF_SUPERVISED`: Physics and multi-pass consistency across all raw drives (C1 pretraining).
  - `SILVER_AGENT`: Agent-authored labels grounded in external FAA/FCC/OUI/GIS evidence. Allowed **only in `TRAIN`**, never in `VAL`/`HOLDOUT`.
  - `GOLD_HUMAN`: Direct human attestations (Hub `emitter_verdicts`, approved witness reports, confirmed/dismissed facilities, explicit operator bug-report ground truth). **The only supervised labels allowed in `VAL`/`HOLDOUT` certification.**

---

## The Four Phases

### Phase 1: Hypothesize
Before writing code:
1. Inspect live code and current World Lake evidence (never presuppose what the phone heard when real telemetry is available).
2. Research prior art and existing primitives across `kokoho-graph`, Hub, and Android.
3. Verify the conceptual model: classify whether the defect is a **Competence 1/2/3 modeling problem** or a **deterministic Plumbing/UI/Schema bug**.
4. Ensure single-source semantic ownership in `kokoho-graph` / canonical data packs; reject parallel projections or band-aid suppressions.

### Phase 2: Test (Progressive Certification Ladder)
Match certification cost to solution stability:
- **Tier 0 - Sandbox & World Lake Replay (seconds)**: `kokoho-lake-eval` over `TRAIN`/`VAL`, `KokohoFieldSimulationSandboxTest`, `train_ground_encoders.py`, `evolve_world_lake.py`. Must show quantitative delta across C1/C2/C3 with `0` hard contract/honesty violations.
- **Tier 1 - Local Automated Gates (2-5 min)**: Unfiltered `cargo test --workspace` (all 9+ field replay scorecards + Hub tests), `caution_policy.test.mjs`, `node --check`, `sync_canonical_data.ps1 -CheckOnly`, JNI rebuild + unfiltered `:app:testFossDebugUnitTest`. **Mandatory Android UI Surface Rule**: every UI rendering, entity detail, or report wizard expectation MUST be asserted end-to-end against the real Robolectric `Activity`/`Fragment`/`Dialog` surface fed with real Hub JSON (`/v1/trends`, `/v1/state`, `/v1/entities/{uuid}/details`), inspecting actual rendered `TextView`/`EditText`/`CheckBox` widgets and click-to-submit payloads rather than only unit-testing isolated helpers with mocked objects. Zero failures, zero skipped tests, zero regressions.
- **Tier 2 - Staging (`kokoho-next`) Reality Test (5-10 min)**: Fast local on-host snapshot (`.snapshots/`), immutable release on `:18086`, `reconsider-v3` before/after diff (mandatory **Retroactive `reconsider-v3` Parity**: every new dedup, spatial, or classification rule MUST be wired into `reconsider-v3` so past persisted Hub records converge honestly rather than shipping "future-only" fixes), `1.5.x-next` OTA + USB install + selective cache reset, mandatory **Persisted-Entity & Visual Reality Verification Gate** (verify the exact motivating persisted entity UUIDs in live `/v1/trends`, inspect the phone's resynced `kokoho_v2.db` AND actual screen render via `adb screencap` + live `/app`), and live field drive soak.
- **Tier 3 - Production Promotion (`Promote`, ~10 min)**: Only after Tier 2 proof and explicit user approval. Fast local on-host snapshot of `kokoho.sqlite3` (`.snapshots/`, cap 2-3), signed R8 APK + QA parity, immutable release on `:18085`, `reconsider-v3` diff, external HTTPS + `auxnet-maintenance` gate. **Never** run deploy-time off-host backups; DR stays on its own independent schedule.

### Phase 3: Analyze (Treed Sub-Skills)
Load the matching reference procedure:
- **With new field testing / connected phone** (trigger: `"I've returned from field testing / please analyze"`): follow [references/analyze-field-return.md](references/analyze-field-return.md).
  - **CRITICAL UX RULE (Minimize Tether Time)**: When a phone is attached, run `python C:\projects\TCO-guests\kokoho-hub\tools\pull_phone_fast.py` **FIRST**, verify `STATUS: OK_SAFE_TO_UNPLUG`, and **immediately tell the user they can unplug** before running any ingestion, Hub pulls, or analysis!
  - Strictly **read-only first**: never edit repo code, build, or deploy until the user selects the target hypothesis.
- **Without new field data** (backlog triage, maintenance, task search): follow [references/analyze-backlog.md](references/analyze-backlog.md).
  - Tag `next` vs `prod` codebase applicability for every open issue/bug/submission and track likely-fixed items as first-class `SolutionCandidate`s (`OPEN -> CANDIDATE_COVERED -> SANDBOX_VERIFIED -> VERIFIED_NEXT -> CLOSED`).

### Phase 4: Promote | Hypothesize
- If Tier 2 reality testing is clean and user approves, graduate one tier (`next` -> `prod`) using on-host `.snapshots/` + diff/mergedown.
- If analysis uncovers a deeper architectural defect or a better model candidate, loop directly back to **Phase 1: Hypothesize**.

---

## Evolutionary Lab Guardrails
- `kokoho-lake-eval` runs compiled `--release` Rust over `C:\projects\kokoho-world-lake\world_lake.sqlite3` + `spatial_priors_az.sqlite3` with an optional Cargo feature (`lake-eval`) so Android JNI `cdylib` stays 100% SQLite-free.
- Whole-drive splits (`TRAIN`/`VAL`/`HOLDOUT`, segmented on `> 20 min` gaps) are locked in `drive_splits`; never split frames inside the same drive.
- `evolve_world_lake.py` optimizes on `TRAIN`, selects Pareto champions on `VAL`, enforces hard feasibility (`contract_violations == 0`, `honesty_violations == 0`), and unlocks `HOLDOUT` (`GOLD_HUMAN` + physics only) once per experiment.
- Evolved genomes and compact neural weights are **never auto-committed**: store under `C:\projects\kokoho-world-lake\experiments\<run_id>\` for human + `Analyze` review first.

---

## Anti-Split-Brain, Ghost-Filter & Real-Device Proof Invariants (Mandatory)
1. **Zero Client-Side Shadow Suppression Lists**: Never run duplicate OUI/RF/sighting-count blacklists (such as `KokohoEntityLedger.isSuppressedFalsePositiveRow`) over Hub-authoritative `/v1/trends` entities. Suppression lives once in `kokoho_ontology.json` + `kokoho-graph` + Hub `reconsider-v3`; clients apply only explicit user toggles (Military, Flock, Caution Level).
2. **Single-Source Physics & Threshold Tables**: Every physical threshold (`pinpoint_max_radius_m = 3.0 m`, RSSI-distance propagation profiles, canonical facet-to-modality lookup) lives once in `kokoho_ontology.json` (`emitter_physics_profiles` + `thresholds`) and `kokoho-graph::solve_emitter_posterior`, never re-hardcoded as ad-hoc string checks across Hub, Web, and Android.
3. **Mutate-Before-Notify Sync Law**: Never emit UI redraw or `publishSyncCompleted` events before in-memory mirrors and SQLite ledger reconciliations finish.
4. **Real-Device ADB Proof Before Declaring Done**: Whenever a phone is attached via USB debugging, verify UI, map, and detail fixes by operating the real app on the phone (`adb` tap/navigate + `adb exec-out screencap` + `kokoho_v2.db` inspection) and visually checking every target screen before calling work done. Never guess or ask the user what their screen shows when you can inspect it directly.
