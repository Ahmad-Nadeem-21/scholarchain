# Work order T3 (test-engineer): expectations for D-03, groundedness rule 4, Bedrock spike harness

Issued by the orchestrator, 2026-10-31.

You write only under tests/**. Never edit production code or modules/*/src/test/**.

Read first:
- docs/agent-runs/phase-09/decisions.md (D-03 and its progress notes);
- agent-report-14-rag-rb.md (the new rules, and section "tests/** expectations to update", which lists files and lines);
- agent-report-10-rag-repair-ra.md (its note on groundedness rule 4);
- agent-report-13-storage-9e-adapter.md (the Bedrock adapter API and the AWS call plan);
- your own test-report-01-t1.md and test-report-02-t2.md.

Deliver:
1. **D-03 expectations.**
   - Update every item in agent-report-14 section "tests/** expectations to update":
     - flip the PENDING-DECISION tests to the decided rules and rename them;
     - X03 and X04 now resolve with Low confidence and are answered, with the low-confidence sentence;
     - the Q-R2 zero-publications question is answered, with the P = 0 item cited (run and window) and the claim VERIFIED;
     - the windowless questions M01, M02, P01, P02, C01 and CM01 are answered over the served windows, with the window sentence and expected per-window evidence;
     - R01 and B01 stay NO_EVIDENCE.
   - Recompute expected evidence by descriptor, as in T2. Do not copy system output: derive it from the fixture.
   - Add adversarial cases for the new rules:
     - certainty wording about a Low identity is withheld;
     - a forged ZERO_PUBLICATIONS item without its run or window is refused;
     - a ZERO item cited for C/T/A/M/W or for another window is not VERIFIED;
     - windowless expansion never exceeds the cap, and the uncovered windows are listed.
2. **Groundedness rule 4.** Relax it (`Phase9Benchmark.scala` ~line 642) for IDENTITY and LIMITATION, which are now shown in code-composed form. Do this by checking the composed sentence instead, not by dropping the check. Keep a non-vacuity control.
3. **Confinement spec.** Re-run `crossModuleTests/testOnly *AwsSdkConfinementContractSpec*` (blocked earlier by an in-flight rag compile error) and report the count.
4. **9e spike harness** (D-02 item 8; D-03 item 2). Under tests/**, tagged `scholarchain.RequiresAws` so that `sbt check` never runs it. It also requires an explicit opt-in environment variable, e.g. `SCHOLARCHAIN_BEDROCK_SPIKE=1`, and otherwise cancels. **Do NOT run it with AWS. Make no AWS call.**
   - **Setup:** it builds `SdkConverseClient.fromConfig` and `BedrockLlmPort.fromConfig` from core config and the environment. It reads names only: `AWS_PROFILE` (or the role chain), `SCHOLARCHAIN_AWS_REGION`, `SCHOLARCHAIN_SYNTHESIS_MODEL_ID`. It contains no secret or ARN literal.
   - **Hard call counter:** at most 30 calls in total, retries included, from an env or config value capped at 30. It stops at the cap.
   - **Cost accumulator,** per agent-report-13:
     - before each call, worst = ceil(chars / 2) × input rate + maxOutputTokens × output rate;
     - refuse the call if spent + worst would exceed USD 5;
     - after the call, add the real cost from usage, or the worst case if usage is missing.
     - The two rates come from env vars (e.g. `SCHOLARCHAIN_SPIKE_INPUT_USD_PER_MTOK`, `SCHOLARCHAIN_SPIKE_OUTPUT_USD_PER_MTOK`). The harness refuses to start without them. The cap comes from an env var whose maximum is 5.
   - **What it runs:** the planner on the T1 `bedrockSpikeSet` (15 questions). Synthesis runs on those that plan and reach evidence, through the real rag agents and the same in-memory storage fixture as T2. The only real component is the LlmPort.
   - **What it reports,** as a JSON results file under tests/** target output (a generated file, not committed source) and printed counts:
     - per call: stage, question ID, attempt, latency ms, input/output tokens, stop reason/truncated, schema-valid yes/no and rejection codes, cost;
     - totals: schema-valid rate per stage, retries, tokens, latency p50/p95, total cost, calls used;
     - verification outcomes of the synthesized claims;
     - real tokens per character for the synthesis prompt, against the 4 chars/token conversion;
     - any `ValidationException` on the disabled-thinking field. The fallback `disableThinking=false` runs only via an explicit second env flag.
     - No prompt or answer text goes to stdout. Answer text goes only to the local results file, which is not committed (state where it is written and that it is gitignored, or ask).
   - **Tests of the harness itself, with no AWS:**
     - run it against a stub `ConverseClient` and check the counter, the cost-cap refusal, the missing-rate refusal, the missing opt-in cancel, and the report shape;
     - these stub tests run in normal `crossModuleTests` (not tagged);
     - only the real run is tagged.
   - Document the exact command the human (or an approved agent) will use to run it, with env var names only.
5. **Runs.** Run the affected suites with targeted `testOnly`, then the whole `crossModuleTests` once under the new 4 GB heap cap (build-engineer B-1). Report exact counts, and peak java.exe memory if you can sample it read-only (a separate script in your scratch area, never inside the sbt command).

Rules:
- Never weaken or delete a failing assertion. Report a production defect with evidence and its owner.
- No AWS, no model calls, no new dependencies.
- sbt only in the foreground: `cd C:/Users/konum/Documents/scholarchain && mkdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock && { sbt ...; rc=$?; rmdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock; }`. Never rmdir the lock unless your own mkdir just succeeded in that chain. The whole crossModuleTests takes about 15 minutes; if the harness moves it to the background, it must remain a single chain that releases the lock.
- LF endings; `crossModuleTests/Test/scalafmtCheck`. The full `sbt check` is the human's gate.
- Return the standard structured report (STATUS, OWNER, WORK ORDER, FILES with sha256, COMMANDS RUN with exit codes, TEST RESULTS with exact counts per suite, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE, NEXT GATE), plus:
  - the updated benchmark score table;
  - the spike harness command and report schema;
  - defects found.
