# Agent report 02: dataset-engineer, work order dataset-d1 (Phase 15, change set 1)

The orchestrator archived this final report from the subagent hand-back (lightly condensed; every status, file, command result and open issue is kept). The agent was interrupted once by a network outage (API ENOTFOUND) and resumed; on resume it checked `git status --short datasets` and found all edits whole.

Results label (M5): all results FIXTURE (offline self-tests). No REAL-DATA result exists. No AWS calls, no git add/commit, no fetch of DBLP, OpenAlex, Crossref or ORCID data. Public documentation pages were read.

STATUS: BLOCKED-ON. OWNER: dataset-engineer. BLOCKED-ON OWNER: human. BLOCKED-ON EVIDENCE: human retrieval + slice choice + gate 1 pending. Nothing else blocks.

## Summary
Built the DBLP subset tool with a configurable rule and four candidate slice files, a one-pass `count` mode and a `build` mode with deterministic nested subsets; bounded, resumable OpenAlex, Crossref and ORCID API fetchers; a DROPS snapshot download (`--full`, md5, DTD) in `fetch-sample.sh`. The manifest records the API terms decision, S2 as not selected, and the frozen subset parameters as PENDING.

## Files created
datasets/scripts/lib/subset_dblp.py; datasets/scripts/subset-dblp.sh; datasets/scripts/lib/fetch_enrichment.py; datasets/scripts/fetch-enrichment.sh; datasets/scripts/lib/selftest_subset.py; datasets/scripts/lib/selftest_fetchers.py; datasets/subsets/ds-db-net-core-2015-2023.yaml; datasets/subsets/ds-db-net-data-2015-2023.yaml; datasets/subsets/db-data-ds-2015-2023.yaml; datasets/subsets/all-venues-2022-2023.yaml; datasets/schemas/subset-rules.md; datasets/schemas/api-retrieval.md; datasets/RUNBOOK-phase15.md

## Files modified
datasets/dataset-manifest.yaml; datasets/scripts/fetch-sample.sh; datasets/scripts/common.sh (adds `md5_of`); datasets/scripts/lib/extract_sample.py (tag scanner refactored into a streaming `DblpScanner` class; `extract_dblp` behaviour unchanged, Phase 4 selftest cases still pass); datasets/scripts/lib/validate_datasets.py (new check M9 for slice files); datasets/scripts/selftest.sh; datasets/schemas/openalex.md, crossref.md, orcid.md, semantic-scholar.md; datasets/.gitignore (`__pycache__/`). Deleted: none.

## Commands run and results (FIXTURE, output seen by the agent)
- `bash datasets/scripts/selftest.sh`: `selftest: 93 passed, 0 failed` (first run 92/1: a test bug in the dry-run list path, fixed, rerun passed). Covers nested-subset, loopback fetcher, snapshot/md5/`gzip -t`/`.part` resume with a curl stub, and M9 negative cases.
- `python3 datasets/scripts/lib/selftest_subset.py`: `0 failed`. `python3 datasets/scripts/lib/selftest_fetchers.py`: `0 failed`.
- `bash datasets/scripts/validate-datasets.sh`: `markers: UNVERIFIED=71 PENDING=38`, `RESULT: PASS (structure, prefixes, samples, checksums); placeholders remain` (exit 0).
- `validate-datasets.sh --strict`: `FAIL STRICT 109 UNVERIFIED/PENDING markers remain`, `RESULT: FAIL (1 failure(s))` (expected before retrieval).
- `bash -n` on all 8 scripts: ok. `py_compile` on six lib/*.py: ok. shellcheck: rc=1, info-level only (SC1091, SC2015 existing style; SC2034 two pre-existing unused vars in common.sh).

## Gate status
- Manifest validation: PASS non-strict; strict FAIL on 109 markers; manifest review pending.
- No large default download: `fetch-sample.sh` defaults to 1 MiB, full only with `--full` (7200 s timeout); `fetch-enrichment.sh` bounded by `--max-requests` (3000 / 12000 / 20000) and `--max-records`; `--dry-run` needs no network.
- Sample checksums: PASS (no samples changed).
- Licence provenance (read 2026-11-11): OpenAlex CC0; Crossref bibliographic metadata facts/CC0 (abstracts excluded, not fetched); ORCID: limited non-commercial licence under the Public APIs Terms of Service, NOT CC0; DBLP CC0 (DROPS artifact page).
- Self-tests prove: corr/reference exclusion with segment-boundary prefix matching; hash-based (not file-order) selection; nested sizes exact and mutually nested; byte-identical rerun; original XML declaration, DOCTYPE and record bytes kept; seed recorded; truncated gzip flagged; `--label` required (M5); 429 retry; `--max-requests` clean stop and resume; Crossref multi-DOI probe falls back to per-DOI; redirects refused; dummy secrets absent from outputs; ORCID trim drops emails, education, works; Crossref reference/abstract/null-year issued dropped.

## Open issues
- Venue prefixes: none confirmed (dblp.org returned HTTP 202 bot challenges; no real non-reference DBLP record in the repo). All include prefixes (77 / 89 / 63 in the three venue slices) are UNVERIFIED; `count` reports zero-record prefixes.
- PENDING until retrieval: DBLP snapshot_date, retrieval date, sha256, md5, size, record count; slice sizes; frozen parameters and nested checksums; per-source retrieval dates, counts, match rates, cost.
- Confirmed from docs: DROPS 2026-11-01 URL pattern, `.md5`, "1.03 GB", CC0; OpenAlex pipe-OR <= 100, per_page 100, root `select`, USD 0.10 per 1,000 list calls, free USD 1/day with key (USD 0.10 without), 30 req/s with key (10 without); Crossref polite pool 10 req/s with 3 concurrent, public 5 with 1; ORCID Public APIs ToS.
- UNVERIFIED, handled in the tool: OpenAlex authors filter name `openalex` (`--author-filter` override); Crossref repeated `doi` filter OR semantics (probe decides); ORCID endpoint, anonymous read and 12 req/s / 25k per day; ORCID HTTP 409 meaning; live v3.0 JSON shape; md5 file format; runbook durations.
- Human actions: a free OpenAlex key (keyless budget cannot cover ~3k calls); `CROSSREF_MAILTO`; confirm the ORCID non-commercial reading.
- Crossref single-DOI mode is ~130k requests (~4.5 h); default `--max-requests` 12000 stops it; raise only deliberately.
- Nested-size enrichment (manifest Q11): enrichment is fetched once for the largest subset, so 10k and 30k runs read a superset; a restrict/filter step is not built. Decision needed.

## Routing
- Optional hadoop-engineer: treat a null first date part in `CrossrefWorks.yearOf` (SourceNormalizers.scala) as no year instead of MALFORMED_FIELD (not required: the fetcher already removes such `issued`). No hadoop change needed for OpenAlex or ORCID shapes (code read, FIXTURE).
- infra-engineer: no bucket change; prefixes `raw/dblp/...` and `subset/<ds>/snapshot_date=.../subset_rule=<ds>-subset-v1/`, with `size=n10000|n30000|n100000|full` under the DBLP subset prefix.

## Next gate / handoff
1. Human runs datasets/RUNBOOK-phase15.md: `fetch-sample.sh --snapshot --full --with-dtd`, `subset-dblp.sh count`, picks the slice, `build`, three `fetch-enrichment.sh` runs, `aws s3 cp` uploads; sends back the `count` table.
2. Follow-up dataset-engineer work order fills the manifest fields from the sidecars and reruns `--strict`.
3. Human decisions: the slice; build the nested-enrichment filter (Q11) or not; confirm the ORCID non-commercial reading.
4. code-reviewer pass covers datasets/**.
