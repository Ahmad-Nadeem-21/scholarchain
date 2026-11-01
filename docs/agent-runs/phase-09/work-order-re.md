# Work order R-E (rag-engineer): structural claim display (D-05)

Issued by the orchestrator, 2026-11-01.

You own modules/rag/** and prompts/**. Do not touch tests/**, core, storage or build files.

## Read first
- docs/agent-runs/phase-09/decisions.md D-05 (the human's decision, binding);
- review-report-01.md and review-report-02-rereview.md (M1 and its open paths M1-a to M1-d; M2 is closed);
- agent-report-07 (9d synthesis, verification, assembler);
- agent-report-10 (R-A composed wording);
- agent-report-14 (R-B, low confidence and windows);
- agent-report-16 (R-D binding and licensing);
- the course-spec AnswerSynthesisAgent and ClaimVerificationAgent sections in prompt.md.

## Required design (D-05)
1. **The model outputs typed claim records only.**
   - New versioned synthesis prompt and closed output schema: `answer-synthesis-v2` / `answer-synthesis-output-v2`. Update the manifest, and keep v1 files as history if the manifest pattern allows.
   - Each claim is typed fields: claimType, metric, value, window, researcherIds, pathNodes, evidenceIds, and other typed slots each claim type needs (rank position, hop count, joint count, community or component ID, comparison pair, and so on).
   - There is no free-text sentence field for claims of any type other than CONTEXT. The schema stays closed, with no reasoning field.
2. **Free text.** If you keep any model-written free text, it may only be one of:
   - **(a) slot-based by construction:** an enum of allowed phrase IDs or a closed template choice, never a string that can hold digits, IDs, names or metric terms;
   - **(b) a narrative field rendered only as "Unverified narrative (model wording, not checked):"**, clearly separated from verified content, never counted as a claim, and stripped by a structural rule (not a scanner) of anything that is not plain words. Prefer (a), or drop narrative entirely. Document the choice.
   - CONTEXT claims are descriptive semantic summaries. Keep them labelled as descriptive; they may carry no numbers, IDs or metric terms by construction. Choose: render only the cited semantic item's stored summary (data, labelled) instead of model words, or a slot form. Document it.
3. **Verification runs on the typed fields.** ClaimVerification compares every typed slot with the bundle evidence:
   - values (stored-value equality as now);
   - rank positions per named researcher;
   - hop and joint counts;
   - windows, IDs, path hops;
   - type fit (COMMUNITY vs k-core/bridge, semantic never for metrics, edges or paths, the Q-R2 rule);
   - Q-R1 low-confidence statements.

   Each claim gets VERIFIED, PARTIALLY_SUPPORTED, UNSUPPORTED or CONFLICTING by the existing rule set, adapted to slots.
4. **The displayed answer is composed by code from the verified claims.** Per-claim-type templates fill in only typed values, the stored display names from the bundle (never model text), IDs, windows and evidence IDs.
   - VERIFIED: stated plainly.
   - PARTIALLY_SUPPORTED: stated with its label.
   - UNSUPPORTED and CONFLICTING: removed from the stated facts and listed as withheld, with their rule codes. Follow the spec ("removed, weakened, or explicitly labeled").
5. **Templates also render, over the claims:**
   - uncertainty and missing evidence;
   - abstentions;
   - low-confidence identity;
   - window coverage (Q-W1);
   - no-path-within-bounds;
   - the breadth (C) / intensity (W, T) / team size (A, M) / connectivity / bridge distinctions, whenever the claims include those measures.
6. **Lexical checks.** The R-D and R-A lexical checks may stay as defence in depth over any remaining text, but nothing depends on them. Say which you keep. The structural rule is the control.

## Tests (modules/rag/src/test/**)
- A scripted model output that sneaks a number, an ID, a name or a metric term into any free-text-capable place must not reach the displayed answer. Cover every place the schema still allows text, and the four M1 paths:
  - spelled-out numbers;
  - a noun before the number / a generic cue;
  - a multi-measure noun;
  - an ordinal swap between two researchers.

  Each one is shown to be impossible or neutralised by construction, and the probe asserts on the final displayed answer.
- Per-claim-type template tests.
- The status-to-display mapping.
- Distinction rendering.
- The v2 schema rejects free-text fields.
- Update or remove v1-specific tests and list each change.

## Runs (foreground, under the lock)
- `rag/test`, `rag/scalafmtCheck`, `rag/Test/scalafmtCheck`.
- Do NOT run the whole crossModuleTests. T2/T3/T4 fixtures pin the v1 prompt hash and expect model wording in summaries, so many will fail; test-engineer updates them next (T5).
- Instead, list every tests/** suite and expectation the new design changes: prompt hash pins, scripted v1 replies, rule 4, section J, groundedness rules. Name files and approximate lines.

## Rules
- No new dependencies, no AWS, no model calls.
- sbt only in the foreground: `cd C:/Users/konum/Documents/scholarchain && mkdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock && { sbt ...; rc=$?; rmdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock; }`. Never rmdir the lock unless your own mkdir just succeeded in that chain.
- LF endings (prompts included).
- The 9e spike harness (tests/**) uses the synthesis prompt. Say what test-engineer must change there.

## Return
The standard structured report (STATUS, OWNER, WORK ORDER, FILES with sha256, COMMANDS RUN with exit codes, TEST RESULTS with counts, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE, NEXT GATE), plus:
- the v2 schema summary;
- the template table per claim type and status;
- the free-text decision;
- the CONTEXT decision;
- the tests/** change list.
