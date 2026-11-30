# G1 v2: entity resolution

**real-data precision/recall: NOT MEASURED — GOLD-SET-V2 unlabelled (human decision, time)**

Human decision: GOLD-SET-V2 not labelled (time). G1 reports synthetic-gold metrics as a policy-logic check and real-data label-free ER statistics; real-data precision/recall NOT MEASURED. The sheet remains in the repo for future labelling. (2026-11-29)

Supersedes the framing of experiments/eval/results/g1_er/ (G1 PRELIMINARY, 'NOT EVALUATED against gold'); those files stay frozen and unchanged. Block A numbers equal g1_er_results.json (see block A agrees_with_prior_frozen_result).

## Block A: SYNTHETIC GOLD (GOLD-SET-V1), policy-logic check on synthetic data, not real-data accuracy

Policy: er-policy-v2 only. er-policy-v3: NOT EVALUATED on the synthetic set: no er-policy-v3 decisions exist for the GOLD-SET-V1 sample, and this work order allows no ER run. v3 is covered on the real data by block B (label-free) and by the pinned PolicyV3Spec replay (18 accepted / 12 conflict).

Sources: gold `experiments/eval/raw/g1_er/gold-labels-v1` (168 pairs, 17 files); decisions `experiments/eval/raw/g1_er/synthetic-sample-resolve-v2/decisions.jsonl` (sha256 f0dd86340c2b95e951b41d0c12ac5206757a6d270de60b2791193c04f5bd713b, 133 rows, policy er-policy-v2); strata `experiments/eval/raw/g1_er/queue-v2/er-review-queue-v2.strata.jsonl`; policy `experiments/eval/raw/g1_er/policy/er-policy-v2.json`.

| slice | labeled | ambiguous | TP | FP | TN | FN | unres. MATCH | unres. NON_MATCH | conflict | precision | recall | F1 | coverage |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| RESEARCHER | 118 | 2 | 54 | 0 | 2 | 0 | 58 | 4 | 0 | 1.0000 | 0.4821 | 0.6506 | 0.4746 |
| WORK | 13 | 0 | 13 | 0 | 0 | 0 | 0 | 0 | 0 | 1.0000 | 1.0000 | 1.0000 | 1.0000 |
| ALL kinds | 131 | 2 | 67 | 0 | 2 | 0 | 58 | 4 | 0 | 1.0000 | 0.5360 | 0.6979 | 0.5267 |


By match path

| slice | labeled | ambiguous | TP | FP | TN | FN | unres. MATCH | unres. NON_MATCH | conflict | precision | recall | F1 | coverage |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC | 33 | 0 | 29 | 0 | 0 | 0 | 4 | 0 | 0 | 1.0000 | 0.8788 | 0.9355 | 0.8788 |
| RESEARCHER/EXACT_ID | 22 | 0 | 21 | 0 | 1 | 0 | 0 | 0 | 0 | 1.0000 | 1.0000 | 1.0000 | 1.0000 |
| RESEARCHER/PROBABILISTIC | 63 | 2 | 4 | 0 | 1 | 0 | 54 | 4 | 0 | 1.0000 | 0.0690 | 0.1290 | 0.0794 |
| WORK/EXACT_ID | 13 | 0 | 13 | 0 | 0 | 0 | 0 | 0 | 0 | 1.0000 | 1.0000 | 1.0000 | 1.0000 |


Confusion (gold x outcome)


RESEARCHER

| gold | ACCEPTED | REJECTED | UNRESOLVED | CONFLICT |
|---|---|---|---|---|
| MATCH | 54 | 0 | 58 | 0 |
| NON_MATCH | 0 | 2 | 4 | 0 |
| AMBIGUOUS | 0 | 0 | 2 | 0 |


WORK

| gold | ACCEPTED | REJECTED | UNRESOLVED | CONFLICT |
|---|---|---|---|---|
| MATCH | 13 | 0 | 0 | 0 |
| NON_MATCH | 0 | 0 | 0 | 0 |
| AMBIGUOUS | 0 | 0 | 0 | 0 |


ALL

| gold | ACCEPTED | REJECTED | UNRESOLVED | CONFLICT |
|---|---|---|---|---|
| MATCH | 67 | 0 | 58 | 0 |
| NON_MATCH | 0 | 2 | 4 | 0 |
| AMBIGUOUS | 0 | 0 | 2 | 0 |


Agrees with prior frozen `experiments/eval/results/g1_er/g1_er_results.json` (sha256 4764ed030252ddee95fb28a91fdee8beb71230923fb408974ff6c2ee6620b567): True


Caveat: N=168 synthetic pairs drawn from the committed Phase 4 sample; the sample is a constructed mixture (see queue strata), so these numbers check that the policy logic behaves as designed on constructed cases. They say nothing about accuracy on real DBLP/OpenAlex/Crossref data.


## Block B: REAL-DATA LABEL-FREE ER statistics (n10000, 413,699 candidates; no labels)

real-data precision/recall: NOT MEASURED — GOLD-SET-V2 unlabelled (human decision, time)

- v2: er-policy-v2, `run:v1:03aa19cf03437758a0da587d01b59ee5`, `.ops/rehearsal/er-out/decisions.jsonl` sha256 456e2d233eff18180f3fb2ab257a22af3e364bb27f4f657d3fd18b59c9f9f5c1, 413699 records

- v3: er-policy-v3, `run:v1:6041600639e130dbc343bbbc9ff1cfba`, `.ops/er-v3-n10000-20261126T043241Z/er-out/decisions.jsonl` sha256 862772eb837b833daf2056873faf243c987070b4ba913d60c2db76b0fa7b40c7, 413699 records


### Outcomes overall and by kind

| run | kind | decisions | ACCEPTED | REJECTED | UNRESOLVED | CONFLICT | unresolved rate | conflict rate |
|---|---|---|---|---|---|---|---|---|
| v2 | ALL | 413699 | 222044 | 21914 | 154841 | 14900 | 0.3743 | 0.0360 |
| v2 | RESEARCHER | 384883 | 193258 | 21914 | 154841 | 14870 | 0.4023 | 0.0386 |
| v2 | WORK | 28816 | 28786 | 0 | 0 | 30 | 0.0000 | 0.0010 |
| v3 | ALL | 413699 | 222062 | 21914 | 154841 | 14882 | 0.3743 | 0.0360 |
| v3 | RESEARCHER | 384883 | 193258 | 21914 | 154841 | 14870 | 0.4023 | 0.0386 |
| v3 | WORK | 28816 | 28804 | 0 | 0 | 12 | 0.0000 | 0.0004 |


### Outcomes by kind and match path

| run | kind/path | decisions | ACCEPTED | REJECTED | UNRESOLVED | CONFLICT | unresolved rate | conflict rate |
|---|---|---|---|---|---|---|---|---|
| v2 | RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC | 86764 | 81476 | 3 | 85 | 5200 | 0.0010 | 0.0599 |
| v2 | RESEARCHER/EXACT_ID | 137191 | 106059 | 21898 | 0 | 9234 | 0.0000 | 0.0673 |
| v2 | RESEARCHER/PROBABILISTIC | 160928 | 5723 | 13 | 154756 | 436 | 0.9616 | 0.0027 |
| v2 | WORK/EXACT_ID | 28816 | 28786 | 0 | 0 | 30 | 0.0000 | 0.0010 |
| v3 | RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC | 86764 | 81476 | 3 | 85 | 5200 | 0.0010 | 0.0599 |
| v3 | RESEARCHER/EXACT_ID | 137191 | 106059 | 21898 | 0 | 9234 | 0.0000 | 0.0673 |
| v3 | RESEARCHER/PROBABILISTIC | 160928 | 5723 | 13 | 154756 | 436 | 0.9616 | 0.0027 |
| v3 | WORK/EXACT_ID | 28816 | 28804 | 0 | 0 | 12 | 0.0000 | 0.0004 |


### Score bands by kind/path (decisions per band; outcome split in the JSON)

| run | kind/path | band | total | ACCEPTED | REJECTED | UNRESOLVED | CONFLICT |
|---|---|---|---|---|---|---|---|
| v2 | RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC | [0,0.2) | 3 | 0 | 3 | 0 | 0 |
| v2 | RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC | [0.7,0.85) | 2 | 2 | 0 | 0 | 0 |
| v2 | RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC | [0.85,0.9) | 91 | 90 | 0 | 0 | 1 |
| v2 | RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC | [0.9,0.95) | 653 | 623 | 0 | 0 | 30 |
| v2 | RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC | [0.95,1] | 86015 | 80761 | 0 | 85 | 5169 |
| v2 | RESEARCHER/EXACT_ID | [0,0.2) | 4 | 0 | 4 | 0 | 0 |
| v2 | RESEARCHER/EXACT_ID | [0.5,0.7) | 74393 | 48330 | 21423 | 0 | 4640 |
| v2 | RESEARCHER/EXACT_ID | [0.7,0.85) | 12490 | 11151 | 421 | 0 | 918 |
| v2 | RESEARCHER/EXACT_ID | [0.85,0.9) | 1576 | 1413 | 50 | 0 | 113 |
| v2 | RESEARCHER/EXACT_ID | [0.9,0.95) | 12112 | 10808 | 0 | 0 | 1304 |
| v2 | RESEARCHER/EXACT_ID | [0.95,1] | 36616 | 34357 | 0 | 0 | 2259 |
| v2 | RESEARCHER/PROBABILISTIC | [0,0.2) | 13 | 0 | 13 | 0 | 0 |
| v2 | RESEARCHER/PROBABILISTIC | [0.2,0.5) | 2 | 0 | 0 | 2 | 0 |
| v2 | RESEARCHER/PROBABILISTIC | [0.5,0.7) | 125127 | 0 | 0 | 125127 | 0 |
| v2 | RESEARCHER/PROBABILISTIC | [0.7,0.85) | 25795 | 0 | 0 | 25795 | 0 |
| v2 | RESEARCHER/PROBABILISTIC | [0.85,0.9) | 3826 | 0 | 0 | 3826 | 0 |
| v2 | RESEARCHER/PROBABILISTIC | [0.9,0.95) | 3211 | 2905 | 0 | 6 | 300 |
| v2 | RESEARCHER/PROBABILISTIC | [0.95,1] | 2954 | 2818 | 0 | 0 | 136 |
| v2 | WORK/EXACT_ID | [0.2,0.5) | 4 | 4 | 0 | 0 | 0 |
| v2 | WORK/EXACT_ID | [0.5,0.7) | 251 | 251 | 0 | 0 | 0 |
| v2 | WORK/EXACT_ID | [0.7,0.85) | 622 | 620 | 0 | 0 | 2 |
| v2 | WORK/EXACT_ID | [0.85,0.9) | 165 | 165 | 0 | 0 | 0 |
| v2 | WORK/EXACT_ID | [0.9,0.95) | 217 | 216 | 0 | 0 | 1 |
| v2 | WORK/EXACT_ID | [0.95,1] | 27557 | 27530 | 0 | 0 | 27 |

| run | kind/path | band | total | ACCEPTED | REJECTED | UNRESOLVED | CONFLICT |
|---|---|---|---|---|---|---|---|
| v3 | RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC | [0,0.2) | 3 | 0 | 3 | 0 | 0 |
| v3 | RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC | [0.7,0.85) | 2 | 2 | 0 | 0 | 0 |
| v3 | RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC | [0.85,0.9) | 91 | 90 | 0 | 0 | 1 |
| v3 | RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC | [0.9,0.95) | 653 | 623 | 0 | 0 | 30 |
| v3 | RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC | [0.95,1] | 86015 | 80761 | 0 | 85 | 5169 |
| v3 | RESEARCHER/EXACT_ID | [0,0.2) | 4 | 0 | 4 | 0 | 0 |
| v3 | RESEARCHER/EXACT_ID | [0.5,0.7) | 74393 | 48330 | 21423 | 0 | 4640 |
| v3 | RESEARCHER/EXACT_ID | [0.7,0.85) | 12490 | 11151 | 421 | 0 | 918 |
| v3 | RESEARCHER/EXACT_ID | [0.85,0.9) | 1576 | 1413 | 50 | 0 | 113 |
| v3 | RESEARCHER/EXACT_ID | [0.9,0.95) | 12112 | 10808 | 0 | 0 | 1304 |
| v3 | RESEARCHER/EXACT_ID | [0.95,1] | 36616 | 34357 | 0 | 0 | 2259 |
| v3 | RESEARCHER/PROBABILISTIC | [0,0.2) | 13 | 0 | 13 | 0 | 0 |
| v3 | RESEARCHER/PROBABILISTIC | [0.2,0.5) | 2 | 0 | 0 | 2 | 0 |
| v3 | RESEARCHER/PROBABILISTIC | [0.5,0.7) | 125127 | 0 | 0 | 125127 | 0 |
| v3 | RESEARCHER/PROBABILISTIC | [0.7,0.85) | 25795 | 0 | 0 | 25795 | 0 |
| v3 | RESEARCHER/PROBABILISTIC | [0.85,0.9) | 3826 | 0 | 0 | 3826 | 0 |
| v3 | RESEARCHER/PROBABILISTIC | [0.9,0.95) | 3211 | 2905 | 0 | 6 | 300 |
| v3 | RESEARCHER/PROBABILISTIC | [0.95,1] | 2954 | 2818 | 0 | 0 | 136 |
| v3 | WORK/EXACT_ID | [0.2,0.5) | 4 | 4 | 0 | 0 | 0 |
| v3 | WORK/EXACT_ID | [0.5,0.7) | 251 | 251 | 0 | 0 | 0 |
| v3 | WORK/EXACT_ID | [0.7,0.85) | 622 | 622 | 0 | 0 | 0 |
| v3 | WORK/EXACT_ID | [0.85,0.9) | 165 | 165 | 0 | 0 | 0 |
| v3 | WORK/EXACT_ID | [0.9,0.95) | 217 | 217 | 0 | 0 | 0 |
| v3 | WORK/EXACT_ID | [0.95,1] | 27557 | 27545 | 0 | 0 | 12 |


### Component-consistency downgrades

| run | decisions with reason component-conflict | decisions with any component-violation reason | summary componentViolations | summary componentDowngradedEdges |
|---|---|---|---|---|
| v2 | 13596 | 13596 | 5394 | 13596 |
| v3 | 13581 | 13581 | 5388 | 13581 |


### Reason-code frequencies (decisions carrying the code), top 25 per run


v2

| reason code | decisions |
|---|---|
| score-in-llm-band | 154748 |
| llm-ineligible-no-non-name-evidence | 112587 |
| id-agree:orcid | 96448 |
| deterministic-match | 86739 |
| llm-disabled | 42135 |
| id-agree:doi | 28816 |
| id-agree:dblp-person | 25005 |
| id-agree:openalex-author | 21922 |
| id-disagree:orcid | 17161 |
| component-conflict | 13596 |
| component-violation:rejected-by-rule | 10365 |
| component-violation:id-disagree:orcid | 8882 |
| component-violation:id-disagree:openalex-author | 8413 |
| component-violation:conflict-pair | 8150 |
| id-disagree:dblp-person | 6698 |
| score-above-accept | 6165 |
| id-disagree:openalex-author | 6130 |
| component-violations:N | 5278 |
| component-violation:id-disagree:dblp-person | 5109 |
| id-disagree-vs-evidence | 1123 |
| id-conflict | 165 |
| id-multivalued:orcid | 111 |
| identity-ambiguous | 111 |
| component-violation:id-disagree:openalex | 25 |
| ambiguous-linked-name | 22 |


v3

| reason code | decisions |
|---|---|
| score-in-llm-band | 154748 |
| llm-ineligible-no-non-name-evidence | 112587 |
| id-agree:orcid | 96448 |
| deterministic-match | 86739 |
| llm-disabled | 42135 |
| id-agree:doi | 28816 |
| id-agree:dblp-person | 25005 |
| id-agree:openalex-author | 21922 |
| id-disagree:orcid | 17161 |
| component-conflict | 13581 |
| component-violation:rejected-by-rule | 10365 |
| component-violation:id-disagree:orcid | 8882 |
| component-violation:id-disagree:openalex-author | 8413 |
| component-violation:conflict-pair | 8135 |
| id-disagree:dblp-person | 6698 |
| score-above-accept | 6165 |
| id-disagree:openalex-author | 6130 |
| component-violations:N | 5278 |
| component-violation:id-disagree:dblp-person | 5109 |
| id-disagree-vs-evidence | 1123 |
| id-conflict | 162 |
| id-multivalued:orcid | 111 |
| identity-ambiguous | 111 |
| ambiguous-linked-name | 22 |
| score-below-reject | 13 |


`duplicate-source-record`: v2 0, v3 3 decisions.


### v2 to v3 (same 413,699 candidates)

| outcome | v3 - v2 |
|---|---|
| ACCEPTED | 18 |
| REJECTED | 0 |
| UNRESOLVED | 0 |
| CONFLICT | -18 |


Pairs in both: 413699; only v2: 0; only v3: 0; changed outcome: 18; changed kind/path: 0; changed score: 0.


| kind/path | transition | pairs |
|---|---|---|
| WORK/EXACT_ID | CONFLICT->ACCEPTED | 18 |


### Canonical entities (Spark outputs) and M1 duplicate-DOI

| run | Researcher | Work | AuthorMention | source |
|---|---|---|---|---|
| v2 | 39655 | 10104 | 123316 | experiments/A/raw/LOCAL-REHEARSAL/spark-v2/run/run-stats.json |
| v3 | 39655 | 10095 | 123316 | experiments/A/local-v3-n10000/raw/spark-run-stats.json |


| run | duplicate-DOI clusters | excess works | excess support rows ALL | excess support rows 2015-2023 | source |
|---|---|---|---|---|---|
| v2 | 5 | 15 | 2364 | 1182 | experiments/eval/m1/v2-frozen/raw/g2_m1_results.json |
| v3 | 2 | 6 | 2268 | 1134 | experiments/eval/m1/v3-n10000-20261126T043241Z/raw/g2_m1_results.json |


ALL sums three overlapping windows and equals 2 x the 2015-2023 count (see experiments/A/local-v3-n10000/results.md); the 2015-2023 figure is the one without double counting.


Outcome shares, score bands and reason codes describe what the policy decided; they say nothing about whether the decisions are correct.
