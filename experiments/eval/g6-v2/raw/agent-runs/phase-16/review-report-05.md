# Phase 16 change set 3: code-reviewer pass (P16-CS3-R), assembled by the orchestrator

Scope: experiment-engineer work order P16-CS3-X1. It froze the er-policy-v3 n10000 and n100000 evidence, wrote the results files and SF-3, and added `--er-heap`/`--spark-heap` to `experiments/A/local-v3/run-er-v3-spark.sh`. It touched only `experiments/**`.

**Verdict: APPROVE** (critical 0, major 0, minor 3, nit 6). Every headline figure matches the raw files. The SF-1, SF-2, abort-timeline and m5.xlarge qualifications are honest. The script keeps every guard, and the 8g default is unchanged.

| # | Sev | Where | Finding |
|---|---|---|---|
| 1 | minor | `experiments/A/local-v3-n10000/results.md:44` | It reports a non-existent discrepancy with the brief's "12". The v2 WORK EXACT_ID conflicts went from 30 to net +18 ACCEPTED / 12 CONFLICT, which matches the pinned replay (`modules/entity-resolution/README.md:13-14`). |
| 2 | minor | `results.md:15` | It says 29 invariant counters at `:179-210`. The file has 30, at `spark-run-metrics.json:180-209`. |
| 3 | minor | `scalability-finding-SF-3.md:9` | "SF-1 is not what failed" is tagged measured. It is an inference. |
| 4 | nit | `results.md:71` | "9 fewer canonical works, all inside the three resolved clusters" should be labelled inference. |
| 5 | nit | `results.md:74,76` | The ALL row double-counts overlapping windows (the widest window fell by 48). "18 pairs moved" should say net +18/−18. |
| 6 | nit | `SF-3.md:14` | The "memory-bound, not CPU/I/O-bound" claim is unsupported. |
| 7 | nit | `SF-3.md` | It lacks the abort no-op note, or a pointer to it in `results.md:26-27`. |
| 8 | nit | `scripts/verify-raw-evidence.sh:84` | `SHA256SUMS.from-run` (with a dot) is not discovered directly. It is covered through the new SHA256SUMS. Optional rename to `SHA256SUMS-from-run`. |
| 9 | nit | `run-er-v3-spark.sh:101` | The usage text omits the heap flags, and there is no lower bound (for example 1g). |

Evidence the reviewer requested, which the orchestrator ran read-only on 2026-11-26: `sha256sum -c --quiet` passes for `local-v3-n10000/raw/{SHA256SUMS,SHA256SUMS.from-run}`, `local-v3-n100000/raw/{SHA256SUMS,SHA256SUMS.from-run}` and `eval/m1/v3-n10000-20261126T043241Z/raw/SHA256SUMS`. Both `raw/driver.out` files are `cmp`-identical to `.ops/er-v3-n{10000,100000}-driver.out`.
