# datasets/

Owner: dataset-engineer (sole writer of `datasets/**`).

| Path | Content |
|---|---|
| `dataset-manifest.yaml` | Source, license, snapshot, format, size, S3 prefixes, checksums, subset rule, schema, linkage keys, update method, limitations, privacy notes, and validation commands for DBLP, OpenAlex, ORCID, Crossref, and Semantic Scholar. License and privacy records live in each entry. |
| `schemas/` | Schema notes: `manifest-fields.md` (manifest fields and sidecar formats) and one note per dataset. |
| `samples/` | Small **synthetic** sample files with a linked fictional scenario, plus `SHA256SUMS`. See `samples/README.md`. |
| `scripts/` | Bounded retrieval, sample extraction, validation, checksum, and self-test scripts. |
| `.work/` | Untracked output of bounded fetches and real extracts (ignored by `datasets/.gitignore`). |

Most upstream facts are still `UNVERIFIED:`: the run that wrote this tree had no network
access. The validator lists every placeholder.

## Commands

All commands are offline unless noted. Run them from the repository root.

```bash
bash datasets/scripts/validate-datasets.sh            # manifest + samples + checksums; lists placeholders
bash datasets/scripts/validate-datasets.sh --strict   # also fails while UNVERIFIED/PENDING remain
bash datasets/scripts/selftest.sh                     # offline tests of all scripts
bash datasets/scripts/update-sample-checksums.sh      # after an intentional sample edit

# Network (needs an approved work order). Bounded to 1 MiB by default:
bash datasets/scripts/fetch-sample.sh --dataset dblp --dry-run
bash datasets/scripts/fetch-sample.sh --dataset dblp
bash datasets/scripts/make-sample.sh --format dblp-xml \
  --in datasets/.work/dblp/dblp.xml.gz.first-1048576-bytes \
  --out datasets/.work/dblp/sample-100.xml --records 100
```

## Safety rules

- No script downloads a full corpus by default. `fetch-sample.sh` writes at most 1 MiB
  unless `--max-bytes` (ceiling 64 MiB) or the explicit `--full` flag is given.
  `make-sample.sh` extracts at most 10000 records unless `--large` is given.
- Scripts never write under `datasets/samples/`; committed samples are synthetic only.
- Scripts never write to S3. Bucket names are never literal; prefixes use
  `${SCHOLARCHAIN_RAW_BUCKET}`.
- API keys are referenced only by environment variable name (`S2_API_KEY`) and are passed
  to `curl` on stdin, never on the command line or in output. While an auth header is
  set, `fetch-sample.sh` refuses every HTTP redirect, because curl would forward a
  custom header to the redirect host.
- Requirements: bash, curl (network commands only), gzip, sha256sum or shasum, Python
  3.8+ with PyYAML (validator).
