# API retrieval note (Phase 15, change set 1)

Owner: dataset-engineer. Scripts: `datasets/scripts/fetch-enrichment.sh` (`lib/fetch_enrichment.py`).
Status labels: FIXTURE = offline self-test against a loopback server; REAL-DATA = none yet.

## Output files per source (`<out-dir>/<source>/`)

| File | Content |
|---|---|
| `openalex-works.jsonl.gz`, `openalex-authors.jsonl.gz`, `crossref-works.jsonl.gz`, `orcid-records.jsonl.gz` | JSON Lines, deterministic gzip, input to `SourceNormalizeJob` kinds `openalex-works`, `openalex-authors`, `crossref-works`, `orcid-records` |
| `<file>.sha256` | `sha256sum` format |
| `<file>.provenance.json` | dataset, stage, endpoint, request parameters (no keys, no addresses), `retrieved_at_utc` (last) and `_first`, records, units, `complete`, `stop_reason`, requests, `cost_usd_reported` (OpenAlex), non-200 status counts, caps, rate, credential flags (`api_key_used`, `mailto_used`), input list name/count/sha256, `ids_found`, `ids_not_found`, sha256, bytes, label |
| `<name>.matches.json` | match counts against the DOI/ORCID list |
| `openalex-works.unmatched-dois.txt`, `crossref-works.unmatched-dois.txt` | DOIs with no record |
| `parts/*.jsonl`, `parts/*.meta.json` | resume units (kept; a rerun skips units whose input and parameter hashes match) |
| `mode.json` (Crossref) | outcome of the multi-DOI probe: `batch` or `single` |

## Which script fills which manifest field

| Manifest field | Filled from |
|---|---|
| `dblp.snapshot.snapshot_date`, `retrieval_date`, md5, sha256, size | `fetch-sample.sh --snapshot ... --full` provenance sidecar |
| `dblp.subset_rule.candidate_slice_sizes` | `subset-dblp.sh count` -> `slice-counts.json` |
| `dblp.subset_rule.frozen_parameters.*`, `subset_outputs.*` | human choice + `subset-dblp.sh build` -> `build-manifest.json`, `counts.json`, `.sha256` |
| API sources: `snapshot_date`, `retrieval_date`, `size.observed`, counts, `checksums.local` | `fetch-enrichment.sh` provenance sidecar and `<name>.matches.json` |

## Normalizer compatibility (read, not run)

`SourceNormalizers.scala` treats JSON null as absent and rejects wrong types. OpenAlex `primary_location.source`
null, `authorships[].author.orcid` null and empty arrays are fine. Crossref `issued.date-parts [[null]]` is
the one API shape that would be rejected; the fetcher removes that `issued`. No hadoop-engineer change is
required for the shapes the fetchers write (FIXTURE-validated only).
