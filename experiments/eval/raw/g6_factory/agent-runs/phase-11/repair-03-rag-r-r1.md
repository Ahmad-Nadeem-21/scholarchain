# Repair 03: rag-engineer, R-R1 (D-B1, colon look-alikes in CONTEXT quotes)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE for the dispatch gate. `sbt check` was not run.
- **Files modified:**
  - `modules/rag/src/main/scala/scholarchain/rag/answer/BundleFacts.scala`
  - `modules/rag/src/test/scala/scholarchain/rag/answer/ContextQuoteSpec.scala`

## Results

| Command | Exit | Result |
|---|---|---|
| `rag/test rag/scalafmtCheck rag/Test/scalafmtCheck` | 0 | 652 succeeded, 0 failed, 44 suites |
| `crossModuleTests/testOnly` on ContextQuoteIndependentOracleSpec, DisplayPrecisionAdversarialSpec, EndToEndAdversarialSpec, GroundednessSpec, BenchmarkPart2Spec | 0 | 382 succeeded, 0 failed |

- Both D-B1 tests now pass.
- Groundedness and benchmark part 2 are complete in every category.
- The files have LF endings and 0 CR bytes.

## Change

1. **Lisu.** The look-alike modifier exclusion now also covers U+A4F8 to A4FF, the Lisu tone and punctuation letters. The Lisu `Lo` letters U+A4D0 to A4F7 stay.
2. **New `VisargaLike` set.** It is checked before the combining-mark branch, and a match becomes a space. It has two parts:
   - **Explicit core:** U+0903, 0983, 0A03, 0A83, 0B03, 0C03, 0C83, 0D03, 0D83 and 1038.
   - **Name-derived:** every code point whose JDK `Character.getName` contains VISARGA, BISAH, PANGWISAD, RNAM BCAD, REAHMUK or YUUKALEAPINTU.
3. **Tests:**
   - each core point and U+A4F8 to A4FF, between neighbours;
   - a closed-class scan of every VISARGA-named code point;
   - Devanagari readability.

## Assumptions and risks

- **Unverified source.** UTS 39 `confusables.txt` was not fetched offline. The documented source is the Unicode name data plus the known UTS 39 colon entries.
- **JDK dependence.** The name-derived part depends on the JDK's Unicode version. The explicit core set and the allow-list still hold on any JDK.
- **Lost characters.** Indic words lose their visarga, which becomes a space.
- **Stale comment.** The Scaladoc residual note "for example Lisu" is now out of date (nit).

## Orchestrator notes for the phase review

- **Runtime cost.** The name-derived set scans `Character.getName` over the code space. The review checks that this runs once (a lazy or static val), not on each call.
- **Determinism.** The review also checks that output does not differ across the producer and consumer JDKs. This is the same JDK-Unicode coupling risk recorded in the Phase 9 gate.
