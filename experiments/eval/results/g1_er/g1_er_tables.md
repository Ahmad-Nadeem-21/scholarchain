# Group 1: entity resolution (PRELIMINARY)

Gold set N=168 (< 200); labels are on the synthetic sample, not real data.

## Candidate pairs (decided by blocking+resolver), by partition and kind

| slice | labeled | ambiguous | TP | FP | TN | FN | unres. MATCH | unres. NON_MATCH | conflict | precision | recall | F1 | coverage |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| calibration/RESEARCHER | 52 | 1 | 22 | 0 | 2 | 0 | 26 | 2 | 0 | 1.0000 | 0.4583 | 0.6286 | 0.4615 |
| calibration/WORK | 5 | 0 | 5 | 0 | 0 | 0 | 0 | 0 | 0 | 1.0000 | 1.0000 | 1.0000 | 1.0000 |
| holdout/RESEARCHER | 66 | 1 | 32 | 0 | 0 | 0 | 32 | 2 | 0 | 1.0000 | 0.5000 | 0.6667 | 0.4848 |
| holdout/WORK | 8 | 0 | 8 | 0 | 0 | 0 | 0 | 0 | 0 | 1.0000 | 1.0000 | 1.0000 | 1.0000 |
| all partitions/RESEARCHER | 118 | 2 | 54 | 0 | 2 | 0 | 58 | 4 | 0 | 1.0000 | 0.4821 | 0.6506 | 0.4746 |
| all partitions/WORK | 13 | 0 | 13 | 0 | 0 | 0 | 0 | 0 | 0 | 1.0000 | 1.0000 | 1.0000 | 1.0000 |


## By match path (all partitions)

| slice | labeled | ambiguous | TP | FP | TN | FN | unres. MATCH | unres. NON_MATCH | conflict | precision | recall | F1 | coverage |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC | 33 | 0 | 29 | 0 | 0 | 0 | 4 | 0 | 0 | 1.0000 | 0.8788 | 0.9355 | 0.8788 |
| RESEARCHER/EXACT_ID | 22 | 0 | 21 | 0 | 1 | 0 | 0 | 0 | 0 | 1.0000 | 1.0000 | 1.0000 | 1.0000 |
| RESEARCHER/PROBABILISTIC | 63 | 2 | 4 | 0 | 1 | 0 | 54 | 4 | 0 | 1.0000 | 0.0690 | 0.1290 | 0.0794 |
| WORK/EXACT_ID | 13 | 0 | 13 | 0 | 0 | 0 | 0 | 0 | 0 | 1.0000 | 1.0000 | 1.0000 | 1.0000 |


## Confusion matrix (gold x outcome), RESEARCHER and WORK candidate pairs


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


## Threshold sensitivity (RESEARCHER, scored probabilistic pairs; reject threshold 0.20)


partition_holdout

| accept t | pairs | TP | FP | precision | recall | coverage |
|---|---|---|---|---|---|---|
| 0.2500 | 35 | 33 | 2 | 0.9429 | 1.0000 | 1.0000 |
| 0.3000 | 35 | 32 | 2 | 0.9412 | 0.9697 | 0.9714 |
| 0.3500 | 35 | 30 | 2 | 0.9375 | 0.9091 | 0.9143 |
| 0.4000 | 35 | 30 | 0 | 1.0000 | 0.9091 | 0.8571 |
| 0.4500 | 35 | 30 | 0 | 1.0000 | 0.9091 | 0.8571 |
| 0.5000 | 35 | 28 | 0 | 1.0000 | 0.8485 | 0.8000 |
| 0.5500 | 35 | 21 | 0 | 1.0000 | 0.6364 | 0.6000 |
| 0.6000 | 35 | 20 | 0 | 1.0000 | 0.6061 | 0.5714 |
| 0.6500 | 35 | 16 | 0 | 1.0000 | 0.4848 | 0.4571 |
| 0.7000 | 35 | 13 | 0 | 1.0000 | 0.3939 | 0.3714 |
| 0.7500 | 35 | 13 | 0 | 1.0000 | 0.3939 | 0.3714 |
| 0.8000 | 35 | 11 | 0 | 1.0000 | 0.3333 | 0.3143 |
| 0.8500 | 35 | 4 | 0 | 1.0000 | 0.1212 | 0.1143 |
| 0.9000 | 35 | 3 | 0 | 1.0000 | 0.0909 | 0.0857 |
| 0.9500 | 35 | 0 | 0 | n/a | 0.0000 | 0.0000 |


partition_calibration

| accept t | pairs | TP | FP | precision | recall | coverage |
|---|---|---|---|---|---|---|
| 0.2500 | 28 | 24 | 2 | 0.9231 | 0.9600 | 0.9643 |
| 0.3000 | 28 | 23 | 2 | 0.9200 | 0.9200 | 0.9286 |
| 0.3500 | 28 | 23 | 2 | 0.9200 | 0.9200 | 0.9286 |
| 0.4000 | 28 | 23 | 0 | 1.0000 | 0.9200 | 0.8571 |
| 0.4500 | 28 | 23 | 0 | 1.0000 | 0.9200 | 0.8571 |
| 0.5000 | 28 | 23 | 0 | 1.0000 | 0.9200 | 0.8571 |
| 0.5500 | 28 | 18 | 0 | 1.0000 | 0.7200 | 0.6786 |
| 0.6000 | 28 | 16 | 0 | 1.0000 | 0.6400 | 0.6071 |
| 0.6500 | 28 | 15 | 0 | 1.0000 | 0.6000 | 0.5714 |
| 0.7000 | 28 | 10 | 0 | 1.0000 | 0.4000 | 0.3929 |
| 0.7500 | 28 | 10 | 0 | 1.0000 | 0.4000 | 0.3929 |
| 0.8000 | 28 | 10 | 0 | 1.0000 | 0.4000 | 0.3929 |
| 0.8500 | 28 | 2 | 0 | 1.0000 | 0.0800 | 0.1071 |
| 0.9000 | 28 | 1 | 0 | 1.0000 | 0.0400 | 0.0714 |
| 0.9500 | 28 | 0 | 0 | n/a | 0.0000 | 0.0357 |


## Errors

False positives: 0. False negatives (MATCH and REJECTED): 0. Missed matches that were abstentions (UNRESOLVED or CONFLICT): 58 (first 10 listed in the JSON).


## Real-data run (er-policy-v2, run:v1:03aa19cf03437758a0da587d01b59ee5)

Status: **NOT EVALUATED against gold**. 0 of 168 gold pairs are decided in the real-data run (413699 decisions scanned); mention IDs (RESEARCHER pairs) 0 of 31 found as pair endpoints (mnt 0/31); work IDs (WORK pairs) 0 of 14 found as pair endpoints (dblp 0/5, doi 0/3, openalex 0/3, s2 0/3). The gold set was drawn from the synthetic Phase 4 sample (queue manifest snapshot 'synthetic-sample'), so it cannot score real-data decisions.


## Leakage check

Files scanned: 23; gold identifiers checked: 213; gold-note name phrases checked: 6; hits: 0. Leakage found: **False**.
