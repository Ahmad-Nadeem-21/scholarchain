# Test report 04: test-engineer, T3b (Rex Rooke expectation; whole crossModuleTests)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed.

**STATUS:** COMPLETE.

- **Rex Rooke's stored facts.** Verified through the real `ExecutorGraphReadPort` and the resolver on the loaded fixture: identityStatus REJECTED_ONLY, mention count 1, statuses [REJECTED_ONLY], outcomes [UNRESOLVED]; it resolves Low. Rex Rooke is a separate researcher from Rex Rook (mention A11, position 1). The production rule is right and the test was wrong: the rejected pair leaves both sides as lone REJECTED_ONLY researchers.
- **Changes.** `tests/integration/scholarchain/tests/integration/ExecutorBackedResolverSpec.scala`, sha256 ae810b89f3432bb8f6ebb00a9bbcc7397cebf54c4316f4d2387da1bf7bc64799 (LF):
  - Rex Rooke is added to `expectedResolved`. The "over every name" test still fails for any name outside the set.
  - New test: Rex Rooke resolves Low, with mention count 1, the statuses and outcomes above, and an ID different from Rex Rook's.
- **Runs** (foreground, single lock chains):
  - Seven targeted suites: exit 0; 287 run, 287 passed, 0 failed.
  - `crossModuleTests/Test/scalafmtCheck crossModuleTests/test`: exit 0. scalafmtCheck passed; 793 run, 793 passed, 0 failed, 51 suites, 0 aborted (23 min 11 s). 793 = 791 + 1 new test + 1 registered elsewhere; this total is cross-checked with TestRegistrationSpec (TOTAL registered = 793).
- **Final benchmark.**
  - Part 2: 40 questions, 29 answered, 11 abstained.

    | Category | Score |
    |---|---|
    | Planning | 40/40 |
    | Resolution | 37/37 |
    | Graph retrieval | 40/40 |
    | Semantic retrieval (scored separately) | 40/40 |
    | Verification | 28/28 |
    | Abstention / answer kind | 40/40 |
    | Audit read back | 40/40 |

    Scripted claims: VERIFIED 36, PARTIALLY_SUPPORTED 6, UNSUPPORTED 7, CONFLICTING 2.
  - Part 1: planning 28/28, resolution 28/28.
- **Checks.** No AWS calls, model calls or new dependencies. The live spike stayed cancelled. The AWS SDK confinement scan is clean.
