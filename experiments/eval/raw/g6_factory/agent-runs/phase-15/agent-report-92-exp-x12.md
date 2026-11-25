# Agent report 92: experiment-engineer, exp-x12 (Phase 15: budget options after the S1 incident, report only)

The orchestrator archived this report from the subagent hand-back (condensed). Report only; no repo writes, no AWS, no sbt. All figures ESTIMATES (baseline USD 0.36/h UNVERIFIED; infra-a1 / exp-x6 / exp-x7 figures).

Assumed ~USD 20 gross used: 5.0 left to the USD 25 total, 2.0 to the USD 22 stop; a full S1 (5.40) no longer fits. Cost model: EMR hours n10000 only 0.92 h, n10000 + n100000 2.17 h; EMR at 0.72 USD/h; other non-baseline 0.60 for a full n100000 load; laptop Titan 0.04-0.20.

| Option | Session | Gross at 20 | Under 22 | Under 25 |
|---|---|---|---|---|
| A: one combined session (n10000 + n100000, load, vectors, smoke, reduced C/F/D/E) | ~6.4 (7.4 h) | 26.4-26.6 | no | no |
| B1: n10000 + n100000, load, smoke, minimal C and F | ~4.7 (5.3 h) | 24.7-24.9 | no | barely (EMR at 3.60 -> 25.0) |
| B2: n10000 only on EMR, load, ~100 vectors, smoke, minimal C and F | ~2.9 (3.5 h) | 22.9-23.1 | no | yes (margin ~2; covers one EMR retry ~1.0) |
| C: local real-data run on n10000 plus a minimal AWS session | ~1.7 (2.2 h) | 21.7-21.9 | yes | yes |

Rubric (docs/course-spec.md Phase 15 2000-2069, rubric 3029-3044, deductions 3053-3084): B2 keeps a real EMR Hadoop/Spark run, Neptune and S3 Vectors on real data, a smoke, one scale-out/scale-in and one failure/recovery; loses B, size scaling, D, E (optional +0.25), the 10k-vector target. C triggers the "Hadoop replaced by a local loop" (up to 3) and Spark distribution deductions and needs untested engineering. All options need the incident explanation (resources left running, up to 2 points). Recommendation: B2 (stop line ~23.5).
