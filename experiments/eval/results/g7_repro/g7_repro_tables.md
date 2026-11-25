# Group 7: reproducibility (COMPLETE)

Full sbt check: 3279 tests, 0 failed, full `sbt check`, 2026-11-23 20:44 CST (local) (human record; found in both files: True).


## Phase 14 plan checksums

| plan dir | add/change/destroy/replace | plan_sha256 | apply exit |
|---|---|---|---|
| 62f354700591-20261109T232719Z (apply 1) | 226/0/0/0 | 74fd134b1b00770179b2e2d38585bc96370d032116777e93e666e953fb993e51 | 1 |
| 419c05d9b119-20261110T005451Z (apply 2) | 32/1/3/3 | d1facb3a850b723a2265bf8f8073dde11757e8c532d2da72537b499f0620adbf | 1 |
| d803e879ef10-20261110T030526Z (apply 3) | 15/1/7/6 | 8f8d71b88a1cee7d8283679b718e6f51c5b580aaed956dc6a5b8089f14e16e50 | 1 |
| 8107c7dffe49-20261110T054242Z (apply 4) | 10/3/7/6 | f2a6b5273dc5996358118dbcbc42a14b1f321fbc510f014bd4decb1adcab0132 | 1 |
| 4985a1feb89d-20261110T064621Z (gate failed) | 7/3/7/6 | d1a9cd1552664ffabbf673a6b68a665dc5eb0d47e7edfb8d73dbe42d79a9a226 | not applied |
| 62623449db02-20261110T073114Z (apply 5) | 6/3/6/5 | 4e5eef78c7c1fe53e22337e85fa430f7e...46cf26cb321c3e4a7a0 (prefix and suffix only; D-14 gives 4e5eef78...c3e4a7a0. The middle was mangled by redaction while reading, so not reproduced here; the full value is in the archive) | 0 |
| 5e7f433d5682-20261111T041301Z | 5/3/5/5 | ac32c45f1124d7d2f6251dfb2a0baa4ca2cc097571f5fed4945873c67c65c185 | 0 |
| 5e7f433d5682-20261111T043302Z (S7) | 0/1/0/0 | 0290041dbf864e7b8efefcf36e90a5fa38d9c020789fc36fa91c32258d1947f8 | 0 |
| e33dcc9d7520-20261111T220835Z (full redeploy) | 136/0/5/5, 10 IAM | 7c8462ac38a421ac4f1f1c70286056c35ab6e431b3d2d10ee24c2ca41b8bd8a7 | 0 |
| e33dcc9d7520-20261111T230438Z (S7, final) | 0/1/0/0 | c0e0fb007e868596b79216f952226edc9d912bca5030e9230d2b3bee0d6de97d | 0 |


Final run manifest equal to approved: True; teardown plan checksum equal to apply record: True.


## Regeneration commands

| what | command | outputs |
|---|---|---|
| freeze (run once, before any result; refuses to run when raw/SHA256SUMS exists) | `python experiments/eval/scripts/freeze.py --resolve-dir <dir> --resolve-log <file>` | raw/**, raw/SHA256SUMS, raw/POINTERS.tsv |
| raw addendum v1.1 (run once; append-only, never overwrites) | `python experiments/eval/scripts/addendum_v1_1.py` | raw/g1_er/real-n10000/gold-overlap-probe-v2.json, raw/POINTERS-ADDENDUM-v1.1.tsv, raw/SHA256SUMS-ADDENDUM-v1.1 |
| G1 entity resolution (PRELIMINARY) | `python experiments/eval/scripts/eval_g1_er.py` | results/g1_er/ |
| G2 graph correctness | `python experiments/eval/scripts/eval_g2_graph.py` | results/g2_graph/ |
| G3 retrieval (PRELIMINARY) | `python experiments/eval/scripts/eval_g3_retrieval.py [--run FILE.json]` | results/g3_retrieval/ |
| G4 answer quality (PRELIMINARY) | `python experiments/eval/scripts/eval_g4_answers.py` | results/g4_answers/ |
| G5 performance and elasticity | `python experiments/eval/scripts/eval_g5_perf.py` | results/g5_perf/ |
| G6 agentic factory | `python experiments/eval/scripts/eval_g6_factory.py` | results/g6_factory/ |
| G7 reproducibility | `python experiments/eval/scripts/eval_g7_repro.py` | results/g7_repro/ |
| plots | `python experiments/eval/scripts/eval_plots.py` | results/plots/*.png, *.svg |
| self-test of the metric functions | `python -m unittest discover -s experiments/eval/tests -v` | stdout |
| everything (not freeze) | `bash experiments/eval/scripts/run_all.sh` | results/** |
| verify raw files | `cd experiments/eval/raw && sha256sum -c SHA256SUMS && sha256sum -c SHA256SUMS-ADDENDUM-v1.1` | stdout |
| verify derived results are byte-identical after a rerun | `python experiments/eval/scripts/hash_results.py --check` | IDENTICAL or DIFFERENT |
