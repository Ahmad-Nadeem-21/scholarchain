# Phase 3 repair-01: dataset-engineer, review findings 4, 5, 6

Assembled by the orchestrator per `docs/agent-runs/README.md`, "Repair records".

## Trigger

code-reviewer's Phase 3 review (`docs/agent-runs/phase-03/review-report.md`, verdict APPROVE,
0 critical, 0 major, 6 minor, 6 nits). The human directed repair of three minor findings owned by
dataset-engineer and deferred nits 11 and 12 to a later phase:

- Finding 4 (minor, secret exposure on redirect), `datasets/scripts/fetch-sample.sh:168-171`, `177`, `187`: "`--location` is combined with a custom API-key header passed through `--config -`. ... So `S2_API_KEY` would be sent to whatever host the URL redirects to".
- Finding 5 (minor, test would pass if behaviour broke), `datasets/scripts/selftest.sh:35-36`: "the 'default 1 MiB bound' check only greps the `--dry-run` log line. Nothing exercises the `curl | head -c` byte cap".
- Finding 6 (minor, unmarked upstream assertions in the manifest), `datasets/dataset-manifest.yaml` lines 155, 244, 419, 513, and line 96's `snapshot_date` sidecar claim.

Domain-engineer findings 1-3 and nits 7-10 are not part of this repair (decision pending with the
human).

## Blocked agent and owning agent

No agent was blocked. Owning agent: dataset-engineer. Routed by the orchestrator.

## Work order given to the owner (verbatim)

````text
WORK ORDER: Phase 3 repair-01 (dataset-engineer). Repair three minor findings from code-reviewer's Phase 3 review, which is archived verbatim at docs/agent-runs/phase-03/review-report.md (read findings 4, 5, 6 there). Your earlier Phase 3 report is in docs/agent-runs/phase-03/agent-report.md, section 1. The human directed this repair.

SCOPE: datasets/** only. Do not touch modules/**, docs/**, or anything else. No network access: do not run any real download; tests must be offline.

FINDING 4 (minor, secret exposure on redirect) — datasets/scripts/fetch-sample.sh:168-171, 177, 187.
`--location` is combined with the custom auth header sent through `--config -`. curl strips only Authorization/Cookie on a cross-host redirect, not custom headers, so S2_API_KEY would follow a redirect to another host.
Fix: when `--auth-header-env` is set, either drop `--location` or detect and refuse a cross-host redirect (your choice; state which and why). Add a selftest case proving the key is not sent cross-host. Use a dummy key value in the test (never a real key; never read .env* files), and keep the existing rule that the key value never appears in output.

FINDING 5 (minor, test passes if behaviour breaks) — datasets/scripts/selftest.sh:35-36.
The "default 1 MiB bound" check only greps the --dry-run log line; the real `curl | head -c` cap and the check at fetch-sample.sh:203-205 are never exercised offline.
Fix: make the cap-and-write step testable without network (for example a stub `curl` placed early on PATH in a temp dir that emits more than the cap). Assert the written file is <= max_bytes and the provenance sidecar reflects it. The test must fail if the cap is removed — say how you confirmed that (e.g. temporarily disabling the cap in a scratch copy, not in the real file).

FINDING 6 (minor, unmarked upstream assertions) — datasets/dataset-manifest.yaml.
Unmarked upstream assertions stated as fact at roughly lines 155 (DOIs only inside ee links), 244 (OpenAlex author IDs are algorithmic clusters), 419 (Crossref ORCID/affiliation "often missing"), 513 (S2 author IDs are algorithmic clusters) need an `UNVERIFIED:` prefix or a real spec citation (docs/course-spec.md line). Line 96 claims the sidecar records `snapshot_date`, but the sidecar (fetch-sample.sh:212-223) records only `retrieved_at_utc`. Fix the prose, and either add snapshot_date to the sidecar (only if it can be recorded honestly, e.g. from an explicit operator-supplied value, never guessed) or correct line 96. Also scan the rest of the manifest and schema notes for any other unmarked upstream assertion of the same kind and fix those too, listing each.

DEFERRED (do not fix now): review nits 11 and 12.

GATE: after the fixes, run `bash -n` on all datasets/scripts/*.sh, `bash datasets/scripts/validate-datasets.sh`, `bash datasets/scripts/selftest.sh`, and `sha256sum -c SHA256SUMS` in datasets/samples (regenerate SHA256SUMS only if a sample changed, which it should not). Report real output, including the new UNVERIFIED/PENDING counts and selftest pass/fail counts.

FINAL REPORT: one `FIELD:` line per required field (STATUS, OWNER, WORK ORDER, FILES CREATED, FILES MODIFIED, COMMANDS RUN, TEST RESULTS, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE, NEXT GATE), plus a per-finding section: what changed (file:line), and the test that proves it.
````

## Owner's final report (verbatim)

````text
## 1. Summary
I repaired all three review findings (4, 5 and 6) and changed files only under `datasets/**`. The gates all pass:
- selftest: 42 passed, 0 failed (was 31)
- validator: PASS, with markers UNVERIFIED=118 (was 104) and PENDING=20 (unchanged)
- `sha256sum -c`: all 7 samples OK

STATUS: COMPLETE

## 2. Artifacts changed (all modified, all within datasets/**)
- `C:\Users\konum\Documents\scholarchain\datasets\scripts\fetch-sample.sh`: modified
- `C:\Users\konum\Documents\scholarchain\datasets\scripts\selftest.sh`: modified
- `C:\Users\konum\Documents\scholarchain\datasets\dataset-manifest.yaml`: modified
- `C:\Users\konum\Documents\scholarchain\datasets\schemas\dblp-xml.md`: modified
- `C:\Users\konum\Documents\scholarchain\datasets\schemas\manifest-fields.md`: modified
- `C:\Users\konum\Documents\scholarchain\datasets\README.md`: modified

No sample changed, so `SHA256SUMS` was not regenerated. Scratch files (loopback server, mutation driver and outputs) are in the session scratchpad only.

## Per-finding detail

### Finding 4: the API key could follow a redirect to another host
**Choice:** I kept `--location` and added `--max-redirs 0` whenever an auth header is set, so every redirect is refused.
- curl has no "follow same host only" mode.
- Dropping `--location` alone would make curl return the 3xx body with exit 0, and the script would save it as data.
- With `-L --max-redirs 0`, curl stops with exit 47 before it sends any request to the new location.
- Unauthenticated fetches still follow redirects.
- Refusing same-host redirects too is deliberately conservative. The error message tells the operator to resolve the final URL and pass it with `--url`.

**Evidence that the leak is real and the fix works:** I ran the real curl 8.7.1 against a loopback-only server on 127.0.0.1 (no external network) that redirects to `localhost`.
- With plain `-L`, the server log shows `localhost:18765 /landed x-test=DUMMYKEY`. The custom header reached the second host.
- With `-L --max-redirs 0`, curl printed `curl: (47) Maximum (0) redirects followed` and exited 47, and the server got no request on the second host.

**Changes:**
- `fetch-sample.sh:177`: `curl_args+=(--max-redirs 0 --config -)`, with an explanatory comment at 173-176.
- `fetch-sample.sh:181`: new `curl_failed()`, which gives a specific message for exit 47 when auth is set.
- `fetch-sample.sh:197` and `:211`: both failure paths now call it.
- The help text and the `datasets/README.md` safety rules document the behaviour.

**Tests** (`selftest.sh`, section 2b from line 64; dummy key `selftest-dummy-key-not-a-secret-7f3a` at line 152; no `.env*` file is read). An offline curl stub, placed first on PATH, models the curl behaviour observed above. It logs every simulated request per host. The tests are:
- the redirect with an auth header is refused (rc 1, "Redirects are refused");
- a control check: the stub log shows the key was sent to the origin host, which proves the log would catch a transmission;
- no request and no key reached `other.invalid`;
- the key value is absent from the script output;
- no output file was written;
- without an auth header, redirects are still followed and reach `other.invalid`.

### Finding 5: the byte cap was never exercised
- The same stub ignores `--range` and emits more than the cap. It exits 23 when the pipe closes, like a real curl write error.
- New tests:
  - a default run on a 1052672-byte response;
  - `--max-bytes 1000` on a 5000-byte response.
- Each test checks, through `check_sidecar` (selftest.sh:111):
  - the file size is exactly the cap;
  - `.sha256` matches the file;
  - the sidecar shows `bounded=true`, `max_bytes`, `bytes_written` equal to the cap, and the matching `sha256`.

**How I confirmed the tests catch regressions.** I ran the selftest against scratch copies of `datasets/`, each with one fix removed by `sed`. The real files were not touched.

| Mutant | Result | What failed |
|---|---|---|
| `--max-redirs 0` removed | 39 passed, 3 failed | redirect not refused (rc=0); request and key sent to `other.invalid`; output file written |
| `head -c` cap replaced by `cat` | 37 passed, 5 failed | runs exit 1 because the internal check at fetch-sample.sh 217-219 (old 203-205) fired, so the check itself is now exercised |
| cap removed and the internal check disabled | 38 passed, 4 failed | `size 1052672 != cap 1048576` and `size 5000 != cap 1000` |

### Finding 6: upstream claims stated as fact
**Line 96 (sidecar `snapshot_date`):** I corrected the manifest instead of adding a sidecar field, because the snapshot date is a human choice (Q3) and a script cannot record it honestly.
- `snapshot_date` now reads: chosen by the human, recorded in the manifest, and the sidecar records only `retrieved_at_utc`.
- `manifest-fields.md` gains a paragraph saying the same.

**Manifest edits (current line numbers):**
- **dblp**
  - `record_boundary` (≈110): `dblp` root and one-child-per-record marked UNVERIFIED.
  - `dtd_dependency` (≈114): now cites spec 175 and 2243 for what they actually say; "uses DTD entities" marked UNVERIFIED.
  - `integrated_run` (≈136): "www are person records" marked UNVERIFIED.
  - privacy note on www homepage links (≈154): marked UNVERIFIED.
  - line 159 (review finding, "DOIs only in ee"): now prefixed UNVERIFIED and cites spec 441/1127 for the ee field only.
- **openalex**
  - `bounded_command` and `bounded_default` (≈201-202): the unconfirmed "partition" and "snapshot manifest" wording became "data file" and "snapshot documentation".
  - `smoke` (≈230): same wording change.
  - privacy note (≈245): spec 442 cited; which personal fields are present marked UNVERIFIED.
  - line 248 (review finding, "algorithmic clusters"): now "candidate identities" citing spec 451; algorithmic clustering marked UNVERIFIED.
  - `gzip -t` validation comments (251, 426, 520): now say they apply only if gzip compression is confirmed.
- **orcid**
  - privacy note (≈335): "researchers control visibility" moved inside the UNVERIFIED sentence.
  - coverage limitation: now cites spec 446 and 451.
  - "self-asserted" limitation: marked UNVERIFIED; "strong but not absolute" now cites spec 451.
- **crossref**
  - privacy note: cites spec 444 ("ORCID and ROR fields when supplied"); free-text affiliations marked UNVERIFIED.
  - line 423 (review finding, "often missing"): now prefixed UNVERIFIED and cites spec 444.
  - "DOI-registered works only": marked UNVERIFIED and cites spec 444.
  - open question on the distribution method: rewritten as a conditional on an unverified fact.
- **semantic_scholar**
  - `etag_policy` (pre-signed links): marked UNVERIFIED.
  - `integrated_run` (DBLP external ID): marked UNVERIFIED, noting that spec 447 lists no DBLP key.
  - privacy note: cites spec 447; fields marked UNVERIFIED.
  - line 517 (review finding, "algorithmic clusters"): now "candidate identities" citing spec 451/513; clustering marked UNVERIFIED.

**Schema notes:** `dblp-xml.md` structure bullet (root name and entity source marked UNVERIFIED; spec 175/2243 cited for what they say), the `title` row ("markup" marked UNVERIFIED), and the `url` row (relative or absolute form marked UNVERIFIED).

**Scanned and left unchanged:** the other schema notes (`openalex.md`, `orcid.md`, `crossref.md`, `semantic-scholar.md`) already carry blanket and per-row UNVERIFIED status. `datasets/README.md` and `samples/README.md` had no unmarked upstream claims; samples README line 61 is the deferred nit 12. Q5 in the manifest is phrased as a hedged question.

**Marker count:** +14 UNVERIFIED (104 to 118), exactly the 14 strings newly marked. PENDING stays at 20.

## 3. Tests/commands run (exit codes as observed)
- `for f in datasets/scripts/*.sh; do bash -n "$f"; done`: exit 0 for all six (common, fetch-sample, make-sample, selftest, update-sample-checksums, validate-datasets).
- `command -v shellcheck`: not installed, so shellcheck was not run.
- `bash datasets/scripts/validate-datasets.sh`: exit 0. Output: `samples checked: 7`, `markers: UNVERIFIED=118 PENDING=20`, `RESULT: PASS (structure, prefixes, samples, checksums); placeholders remain, see markers above`.
- `bash datasets/scripts/selftest.sh`: exit 0, `selftest: 42 passed, 0 failed`. This includes `validate-datasets.sh --strict fails while placeholders remain`, which passed as expected.
- `cd datasets/samples && sha256sum -c SHA256SUMS`: exit 0, all 7 files OK.
- Loopback curl check (127.0.0.1 only): results under finding 4.
- Mutation runs in scratch copies: results under finding 5.

## 4. Gate status
- Manifest validation: PASS.
- Script syntax: PASS (`bash -n`). Shellcheck NOT RUN (not installed).
- No large default download: PASS. Defaults are unchanged, and the stub tests now prove the 1 MiB cap end to end.
- Sample checksums: PASS. Samples unchanged.
- License provenance: unchanged. All licenses are still UNVERIFIED (Q1).
- Manifest review: pending.

## 5. Required fields
- STATUS: COMPLETE
- OWNER: dataset-engineer
- WORK ORDER: Phase 3 repair-01 (review findings 4, 5, 6)
- FILES CREATED: none
- FILES MODIFIED: `datasets/scripts/fetch-sample.sh`; `datasets/scripts/selftest.sh`; `datasets/dataset-manifest.yaml`; `datasets/schemas/dblp-xml.md`; `datasets/schemas/manifest-fields.md`; `datasets/README.md`
- COMMANDS RUN: as listed in section 3
- TEST RESULTS: selftest 42 passed, 0 failed; mutants fail 3, 5 and 4 tests respectively
- VALIDATION RESULTS: validator PASS with UNVERIFIED=118 and PENDING=20; `sha256sum -c` 7/7 OK; `bash -n` 6/6 OK
- ASSUMPTIONS:
  - The stub models curl 8.x as observed on loopback with the local curl 8.7.1. Other curl versions were not tested.
  - Refusing same-host redirects too is acceptable.
- RISKS:
  - The redirect test runs against a stub, not real curl over HTTPS. The real-curl evidence comes from the loopback run, which is not part of the selftest.
  - shellcheck was not run.
- MANUAL ACTION REQUIRED: none. Optionally, install shellcheck for future gates.
- BLOCKED-ON OWNER: none
- BLOCKED-ON EVIDENCE: none
- NEXT GATE: code-reviewer re-review of findings 4, 5 and 6, then human phase acceptance

## 6. Open issues
- Nits 11 and 12 are deferred, as the work order directed.
- All licenses are still UNVERIFIED (Q1).
- PyYAML is still unpinned.
- No declined requests.

## 7. Handoff to orchestrator
Route to code-reviewer for re-review of findings 4, 5 and 6. The diff is limited to the six files above. The only human decision is phase acceptance.
````

## Gate rerun evidence (orchestrator, after the report)

Working directory `C:/Users/konum/Documents/scholarchain`.

- `git status --short --untracked-files=all`, excluding `datasets/` and `modules/core/`: only
  `docs/agent-runs/phase-03/{agent-report.md,prompt.md,review-report.md}`. Nothing outside the
  phase territories changed.
- `bash -n` on each `datasets/scripts/*.sh`: no failures.
- `bash datasets/scripts/validate-datasets.sh`: exit 0,
  `RESULT: PASS (structure, prefixes, samples, checksums); placeholders remain, see markers above`.
- `bash datasets/scripts/selftest.sh`: exit 0, `selftest: 42 passed, 0 failed`.
- `sha256sum -c SHA256SUMS` in `datasets/samples`: 7 `OK`.
- `bash .claude/hooks/verify-tests-ran.sh --check`: `FRESH: .claude/.last-test-run is newer than
  every *.scala, *.sbt, and project/** source.` (repair touched no Scala or build sources).
- `sed -n 173,178p datasets/scripts/fetch-sample.sh`: shows the comment and
  `curl_args+=(--max-redirs 0 --config -)` as reported.

## Blocked-agent rerun

Not applicable: no agent was blocked.

## Part 1 outcome

Repaired by the owner; gates rerun green. Nits 11 and 12 deferred by human decision.

---

# Part 2: domain-engineer, review findings 1, 2, 3

## Trigger (part 2)

Same review (`review-report.md`). The human directed repair of findings 1-3 (not logged as known
risk), kept nits 7-10 deferred, and directed one combined re-review of findings 1-6 folded into
this file rather than a repair-02:

- Finding 1 (minor, over-merge risk), `Validation.scala:245-249`: "`authorship.copy(matchOutcome = MatchOutcome.Conflict)` (or `Unresolved`) with `researcherId = r1` validates. Only `REJECTED` is refused."
- Finding 2 (minor, grounding), `Validation.scala:580` and `587-591`: "`answer.copy(claims = Vector.empty)` with `verificationStatus = VERIFIED` validates".
- Finding 3 (minor, spec 664 not enforced), `Validation.scala:451-464`: "a `COAUTHORED_WITH` GraphEdge with `properties = Map.empty` validates."

## Human-reviewable policy call (finding 1)

The authorship rule below is **provisional**, set by the human pending entity-resolution-engineer's
own code, and open to revision in Phase 5:

- AuthorshipRecord rejects REJECTED and CONFLICT outright.
- UNRESOLVED is allowed only when `researcherId` equals the mention's own provisional identity,
  `ResearcherId.provisional(provenance.policyVersion, mentionId)`, never an external `orcid:` or
  `openalex:` ID or another `scr:` identity.
- domain-engineer added the provisional identity formula to make this checkable:
  `scr:v1:` + first 32 hex of SHA-256 over the length-prefixed encoding of
  ("scholarchain/researcher/v1", identityPolicyVersion, mentionId). It is the existing scr:v1
  cluster formula with the mention ID as the only anchor. Changing it later changes researcher
  IDs, so it must be settled before Phase 5 produces outputs.

## Work order given to the owner (part 2, verbatim)

````text
WORK ORDER: Phase 3 repair-01, part 2 (domain-engineer). The human directed this repair. code-reviewer's Phase 3 review is archived verbatim at docs/agent-runs/phase-03/review-report.md (read findings 1-3 there); your earlier Phase 3 report is in docs/agent-runs/phase-03/agent-report.md, section 2.

SCOPE: modules/core/** only. No new dependencies. Each behaviour change needs a test in modules/core/src/test/** that fails without the change. If a frozen wire example must change, explain why in the report.

Human's work order (verbatim):

Fix three minor findings from code-reviewer's Phase 3 review (findings 1-3; nits 7-10 stay deferred):

Finding 1 (Validation.scala:245-249): AuthorshipRecord validation only refuses REJECTED; CONFLICT and UNRESOLVED both pass. Policy (provisional, pending entity-resolution-engineer's own code — flag this as a human-reviewable policy call in the repair record, open to revision in Phase 5): reject CONFLICT outright, same as REJECTED. Allow UNRESOLVED only when the record's researcherId is the mention's own provisional scr: identity (derived from that AuthorMention) — reject UNRESOLVED attached to any external ORCID or OpenAlex ID. Add a test for each of the four outcome/identity combinations that must now fail.
Finding 2 (Validation.scala:580,587-591): an AnswerResponse with zero claims can still be marked VERIFIED since forall is vacuously true on an empty vector. Require at least one claim before verificationStatus can be VERIFIED. Add a test.
Finding 3 (Validation.scala:451-464 vs. Records.scala:238-247): the generic GraphEdge validator doesn't enforce spec line 664's required properties for undirected COAUTHORED_WITH edges. Require jointPublicationCount, firstCollaborationYear, lastCollaborationYear in properties for that edge type, and check firstCollaborationYear <= lastCollaborationYear. Add tests for each missing property and for reversed years.

After the fixes, run sbt check and report the results.

ORCHESTRATOR NOTES:
- Finding 1: "derived from that AuthorMention" — determine how an AuthorshipRecord identifies its mention in the current Records.scala and how the mention's provisional scr: identity is computed (StableIds). If a standalone AuthorshipRecord validator cannot recompute that identity from the record's own fields, say exactly what you did instead (e.g. a validator that takes the mention as context, or a field addition) and why; do not silently weaken the rule. State which four combinations you test (e.g. CONFLICT with an external ID, CONFLICT with scr:, UNRESOLVED with orcid:, UNRESOLVED with openalex:) and any extra ones (e.g. UNRESOLVED with another mention's scr:). Mark the policy as provisional in a code comment referencing Phase 5 / entity-resolution-engineer.
- Finding 3: spec line 664 also mentions supporting work IDs; the human did not ask you to enforce them here. Do not add that rule; note in RISKS whether it is currently enforced elsewhere.
- Do not touch nits 7-10.
- Run `sbt check` after your last source change and report real output (it writes .claude/.last-test-run via markTestRun; never touch that file yourself). If it cannot pass for a reason outside your territory, return BLOCKED-ON with evidence.

FINAL REPORT: one `FIELD:` line per required field (STATUS, OWNER, WORK ORDER, FILES CREATED, FILES MODIFIED, COMMANDS RUN, TEST RESULTS, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE, NEXT GATE), plus a per-finding section with what changed (file:line) and the test names that prove it, and exact test counts.
````

## Owner's final report (part 2, verbatim)

````text
STATUS: COMPLETE

## Summary
All three findings are fixed in `modules/core/**`. The changes are a CONFLICT/UNRESOLVED authorship rule (provisional), a ban on VERIFIED answers with no claims, and the spec-664 property rule for COAUTHORED_WITH edges. `sbt check` passed: 139 tests, up from 127, with 0 failures. The marker was written by markTestRun, and `verify-tests-ran.sh --check` reports FRESH.

## Report fields
OWNER: domain-engineer
WORK ORDER: Phase 3 repair-01, part 2 (code-reviewer findings 1-3; nits 7-10 deferred and not touched)
FILES CREATED: none
FILES MODIFIED:
- C:\Users\konum\Documents\scholarchain\modules\core\src\main\scala\scholarchain\core\ids\StableIds.scala (new `ResearcherId.provisional`, line 234)
- C:\Users\konum\Documents\scholarchain\modules\core\src\main\scala\scholarchain\core\validation\Validation.scala (lines 245-276 for AuthorshipRecord; 488-530 for GraphEdge; 658-662 for AnswerResponse)
- C:\Users\konum\Documents\scholarchain\modules\core\src\test\scala\scholarchain\core\ValidationSpec.scala (11 new tests)
- C:\Users\konum\Documents\scholarchain\modules\core\src\test\scala\scholarchain\core\StableIdsSpec.scala (1 new test)
- No frozen wire examples changed. None needed to: `authorship-record.json` is ACCEPTED, `graph-edge.json` already carries all three properties, and `answer-response.json` has one VERIFIED claim. All 21 still round-trip and validate.

COMMANDS RUN:
1. `sbt -batch check` (first run): FAILED at `core / Test / scalafmtCheck`. Output: "scalafmt: ...ValidationSpec.scala isn't formatted properly!" and "[error] scalafmt: 1 files must be formatted". The cause was three test lines over 100 columns. I fixed them by hand; I did not run `sbt fmt`.
2. `sbt -batch check` (final, after the last source change): exit 0. Output: "Total number of tests run: 139", "Suites: completed 5, aborted 0", "Tests: succeeded 139, failed 0, canceled 0, ignored 0, pending 0", "All tests passed.", "markTestRun: all checks passed; wrote ...\.claude\.last-test-run", "[success] Total time: 3 s".
3. `bash .claude/hooks/verify-tests-ran.sh --check`: exit 0, "FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source."
4. Read-only `git status --short modules/core`: "?? modules/core/". The tree is still untracked from Phase 3.

TEST RESULTS: 139 succeeded, 0 failed, 0 canceled, 0 ignored, 0 pending, in 5 suites. That is 127 before plus 12 new: 11 in ValidationSpec and 1 in StableIdsSpec.

VALIDATION RESULTS:
- Contract tests: PASS.
- `sbt check`: PASS.
- Provenance validation: PASS. Unchanged, and the new UNRESOLVED rule needs `provenance.policyVersion`.
- Pair-ordering and time-window tests: PASS, plus the new reversed-year property test.
- Code review: pending.

ASSUMPTIONS:
- Finding 1 needs a formula for "the mention's provisional scr: identity", and none existed in StableIds. I added one: `ResearcherId.provisional(identityPolicyVersion, mentionId) = ResearcherId.scholarchain(identityPolicyVersion, Vector(mentionId))`. It is the existing scr:v1 cluster formula with the mention ID as the only anchor key, and it rejects a malformed mention ID.
- The standalone AuthorshipRecord validator can recompute this identity from the record's own fields:
  - `mentionId` is already checked against `MentionId.of(workId, position)`, so it is derived from the AuthorMention's own ID inputs.
  - The policy-version input is the record's `provenance.policyVersion`, the ER policy that produced the UNRESOLVED outcome.
  - So no field was added, no mention-context validator was needed, and the rule was not weakened.
- An UNRESOLVED record without `provenance.policyVersion` is rejected as Inconsistent ("cannot derive"). It is never defaulted.
- Tightening validation without changing any field's shape or meaning was treated as not a wire-format change, so schema versions stay `*-v1`.

RISKS:
- Policy call for human review (Finding 1): the CONFLICT/UNRESOLVED rule is PROVISIONAL. Its code comment at Validation.scala:247-252 says it is open to revision in Phase 5 by entity-resolution-engineer and human review. If ER prefers a different singleton anchor or policy-version source, the provisional formula changes. That would be a new scr ID derivation, so it must be decided before Phase 5 outputs are produced.
- Spec 664 "supporting work identifiers or a stable pointer" is not enforced as a COAUTHORED_WITH property, as instructed. The only current partial enforcement is that `sourceEvidenceIds` must be non-empty (GraphEdgeId.of, StableIds.scala). Nothing checks that those IDs point to works or to a CoauthorEdge, whose own validator does require non-empty `representativeWorkIds`.
- "Fails without the change" was established by reasoning, not by a mutation run:
  - Each new rejection input was valid before. The review report confirms this for CONFLICT/UNRESOLVED with r1, empty claims with VERIFIED, and `properties = Map.empty`.
  - ErrorCode.IdMismatch and BlankField at `$.properties.*` paths could not occur on these inputs before.
- A null `AnswerResponse.claims` still throws in the existing `forall`/`map`. This is a pre-existing issue, outside scope and unchanged.
- No new ErrorCode was added; non-numeric properties map to Inconsistent.

MANUAL ACTION REQUIRED: The human reviews and ratifies or revises the provisional authorship policy (Finding 1) and the provisional identity formula.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer re-review of the three findings, then the Phase 3 human gate.

## Per-finding detail

**Finding 1 (AuthorshipRecord outcomes)**
- Validation.scala:245 calls the new `outcomeErrors` at 247-276:
  - REJECTED and CONFLICT give Inconsistent at `$.matchOutcome`.
  - UNRESOLVED requires `researcherId == ResearcherId.provisional(provenance.policyVersion, mentionId)`. A mismatch gives IdMismatch at `$.researcherId`; a missing policyVersion gives Inconsistent.
  - ACCEPTED is unchanged.
- StableIds.scala:229-236 adds `ResearcherId.provisional`.
- The four required failing combinations, one test each:
  - "authorship: CONFLICT is rejected with an external ID" (CONFLICT + orcid:)
  - "authorship: CONFLICT is rejected even with the mention's own provisional scr: ID"
  - "authorship: UNRESOLVED attached to an orcid: ID is rejected"
  - "authorship: UNRESOLVED attached to an openalex: ID is rejected"
- Extra tests:
  - "authorship: UNRESOLVED attached to another scr: identity is rejected" (a cluster scr r5, and another mention's provisional ID)
  - "authorship: UNRESOLVED without a policy version cannot derive its identity"
  - "authorship: UNRESOLVED with the mention's own provisional identity is valid" (positive case, plus REJECTED with the provisional ID still rejected)
  - StableIdsSpec "provisional mention identity: singleton scr: ID anchored on the mention ID only" (determinism, equality with the scholarchain formula, distinct per mention and per policy, malformed inputs rejected)

**Finding 2 (VERIFIED answer with no claims)**
- Validation.scala:658-662: when `verificationStatus == VERIFIED && claims.isEmpty`, the result is Inconsistent at `$.claims` with "a VERIFIED answer needs at least one claim".
- Test: "an answer with no claims cannot be VERIFIED". It also asserts that an UNSUPPORTED answer with no claims stays valid.

**Finding 3 (COAUTHORED_WITH properties)**
- Validation.scala:488-489 calls `coauthoredWithErrors` at 491-530, for EdgeType.CoauthoredWith only.
- What it checks:
  - `jointPublicationCount`, `firstCollaborationYear` and `lastCollaborationYear` must be present: BlankField at `$.properties.<key>`.
  - Each must be an integer: Inconsistent.
  - The count must be at least 1: NegativeValue.
  - The years must be four digits: InvalidTimeWindow.
  - `firstCollaborationYear <= lastCollaborationYear`: InvalidTimeWindow.
- Tests:
  - "COAUTHORED_WITH edges need every required property". It loops over each key, asserting BlankField at that exact path, and also checks empty properties.
  - "COAUTHORED_WITH edges reject reversed collaboration years". 2022/2019 is rejected; 2022/2022 is valid.
  - "COAUTHORED_WITH properties must be well-formed numbers"
- The existing directed AUTHORED edge with empty properties is still valid ("directed graph edges keep their direction and reject self-loops").

## Open issues
- **Stable ID formula added:**
  - `scr:v1:` + first 32 hex of SHA-256 over the length-prefixed encoding of ("scholarchain/researcher/v1", identityPolicyVersion, mentionId).
  - It is the existing cluster formula with one anchor.
  - Example inputs: ("er-v1", mention1's `mnt:v1:` ID).
- **Unchanged:** schema versions (all v1), pair canonicalization (UTF-8 byte order), configuration precedence and the other ID formulas.
- **Downstream owners that must adapt:** there are no current consumers outside core (grep of modules/*/src and tests/ found none).
  - entity-resolution-engineer (Phase 5) must emit UNRESOLVED AuthorshipRecords with `researcherId = ResearcherId.provisional(policyVersion, mentionId)` and never emit CONFLICT AuthorshipRecords. CONFLICT stays in MatchDecision only.
  - spark-engineer must create a CanonicalResearcher for each provisional identity it keeps, and must carry the three properties on COAUTHORED_WITH GraphEdges.
  - storage-engineer and rag-engineer: a VERIFIED AnswerResponse needs at least one claim.
- **Declined:** none. Nits 7-10 are deferred as instructed.

## Handoff to orchestrator
- Route to code-reviewer for a re-review of findings 1-3.
- Present the provisional authorship policy and the provisional identity formula to the human as a reviewable policy call, revisable in Phase 5 with entity-resolution-engineer.
- Marker freshness is already confirmed (`verify-tests-ran.sh --check` exit 0).
````

## Gate rerun evidence (part 2, orchestrator, after the report)

Working directory `C:/Users/konum/Documents/scholarchain`.

- `sbt check`: exit 0, `Suites: completed 5, aborted 0`,
  `Tests: succeeded 139, failed 0, canceled 0, ignored 0, pending 0`,
  `markTestRun: all checks passed; wrote ...\.claude\.last-test-run`.
- `sed -n 245,276p modules/core/src/main/scala/scholarchain/core/validation/Validation.scala`:
  shows the `PROVISIONAL POLICY` comment and `outcomeErrors` rejecting REJECTED and CONFLICT and
  matching UNRESOLVED against `ResearcherId.provisional(pv, a.mentionId)`, as reported.

## Combined re-review (findings 1-6)

One focused code-reviewer re-review of findings 1-6, run in a fresh context after both parts
landed, per the human's direction. Final report, verbatim:

````text
## 1. Summary
I re-reviewed Phase 3 repair-01, findings 1-6, read-only. In `modules/core/**` I read `Validation.scala`, `StableIds.scala`, `ValidationSpec.scala`, `StableIdsSpec.scala`, `Fixtures.scala` and the wire examples. In `datasets/**` I read `fetch-sample.sh`, `selftest.sh`, `dataset-manifest.yaml`, `schemas/dblp-xml.md`, `schemas/manifest-fields.md` and `README.md`. I checked every spec citation against `docs/course-spec.md`.

**Verdict: APPROVE.** All six findings are resolved, the regression tests would fail without each fix, and nothing new is critical, major or minor. Three new nits are non-blocking.

## 2. Artifacts changed
none (read-only reviewer)

## 3. Tests/commands run
none (no Bash). I relied on the evidence you observed: `sbt check` exit 0 (5 suites, 139 tests, 0 failed, marker FRESH); `validate-datasets.sh` PASS (UNVERIFIED=118, PENDING=20); `selftest.sh` 42 passed, 0 failed; `sha256sum -c` 7/7; `bash -n` clean. I also used the owners' reports and the mutation-run table in `C:\Users\konum\Documents\scholarchain\docs\agent-runs\phase-03\repair-01.md`.

## 4. Gate status
**APPROVE.** Critical 0, major 0, minor 0, nit 3 (new). Deferred nits 7-12 are not re-raised.

## 5. BLOCKED-ON
none

## 6. Open issues

### Per-finding status

**Finding 1: RESOLVED.** The code implements the provisional policy correctly and safely.
- `Validation.scala:245` calls `outcomeErrors`. Lines 255-260 refuse REJECTED and CONFLICT with Inconsistent, whatever the identity.
- Lines 261-271: UNRESOLVED derives `expected` from `ResearcherId.provisional(pv, a.mentionId)`.
  - A missing policyVersion gives `Left`, which `matches` (`:117-121`) turns into Inconsistent "cannot derive". It is rejected, not defaulted.
  - A blank or malformed policyVersion also gives `Left`, through `isVersionToken` in `scholarchain` (`StableIds.scala:220`).
- Lines 238-243 independently check `mentionId` against `MentionId.of(workId, position)`.
  - A spoofed mentionId (another mention's ID with this work and position) fails with IdMismatch there.
  - The provisional ID is computed from that same mentionId, so either check alone is enough to fail the record.
  - Making both pass requires changing workId and position to match, and then the record simply is that other mention.
- `StableIds.scala:234-236`: `provisional` refuses a malformed mention ID and reuses `scholarchain(pv, Vector(mentionId))`.
- Tests, `ValidationSpec.scala`:
  - The four required combinations: 232 (CONFLICT with orcid), 236 (CONFLICT with own scr), 243 (UNRESOLVED with orcid), 251 (UNRESOLVED with openalex).
  - Extras: 259 (cluster scr `r5` and another mention's provisional ID), 271 (no policyVersion), 282 (positive case, plus REJECTED with the provisional ID).
  - `StableIdsSpec.scala:132-140` covers the formula.
  - The fixture baseline is ACCEPTED with policyVersion `er-v1` (`Fixtures.scala:98-107`). Before the repair, each of these inputs would have validated, so each test fails without the fix.
- **Can UNRESOLVED be attached to an external or other identity and still validate?** Not at the single-record level. The only way is a SHA-256 truncated-128 collision. See nit N1 for a cross-record caveat.

**Finding 2: RESOLVED.**
- `Validation.scala:658-662` refuses VERIFIED with empty claims.
- The test at `ValidationSpec.scala:364-370` covers it, and also asserts that an UNSUPPORTED answer with no claims stays valid. Before the fix the VERIFIED case passed, so the test fails without it.
- `answer-response.json` has one VERIFIED claim, so no frozen example is affected.

**Finding 3: RESOLVED.**
- `Validation.scala:488-489` applies the rule to `CoauthoredWith` only.
- `:494-535` checks:
  - each of the three keys is present (BlankField at `$.properties.<key>`);
  - each value is an integer (`toLongOption`, else Inconsistent);
  - count >= 1 (NegativeValue);
  - years within MinYear 1000 and MaxYear 9999 (`:40-41`), i.e. four digits;
  - first <= last (InvalidTimeWindow).
- Tests: `ValidationSpec.scala:292-301` (each key, asserting the exact path, plus empty properties), `:303-309` (reversed 2022/2019 rejected, 2022/2022 accepted) and `:311-324` (non-numeric, zero count, 2-digit year).
- Directed edges are unaffected (branch at `:488`). The repair record says the existing directed AUTHORED test still passes.
- The fixture `graphEdge` (`Fixtures.scala:227-241`) carries all three properties.

**Finding 4: RESOLVED.**
- `fetch-sample.sh:172-178` adds `--max-redirs 0 --config -` only when an auth header is set. Combined with `--location` (`:170`), curl stops with exit 47 instead of following the redirect.
- `curl_failed` (`:181-186`) gives the specific message, and both paths call it (`:197`, `:211`). The bounded path reads PIPESTATUS index 1 for the auth pipeline (`:203`), which is correct.
- The key value is never printed. It appears only in the printf to curl's stdin (`:191`, `:201`), and the log line `:137` omits it.
- Unauthenticated fetches keep `--location` with no limit, so they still follow redirects.
- **Selftest section 2b** (`selftest.sh:64-185`):
  - The stub parses the real flags fetch-sample passes (`--proto`, `--proto-redir`, `--max-time`, `--retry`, `--range`, `--config -`, `--output`, `--`). It reads the real `--config` stdin, so it records the actual header text at the origin. The control check at `:165` proves the log would catch a transmission.
  - The test exercises the script's real argument construction and error handling.
  - Removing `--max-redirs 0` makes the stub simulate the follow, and `:160`, `:170` and `:176` fail. That matches the reported 3-fail mutant.
  - **Residual (not a finding):** the stub encodes the assumption that real curl stops before contacting the new host. That is supported only by the out-of-band loopback run with curl 8.7.1 described in the report.

**Finding 5: RESOLVED.**
- The stub ignores `--range` and emits more than the cap (`selftest.sh:102-104`). The real `curl | head -c` pipeline and the internal check at `fetch-sample.sh:217-219` both run.
- `check_sidecar` (`selftest.sh:111-130`) asserts:
  - size == cap;
  - `.sha256` matches the file;
  - the sidecar has `bounded is True`, `max_bytes == cap`, `bytes_written == cap` and a matching sha256.
- It is used for a 1 MiB default run on 1,052,672 bytes (`:134-141`) and for `--max-bytes 1000` on 5,000 bytes (`:142-149`).
- Removing `head -c` makes the internal check fire (rc 1, so `expect_rc` fails). Removing both makes size != cap fail. This agrees with the reported mutants (5 and 4 fail).
- Exit code 0 or 23 is accepted (`fetch-sample.sh:211`), so pipe-buffer timing cannot cause flakiness.
- `$py` is assigned at `:131`, before the first `check_sidecar` call at `:137`.

**Finding 6: RESOLVED.**
- The four flagged assertions are now marked UNVERIFIED:
  - `dataset-manifest.yaml:159` (DOIs in ee);
  - `:248` (OpenAlex clusters; "candidate identities" cites spec 451, verified);
  - `:423` (Crossref "often missing"; "when supplied" cites spec 444, verified);
  - `:517` (S2 clusters).
- Line 96 now says the sidecar records only `retrieved_at_utc`. That matches `fetch-sample.sh:226-238` and `manifest-fields.md:76-78`.
- I verified each cited spec line:
  - 175: "DBLP XML dump and DTD".
  - 441, 442, 444 ("DOI-centered … ORCID and ROR fields when supplied"), 446 ("public affiliations") and 447 (no DBLP key in the linkage keys).
  - 451: "canonical author candidates", "strong identity evidence", "where public identifiers are available".
  - 461: 100,000 works.
  - 513, 1126-1127 (ee links, URLs, "present in the chosen snapshot"), 2243 (entity declarations, multiline titles, split boundaries) and 2443 (`dblp:conf/example/Example2024`).
- No citation misrepresents the spec in substance. N3 notes two loose paraphrases.
- I found no new unmarked upstream assertion. "Expected" statements in `dblp-xml.md:15-19` are immediately marked UNVERIFIED.

**Territory and regressions.** The only source trees are `modules/core/src/**`, and the changed files are within `datasets/**` and `modules/core/**`. The wire examples stay consistent: authorship is ACCEPTED, the edge carries the three properties, and the answer has one VERIFIED claim. I found no regression in the touched files.

### New findings (all nits, non-blocking)

**N1, nit (policy note, finding 1 follow-up):** `StableIds.scala:234-236`. The provisional ID is the ordinary cluster formula with the mention ID as its only anchor, under the same domain tag `scholarchain/researcher/v1`.
- **Failure scenario:** an ACCEPTED AuthorshipRecord for a different mention N with `researcherId = provisional(pv, M)` validates, because ACCEPTED does not constrain the identity. Likewise, a cluster whose only anchor is M's mention ID gets the same ID by construction.
- **Impact:** "own singleton identity" is guaranteed per record but not across records. An ER bug could merge other mentions into an UNRESOLVED mention's provisional identity without any validator noticing.
- **Fix (words only):** before Phase 5 fixes ID derivation, consider separating the provisional formula from cluster IDs, either with a distinct digest tag or a reserved anchor prefix such as `mention:`. Then have entity resolution or Spark assert that no ACCEPTED record uses a provisional ID belonging to another mention.
- **Owner:** domain-engineer, with policy input from entity-resolution-engineer and a human decision.

**N2, nit:** `Validation.scala:502`. `toLongOption` accepts non-canonical integer strings such as `"+2019"`, `"02019"` and `"0002"`.
- **Impact:** the same numeric value can appear in different textual forms on equivalent edges, which works against byte-level determinism of the edge property maps.
- **Fix:** also require the canonical decimal form, i.e. the value round-trips through `toString` unchanged.
- **Owner:** domain-engineer.

**N3, nit:** two loose spec paraphrases in `datasets/dataset-manifest.yaml`.
- `:110-111` says Hadoop input "must synchronize on complete top-level records (docs/course-spec.md line 2243)". Spec 2243 says the reader must not assume splits align and "may implement … an input format that synchronizes". The "must" is supported by spec line 1125 ("without splitting an XML record across mappers").
- `:517` paraphrases line 513 as "a matching name is not identity evidence". The spec says "not sufficient evidence".
- **Fix:** cite line 1125 for the requirement, and quote 513 exactly.
- **Owner:** dataset-engineer.

### Unverified (not findings)
- That real curl versions other than 8.7.1 stop with exit 47 before any request reaches the redirect host. The only evidence is the owner's loopback run, which is not reproducible from the selftest.
- The mutation-run results and test counts, which rest on your pasted evidence and the owners' reports. I could not run them.
- Pre-existing, outside this repair: `AnswerResponse.claims == null` throws at `Validation.scala:651`, as the domain-engineer disclosed.

## 7. Handoff to orchestrator
- **domain-engineer:** N1 (provisional-ID domain separation; policy decision with entity-resolution-engineer and the human before Phase 5) and N2 (canonical integer strings). Both are optional or deferrable.
- **dataset-engineer:** N3 (citation precision). Optional or deferrable.
- **human:** ratify or revise the provisional authorship policy and the provisional identity formula (finding 1, N1), then decide on Phase 3 acceptance. Findings 1-6 are closed. Nits 7-12 remain deferred as you decided.

Relevant files:
- `C:\Users\konum\Documents\scholarchain\modules\core\src\main\scala\scholarchain\core\validation\Validation.scala`
- `C:\Users\konum\Documents\scholarchain\modules\core\src\main\scala\scholarchain\core\ids\StableIds.scala`
- `C:\Users\konum\Documents\scholarchain\modules\core\src\test\scala\scholarchain\core\ValidationSpec.scala`
- `C:\Users\konum\Documents\scholarchain\modules\core\src\test\scala\scholarchain\core\StableIdsSpec.scala`
- `C:\Users\konum\Documents\scholarchain\datasets\scripts\fetch-sample.sh`
- `C:\Users\konum\Documents\scholarchain\datasets\scripts\selftest.sh`
- `C:\Users\konum\Documents\scholarchain\datasets\dataset-manifest.yaml`
- `C:\Users\konum\Documents\scholarchain\datasets\schemas\dblp-xml.md`
- `C:\Users\konum\Documents\scholarchain\datasets\schemas\manifest-fields.md`
````

## Outcome

**Resolved.** Findings 1-6 are closed (combined re-review APPROVE: critical 0, major 0, minor 0,
3 new nits). Carried forward, not blocking, pending human decision:

- Nits 7-12 from the original review: deferred by human decision.
- New nits N1 (provisional-ID domain separation; ties to the finding-1 policy call, decide before
  Phase 5), N2 (canonical integer strings in COAUTHORED_WITH properties), N3 (two loose spec
  paraphrases in the manifest).
- The finding-1 provisional authorship policy and provisional identity formula await human
  ratification or revision.
