# Analyze Sub-Skill: Backlog & SolutionCandidate Audit (`analyze-backlog`)

Triggered during task search, release-readiness checks, or low-priority maintenance when there is no new field drive to pull.

## Purpose
Keep Hub issues, bug reports, and pending witness submissions accurately correlated to the actual state of BOTH codebases (`prod` vs `next`), eliminating stale/phantom backlog drift and preventing premature or unverified closures.

## `SolutionCandidate` Lifecycle
Every open bug, issue, or submission is tracked in `world_lake.sqlite3` (`solution_candidates`) with:
- `applies_to_next` (`0`/`1`) and `applies_to_prod` (`0`/`1`)
- `fix_class`: `SMART_MODEL` (Competence 1/2/3), `PLUMBING`, `UI_UX`, `DATA_CATALOG`, or `ALREADY_FIXED`
- `root_cause_group`: shared architectural cluster name
- `lifecycle_state`:
  1. `OPEN`: Confirmed active defect on target branch(es).
  2. `CANDIDATE_COVERED`: A higher-order architectural change or commit likely resolved this defect, pending proof.
  3. `SANDBOX_VERIFIED`: Replayed against real World Lake / fixture telemetry in `kokoho-lake-eval` or unit/replay tests with quantitative proof that the defect is eliminated.
  4. `VERIFIED_NEXT`: Verified live on `kokoho-next` (or `reconsider-v2` diff + visual/API check).
  5. `CLOSED`: Recorded as resolved/closed on Hub (only after explicit verification and user authorization for mutations).

## Exact Procedure
1. **Refresh Hub Backlog (Read-Only `next` + `prod`)**:
   ```powershell
   python C:\projects\TCO-guests\kokoho-hub\tools\ingest_world_lake.py --lake C:\projects\kokoho-world-lake --hub
   ```
2. **Run Backlog Analyzer**:
   ```powershell
   python C:\projects\TCO-guests\kokoho-hub\tools\analyze_world_lake.py --lake C:\projects\kokoho-world-lake --mode backlog
   ```
3. **Verify `CANDIDATE_COVERED` Items**:
   - For each `CANDIDATE_COVERED` item, check the exact commit/code path on `next` and `prod` and run targeted sandbox/replay verification before advancing state to `SANDBOX_VERIFIED` or `VERIFIED_NEXT`.
   - Never assume a bug is fixed from its title alone; verify against actual code and real lake records.
4. **Report Format**:
   - Group open items by `fix_class` (`SMART_MODEL` vs `PLUMBING` vs `UI_UX` vs `DATA_CATALOG`), clearly marking `next` vs `prod` applicability.
   - List `CANDIDATE_COVERED` / `SANDBOX_VERIFIED` items ready to verify and close.
   - Surface highest-leverage architectural bundles for the next `Hypothesize` cycle.
