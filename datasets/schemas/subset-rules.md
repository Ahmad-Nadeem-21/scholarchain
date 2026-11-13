# DBLP subset rule files (`datasets/subsets/*.yaml`)

Owner: dataset-engineer. Tool: `datasets/scripts/subset-dblp.sh` (`lib/subset_dblp.py`). Validated by M9.

| Key | Meaning |
|---|---|
| `kind` | `candidate-slice` |
| `rule_id` | equals the file name stem |
| `years.from`, `years.to` | inclusive, from the record's `<year>`; a record without a year is not selected |
| `types` | DBLP record element names to treat as works (candidates: article, inproceedings) |
| `include_key_prefixes` | key prefixes matched at a path-segment boundary (`conf/sigmod` matches `conf/sigmod/X`, not `conf/sigmodx/X`); empty = every key |
| `exclude_key_prefixes` | same matching; always contains `journals/corr` and `reference` (D-01 decision 3; M9 enforces) |
| `record_limit` | keep the lowest-hash works when the slice is larger |
| `seed` | part of the selection hash |
| `prefix_verification` | which prefixes are confirmed (none yet) and from what |

Selection order: `sha256("dblp-subset-hash-v1" 0x1f seed 0x1f dblp_key)`, first 8 bytes big endian; ties by
file order. Nested subsets are the n lowest-ranked works, so 10k within 30k within 100k within full.
Counts (`count`) ignore `record_limit` and report `works_after_record_limit` separately.

Venue prefix status: all UNVERIFIED (dblp.org returned a bot challenge, HTTP 202, on 2026-11-11; the repository
holds no real non-reference DBLP record). `count` lists every prefix with zero records in any year or type.
