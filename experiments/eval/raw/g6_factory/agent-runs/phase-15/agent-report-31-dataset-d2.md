# Agent report 31: dataset-engineer, work order dataset-d2 (Phase 15, change set 2: nested enrichment filter, ORCID licence)

The orchestrator archived this final report from the subagent hand-back (lightly condensed).

Results label (M5): FIXTURE (synthetic data); real-data match rates PENDING.

STATUS: COMPLETE. BLOCKED-ON OWNER: none (one routed template change for infra-engineer).

## Files (all under datasets/)
Created: scripts/filter-enrichment.sh; scripts/lib/filter_enrichment.py; scripts/lib/selftest_filter.py. Modified: scripts/selftest.sh (py_compile list + filter selftest); dataset-manifest.yaml (header nit dated and marked superseded for API-source licences by the 2026-11-11 reads; manifest_status draft-phase-15-change-set-2; terms_decisions T4 ORCID non-commercial licence accepted per D-03 item 7, T5 nested-subset filter per D-03 item 8; s3_layout.enrichment_per_size; ORCID privacy_notes with acceptance, untracked-storage rule, attribution requirement; ORCID non-commercial open question RESOLVED, anonymous-endpoint question still open); RUNBOOK-phase15.md (section 5b filter, 6b per-size uploads and template change, ORCID privacy/attribution note).

## Commands (output seen by the agent)
- `bash datasets/scripts/selftest.sh`: exit 0, "selftest: 95 passed, 0 failed" (incl. "PASS bash -n filter-enrichment.sh", "PASS enrichment filter self-test (15 checks, FIXTURE)").
- `python datasets/scripts/lib/selftest_filter.py`: 15 PASS, 0 FAIL (per-size counts n3 3/4/3/2, n6 6/7/6/5, full 9/10/8/8 works/authors/crossref/orcid; nested outputs; byte-identical determinism; idempotent rerun "unchanged"; sidecars and match rates; DOI case/prefix normalisation; refusal of non-nested lists, incomplete input, sha256 mismatch, missing provenance; required --label).
- `bash datasets/scripts/validate-datasets.sh`: exit 0, "RESULT: PASS ... placeholders remain".
- `bash -n datasets/scripts/filter-enrichment.sh`: exit 0. `git check-ignore -v`: datasets/.gitignore (`.work/`) ignores .work/enrichment-sized/orcid/... and .work/enrichment/orcid/....
- First combined selftest blocked by the guard (unknown-cwd rule); re-run with a plain cd.

## Filter design
`bash datasets/scripts/filter-enrichment.sh --subset-root datasets/.work/subset/<rule_id> --label REAL-DATA [--enrich-dir ...] [--out-dir ...] [--sizes ...]` -> `datasets/.work/enrichment-sized/<source>/size=<n10000|n30000|n100000|full>/<name>.jsonl.gz` with .sha256 and .provenance.json per file plus filter-manifest.json. OpenAlex works and Crossref works kept by DOI in dois.txt; ORCID by iD in orcids.txt; OpenAlex authors kept when in a kept work's authorships. Line-for-line copy, deterministic gzip, no timestamps. Refuses non-nested lists, complete=false inputs, sha256 mismatch or missing sidecar. Provenance: source sha256, list sha256, counts, match rate, fetch label.

## Routed
- infra-engineer (scripts/pipeline-input-template.json and .md): `scholarchain.hadoop.input.openalex-works={{ENRICH_OPENALEX_PREFIX}}size={{SIZE}}/openalex-works.jsonl.gz`; `...openalex-authors={{ENRICH_OPENALEX_PREFIX}}size={{SIZE}}/openalex-authors.jsonl.gz`; `...crossref-works={{ENRICH_CROSSREF_PREFIX}}size={{SIZE}}/crossref-works.jsonl.gz`; `...orcid-records={{ENRICH_ORCID_PREFIX}}size={{SIZE}}/orcid-records.jsonl.gz` ({{SIZE}} = existing label; no new param); .md raw-layout mentions `size=<label>/`.
- documentation-engineer (later): ORCID attribution and non-commercial note in the final report.
- Still UNVERIFIED: ORCID anonymous endpoint; whether to register a token.
