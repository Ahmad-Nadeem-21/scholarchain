# Review report 02: code-reviewer, focused re-review of M1 and M2

Archived by the orchestrator from the reviewer's final report (2026-10-31). Condensed; file:line references are the reviewer's.

**Verdict: REQUEST_CHANGES.** Critical 0, major 4, minor 5, nit 2. M1 is NOT closed. M2 is closed in the code, but two of its tests are vacuous.

## Majors (rag-engineer; open M1 paths)
A wrong number still reaches the summary as VERIFIED, printed in the model's own words (`AnswerAssembler.scala:91,156`):

| # | Where | Path | Example |
|---|---|---|---|
| M1-a | `ClaimText.scala:275-292`; `ClaimVocabulary.scala:103` | A spelled-out number not followed by a count noun is never checked, and it is blanked out of the vocabulary check. | "joint publication count of twelve" with a stored count of 1; "hop count of three" with stored hops of 2; "coauthor count ... is twelve" with C = 3. All VERIFIED. |
| M1-b | `ClaimText.scala:228-234`; `ClaimVerifier.scala:568-573, 620-626, 680` | A noun before the number is not bound. A generic cue ("count") binds to the declared metric, and a bare number matches the declared value. | Declared P = 3, stored C = 7: "coauthor count ... is 3" and "the number of coauthors ... is 3" are VERIFIED. |
| M1-c | `ClaimVerifier.scala:631-635, 792-822, 846` | A noun maps to a set of measures ("coauthors" means C, T, A or M), and the number passes if it equals any stored value in the set. | Stored M = 3: "3 coauthors" is VERIFIED while C = 7. |
| M1-d | `ClaimVerifier.scala:638-648, 669-673` | An ordinal is accepted if it equals the stored position of any declared researcher. | Stored order Alda, Sered: "Sered is ranked 1st and Alda 2nd" is VERIFIED. |

## Minors and nits
- **m-1** (test-engineer): the section J quote and name tests are vacuous. "says" and "led" are outside the vocabulary, so those claims failed under the old code too.
- **m-2** (rag): the quote test in BindingSpec is vacuous ("See" is outside the vocabulary).
- **m-3** (test-engineer): the rule-2 oracle reads digits only and accepts an ordinal at any named researcher's position, so it misses M1-a and M1-d.
- **m-4** (rag): a bare number, or a value shaped like a year, is accepted when it equals any number in the cited graph evidence.
- **m-5** (rag, extends backlog m4): full stored display names and graph text license quoted phrases and capitalized runs, and display names are untrusted data.
- **n-1** (rag): `licensed` defaults to `_ => true`. Only tests use the default.
- **n-2** (rag): one binding test asserts only that a finding is absent.

## Answers
- **M2: closed in the code.**
  - The `licensed` predicate uses only graph text and stored names.
  - Unlicensed runs and quotes are no longer blanked.
  - Semantic text is excluded for claims other than CONTEXT.
  - No production caller is left on the default predicate.
- **Adjacent rules:** no breakage. The R-A composed wording, Q-R1, Q-R2, and the type-fit, path and no-path rules are intact.
- **Detector change in ModelCallAndRendererBoundaryContractSpec:** it narrows false positives only.
- **Probes that fail closed:** numbers inside IDs, two numbers sharing one noun, a noun three words away, and the "on one paper" exemption.
