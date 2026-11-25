# Agent report 54: dataset-engineer, work order dataset-d3 (Phase 15: freeze dblp-subset-v1, build nested subsets)

The orchestrator archived this final report from the subagent hand-back (lightly condensed; figures and commands kept).

Results label (M5): REAL-DATA unless marked FIXTURE. STATUS: COMPLETE (manifest review pending). No network or AWS call; no sbt; no git write.

## Summary
Slice ds-db-net-core-2015-2023 with conf/disc -> conf/wdag recounted at 128,800 works (inside 110-130k), frozen as dblp-subset-v1. Nested 10k/30k/100k + full built from dblp-2026-11-01; nesting holds; rerun byte-identical. Manifest and RUNBOOK section 8 updated.

## Files (datasets/**)
Modified: datasets/subsets/ds-db-net-core-2015-2023.yaml (conf/wdag; status frozen-dblp-subset-v1; prefix_verification lists all 76 prefixes confirmed with source; rule_file_sha256 a583c0e2...9b3, was 74ce5668... with identical selection parameters); datasets/dataset-manifest.yaml (dblp snapshot, size, checksums; subset_rule.frozen_parameters; slice_composition; subset_outputs checksums, id-list checksums, counts, build_rerun; networking-dominated limitation; Q9, Q10, Q11 and the DBLP open question resolved); datasets/RUNBOOK-phase15.md (section 8 exact commands); datasets/scripts/selftest.sh, lib/selftest_subset.py (two stale assertions updated for the frozen status). Untracked, git-ignored: datasets/.work/subset/ds-db-net-core-2015-2023/ (63 files), slice-counts-wdag.json, count-wdag.log, buildA.log, buildB.log.

## Commands (output seen by the agent)
- sha256 dblp-2026-11-01.xml.gz 0376ad01...1b18 (match); md5 18ad5db59592406ec74289975c4b44cb = upstream (md5_verified true); sha256 dblp.dtd 2d864498...b1ef6 (match).
- Recount `subset-dblp.sh count --in datasets/.work/dblp/dblp-2026-11-01.xml.gz --label REAL-DATA --slices datasets/subsets/ds-db-net-core-2015-2023.yaml --out datasets/.work/subset/slice-counts-wdag.json`: exit 0; 128800 works; 13,073,341 records scanned; DOI 96.9%; ORCID 68.1%; no zero-hit prefix (conf/wdag 456 works).
- Build `subset-dblp.sh build ... --sizes 10000,30000,100000`: three runs, exit 0 (first under the original rule file; rebuilt twice after the prefix_verification edit changed rule_file_sha256; runs A and B "unchanged" for every size, 63 files byte-identical; the 16 data files identical to the first build too).
- Nesting: 10000 ⊂ 30000 ⊂ 100000 ⊂ 128800 distinct keys: True.
- validate-datasets.sh: exit 0, PASS, placeholders remain (UNVERIFIED=69, PENDING=21 before the last edits); `--strict`: exit 1, 90 markers (DBLP: source.data_urls[3].provenance, snapshot.release_naming, size.expected_uncompressed, exclusions[0].scope_note, exclusions[1].evidence, update_method.incremental/staleness, privacy_notes[2], limitations[4], [7], [8]; openalex/crossref/orcid PENDING until fetches; Semantic Scholar the rest).
- `bash -n` all pass; selftest.sh 95 passed, 0 failed (93/2 before the stale assertions were updated); shellcheck info only.

## Frozen figures (REAL-DATA)
Years 2015-2023: 11844, 12278, 13054, 13667, 14551, 14840, 14699, 16471, 17396. Types: inproceedings 80335, article 48465. Distinct DOIs 125,267; distinct ORCID iDs 68,989.
| Size | Works | Distinct DOIs | Distinct ORCID iDs | Bytes | sha256 |
|---|---|---|---|---|---|
| n10000 | 10000 | 9738 | 11354 | 1264681 | e0f61e3c5d03f53871e72b5cc4b0566f30ec48b90ec9cd7aea6c9e1a8aae058d |
| n30000 | 30000 | 29170 | 26169 | 3727735 | ce1d9b7347441afe7187056248cb94d8d6231c413ba02e45b8d45a6751e1826b |
| n100000 | 100000 | 97223 | 59159 | 12332894 | cab4e6c7c30c7a4e4e7f5f568dc7d1ad765dc21b9471b11d5e45b947ddbb27fb |
| full | 128800 | 125267 | 68989 | 15873105 | 37bf03c3a173406842fb41847993e5f5f35f9acbda478e3f39de076d209a2ec3 |
build-manifest.json f9d872cc1295248559bcdee17a06049295c1fdebe1765707fdf9935a90334492.
Networking dominance: networking and mobile 56.5% (72,734; 56.4/56.7/56.5% at 10k/30k/100k); databases and data management 21.6%; distributed systems and HPC 21.9%; core DS venues (OSDI, SOSP, NSDI, EuroSys, PODC, DISC, SoCC, FAST) 3,763 works (< 3%). Top-10 venues (49.5%): ICC 11568 (8.98%), GLOBECOM 11501 (8.93%), IoT-J 7701 (5.98%), IEEE BigData 6550 (5.09%), TWC 5392 (4.19%), WCNC 4630 (3.59%), CIKM 4413 (3.43%), FGCS 4378 (3.40%), INFOCOM 4375 (3.40%), Computer Networks 3252 (2.52%). (IEEE BigData ranks fourth, TWC fifth.) Limitation recorded: question topics from what the slice supports (wireless and mobile networking, IoT, communications, big data and data management).

## Open issues
- ORCID cap (human decision): orcids.txt is sorted by iD; the default cap 20,000 takes the first 20,000 of 59,159 iDs at n100000 — an iD-range slice, not a random sample (~35% of each size's iDs). Option A default; Option B `--max-records 59159 --max-requests 59159` (>= 99 min at 10 req/s). Filter ORCID output partial under A.
- slice-counts-wdag.json carries the earlier rule hash; selection parameters and data files identical.
- Uncompressed DBLP size UNVERIFIED (gzip -l unreliable above 4 GiB).
- Enrichment filter not exercised on REAL-DATA (fetches not run); FIXTURE selftest passes.
- Offline dry-run estimates: OpenAlex 973 work requests; Crossref 1945 requests at 8/s (>= 4 min, expect 15-40); ORCID 20,000 requests (>= 33 min); OpenAlex works cost USD 0.10 (script estimate, UNVERIFIED).
- Fetched ORCID records are personal data: untracked, private bucket, attribution (D-03 decision 7).
- Old RUNBOOK section 6 uploads the full dump and unfiltered root files; section 8 does not (the pipeline reads neither).

## Next commands (RUNBOOK section 8; Git Bash, repo root)
```bash
cd /c/Users/konum/Documents/scholarchain
export OPENALEX_API_KEY='...'; export CROSSREF_MAILTO='you@example.org'   # ORCID_ACCESS_TOKEN only if ORCID answers 401/403
R=datasets/.work/subset/ds-db-net-core-2015-2023; SUB=$R/n100000
bash datasets/scripts/fetch-enrichment.sh openalex --subset-dir $SUB --label REAL-DATA
bash datasets/scripts/fetch-enrichment.sh crossref --subset-dir $SUB --label REAL-DATA
bash datasets/scripts/fetch-enrichment.sh orcid    --subset-dir $SUB --label REAL-DATA
bash datasets/scripts/filter-enrichment.sh --subset-root $R --label REAL-DATA --sizes n10000,n30000,n100000
B=scholarchain-dev-raw-<acct>; D=2026-11-01; E=$(date -u +%F)
aws s3 cp datasets/.work/dblp/dblp.dtd s3://$B/raw/dblp/snapshot_date=$D/dblp.dtd
for S in n10000 n30000 n100000; do aws s3 cp $R/$S/ s3://$B/subset/dblp/snapshot_date=$D/subset_rule=dblp-subset-v1/size=$S/ --recursive; done
aws s3 cp $R/build-manifest.json s3://$B/subset/dblp/snapshot_date=$D/subset_rule=dblp-subset-v1/build-manifest.json
SZ=datasets/.work/enrichment-sized
aws s3 cp $SZ/openalex/ s3://$B/subset/openalex/snapshot_date=$E/subset_rule=openalex-subset-v1/ --recursive
aws s3 cp $SZ/crossref/ s3://$B/subset/crossref/snapshot_date=$E/subset_rule=crossref-subset-v1/ --recursive
aws s3 cp $SZ/orcid/    s3://$B/subset/orcid/snapshot_date=$E/subset_rule=orcid-subset-v1/ --recursive
aws s3 cp $SZ/filter-manifest.json s3://$B/subset/openalex/snapshot_date=$E/subset_rule=openalex-subset-v1/filter-manifest.json
```
Template keys: `{{RAW_SUBSET_PREFIX}}size={{SIZE}}/dblp-subset.xml.gz`, `{{RAW_DBLP_PREFIX}}dblp.dtd`, `{{ENRICH_<SRC>_PREFIX}}size={{SIZE}}/<file>.jsonl.gz`; SNAPSHOT=2026-11-01; SNAPSHOT_OPENALEX/CROSSREF/ORCID = fetch date E. Follow-up d4 fills the openalex/crossref/orcid manifest fields from the sidecars.
