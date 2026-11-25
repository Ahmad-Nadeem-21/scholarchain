# Agent report 97: experiment-engineer, exp-x14 (Phase 15: size options under D-21, report only)

The orchestrator archived this report from the subagent hand-back (condensed). Report only; all figures COMPUTED (baseline USD 0.36/h, Route 53 0.50, EMR 0.72 USD/h, all UNVERIFIED).

Loader size independent of processed sizes: yes — scripts/run-bounded-pipeline.sh:655-657 (`LOADER_SIZE="${LOADER_SIZE_ARG:-<last --size label>}"`, must be one of the --size labels, loaders run once for that size), flag parsed at :369, execution input `loaderSize` (template line 4), pointer path size={{LOADER_SIZE}} (template line 84; modules/pipeline/main.tf:39), evidence at :969. Assumes Spark writes one pointer per size (not confirmed in Spark code). One execution runs cluster H for all sizes, then cluster S; an H canary failure stops before S.

| Option | Hours | Session USD | Gross after | Fits 3.50 / 4.5 h / 24.5 |
|---|---|---|---|---|
| (a) n10000 only, with C+F+D(min) | 4.10 | 2.97 | 23.79 | yes / yes / yes (margins 0.53, 24 min, 0.71) |
| (b) EMR n10000 + n100000, loaders/vectors/smoke from n10000, with C+F+D | 5.35 | 4.42 | 25.24 | no / no / no |
| (b-lean) as (b) without C/F/D | 4.50 | 3.90 | 24.72 | no / just / no |
| (b-lean') as (b-lean), API on from the first apply | 4.17 | 3.81 | 24.63 | no (+0.31) / yes / no (+0.13) |
| (b-split) canary then a second execution for n100000 | 4.10 | 4.33 | 25.15 | no / yes / no |
| (c) n10000 + n100000 with the full 100k load, C+F+D | 6.12 | 5.19 | 26.01 | no / no / no |
| (c-lean) as (c) without C/F/D, one apply | 4.94 | 4.58 | 25.40 | no / no / no |

Gross = 19.8 + 0.9 idle + session + laptop Titan 0.12. The 24.5 stop leaves at most 3.68 for the session. (b) costs ~0.9 more than (a) from the ~0.5 h two-cluster overhead plus 1.25 h of n100000 work. Sensitivity (not relied on): a 0.30/h baseline would put (b-lean') at 3.56; an unbilled Route 53 zone (stack deleted within 12 h, UNVERIFIED) would take another 0.50 off.
Mappers: (b) would show 1 -> 7 at 8 MiB. (a) shows 1 mapper at 8 MiB; a lower split for the n10000 run only (HADOOP_SPLIT_MAX_SIZE 1 MiB, allowed 1-128 MiB) gives 6 mappers at no extra cost (human decision; D-08 item 3 approved 8 MiB).
Laptop vector load: always from the run loaded into Neptune (n10000 summaries for (a) and (b) variants; real total UNVERIFIED until run-stats.json `summaries.totalAfterCap`; embeds = T - T/11 - 100 at 55/min); embedding n100000 summaries with an n10000 graph would make vectors and graph disagree.
Recommendation: (a). The closest (b) variant is (b-lean'), which needs the cap and stop raised (~3.9 and ~25.0, outside D-21), drops C/F/D/E entirely and has no margin; not recommended. File changes for (a) as in agent-report-94, optionally HADOOP_SPLIT_MAX_SIZE.
