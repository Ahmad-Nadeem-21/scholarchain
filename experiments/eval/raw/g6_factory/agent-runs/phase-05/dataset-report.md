# Phase 5 agent report: dataset-engineer, exclude `reference/` from dblp-subset-v1

Assembled verbatim by the orchestrator from the subagent's final report. Agent-generated; not a human decision. The full manifest diff is in the working tree (`git diff -- datasets/dataset-manifest.yaml`); the report's condensed diff is reproduced below as given.

Orchestrator verification after the report:
- `git status --porcelain`: modified only `datasets/dataset-manifest.yaml`, `datasets/schemas/dblp-xml.md`, `datasets/schemas/manifest-fields.md`, `datasets/scripts/lib/validate_datasets.py`, `datasets/scripts/selftest.sh` (plus the concurrent entity-resolution work under `modules/entity-resolution/` and this evidence directory).
- `git diff --stat -- datasets`: 5 files, 164 insertions, 7 deletions.
- `datasets/scripts/lib/`: no leftover `__pycache__`.

---

STATUS: COMPLETE
OWNER: dataset-engineer
WORK ORDER: Phase 5, exclude DBLP `reference/` records from dblp-subset-v1 by default (human decision 2026-10-03).

## 1. Summary
`dblp-subset-v1` now excludes every record whose DBLP key starts with `reference/`, in both the smoke rule and the integrated-run rule. The exclusion is a structured, validated manifest field (`subset_rule.exclusions`, checked by new validator rule M8), not just prose. The subset version and the manifest version are unchanged (reasons below). Both dataset gates pass: validate PASS, selftest 59 passed, 0 failed.

## 2. Artifacts changed
All under `datasets/`; every file modified, none created or deleted.
- `dataset-manifest.yaml` (diff below)
- `schemas/dblp-xml.md`: Q2 item 6 now points to the decision and says parsers must still accept `reference/` records. No format fact changed, so the note stays `dblp-xml-note-v3`.
- `schemas/manifest-fields.md`: documents optional fields `subset_rule.version_note` and `subset_rule.exclusions` (item shape; excluded records are not rejects; a kept-but-flagged class does not belong in this field).
- `scripts/lib/validate_datasets.py`: new check M8 for optional exclusion lists. Each item needs `id`, `match` (`field`, `op` = `prefix` or `equals`, `value`), `applies_to` (from `smoke`, `integrated_run`), `disposition` = `excluded`, `decision`, `rationale`, `evidence`. IDs must be unique.
- `scripts/selftest.sh`: new section 4b with 8 cases: the real manifest has exactly one `key prefix reference/` exclusion scoped to `smoke` and `integrated_run` with version still `dblp-subset-v1`; an unmodified scratch copy passes (control); six malformed copies fail (empty list, missing decision, op `regex`, scope `full`, disposition `flagged`, duplicate id).

Condensed manifest diff as reported:
```diff
@@ subset_rule:
       version: dblp-subset-v1
-      smoke: "The first N complete top-level records of the decompressed stream (default N=100, script default byte cap 1 MiB)."
+      version_note: >-
+        The exclusion of reference/ keys (exclusions[0]) was added on 2026-10-03 without a
+        version change. Reason: no dblp-subset-v1 output is known to have been produced (no
+        snapshot is pinned, see snapshot.snapshot_date; no subsetting tool exists under
+        datasets/scripts/ or modules/hadoop; no pipeline run on AWS has been recorded in
+        docs/agent-runs/), and until this change the rule explicitly neither included nor
+        excluded reference/ records (open question, human decision 2026-10-02). So no
+        existing output or consumer has a different meaning of v1. Any later change to the
+        exclusions, after a v1 subset has been produced, needs a new subset version.
+      smoke: >-
+        The first N complete top-level records of the decompressed stream (default N=100,
+        script default byte cap 1 MiB) that are not excluded by exclusions below. Consequence
+        on current data: every record in the 1 MiB prefix of the rolling dump read
+        2026-10-02 (S7) has a reference/ key (22224 of 22224 keys, datasets/schemas/dblp-xml.md),
+        so a v1 smoke subset taken from that prefix is EMPTY. A v1 smoke run therefore needs
+        either the synthetic sample (datasets/samples/dblp/sample.xml, no reference/ keys) or
+        a bounded read that reaches non-reference/ records (open question below; human
+        decision). make-sample.sh is a raw-extract tool for parser checks and applies no
+        subset rule; its output is not a v1 subset.
       integrated_run: >-
         ...whose year lies in the configured graph window,
+        minus every record matched by exclusions below (reference/ keys). The
         ...
-        order for determinism.
+        order for determinism. Exclusions are applied before the record limit, so
+        excluded records never count toward the 100,000 works.
+      exclusions:
+        - id: dblp-reference-keys
+          match: {field: key, op: prefix, value: "reference/"}   # (block style in file)
+          applies_to: [smoke, integrated_run]
+          disposition: excluded
+          scope_note: key attribute only, any element (S7: incollection 22120, book 102,
+            proceedings 2), any publtype (20259 encyclopedia; 1861 incollection and all
+            book/proceedings have none). Does NOT exclude publtype="encyclopedia" under other
+            prefixes (UNVERIFIED whether any exist; would need a new subset version).
+            Excluded records are dropped by rule, not rejects.
+          decision: Human decision in the Phase 5 session (2026-10-03) ... relayed in the
+            orchestrator's Phase 5 work order; resolves docs/agent-runs/phase-04/human-gate.md
+            "Deferred to Phase 5".
+          rationale: encyclopedia/reference-work entries, not papers (dblp-xml.md Q2 item 6);
+            almost no coauthor signal; name-only ER mentions load the LLM band and enlarge
+            common-surname blocks.
+          evidence: entity-resolution-engineer, docs/agent-runs/phase-05/agent-report.md,
+            "reference/ recommendation": S7 all 22,224 records reference/, 20,259
+            publtype=encyclopedia, 22,716 authors (~1.02 per record). Prefix counts, not
+            rates; share in a full snapshot UNVERIFIED.
@@ limitations:
-      - "The 1 MiB prefix ... Counts from it are prefix counts, not rates."
+      - "The 1 MiB prefix ... Counts from it are prefix counts, not rates. Since 2026-10-03 reference/ records are excluded from dblp-subset-v1 (subset_rule.exclusions), so no record of this prefix is in the subset."
@@ open_questions:
-      - "Whether reference/ encyclopedia records ... belong in dblp-subset-v1. Human decision 2026-10-02: decide when the subset rule is defined; until then subset_rule.integrated_run neither includes nor excludes them explicitly."
+      - "RESOLVED (Phase 5, 2026-10-03; was open since Phase 4): whether reference/ encyclopedia records ... belong in dblp-subset-v1. Human decision 2026-10-03: excluded by default, recorded as subset_rule.exclusions[0] (id dblp-reference-keys), applied to both smoke and integrated_run. Previous state: human decision 2026-10-02 deferred the choice to the subset rule definition."
+      - "Smoke-run input for dblp-subset-v1: with reference/ excluded, the 1 MiB rolling-dump prefix (S7) yields an empty v1 smoke subset. Options for a human decision: run smoke on the synthetic sample only, approve a larger bounded read (fetch-sample.sh --max-bytes, at most 64 MiB without --full; whether 64 MiB passes the reference/ section is unknown), approve a script change for a bounded byte range further into the file, or approve a bounded prefix of a pinned monthly snapshot (fetch-sample.sh --url; whether its record order differs from the rolling dump is UNVERIFIED)."
```

## 3. Tests/commands run
- `bash datasets/scripts/validate-datasets.sh` (final run): `RESULT: PASS (structure, prefixes, samples, checksums); placeholders remain, see markers above`, `validate-exit=0`.
- `bash datasets/scripts/selftest.sh` (final run): `selftest: 59 passed, 0 failed`, exit 0. Phase 4 had 51 cases; 8 new in section 4b.
- Feature-test check of M8: scratch manifest with `disposition: flagged`. HEAD validator (`git show HEAD:...validate_datasets.py`): `RESULT: PASS`, exit 0. New validator: `FAIL M8 dblp.subset_rule.exclusions[0].disposition: must be 'excluded' ...`, `RESULT: FAIL (1 failure(s))`, exit 1.
- `bash -n datasets/scripts/selftest.sh`: exit 0. Shellcheck not installed; not run.
- `python -m py_compile .../validate_datasets.py`: exit 0; the generated `__pycache__` was removed.
- `cd datasets/samples && sha256sum -c SHA256SUMS`: 7/7 OK. (A first attempt from the repo root failed due to relative paths: usage error, not checksum failure.)
- One Bash call blocked by `guard-dangerous.sh` (`unknown-cwd-target`); redone with a plain literal `cd` first and absolute paths.
- No network, no DBLP fetch, no AWS. No `*.scala`/`*.sbt`/`project/**` changed; `sbt check` not required, not run.

## 4. Gate status
- Manifest validation: PASS. `--strict` still fails on remaining UNVERIFIED/PENDING placeholders (expected; asserted by selftest).
- Script syntax: PASS. Shellcheck: NOT RUN.
- No large default download: PASS (fetch/make-sample unchanged).
- Sample checksums: PASS (7/7).
- License provenance: unchanged.
- Manifest review: pending (code-reviewer).

## 5. BLOCKED-ON
none

## 6. Open issues
Assumptions:
- Match rule is the DBLP key prefix `reference/`, not `publtype=encyclopedia`; so 1,861 `reference/` incollection records without publtype and 104 book/proceedings records are also excluded.
- `dblp-subset-v1` keeps its version (no v1 output exists; the rule never decided `reference/` before). `manifest_version` stays 1 (new fields optional and additive).
- Exclusion applies to smoke and integrated runs alike.

Reason to include anyway: none strong enough. Considered: S7 `reference/` mentions carry 2,051 ORCID values, but ORCID/OpenAlex/Crossref already supply identity evidence for in-subset works.

Risks:
1. The v1 smoke subset of S7 (the only real DBLP data read) is empty; a real-data smoke run needs a human choice (new open question).
2. Share of `reference/` in a full snapshot UNVERIFIED.
3. `publtype="encyclopedia"` under other prefixes not excluded; existence UNVERIFIED.

Hadoop impact (follow-up for hadoop-engineer, not done):
- Nothing in `modules/hadoop` reads the manifest or filters by subset rule; `DblpExtractJob` and `DblpNormalizer` process every record. Only kind logic is the person-record check (`DblpNormalizer.scala` lines 77-86).
- `DblpRecord` does not capture `publtype`; a key-prefix filter needs only `key`, already captured.
- No raw → `subset_rule=dblp-subset-v1/` materialization step exists yet.
- Follow-up: apply `dblp-reference-keys` where the subset is materialized, with a counted "excluded by subset rule" counter separate from rejects; decide whether the rule is bound to a subset version via core config (domain-engineer) or fixed per version in code.

## 7. Handoff to orchestrator
Manual action required:
- Human: decide the smoke-run input for v1.
- Human: confirm the key-prefix rule (not a `publtype` rule) is intended.

Next gate:
1. code-reviewer: manifest review (subset rule, M8, selftest; every cited count attributed).
2. Phase 5 acceptance; route materialization to hadoop-engineer and the config-contract question to domain-engineer if wanted.
