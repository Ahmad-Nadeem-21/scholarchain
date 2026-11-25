# Human rating rubric for ScholarChain answers (template, v1)

Status: **NOT PERFORMED.** No human rating exists for any answer. This file is a template only. Ratings, once collected, go in `experiments/eval/ratings/*.csv` (one file per rater) and are aggregated by `experiments/eval/scripts/eval_g4_answers.py`. Raw rating files are immutable after collection; a correction is a new file.

Independence rule (law 8): the rater must not be the author of the prompt or the model under evaluation, and ratings are made blind to the system's own verification status where practical. The rubric and the question set are versioned; do not edit a published version, create v2.

## Per answer, per question id

Rate each criterion as an integer. Leave a cell blank when the criterion does not apply.

| Criterion | 0 | 1 | 2 |
|---|---|---|---|
| groundedness | a claim has no evidence, or cites evidence that does not say it | some claims are supported, some are not | every claim traces to an evidence ID shown with the answer |
| correctness | a number, name or ID in the answer is wrong against the evidence | minor error (rounding, window label) | every number, name and ID matches the evidence |
| completeness | misses what the question asked | answers part of it | answers all of it, or states clearly what is missing |
| clarity | cannot be understood | understandable with effort | clear and concise |
| abstention_appropriate (0 or 1 only) | the system answered when it should have abstained, or abstained when evidence existed | the answer or abstention was the right call | |

## CSV format

Header: `question_id,rater,groundedness,correctness,completeness,clarity,abstention_appropriate,comment`

- `question_id`: an id of the versioned benchmark (for example `R01`).
- `rater`: a stable pseudonym, not a name.
- `comment`: free text; never put a secret, a credential or personal data in it.

## What is reported

Per criterion: number of ratings, mean, and the number of raters. With one rater no agreement statistic is possible and the report says so. With two or more raters, report Cohen's kappa on `abstention_appropriate` and the mean absolute difference on the 0-2 criteria.

## Not allowed

- Rating an answer the rater generated.
- Back-filling ratings from automated verification output.
- Deleting or overwriting a rating file after collection.
