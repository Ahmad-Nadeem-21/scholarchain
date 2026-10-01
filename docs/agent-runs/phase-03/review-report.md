# Phase 3 review report

code-reviewer final report, verbatim, archived by the orchestrator. Scope: `datasets/**`
(dataset-engineer) and `modules/core/**` (domain-engineer).

Orchestrator spot-check after receipt: the cited code for findings 1
(`Validation.scala:245-249`, only REJECTED refused), 2 (`Validation.scala:580`, `forall` over
claims), and 4 (`fetch-sample.sh:168-187`, `--location` with the key header via `--config -`)
matches the description.

````text
## 1. Summary
**Verdict: APPROVE.** I found no critical or major defects. There are 6 minor findings and 6 nits, each routed to its owner below.

I reviewed every Phase 3 artifact read-only:
- **dataset-engineer:** `datasets/**`, meaning the manifest, both READMEs, `.gitignore`, the 6 schema notes, the 7 samples plus `SHA256SUMS`, the 6 shell scripts and the 2 Python helpers.
- **domain-engineer:** `modules/core/**`, meaning the 8 main sources, `reference-v1.yaml`, the 6 test sources and the 21 frozen wire examples (I read 2 of the JSON files directly; the round-trip test covers the rest).

I checked both against `prompt.md`, the spec (lines 437-668, 2243, 3221-3227), `CLAUDE.md` and `docs/agents.md`. Every Phase 3 gate item is supported by the code and by the evidence you reported.

## 2. Artifacts changed
none (read-only reviewer)

## 3. Tests/commands run
none (no Bash).

Evidence I relied on:
- Your reported facts: `sbt check` exit 0 with 127/127 tests passing and the marker FRESH; `validate-datasets.sh` PASS (UNVERIFIED=104, PENDING=20); `selftest.sh` 31/0; `sha256sum -c` all OK.
- The two agents' reports in `C:\Users\konum\Documents\scholarchain\docs\agent-runs\phase-03\agent-report.md`.
- Core's dependencies in `build.sbt` lines 132-138 (uPickle only).

## 4. Gate status
**APPROVE.** Critical 0, major 0, minor 6, nit 6.

How each gate item checks out:
- **Every record has provenance.** All 20 records have a non-optional `provenance`.
  - `WireCodec.provenancePresent` rejects a missing or non-object provenance before decoding.
  - `Checks.provenance` rejects null or blank parts.
  - `RunManifest` is the provenance root and requires inputs with sha256.
- **Wire-format contract tests.** 21 frozen examples, each round-tripped and validated.
- **Manifest validation.** The validator logic (M1-M7, S1-S4) matches its documentation.
- **No silent large fetches.**
  - `fetch-sample.sh` defaults to 1 MiB (Range request plus `head -c`), has a 64 MiB ceiling, and needs `--full` for more. `--full` cannot be combined with `--max-bytes`.
  - Only DBLP has a default URL, and it is the spec's.
  - `make-sample.sh` caps at 10000 records unless `--large` is given.
- **Pair ordering and time windows.** Both are tested, including UTF-8 versus UTF-16 ordering, self-pairs, and windows where start is after end, in YearWindow, CoauthorEdge, ResearcherMetrics, QueryPlan and the config.

**Invention check: passed.**
- All 5 official URLs match spec lines 441-447 and 3221-3227. The DBLP data and DTD URLs match spec lines 498-499.
- Every license value is `UNVERIFIED:` with `verified: false`.
- Snapshots, sizes, upstream checksums and formats are all marked UNVERIFIED or PENDING.
- Sample identifiers are synthetic: DOI prefix `10.99999/scholarchain-synthetic.*`, ORCID iDs `0000-0000-0000-001X`, `-0028` and `-0036`, OpenAlex `W/A/S/I/T000000000N`, arXiv `9999.00001` (month 99 cannot exist), S2 IDs `9000001xx`.
- All names are fictional. I found no real personal data.
- I recomputed the MOD 11-2 check characters by hand: X, 8 and 6 are correct.

**Boundary rules: passed.**
- Core imports only `scala.*`, `java.*`, `upickle` and `ujson`, with no Hadoop, Spark, AWS, HTTP or LLM code.
- Only `modules/core/src/**` exists among the module source trees.
- `datasets/.gitignore` covers `.work/`, and the root `.gitignore` covers `target/`.

## 5. BLOCKED-ON
none

## 6. Open issues

### Verified findings

1. **minor (over-merge risk in the contract)**, `modules/core/src/main/scala/scholarchain/core/validation/Validation.scala:245-249`.
   - **Failure input:** `authorship.copy(matchOutcome = MatchOutcome.Conflict)` (or `Unresolved`) with `researcherId = r1` validates. Only `REJECTED` is refused.
   - **Impact:** a downstream builder that trusts validated AuthorshipRecords could attribute a CONFLICT mention to one of the competing identities. That is the silent merge `CLAUDE.md` forbids.
   - **Fix:** reject `CONFLICT` in AuthorshipRecord. Either restrict `UNRESOLVED` to a singleton `scr:` identity, or document that consumers must filter on `ACCEPTED`. Add a test either way.
   - **Owner:** domain-engineer (policy input from entity-resolution-engineer).

2. **minor (grounding)**, `Validation.scala:580` and `587-591`.
   - **Failure input:** `answer.copy(claims = Vector.empty)` with `verificationStatus = VERIFIED` validates, because `forall` over an empty list is true.
   - **Impact:** an answer with a summary but no supported claim can be labelled VERIFIED.
   - **Fix:** require at least one claim, or forbid VERIFIED when there are no claims. Add a test.
   - **Owner:** domain-engineer.

3. **minor (spec 664 not enforced)**, `Validation.scala:451-464`.
   - **Failure input:** a `COAUTHORED_WITH` GraphEdge with `properties = Map.empty` validates.
   - **Impact:** spec line 664 says these edges must carry `jointPublicationCount`, `firstCollaborationYear`, `lastCollaborationYear` and supporting work IDs. The fixture has them, but the validator does not require them.
   - **Fix:** for undirected COAUTHORED_WITH edges, require those property keys (plus a non-empty `sourceEvidenceIds`, already enforced) and check that the years are ordered.
   - **Owner:** domain-engineer.

4. **minor (secret exposure on redirect)**, `datasets/scripts/fetch-sample.sh:168-171`, `177`, `187`.
   - **Problem:** `--location` is combined with a custom API-key header passed through `--config -`.
   - **Why it leaks:** curl strips only Authorization and Cookie headers on a cross-host redirect, not custom headers such as `x-api-key`. So `S2_API_KEY` would be sent to whatever host the URL redirects to, for example a presigned-download host.
   - **Fix:** when `--auth-header-env` is set, either drop `--location` or refuse redirects to another host. Add a selftest case for the rule.
   - **Owner:** dataset-engineer.

5. **minor (test would pass if behaviour broke)**, `datasets/scripts/selftest.sh:35-36`.
   - **Problem:** the "default 1 MiB bound" check only greps the `--dry-run` log line. Nothing exercises the `curl | head -c` byte cap or the check at `fetch-sample.sh:203-205`.
   - **Impact:** a regression that removed `head -c` would still pass 31/31. The agent report says the bound is covered.
   - **Fix:** factor the cap-and-write step so it can be tested offline (for example a stub `curl` early on `PATH` that emits more than the cap), and assert the output is at most `max_bytes` and that the sidecar records it.
   - **Owner:** dataset-engineer.

6. **minor (unmarked upstream assertions in the manifest)**, `datasets/dataset-manifest.yaml`.
   - **Unmarked assertions:**
     - Line 155: "DOIs appear only inside electronic edition links (ee)". Only the coverage rate is marked UNVERIFIED.
     - Line 244: "OpenAlex author IDs are algorithmic clusters". The spec says only "canonical author candidates".
     - Line 419: Crossref ORCID and affiliation fields are "often missing".
     - Line 513: S2 "Author IDs are algorithmic clusters".
   - **Mismatched sidecar claim:** line 96 says `snapshot_date` is "recorded by fetch-sample.sh provenance sidecar", but the sidecar (`fetch-sample.sh:212-223`) records only `retrieved_at_utc`.
   - **Impact:** upstream behaviour is stated as fact without spec support, against the manifest's own marker rule. This is not a license, identifier or source invention.
   - **Fix:** prefix these with `UNVERIFIED:` (or cite the spec), and either add `snapshot_date` to the sidecar or correct line 96.
   - **Owner:** dataset-engineer.

7. **nit**, `Validation.scala:466-469` and `Records.scala:252-265`. EvidenceItem's `evidenceId` is only syntax-checked. The record does not store the formula inputs (`basisId`, `sourceVersion`), so a mis-attributed evidence ID passes. Consider storing them so validation can recompute the ID. **Owner:** domain-engineer.

8. **nit**, `Validation.scala:417-432`. An ACCEPTED MatchDecision with empty `candidateIds` validates. `targetId` is checked only for being non-blank, not for researcher-ID syntax. Similarly, `ResearcherMetrics` does not check `M <= C`. **Owner:** domain-engineer.

9. **nit**, `config/Config.scala:309-317`. Config windows accept `0000-0001`, which `Checks.year` (`Validation.scala:85-90`) later rejects. Apply the same 4-digit year range in `Settings.graph`. **Owner:** domain-engineer.

10. **nit**, `config/YamlSubset.scala:82`. Only a space before `#` starts a comment, but YAML also accepts a tab. `a: b<TAB># c` is read as the value `b\t# c`, which contradicts the header's claim that "any YAML parser reads the same way". **Owner:** domain-engineer.

11. **nit**, `datasets/scripts/lib/validate_datasets.py:264-269`. The S4 synthetic guard covers only DOIs and ORCID iDs. OpenAlex, S2 (`9000001xx`) and DBLP IDs are not range-checked, and `9000001xx` may fall inside real S2 ID space. **Owner:** dataset-engineer.

12. **nit**, `datasets/samples/README.md:61`.
   - **Claim:** "ORCID evidence for R1 and R3 through OpenAlex, Crossref, and S2".
   - **Actual:** R3 has an ORCID only in OpenAlex. `crossref/works.jsonl:1` has no ORCID for Zoë, and `semantic_scholar/authors.jsonl:3` has ORCID null.
   - **Owner:** dataset-engineer.

### Unverified questions (not findings)
- **RunId uniqueness.** It depends on callers incrementing `attempt` (`StableIds.scala:387-410`). Is that intended as idempotent reuse? Storage-engineer should enforce it with the conditional writes `CLAUDE.md` requires.
- **OpenAlex as canonical researcher namespace.** Core accepts `openalex:A…` as a canonical researcher ID (`StableIds.scala:205-208`), while the manifest calls OpenAlex IDs candidates. A researcher's ID would also change if an ORCID is validated later. This is entity-resolution-engineer and human policy (relates to Q10).
- **Q9.** From my own knowledge, ORCID documents ISO 7064 MOD 11-2 and allocates iD blocks outside `0000-0000-*`. I could not check this against a primary source.
- **Registry checks.** Whether `10.99999` is an unregistered DOI prefix, and whether low OpenAlex IDs such as `W0000000001` resolve, could not be checked offline.
- **uPickle behaviour.** That a missing Option key fails decoding and Options encode as null rests only on your report that the tests pass. I did not run them.
- **Dependency pinning.** PyYAML is not pinned anywhere (the agent disclosed this). It is outside the sbt version ledger.

## 7. Handoff to orchestrator

**domain-engineer** (`modules/core/**`):
- Finding 1: AuthorshipRecord outcome rule. Coordinate the policy with entity-resolution-engineer through the orchestrator.
- Finding 2: a VERIFIED answer with no claims.
- Finding 3: required COAUTHORED_WITH properties.
- Nits 7-10.
- Each behaviour change needs a test in `modules/core/src/test/**` that fails without it, and then `sbt check`.

**dataset-engineer** (`datasets/**`):
- Finding 4: API key sent on redirect.
- Finding 5: test the byte cap offline.
- Finding 6: mark the unmarked manifest assertions, and fix the sidecar `snapshot_date` claim.
- Nits 11-12.
- Then rerun `validate-datasets.sh` and `selftest.sh`.

**human:** Q1-Q3, Q5-Q10 as listed in the agent reports; whether to pin a Python/PyYAML toolchain; and the RunId and OpenAlex-namespace questions above.

None of the findings blocks phase acceptance. The minors can go to a repair loop or be logged as known risks at your and the human's discretion.
````
