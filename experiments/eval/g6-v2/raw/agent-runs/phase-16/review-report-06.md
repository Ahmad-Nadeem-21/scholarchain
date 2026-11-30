# Phase 16 change set 4: code-reviewer pass (P16-CS4-R), assembled by the orchestrator

Scope: experiment-engineer work order P16-CS4-X1. It covers:
- the frozen n100000 v3 HEAP-SENSITIVITY evidence: the 12g OOM run, two 20g attempts the human stopped for memory reasons, and the human's timeline;
- the SF-3 update with the 8g (426 s) and 12g (744 s) data points, and the human's decision that distributed or partitioned ER is out of scope and the integrated real-data run stays at n10000;
- the review-05 repairs F1 to F9, including the `SHA256SUMS.from-run` to `SHA256SUMS-from-run` rename;
- the heap flags and a 1g minimum in the usage text of `experiments/A/local-v3/run-er-v3-spark.sh`.

Only `experiments/**` was touched.

**Verdict: APPROVE** (critical 0, major 0, minor 1, nit 3). It was conditional on checks (a) to (c) below, which all passed.

| # | Sev | Where | Finding |
|---|---|---|---|
| 1 | minor | `experiments/A/local-v3-n100000/scalability-finding-SF-3.md:27,34` | It cites `raw/human-timeline/timeline.txt`, but that path does not exist under `local-v3-n100000/raw/`. It should be `../local-v3-n100000-heap/raw/human-timeline/timeline.txt`. |
| 2 | nit | heap `results.md:23`, `SF-3.md:18` | The frame `ResolveCli$.run(ErCli.scala:188)` is not in the log. The `:188` frame is a lambda in `run` (`er-run.log:10`); `run` itself is at `:183`. The conclusion is correct. |
| 3 | nit | `SF-3.md:22` | 12 GiB / 5,995,333 is about 2,149 bytes per candidate, not 2,148. |
| 4 | nit | both `results.md:3` | The verifier discovers the renamed sums only after the files are tracked. |

Verified by the reviewer: all 12g figures, including the stack trace through `Resolver.scala:908` and `ErCli.scala:188`, which confirms that loading finished and the resolve and write stages were never reached; MemFree 15,517,308 kB, with the human's ~15.7 GB attributed to the timeline; the unexplained 09:59:17Z timeline stamp; both 20g attempts and how far each got; the verbatim timeline, with its "SF-1/SF-2 passed" cited only as the human's note; F1 to F9 closed, with the F5 window arithmetic correct; an unchanged 8g default path and guards; and that both old `.from-run` files were tracked, so their deletions stage correctly.

Evidence the orchestrator ran read-only on 2026-11-26:
- (a) `sha256sum -c --quiet` passes for `SHA256SUMS` and `SHA256SUMS-from-run` in `local-v3-n10000/raw` and `local-v3-n100000/raw`, for `SHA256SUMS` and `SHA256SUMS-from-run` in `heap12g`, and for `SHA256SUMS` in `heap20g-attempt1`, `heap20g-attempt2` and `human-timeline`.
- (b) `timeline.txt` and the three `driver.out` copies are `cmp`-identical to their `.ops` sources. `diff -rq` between the `.ops` heap12g `evidence/` and the frozen dir differs only by the added `driver.out`, the new outer `SHA256SUMS`, and `SHA256SUMS-from-run`, which is `cmp`-identical to `evidence/SHA256SUMS`.
- (c) `git diff` of both outer `SHA256SUMS` shows exactly one changed line each, the filename only, with the hash unchanged.
- (d) HEAD's `run-er-v3-spark.sh` sha256 is `d196061c…98d7f0`, matching the version the human ran. The working-tree diff is 4 insertions and 2 deletions.
- (e) The 12g top-level `exit-codes.tsv`, `timings.tsv` and `n100000.v3.json` are `cmp`-identical to their `evidence/` copies.
