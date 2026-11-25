# GOLD-SET-V2 sampling rules — entity-resolution-engineer P16-E1, part (B) (archived by the orchestrator; transcribed from the agent's final report)

These rules were passed verbatim to experiment-engineer in work order P16-X3, and they are implemented in `experiments/gold-set-v2/scripts/build_sheet.py`. Real per-stratum populations and drawn counts are recorded in `experiments/gold-set-v2/manifest.yaml`.

## Universe
The universe is the 413,699 decisions of run:v1:03aa19cf03437758a0da587d01b59ee5 (er-policy-v2). Each pair (pairId) is one sampling unit.

## Exclusions
- Researcher pairs whose blockingKey has 1,000 or more candidate pairs. The blockingKey is found by joining `candidateIds[0]` to the Hadoop candidate files. About 7,855 pairs are excluded.
- Pairs where either record has an empty title.
- Pairs already in the gold-set-v1 queue.

## Kinds
- 160 RESEARCHER pairs (MENTION_MENTION).
- 60 WORK pairs (WORK_WORK).
- There is no WORK PROBABILISTIC stratum, because none exists in this run.

## Score bands
- Policy thresholds:
  - researcher: accept 0.90, reject 0.20, LLM band [0.5, 0.9)
  - work: accept 0.95, reject 0.20, LLM band [0.5, 0.95)
- Bands are half-open: [0,.2) [.2,.5) [.5,.7) [.7,.85) [.85,.9) [.9,.95) [.95,1].
- For EXACT_ID and DETERMINISTIC_BIBLIOGRAPHIC, the outcome is the primary dimension and the score is secondary. Near-threshold oversampling applies on the PROBABILISTIC path.

## Strata and allocation (31 strata; total 220)
Format: stratum, kind/path/outcome/band, allocation.

**Researcher strata**
- R-E-A-1, R/EXACT_ID/ACCEPTED/[.5,.7), 6
- R-E-A-2, R/EXACT_ID/ACCEPTED/[.7,.9), 6
- R-E-A-3, R/EXACT_ID/ACCEPTED/[.9,1], 6
- R-E-J-0, R/EXACT_ID/REJECTED/[0,.5), 4 (census)
- R-E-J-1, R/EXACT_ID/REJECTED/[.5,.7), 8
- R-E-J-2, R/EXACT_ID/REJECTED/[.7,.9), 8
- R-E-C-1, R/EXACT_ID/CONFLICT/[.5,.9), 8
- R-E-C-2, R/EXACT_ID/CONFLICT/[.9,1], 8
- R-D-A-1, R/DETERMINISTIC/ACCEPTED/[.5,.9), 8
- R-D-A-2, R/DETERMINISTIC/ACCEPTED/[.9,.95), 6
- R-D-A-3, R/DETERMINISTIC/ACCEPTED/[.95,1], 6
- R-D-C, R/DETERMINISTIC/CONFLICT/any, 8
- R-D-J, R/DETERMINISTIC/REJECTED/any, 3 (census)
- R-D-U, R/DETERMINISTIC/UNRESOLVED/any, 5
- R-P-A-1, R/PROBABILISTIC/ACCEPTED/[.9,.95), 12
- R-P-A-2, R/PROBABILISTIC/ACCEPTED/[.95,1], 8
- R-P-C, R/PROBABILISTIC/CONFLICT/[.9,1], 8
- R-P-U-1, R/PROBABILISTIC/UNRESOLVED/[.85,.9), 16
- R-P-U-2, R/PROBABILISTIC/UNRESOLVED/[.7,.85), 8
- R-P-U-3, R/PROBABILISTIC/UNRESOLVED/[.5,.7), 4
- R-P-U-0, R/PROBABILISTIC/UNRESOLVED/[.2,.5), 2 (census)
- R-P-U-4, R/PROBABILISTIC/UNRESOLVED/[.9,1], 6 (census)
- R-P-J, R/PROBABILISTIC/REJECTED/[0,.2), 6

**Work strata**
- W-E-A-0, W/EXACT_ID/ACCEPTED/[.2,.5), 4 (census)
- W-E-A-1, W/EXACT_ID/ACCEPTED/[.5,.8), 10. Note: these band edges are specific to the work strata.
- W-E-A-2, W/EXACT_ID/ACCEPTED/[.8,.9), 10
- W-E-A-3, W/EXACT_ID/ACCEPTED/[.9,.95), 10
- W-E-A-4a, W/EXACT_ID/ACCEPTED/[.95,1], crossref–dblp, 6
- W-E-A-4b, W/EXACT_ID/ACCEPTED/[.95,1], dblp–openalex, 6
- W-E-A-4c, W/EXACT_ID/ACCEPTED/[.95,1], crossref–openalex, 6
- W-E-C, W/EXACT_ID/CONFLICT/any, 8

## Seed and method
- Seed: `gold-set-v2|run:v1:03aa19cf03437758a0da587d01b59ee5|er-policy-v2|20261125`.
- Within each stratum, rank eligible pairs by `sha256(seed + "|" + pairId)` ascending and take the first `alloc` pairs.
- Process strata in order of smallest population first.
- Diversity limits:
  - In researcher strata with a population of 100 or more, no mention ID may appear twice, and at most 2 pairs may share a blockingKey. Smaller strata are exempt.
  - In WORK strata, at most 1 pair per DOI group (2 in W-E-C).
- Gold labels are never read.

## Hold-out and calibration split
- Within each stratum, in hash order, even-indexed pairs go to HOLDOUT and odd-indexed pairs to CALIBRATION. When a stratum has an odd count, the extra pair goes to HOLDOUT.
- The split is fixed before any label exists.
- Only CALIBRATION labels may inform tuning. HOLDOUT is used for final reporting only.
- The P16-E1 estimate was 112/108. The realised split is 111/109 (manifest).

## Fields and blindness
- Fields are shown side by side, as listed in work order P16-X3.
- The sheet does not show outcome, score, path, stratum, partition or reason codes. These are kept in a separate key file.

## Mapping to the evaluator (`Evaluator.scala:152-171`)
- Labels map as follows: SAME→MATCH, DIFFERENT→NON_MATCH, UNSURE→AMBIGUOUS. AMBIGUOUS pairs are excluded from precision and recall and reported separately.
- Outcomes are counted as follows:
  - ACCEPTED is a predicted match (TP or FP).
  - REJECTED is a predicted non-match (TN or FN).
  - UNRESOLVED and CONFLICT are abstentions.
- Results are reported per kind, per path and per partition.
- Caveat: only decided candidate pairs are sampled, so blocking misses cannot be measured from this sheet.

## Thin cells noted by P16-E1
- R PROBABILISTIC REJECTED has 13 pairs, all scored below 0.2. Nothing sits near the 0.2 reject threshold, so that threshold cannot be validated from this data.
- R PROBABILISTIC UNRESOLVED in [.2,.5) has 2 pairs.
- R DETERMINISTIC REJECTED has 3 pairs.
- WORK has no REJECTED or UNRESOLVED pairs.
