# Frozen Phase 4 sample (test fixture)

Verbatim copies of Hadoop outputs from the ratified Phase 4 local pipeline over the committed
**synthetic** dataset samples (`datasets/samples/`). Lines are sorted (byte order); content is
unchanged. Entity resolution reads Hadoop outputs as data and never links Hadoop code.

| File | Source (under `modules/hadoop/target/test-runs/pipeline-a*/run=run_v1_aa2577283d060cc4d4153d33bb0d652c/`) | Lines | sha256 |
|---|---|---|---|
| `works.jsonl` | `dblp-extract/works/**/part-*` and `source-normalize/works/**/part-*` | 14 | `b919e767b16c17562d095b78fa80e4d96d09ae608b9acf0d57adc63235329fd8` |
| `profiles.jsonl` | `source-normalize/profiles/**/part-*` | 11 | `052888a5cc23c9d801c5ca23b3e04abb834cd3528bae07e96296fe4b09beef54` |
| `match-candidates.jsonl` | `match-candidates/match-candidates/**/part-*` | 251 | `1f0ed474757a29d51d9a9789eb637625bc47d8184f98885e2aa39b7287f8c98a` |

Provenance of every record: Phase 4 run `run:v1:aa2577283d060cc4d4153d33bb0d652c`, snapshot label
`synthetic-sample`, normalizer `hadoop-normalize-v2`, candidate features `hadoop-mc-features-v1`.
Phase 4 outputs are byte-identical across reruns (Phase 4 `LocalPipelineSpec`), so regenerating
them from the same commit gives the same files. These are not gold labels and contain none.
