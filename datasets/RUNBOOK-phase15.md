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
Output `datasets/.work/subset/<rule_id>/{n10000,n30000,n100000,full}/` (dblp-subset.xml.gz and the uncompressed dblp-subset.xml, keys.txt, dois.txt, orcids.txt, counts.json, sidecars) and `build-manifest.json` (sha256 and bytes of both the .xml and the .xml.gz, D-07 item 7). Rerun is a no-op ("unchanged").

## 5. Enrichment fetches (use the `full` directory; `--dry-run` first on each)

```bash
SUB=datasets/.work/subset/<rule_id>/full
bash datasets/scripts/fetch-enrichment.sh openalex --subset-dir $SUB --label REAL-DATA --dry-run
bash datasets/scripts/fetch-enrichment.sh openalex --subset-dir $SUB --label REAL-DATA    # works then authors; about 1.3k + 2k+ list calls; 15-60 min; cost about USD 0.2-0.5 (estimate)
bash datasets/scripts/fetch-enrichment.sh crossref --subset-dir $SUB --label REAL-DATA    # batch mode: about 2.6k requests, 15-40 min; if mode.json says "single", 130k requests (about 4.5 h): stop and ask
bash datasets/scripts/fetch-enrichment.sh orcid    --subset-dir $SUB --label REAL-DATA    # at most 20000 iDs, about 40-90 min
```
Outputs in `datasets/.work/enrichment/<source>/`. Exit 3 = stopped by an API error or cap; repeat the same command to resume. A cap stop writes a file with `complete: false` in its provenance: do not upload it as final.

## 5b. Filter the enrichment to each nested subset (offline, about 1-5 min; D-03 decision 8)

```bash
bash datasets/scripts/filter-enrichment.sh --subset-root datasets/.work/subset/<rule_id> --label REAL-DATA
```
Reads the four files of section 5 (refuses inputs whose provenance says `complete: false`, whose sha256 differs from the sidecar, or whose id lists are not nested) and writes
`datasets/.work/enrichment-sized/<source>/size=<n10000|n30000|n100000|full>/<name>.jsonl.gz` with `.sha256` and `.provenance.json`, plus `filter-manifest.json` (counts and match rates per size).
Rules: OpenAlex works and Crossref works by DOI, ORCID by iD, OpenAlex authors by the author ids of the kept works. A rerun prints "unchanged". No network. Fetched ORCID records stay untracked (D-03 decision 7; ORCID must be attributed in the report).

## 6. Upload (you run these; bucket pattern `scholarchain-dev-raw-<acct>`)

The DBLP upload lines below (the `raw/dblp` and `subset/dblp` `--recursive` copies, lines 68-72) are SUPERSEDED for the frozen run by section 8.3 (D-07: uncompressed `dblp-subset.xml`, one `aws s3 cp` per file, no recursion). Do not run them. The API-source lines (73-77, `--exclude "parts/*"`) and 6b stay valid for enrichment; the ORCID fetch itself follows section 8.1 (option C).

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

### 6b. Per-size enrichment (after section 5b)

The enrichment commands below are still current and are repeated in 8.3. Only the DBLP parts of section 6 are superseded.

```bash
SZ=datasets/.work/enrichment-sized
aws s3 cp $SZ/openalex/ s3://$B/subset/openalex/snapshot_date=$E/subset_rule=openalex-subset-v1/ --recursive
aws s3 cp $SZ/crossref/ s3://$B/subset/crossref/snapshot_date=$E/subset_rule=crossref-subset-v1/ --recursive
aws s3 cp $SZ/orcid/    s3://$B/subset/orcid/snapshot_date=$E/subset_rule=orcid-subset-v1/ --recursive
aws s3 cp $SZ/filter-manifest.json s3://$B/subset/openalex/snapshot_date=$E/subset_rule=openalex-subset-v1/filter-manifest.json
```
The `size=<label>/` folders land under each source prefix, next to the unfiltered root files (which equal `size=full`).

Required template change (infra-engineer, `scripts/pipeline-input-template.json` and its .md): the Hadoop enrichment inputs become per-size.
```
"-D", "scholarchain.hadoop.input.openalex-works={{ENRICH_OPENALEX_PREFIX}}size={{SIZE}}/openalex-works.jsonl.gz",
"-D", "scholarchain.hadoop.input.openalex-authors={{ENRICH_OPENALEX_PREFIX}}size={{SIZE}}/openalex-authors.jsonl.gz",
"-D", "scholarchain.hadoop.input.crossref-works={{ENRICH_CROSSREF_PREFIX}}size={{SIZE}}/crossref-works.jsonl.gz",
"-D", "scholarchain.hadoop.input.orcid-records={{ENRICH_ORCID_PREFIX}}size={{SIZE}}/orcid-records.jsonl.gz",
```
`{{SIZE}}` is the existing size label (`n10000`, `n30000`, `n100000`, `full`), the one the DBLP input already uses. The `ENRICH_*_PREFIX` parameters keep their meaning (`.../subset_rule=<ds>-subset-v1/`), so no new parameter is needed. The .md raw-layout section should say the files sit under `size=<label>/`.

Hadoop inputs: `input.dblp-xml` = the one file `size=<label>/dblp-subset.xml` (D-07; never the parent prefix: it would read all sizes); `scholarchain.hadoop.dblp.dtd-path` = the uploaded `dblp.dtd`; enrichment kinds point at the `.jsonl.gz` files. Real ORCID records are personal data: keep the bucket private, never commit them (`datasets/.work/` is git-ignored), and attribute ORCID in the report (D-03 decision 7).

## 7. Manifest fields to fill afterwards (dataset-engineer, next work order, from your outputs)

DBLP: snapshot_date, retrieval_date, size.*, checksums (sha256, md5), candidate_slice_sizes, frozen_parameters.*, subset_outputs.checksums/counts. Each API source: snapshot_date, retrieval_date, size.observed, record counts and match rates, checksums.local; OpenAlex cost; Crossref mode; ORCID status counts. Then `validate-datasets.sh --strict` should flag only what is still genuinely UNVERIFIED.

## 8. Frozen run, exact commands (dblp-subset-v1, dblp-2026-11-01; D-04, 2026-11-13)

Status (REAL-DATA, built 2026-11-13): slice `ds-db-net-core-2015-2023` (`conf/disc` replaced by `conf/wdag`), 128,800 works, frozen as `dblp-subset-v1`. Nested subsets under `datasets/.work/subset/ds-db-net-core-2015-2023/`: n10000, n30000, n100000 (distinct DOIs 97,223 and distinct ORCID iDs 59,159 at 100k), full (128,800; not used for enrichment or experiment A). Sections 1 to 4 are done. The slice is networking-dominated (56.5 percent of works): choose benchmark question topics from what it supports (wireless and mobile networking, IoT, communications, big data and data management).

Git Bash, repository root. `<acct>` = your AWS account id. Never paste keys into chat or commit them.

```bash
cd /c/Users/konum/Documents/scholarchain
export OPENALEX_API_KEY='...'              # free OpenAlex key
export CROSSREF_MAILTO='you@example.org'
# export ORCID_ACCESS_TOKEN='...'          # only if anonymous ORCID reads return 401/403
R=datasets/.work/subset/ds-db-net-core-2015-2023
SUB=$R/n100000                             # largest nested subset: its lists cover 10k and 30k
```

### 8.0 Uncompressed DBLP subsets (D-07 item 7; offline, about 1 min, no network)

The subsets go to S3 UNCOMPRESSED so experiment A runs several mappers and exercises split-boundary handling. The gzip files stay as the provenance originals under `raw/`. The build written on 2026-11-13 holds only the .gz; this adds the .xml files and the xml fields of `build-manifest.json`. A fresh `subset-dblp.sh build` writes the same files itself.

```bash
bash datasets/scripts/subset-dblp.sh materialize --dir $R     # run it twice: the second run prints "unchanged" for every file
```
Each `<size>/dblp-subset.xml` is the decompressed `dblp-subset.xml.gz` (gzip decompression is deterministic: the rerun and a fresh build give byte-identical files, selftest-checked) with `.sha256` and `.provenance.json`; `build-manifest.json` records `xml_sha256`, `xml_bytes`, `xml_gz_sha256`, `xml_gz_bytes` per size. Local sizes and checksums are in `datasets/dataset-manifest.yaml` (`dblp.subset_outputs.checksums`). Verify without trusting the sidecar: `gzip -dc $R/n10000/dblp-subset.xml.gz | sha256sum` must equal `sha256sum $R/n10000/dblp-subset.xml`.

Prologue of every subset file (kept byte for byte from the dump): `<?xml version="1.0" encoding="ISO-8859-1"?>`, then `<!DOCTYPE dblp SYSTEM "dblp-2023-06-28.dtd">`, then `<dblp>`. It is a SYSTEM reference with no internal subset; the named entities (`&uuml;`, ...) resolve only through `scholarchain.hadoop.dblp.dtd-path` (the uploaded `dblp.dtd`, section 8.3). The DOCTYPE names the dated file `dblp-2023-06-28.dtd`, the retrieved DTD is the rolling `https://dblp.org/xml/dblp.dtd` of 2026-11-13: that they declare the same entities is UNVERIFIED.

### 8.1 API fetches over the 100k lists (dry-run first; each is resumable: rerun the same command after exit 3)

```bash
# OpenAlex: works then authors (default --stage all). 97,223 DOIs, 973 work requests + about 1.5x for authors.
# Estimate: 10-30 min, cost about USD 0.10 for works plus about USD 0.15 for authors (list calls at USD 0.0001; UNVERIFIED), cap 3000 requests.
bash datasets/scripts/fetch-enrichment.sh openalex --subset-dir $SUB --label REAL-DATA --dry-run
bash datasets/scripts/fetch-enrichment.sh openalex --subset-dir $SUB --label REAL-DATA

# Crossref: 97,223 DOIs, batch mode about 1,945 requests at <= 8/s: at least 4 min, expect 15-40 min.
# If .work/enrichment/crossref/mode.json says "single" (about 97k requests, hours): stop and ask.
bash datasets/scripts/fetch-enrichment.sh crossref --subset-dir $SUB --label REAL-DATA --dry-run
bash datasets/scripts/fetch-enrichment.sh crossref --subset-dir $SUB --label REAL-DATA

# ORCID, option C (D-07): all iDs of the 10k subset first (11,354), then fill to 20,000 from the other
# iDs of the 100k list in a fixed hash order. Deterministic: priority iDs sorted ascending, then the rest
# ascending by the first 8 bytes (big endian) of sha256("orcid-fill-hash-v1" + 0x1f + iD), ties by iD.
# The dry run prints the selection (counts, priority-list sha256, selected-ids sha256); no network.
bash datasets/scripts/fetch-enrichment.sh orcid --subset-dir $SUB --label REAL-DATA --orcid-priority-list $R/n10000/orcids.txt --dry-run
bash datasets/scripts/fetch-enrichment.sh orcid --subset-dir $SUB --label REAL-DATA --orcid-priority-list $R/n10000/orcids.txt
# At least 33 min at 10/s for 20,000 iDs. The default cap (20000) is the selection size; the priority iDs
# are requested first, so a cap stop never loses them. Option A (no --orcid-priority-list) and option B
# (--max-records 59159 --max-requests 59159) remain available but were not chosen.
```

Check each run's `.provenance.json` for `"complete": true` before the next step (a cap stop writes `complete: false`).

### 8.2 Filter to the nested sizes (offline, 1-5 min; run after 8.1; excludes `full` because enrichment was fetched for n100000 only)

```bash
bash datasets/scripts/filter-enrichment.sh --subset-root $R --label REAL-DATA --sizes n10000,n30000,n100000
```
Output: `datasets/.work/enrichment-sized/<openalex|crossref|orcid>/size=<n10000|n30000|n100000>/<file>.jsonl.gz` and `filter-manifest.json`.

### 8.3 Uploads (bucket `scholarchain-dev-raw-<acct>`; bucket stays private, ORCID records are personal data)

Every DBLP command (raw/ and subset/) copies ONE named file (`aws s3 cp SRC KEY`): no `--recursive`, no `sync`, no delete, no overwrite of another prefix. The enrichment `size=` folders further down are the only `--recursive` uploads (explained after the block); they also delete nothing.

```bash
B=scholarchain-dev-raw-<acct>
D=2026-11-01                  # DBLP snapshot_date (SNAPSHOT)
E=$(date -u +%F)              # UTC date of the API fetches; use the date in the openalex-works provenance if the fetch spanned midnight
W=datasets/.work
# raw/: the DTD (RAW_DBLP_PREFIX, read by scholarchain.hadoop.dblp.dtd-path) and the gzip originals (provenance only, the pipeline never reads them)
for f in dblp.dtd dblp.dtd.sha256 dblp.dtd.provenance.json; do
  aws s3 cp $W/dblp/$f s3://$B/raw/dblp/snapshot_date=$D/$f
done
for f in dblp-2026-11-01.xml.gz dblp-2026-11-01.xml.gz.sha256 dblp-2026-11-01.xml.gz.provenance.json; do   # 1.04 GiB, one multipart upload
  aws s3 cp $W/dblp/$f s3://$B/raw/dblp/snapshot_date=$D/$f
done
for S in n10000 n30000 n100000; do                    # the subset gzip originals, next to the dump, under their own prefix
  for f in dblp-subset.xml.gz dblp-subset.xml.gz.sha256 dblp-subset.xml.gz.provenance.json; do
    aws s3 cp $R/$S/$f s3://$B/raw/dblp/snapshot_date=$D/subset_rule=dblp-subset-v1/size=$S/$f
  done
done
# subset/: the UNCOMPRESSED subsets (RAW_SUBSET_PREFIX + size=<label>/dblp-subset.xml, the single file the pipeline reads), id lists and counts
for S in n10000 n30000 n100000; do
  for f in dblp-subset.xml dblp-subset.xml.sha256 dblp-subset.xml.provenance.json keys.txt dois.txt orcids.txt counts.json; do
    aws s3 cp $R/$S/$f s3://$B/subset/dblp/snapshot_date=$D/subset_rule=dblp-subset-v1/size=$S/$f
  done
done
aws s3 cp $R/build-manifest.json s3://$B/subset/dblp/snapshot_date=$D/subset_rule=dblp-subset-v1/build-manifest.json
# Per-size enrichment: ENRICH_<SRC>_PREFIX = s3://$B/subset/<src>/snapshot_date=$E/subset_rule=<src>-subset-v1/ , then size=<label>/<file>
SZ=$W/enrichment-sized
aws s3 cp $SZ/openalex/ s3://$B/subset/openalex/snapshot_date=$E/subset_rule=openalex-subset-v1/ --recursive
aws s3 cp $SZ/crossref/ s3://$B/subset/crossref/snapshot_date=$E/subset_rule=crossref-subset-v1/ --recursive
aws s3 cp $SZ/orcid/    s3://$B/subset/orcid/snapshot_date=$E/subset_rule=orcid-subset-v1/ --recursive
aws s3 cp $SZ/filter-manifest.json s3://$B/subset/openalex/snapshot_date=$E/subset_rule=openalex-subset-v1/filter-manifest.json
# verify the exact keys the template reads, and the sizes
aws s3 ls s3://$B/subset/dblp/snapshot_date=$D/subset_rule=dblp-subset-v1/ --recursive | grep 'dblp-subset.xml$'
aws s3 ls s3://$B/subset/openalex/snapshot_date=$E/subset_rule=openalex-subset-v1/ --recursive | grep jsonl.gz
```
The per-size enrichment copies keep the existing `--recursive` upload of the `enrichment-sized` folders (an upload only, copies new keys; nothing is deleted). The DBLP subset files above are per-file as D-07 item 7 asks. `full` (128,800 works) stays local: not used for enrichment or experiment A.
Local sizes (bytes) to compare with `aws s3 ls`: n10000 5,859,408 .xml / 1,264,681 .xml.gz; n30000 17,573,844 / 3,727,735; n100000 58,554,170 / 12,332,894; dump .xml.gz 1,116,142,729.

Template status: the DBLP input key is `{{RAW_SUBSET_PREFIX}}size={{SIZE}}/dblp-subset.xml` (the template now reads the uncompressed `.xml`, done by infra-engineer). Experiment A needs an explicit `mapreduce.input.fileinputformat.split.maxsize`: at the EMRFS block size (128 MiB, UNVERIFIED) every subset is one mapper. Expected mappers (FileInputFormat rule, a chunk is cut while remaining/splitSize > 1.1, computed from the exact byte sizes): split.maxsize 32 MiB gives n10000 1, n30000 1, n100000 2; 16 MiB gives 1, 1, 4; 8 MiB gives 1, 2, 7; 4 MiB gives 2, 5, 14.

Keys the template reads (scripts/pipeline-input-template.json, read-only check): `{{RAW_SUBSET_PREFIX}}size={{SIZE}}/dblp-subset.xml` (D-07; the template now reads this `.xml` file), `{{RAW_DBLP_PREFIX}}dblp.dtd`, `{{ENRICH_OPENALEX_PREFIX}}size={{SIZE}}/openalex-works.jsonl.gz` and `openalex-authors.jsonl.gz`, `{{ENRICH_CROSSREF_PREFIX}}size={{SIZE}}/crossref-works.jsonl.gz`, `{{ENRICH_ORCID_PREFIX}}size={{SIZE}}/orcid-records.jsonl.gz`. Pipeline parameters: SNAPSHOT = `2026-11-01`; SNAPSHOT_OPENALEX / SNAPSHOT_CROSSREF / SNAPSHOT_ORCID = the fetch date E.
The unfiltered root files of `datasets/.work/enrichment/` are not uploaded (the pipeline reads only the per-size copies).
