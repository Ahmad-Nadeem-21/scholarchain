# Phase 15 retrieval runbook (human-run, Git Bash, repository root)

Owner: dataset-engineer. No agent runs these retrievals or the uploads. Durations are estimates
(UNVERIFIED until you time them). Everything run so far by tests is FIXTURE; these runs are REAL-DATA.
Replace `<acct>` with your AWS account id and `YYYY-MM-DD` with the snapshot you pin (2026-11-01 was the latest listed on 2026-11-11).

## 0. Environment (never commit these, never paste them into chat)

```bash
export CROSSREF_MAILTO='you@example.org'      # contact address for Crossref's polite pool
export OPENALEX_API_KEY='...'                 # optional but needed in practice (free key; keyless budget is USD 0.10/day)
export ORCID_ACCESS_TOKEN='...'               # optional; only if anonymous reads are refused (HTTP 401/403)
```

## 1. DBLP dump + DTD (about 1.03 GB; 5-30 min depending on bandwidth)

```bash
bash datasets/scripts/fetch-sample.sh --dataset dblp --snapshot YYYY-MM-DD --full --with-dtd --dry-run
bash datasets/scripts/fetch-sample.sh --dataset dblp --snapshot YYYY-MM-DD --full --with-dtd
```
Outputs in `datasets/.work/dblp/`: `dblp-YYYY-MM-DD.xml.gz`, `.sha256`, `.provenance.json` (snapshot_date, upstream_md5, md5_verified), `dblp.dtd` + sidecars. An interrupted run resumes from `.part` when repeated; an md5 or `gzip -t` failure removes the file.

## 2. Count candidate slices (one pass; about 15-40 min, UNVERIFIED)

```bash
bash datasets/scripts/subset-dblp.sh count --in datasets/.work/dblp/dblp-YYYY-MM-DD.xml.gz --label REAL-DATA
```
Writes `datasets/.work/subset/slice-counts.json` (+ sidecars) and prints per slice: works, by year, top venues, DOI% and ORCID%, whether it is in 110k-130k, include prefixes with 0 works, and prefixes with 0 records in any year/type. Send the printed table (or the JSON) back.

## 3. You choose the slice

Pick one file in `datasets/subsets/`. Edit its `include_key_prefixes` to drop prefixes the count shows have 0 records; add real ones you want. Tell dataset-engineer the choice so the frozen parameters can be written into the manifest (do not hand-edit the manifest).

## 4. Build the nested subsets (about 20-45 min)

```bash
bash datasets/scripts/subset-dblp.sh build --in datasets/.work/dblp/dblp-YYYY-MM-DD.xml.gz \
  --rule datasets/subsets/<chosen>.yaml --label REAL-DATA --sizes 10000,30000,100000
```
Output `datasets/.work/subset/<rule_id>/{n10000,n30000,n100000,full}/` (dblp-subset.xml.gz, keys.txt, dois.txt, orcids.txt, counts.json, sidecars) and `build-manifest.json`. Rerun is a no-op ("unchanged").

## 5. Enrichment fetches (use the `full` directory; `--dry-run` first on each)

```bash
SUB=datasets/.work/subset/<rule_id>/full
bash datasets/scripts/fetch-enrichment.sh openalex --subset-dir $SUB --label REAL-DATA --dry-run
bash datasets/scripts/fetch-enrichment.sh openalex --subset-dir $SUB --label REAL-DATA    # works then authors; about 1.3k + 2k+ list calls; 15-60 min; cost about USD 0.2-0.5 (estimate)
bash datasets/scripts/fetch-enrichment.sh crossref --subset-dir $SUB --label REAL-DATA    # batch mode: about 2.6k requests, 15-40 min; if mode.json says "single", 130k requests (about 4.5 h): stop and ask
bash datasets/scripts/fetch-enrichment.sh orcid    --subset-dir $SUB --label REAL-DATA    # at most 20000 iDs, about 40-90 min
```
Outputs in `datasets/.work/enrichment/<source>/`. Exit 3 = stopped by an API error or cap; repeat the same command to resume. A cap stop writes a file with `complete: false` in its provenance: do not upload it as final.

## 6. Upload (you run these; bucket pattern `scholarchain-dev-raw-<acct>`)

```bash
B=scholarchain-dev-raw-<acct>; D=YYYY-MM-DD       # DBLP snapshot date
aws s3 cp datasets/.work/dblp/ s3://$B/raw/dblp/snapshot_date=$D/ --recursive --exclude "*.part"
for S in n10000 n30000 n100000 full; do
  aws s3 cp datasets/.work/subset/<rule_id>/$S/ s3://$B/subset/dblp/snapshot_date=$D/subset_rule=dblp-subset-v1/size=$S/ --recursive
done
aws s3 cp datasets/.work/subset/<rule_id>/build-manifest.json s3://$B/subset/dblp/snapshot_date=$D/subset_rule=dblp-subset-v1/
# API sources: snapshot_date = UTC date of the fetch (E=YYYY-MM-DD). They are already restricted to the subset, so they go under subset/.
E=YYYY-MM-DD
aws s3 cp datasets/.work/enrichment/openalex/ s3://$B/subset/openalex/snapshot_date=$E/subset_rule=openalex-subset-v1/ --recursive --exclude "parts/*"
aws s3 cp datasets/.work/enrichment/crossref/ s3://$B/subset/crossref/snapshot_date=$E/subset_rule=crossref-subset-v1/ --recursive --exclude "parts/*"
aws s3 cp datasets/.work/enrichment/orcid/    s3://$B/subset/orcid/snapshot_date=$E/subset_rule=orcid-subset-v1/ --recursive --exclude "parts/*"
```
Hadoop inputs: `input.dblp-xml` = one `size=` prefix (never the parent: it would read all sizes); `scholarchain.hadoop.dblp.dtd-path` = the uploaded `dblp.dtd`; enrichment kinds point at the `.jsonl.gz` files. Real ORCID records are personal data: keep the bucket private.

## 7. Manifest fields to fill afterwards (dataset-engineer, next work order, from your outputs)

DBLP: snapshot_date, retrieval_date, size.*, checksums (sha256, md5), candidate_slice_sizes, frozen_parameters.*, subset_outputs.checksums/counts. Each API source: snapshot_date, retrieval_date, size.observed, record counts and match rates, checksums.local; OpenAlex cost; Crossref mode; ORCID status counts. Then `validate-datasets.sh --strict` should flag only what is still genuinely UNVERIFIED.
