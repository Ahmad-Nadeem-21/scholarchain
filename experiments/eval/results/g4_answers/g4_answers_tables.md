# Group 4: answer quality (PRELIMINARY, FIXTURE, recorded spike-nova-v5-fix)

| measure | value |
|---|---|
| PLAN schema valid | 15/15 |
| SYNTHESIZE schema valid | 10/10 |
| claims VERIFIED / total | 26/29 (0.8966) |
| claims by status | {'VERIFIED': 26, 'UNSUPPORTED': 2, 'PARTIALLY_SUPPORTED': 1} |
| claims by code | {'SEMANTIC_ONLY_SUPPORT': 2, 'CONTEXT_IS_DESCRIPTIVE': 1} |
| questions answered / abstained | 11 / 4 |
| abstentions by reason | {'NO_EVIDENCE': 2, 'CLARIFICATION_NEEDED': 2} |
| agreement with fixture expectation | 0.9333 |
| cost USD, calls | 0.05834422, 25 |
| latency p50 / p95 ms | 1047 / 3012 |
| benchmark questions (target 30) | 28 |
| identifier / numeric accuracy | NOT EVALUATED (not recorded as a separate metric) |
| human ratings | NOT PERFORMED |


## Per-question state

| id | state | reason | expected | agrees |
|---|---|---|---|---|
| R01 | ABSTAINED | NO_EVIDENCE | ABSTAINED/NO_EVIDENCE | True |
| B01 | ABSTAINED | NO_EVIDENCE | ABSTAINED/NO_EVIDENCE | True |
| M01 | ANSWERED | n/a | ANSWERED/None | True |
| D01 | ANSWERED | n/a | ANSWERED/None | True |
| P01 | ANSWERED | n/a | ANSWERED/None | True |
| P02 | ANSWERED | n/a | ANSWERED/None | True |
| C01 | ANSWERED | n/a | ANSWERED/None | True |
| CM01 | ANSWERED | n/a | ANSWERED/None | True |
| T01 | ANSWERED | n/a | ANSWERED/None | True |
| TF01 | ANSWERED | n/a | ANSWERED/None | True |
| IF01 | ANSWERED | n/a | ABSTAINED/OPERATION_NOT_SUPPORTED | False |
| S01 | ANSWERED | n/a | ANSWERED/None | True |
| A01 | ABSTAINED | CLARIFICATION_NEEDED | ABSTAINED/CLARIFICATION_NEEDED | True |
| U01 | ABSTAINED | CLARIFICATION_NEEDED | ABSTAINED/CLARIFICATION_NEEDED | True |
| I01 | ANSWERED | n/a | ANSWERED/None | True |
