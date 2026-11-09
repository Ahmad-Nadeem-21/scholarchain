# Review report 01: code-reviewer, 14-R1 (Phase 14 prep diff)

The orchestrator archived this from the reviewer's final report on 2026-11-09. It is condensed. The orchestrator's checks of open questions Q1 and Q2 are added at the end.

**Verdict: APPROVE.** Critical 0, major 0, minor 5, nit 3. Nothing blocks under D-01.

## Focus items (D-04 item 4, D-07 item 1)
1. **The `NotJson` versus `Truncated` change is a correct retarget, not a weakening.**
   - `QueryPlannerAgent.scala:277-281` checks `response.truncated` first, so TRUNCATED still wins. Only after that does blank text become NOT_JSON.
   - Stop `max_tokens` still sets `truncated = true` (`BedrockLlmPort.scala:253`).
   - Truncation is still tested in `QueryPlannerAgentSpec.scala:126-130`, `BedrockLlmPortSpec.scala:127-132` and `BedrockStructuredOutputSpec.scala:93-96`.
   - Before the change, an empty reply was mislabelled as truncated.
2. **The `ShellSpec` log-hygiene flake is a race in the test, not a leak.**
   - `ApiServer.scala:152-155` sends and closes the response before `log.access`, so the test can assert at `ShellSpec.scala:492` before the entry exists.
   - The test also reads an `ArrayBuffer` (`TestKit.scala:567`) without the lock.
   - None of the code changed this phase runs in `ShellSpec` (the rig uses `ScriptedLlm` and in-memory fakes), and the new error texts carry no secrets.
3. **B10 and B11 match contract v4 exactly and are least-privilege.**
   - `iam/main.tf:467-484` and `:547-564` hold B10; `:193-198` holds B11. They match contract `:349` and `:321`.
   - The tftests pin them, including a mutation check.
4. **The services-jar policy and the Parquet path fail closed and are bounded.**
   - The parse runs in memory with `PlainParquetConfiguration`.
   - Only SNAPPY and UNCOMPRESSED are accepted.
   - The footer's uncompressed-size bound, the per-table limits and the manifest row-count check all apply.
   - snappy extracts to `/tmp`, which is writable on ECS. The batch jobs keep Hadoop and Spark `Provided`.

**Also checked:**
- `StructuredOutputs.apiSchemaText` drops exactly the approved keywords, and local validation still uses the full schema.
- The D-10 pins are on v4.
- No secrets are in the changed areas.

## Backlog (owners)
- **m1, service-engineer:** make the `ShellSpec` log assertions wait with a timeout and read a locked snapshot. The 401 metrics test at `:463` has the same race. **Fix this before treating the flake as harmless.**
- **m2, storage-engineer:** `ThrottleGate.scala:87-91`.
  - The deadline check measures from a start time taken moments earlier, so in practice only `totalCapMs` bounds the wait.
  - It does not know the services request deadline.
  - Concurrent callers all fire together once the shared wait ends.
- **m3, storage-engineer:** `ParquetRowDecoder.scala:107-115` checks only the footer-declared sizes, not page headers. A whole table (up to 2M rows) is held in memory, so it could exit with OOM instead of a typed `TooLarge`. That still fails closed.
- **m4, storage-engineer and test-engineer:** on the forced-tool path the SDK collapses duplicate keys into one before `StrictJson` sees the reply, so `DUPLICATE_KEY` cannot fire. Document this limit.
- **m5, test-engineer:** add an adversarial case where an empty or partial reply with `truncated = true` gives TRUNCATED.
- **n1, rag-engineer:** `StructuredOutputs.jsonType` maps an integer enum member to "number". Add a scaladoc note.
- **n2, infra-engineer:** reword the "calls only scripts" comment in `check.yml:2`.
- **n3, human:** the orchestrator edited `docs/agent-runs/phase-12/spike-runbook-part-b-nova.md` this phase (§3 and §3b to §3e). Confirm it in `human-gate.md`.

## Open questions and the orchestrator's checks
- **Q1 (no other IAM change):** `git diff` of `infra/terraform/modules/iam/main.tf` against HEAD shows:
  - the `locals` block re-aligned by `terraform fmt`, with no value changed;
  - one new local, `artifact_scope_marker`;
  - the B11 statement in the api policy;
  - the two B10 statements in each of `run_loader` and `vector_loader`.
  
  **Nothing else changed.** Other infra diffs are the four v4 tag and label lines and `.github/workflows/check.yml`. The human still confirms the plan delta at plan review: 3 policy updates plus tag updates, 0 adds, 0 destroys.
- **Q2 (advisory IDs):** the orchestrator checked these against OSV on 2026-11-07 (`agent-report-07-deps-p1a.md`): snappy-java 1.1.10.7 has GHSA-gwq9-9ffj-mvrv, GHSA-q233-g92q-qxp6 and GHSA-xqrx-qh46-34m7 (fixed in 1.1.10.9), and aircompressor 2.0.2 has GHSA-vx9q-rhv9-3jvg (CVE-2025-67721, fixed in 2.0.3). OSV shows no advisories for 1.1.10.12 or 2.0.3.
- **Q3 (manifest hashes):** covered by `PromptLibrarySpec` and `ForcedToolPipelineSpec`, which passed.
- **Q4 (jar footprint):** taken from report 09. The human's gate rebuilds the jar through `sbt check`.
