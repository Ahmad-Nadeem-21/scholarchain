# Dataset manifest fields (`datasets/dataset-manifest.yaml`)

Schema note version: `manifest-fields-v1` (manifest_version 1). Owner: dataset-engineer.

The required content comes from `docs/course-spec.md` lines 469-489 (Dataset manifest)
and the Phase 3 work order (spec lines 1064-1104). `datasets/scripts/validate-datasets.sh`
enforces every field marked **required** below.

## Value markers

| Marker | Meaning |
|---|---|
| `UNVERIFIED: <what to confirm and where>` | Not confirmed from a primary source in a dataset-engineer run. Never a fact. |
| `PENDING: <step that produces it>` | Known only after a real retrieval (observed size, local checksum, chosen snapshot). |

The validator prints every marker with its path. `--strict` makes any marker a failure;
use it as the gate before the integrated run.

## Top level

| Field | Required | Notes |
|---|---|---|
| `manifest_version` | yes | Integer. Currently `1`. |
| `owning_agent` | yes | `dataset-engineer`. |
| `s3_layout` | yes | `bucket_variable`, `raw_prefix_template`, `subset_prefix_template`. Bucket is a variable, never a literal. |
| `sample_policy` | yes | Location, synthetic statement, `max_file_bytes`, `checksum_file`. |
| `datasets` | yes | Mapping of dataset ID to entry. IDs: `dblp`, `openalex`, `orcid`, `crossref`, `semantic_scholar`. |
| `known_unresolved_dataset_questions` | yes | List of `{id, question, owner}`. |

## Dataset entry

| Field | Required | Spec item |
|---|---|---|
| `name`, `purpose`, `role`, `required` | yes | Name and purpose |
| `owning_agent` | yes | Owning agent |
| `source.official_url`, `source.official_url_provenance`, `source.documentation_urls`, `source.availability` | yes | Official source and documentation links; actual availability (spec line 453) |
| `source.data_urls` | yes (may be empty with `data_urls_status`) | Retrieval source |
| `license.value`, `license.verified`, `license.verification_source`, `license.attribution_required`, `license.redistribution_of_extracts` | yes | License or reuse terms. `verified: false` requires `value` to start with `UNVERIFIED:`. |
| `snapshot.snapshot_date`, `snapshot.retrieval_date`, `snapshot.release_naming` | yes | Snapshot or retrieval date |
| `retrieval.bounded_command`, `retrieval.bounded_default`, `retrieval.sample_command`, `retrieval.full_command` | yes | Retrieval command or script |
| `format.file_format`, `format.compression`, `format.encoding`, `format.record_boundary` | yes | File format and compression |
| `size.expected_compressed`, `size.expected_uncompressed`, `size.expected_record_count`, `size.observed` | yes | Expected and observed size |
| `s3_prefixes.raw`, `s3_prefixes.subset` | yes | S3 raw prefix. Must start with `s3://${SCHOLARCHAIN_RAW_BUCKET}/` and contain `<dataset_id>/snapshot_date=${SNAPSHOT_DATE}/`. |
| `checksums.algorithm`, `checksums.local`, `checksums.upstream_published`, `checksums.etag_policy` | yes | SHA-256 checksum, ETag policy, or equivalent |
| `schema.scholarchain_schema_version`, `schema.schema_note`, `schema.upstream_schema`, `schema.upstream_schema_version` | yes | Schema version. `schema_note` must exist. |
| `subset_rule.version`, `subset_rule.smoke`, `subset_rule.integrated_run`, `subset_rule.parameters_from_config` | yes | Selected subset rule. Numeric parameters come from configuration. |
| `subset_rule.version_note` | no | Why the version did or did not change with the last rule edit. |
| `subset_rule.exclusions` | no (non-empty list when present; validator check M8) | Record classes dropped by the rule. Each item: `id` (unique within the dataset), `match` (`field`, `op` = `prefix` or `equals`, `value`, all strings), `applies_to` (list from `smoke`, `integrated_run`), `disposition` (must be `excluded`), `decision` (who decided, when), `rationale`, `evidence` (sources of the cited figures). Optional `scope_note`. Excluded records are dropped by rule; they are not rejects. A class that is kept but flagged is not an exclusion and does not go here. Changing exclusions after a subset of that version has been produced requires a new subset version. |
| `update_method.strategy`, `update_method.incremental`, `update_method.staleness` | yes | Incremental update strategy; known staleness |
| `linkage_keys.keys`, `linkage_keys.provenance` | yes | Linkage fields |
| `privacy_notes` | yes, non-empty list | Personal data and privacy considerations |
| `limitations` | yes, non-empty list | Known omissions or quality limitations |
| `validation_commands` | yes, non-empty list | Validation commands |
| `sample.files`, `sample.synthetic`, `sample.schema_note` | yes | Sample files must exist and be listed in `datasets/samples/SHA256SUMS`. |
| `open_questions` | yes (may be empty) | Per-dataset unresolved items |
| `access_credentials` | no | Environment variable **names** only. Never values. |

## S3 prefix layout

```
s3://${SCHOLARCHAIN_RAW_BUCKET}/raw/<dataset_id>/snapshot_date=${SNAPSHOT_DATE}/
s3://${SCHOLARCHAIN_RAW_BUCKET}/subset/<dataset_id>/snapshot_date=${SNAPSHOT_DATE}/subset_rule=<subset_rule_version>/
```

`SNAPSHOT_DATE` is `YYYY-MM-DD`. A new retrieval always writes a new `snapshot_date`
prefix; existing prefixes are never overwritten. `SCHOLARCHAIN_RAW_BUCKET` is a proposed
name that must match domain-engineer's configuration contract.

## Retrieval provenance sidecar

`datasets/scripts/fetch-sample.sh` writes, next to each retrieved file `<f>`:

- `<f>.sha256`: one line in `sha256sum` format (`<hex>  <basename>`).
- `<f>.provenance.json`: `dataset`, `source_url` (query string removed), `retrieved_at_utc`,
  `bounded` (bool), `max_bytes` (null when `--full`), `bytes_written`, `sha256`,
  `script`, `script_version`.

The sidecar has no `snapshot_date`. The snapshot date is a human choice made at the first
approved retrieval (manifest question Q3) and is recorded in the manifest, never inferred
by a script. `retrieved_at_utc` fills the manifest's `snapshot.retrieval_date`.

`datasets/scripts/make-sample.sh` writes `<out>.sha256` and `<out>.provenance.json`
with `input`, `input_sha256`, `format`, `records_requested`, `records_written`,
`input_truncated`, `script_version`.
