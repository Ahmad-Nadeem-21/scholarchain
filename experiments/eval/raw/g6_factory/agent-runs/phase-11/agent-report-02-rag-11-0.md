# Agent report 02: rag-engineer, 11-0 (allow-list for the CONTEXT-quote sanitizer)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE. The dispatch gate was the rag subset. `sbt check` was not run.
- **Closes:** Phase 9 review-report-04 finding 1 (Phase 9 D-07 item 4).
- **Files modified** (orchestrator check: `git diff --stat`, 184 insertions, 20 deletions):
  - `modules/rag/src/main/scala/scholarchain/rag/answer/BundleFacts.scala`: `cleanSummary` now applies an allow-list, and the SpaceTypes deny-list is removed.
  - `modules/rag/src/test/scala/scholarchain/rag/answer/ContextQuoteSpec.scala`: 5 tests added, with no existing assertion changed.
  - `prompts/**` and `tests/**` are untouched.
- **Test results:** `sbt -batch rag/test rag/scalafmtCheck rag/Test/scalafmtCheck` exited 0 on the second run. The first run failed at Test/compile on a type inference error in the new test.
  - 649 tests: 649 succeeded, 0 failed, 0 canceled, across 44 suites.
  - scalafmt: success.
  - LF endings: both files are `i/lf w/lf`.
- **Lock:** taken with `mkdir`. The agent released it after its own run; the orchestrator confirmed the lock directory is absent.
- **Guard refusals:** two, neither retried as a variant.
  - A python heredoc patch was refused. The agent used the Edit tool instead.
  - A combined `rmdir; cd; git; sed` command was refused (`sed` with a relative path after an unknown cwd). It never ran. The agent then ran `rmdir` alone.

## Allow-list (from the report)

- **Base characters kept:** letters of types Lu, Ll, Lt and Lo, decimal digits (Nd), and Lm outside U+02B0-02FF and U+A700-A7FF.
- **ASCII kept:** `' ()-.,;!?%+/&_`.
- **Combining marks:** Mn and Mc are kept only directly after a kept letter or digit, at most `MaxMarksPerBase` = 2 per base. Me is never kept.
- **The D-06 m2 mappings still run first.** Cf and invisible characters are stripped, quotes become `'`, known brackets become round brackets, and an ASCII colon becomes " -".
- **Everything else becomes one space,** and runs of spaces collapse.

## New tests

1. Each of the 17 code points listed in finding 1.
2. A rendered quote that contains look-alikes.
3. A combining-mark flood.
4. Legitimate text stays readable: NFD diacritics, Vietnamese, O'Brien-Smith, CJK, Cyrillic, Arabic-Indic digits, and katakana ー.
5. A seeded 2000-string property test against an in-test oracle.

The agent did not run the new tests against the old code. It argues they fail there by construction, because the old code passed all 17 code points unchanged.

## Agent choices flagged for the human

- **Symbols and dashes.** These now become a space in CONTEXT quotes: `$ # = * ~ ^ @ { } | \`, `…`, the typographic dashes U+2013 and U+2014, and the hyphen U+2010. Only the ASCII hyphen-minus is kept. This affects readability, not safety.
- **Other numeric types.** `No` and `Nl` characters become a space unless NFKC folds them to digits.
- **Visual look-alikes among letters.** Exotic-script letters (for example Lisu) can still look like punctuation, but they are not punctuation characters.

## Next

- test-engineer writes the independent oracle 1b (T-B).
- The Phase 11 review re-checks finding 1.
