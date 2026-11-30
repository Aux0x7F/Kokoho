# Kokoho Agent Instructions

Always abide by `./CONTRACT.md` and treat it as this repository's engineering and operational contract.

Before designing, modifying, debugging, or deploying Kokoho (Android `C:\projects\Kokoho`, Hub `C:\projects\TCO-guests\kokoho-hub`, or shared Rust core `crates/kokoho-graph`), you MUST read and follow these three authorities:

1. **Architect Skill**: Read `C:\projects\skills\architectural-systems-thinking\SKILL.md` (and its references as needed). Model highest-order primitives first, keep semantic ownership single-source, avoid parallel projections or band-aid patches, and prove changes quantitatively.
2. **Auxnet / Tucson Community Online Operations**: For ANY server access, Gitolite release, staging (`kokoho-next.tucsoncommunity.online`) or production (`kokoho.tucsoncommunity.online`) deployment, host permissions, backups, or systemd/Nginx/SELinux changes, work from `C:\projects\tucsoncommunity.online` and follow its `AGENTS.md`, `CONTRACT.md`, `auxnet.json`, and `C:\projects\auxnet\skills\manage-auxnet\SKILL.md` (plus `repository-project-and-release.md` and `convergence-and-recovery.md`). NEVER overwrite an existing immutable release directory in place and NEVER improvise direct-host shortcuts.
3. **Kokoho Operations & Copy Rules**: Read `.agents/skills/kokoho-ops/SKILL.md` and `.agents/rules/kokoho-copy.md` (plus `.agents/rules/kokoho-seat006.md` when calling authenticated Hub APIs).

## Mandatory Operating Rules

- **Verify Quantitatively**: Changes to `kokoho-graph`, attribution, kinematics, or RF/BLE/Wi-Fi fusion MUST pass the deterministic replay scorecard (`replay_scorecard` + `field_20261129_replay` + all recorded field corpora) with equal or better metrics and zero regressions before deployment. Never fudge or fabricate test data; when real device data is needed and the phone is attached via USB debugging, inspect/pull real telemetry.
- **Reclassify & Redetermine Persisted Collaborative Data**: Whenever you fix a classification, attribution, spatial-resolution, or facet rule that affected persisted Hub or phone records, wire the same single-source `kokoho-graph` / ontology rule into Hub `reconsider-v2` (never ad-hoc deletions or incongruous manual overrides), run `reconsider-v2` on deployment to reclassify and redetermine existing records honestly, and reset the selective Android local cache (`databases/kokoho_v2.db*` and `shared_prefs/kokoho_landed_air.xml`, preserving auth/trust/locale) so the phone cleanly resyncs.
- **Update This Contract As We Learn**: Whenever a field drive, deployment, regression, or operator correction uncovers a new invariant, failure mode, or operational recipe, update `./CONTRACT.md` and `.agents/skills/kokoho-ops/SKILL.md` in the same unit of work so future sessions cannot repeat the mistake.
