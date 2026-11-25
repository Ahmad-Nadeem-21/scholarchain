# Phase 3 agent reports

Assembled by the orchestrator (the main session). Per `docs/agent-runs/README.md`, each owning
agent's final report appears verbatim, in invocation order. No hidden model reasoning,
scratchpad content, or private transcript is stored.

Format note: dataset-engineer's report carries every required field, but some appear as section
headings (for example "## 2. Artifacts changed (FILES CREATED; FILES MODIFIED: none ...)") rather
than as one `FIELD:` line each. It is reproduced unchanged.

## 1. dataset-engineer (Phase 3, step 1 of 2)

Orchestrator verification (rerun independently after the report; outputs in `commands.md` when
assembled): `git status --short --untracked-files=all` showed only `datasets/**` plus
`docs/agent-runs/phase-03/prompt.md`; `bash datasets/scripts/validate-datasets.sh` exit 0,
`RESULT: PASS (structure, prefixes, samples, checksums); placeholders remain`;
`bash datasets/scripts/selftest.sh` `selftest: 31 passed, 0 failed`; `sha256sum -c SHA256SUMS`
in `datasets/samples` all 7 `OK`.

````text
STATUS: COMPLETE

## 1. Summary
I created the dataset manifest for DBLP, OpenAlex, ORCID, Crossref and Semantic Scholar, plus schema notes, linked synthetic samples with checksums, and bounded, idempotent scripts, all under `datasets/**`. The work order didn't allow network access, so no primary source was opened. Every license, snapshot, size, upstream checksum and upstream format detail is marked `UNVERIFIED:` (to confirm) or `PENDING:` (filled at retrieval), not filled in from memory. Manifest validation passes, with 104 UNVERIFIED and 20 PENDING placeholders listed.

OWNER: dataset-engineer
WORK ORDER: Phase 3, step 1 of 2 (dataset-engineer); source `docs/agent-runs/phase-03/prompt.md`

## 2. Artifacts changed (FILES CREATED; FILES MODIFIED: none; all under datasets/)
All paths are under `C:\Users\konum\Documents\scholarchain\datasets\`. All were created; nothing was modified or deleted.
- `dataset-manifest.yaml`: 5 entries with every field the spec requires (lines 469-489) and the work order requires; the S3 layout; the sample policy; and `known_unresolved_dataset_questions` Q1-Q8.
- `README.md`: layout, commands, safety rules.
- `.gitignore`: ignores the untracked `datasets/.work/` folder (a nested `.gitignore` inside my own tree, per the carve-out).
- `schemas/manifest-fields.md`: field definitions, the meaning of UNVERIFIED/PENDING, the S3 prefix layout, and the formats of the provenance and sha256 files written next to each output.
- `schemas/dblp-xml.md`, `schemas/openalex.md`, `schemas/orcid.md`, `schemas/crossref.md`, `schemas/semantic-scholar.md`: one note per dataset, giving each field's verification status.
- `samples/README.md`: synthetic statement, file table, and the linked fictional scenario with its intended test cases.
- `samples/SHA256SUMS` and the 7 sample files listed in the sample section below.
- `scripts/common.sh`: shared helpers (strict mode, path resolution, refusal to write under `samples/`, sha256).
- `scripts/fetch-sample.sh`: bounded HTTPS fetch.
- `scripts/make-sample.sh` and `scripts/lib/extract_sample.py`: offline extraction of complete records.
- `scripts/validate-datasets.sh` and `scripts/lib/validate_datasets.py`: manifest and sample validator.
- `scripts/update-sample-checksums.sh`: regenerates `samples/SHA256SUMS`.
- `scripts/selftest.sh`: offline tests of all scripts.

## 3. Tests/commands run (COMMANDS RUN / TEST RESULTS)
- `bash datasets/scripts/update-sample-checksums.sh`: exit 0, `written: .../samples/SHA256SUMS` plus 7 lines.
- `bash -n` on every `datasets/scripts/*.sh`: exit 0, `ok` for all 6.
- `bash datasets/scripts/validate-datasets.sh`: exit 0. Final run output:
  - `markers: UNVERIFIED=104 PENDING=20`
  - `RESULT: PASS (structure, prefixes, samples, checksums); placeholders remain, see markers above`
- `bash datasets/scripts/selftest.sh`: exit 0, `selftest: 31 passed, 0 failed`. Every line was PASS. The checks cover:
  - default 1 MiB bound;
  - a dry run writes nothing;
  - `--url` is required for the four enrichment datasets;
  - more than 64 MiB without `--full` is refused;
  - `--full` together with `--max-bytes` is refused;
  - `http://` URLs are refused;
  - writing under `samples/` is refused, including via `..`;
  - query strings are removed from the recorded URL;
  - the API key value never appears in output;
  - rerunning the DBLP extraction leaves it unchanged, byte-for-byte;
  - a truncated gzip prefix still yields well-formed XML;
  - a truncated last JSONL line is dropped, but invalid JSON mid-file is an error;
  - more than 10000 records needs `--large`;
  - the validator passes, and `--strict` fails while placeholders remain.
- Negative test on a tampered copy in the scratchpad (literal bucket, extra line with a real-looking DOI): exit 1, `RESULT: FAIL (4 failure(s))`. It flagged:
  - M5 twice for the literal bucket `s3://scholarchain-raw/...`;
  - S1 for the checksum mismatch;
  - S4 for the DOI prefix `10.1234/`.
- `sha256sum -c SHA256SUMS` in `datasets/samples`: all 7 `OK`, exit 0.
- `git status --porcelain --untracked-files=all`: only `datasets/**` plus the existing `docs/agent-runs/phase-03/prompt.md`. No `.work/` directory was created.
- No network command was run, and `shellcheck` is not installed.

## 4. Gate status (VALIDATION RESULTS)
- **Manifest validation:** PASS. Checks M1-M7: required fields present, dataset IDs exactly the 5 selected, unverified licenses use `UNVERIFIED:`, S3 prefixes use the bucket variable, referenced files exist, and credentials are given by variable name only.
- **Script syntax:** PASS (`bash -n`). Shellcheck: NOT RUN, because it isn't installed.
- **No large default download:** PASS.
  - `fetch-sample.sh` writes at most 1 MiB by default, enforced by an HTTP Range request and a local byte cap. The ceiling is 64 MiB; anything larger needs `--full`.
  - `make-sample.sh` extracts at most 10000 records without `--large`.
  - Only DBLP has a default URL, `https://dblp.org/xml/dblp.xml.gz` from spec line 498. The others need `--url`.
- **Sample checksums:** PASS (SHA256SUMS verified; all files ≤ 64 KiB, 12,934 bytes total).
- **License provenance:** PASS for no invention. Every license is `verified: false` with an `UNVERIFIED:` value. Actually verifying the licenses: NOT RUN (no network).
- Manifest review by code-reviewer is pending.

## 5. BLOCKED-ON
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none

## 6. Open issues (ASSUMPTIONS / RISKS / UNVERIFIED list / unresolved questions)

**What the manifest takes from the spec.** Dataset list, official URLs, contributions and linkage keys come from `docs/course-spec.md` lines 437-451 and 3221-3227. The DBLP data and DTD URLs and the `xml.gz` format come from the spec example at lines 493-514.

**UNVERIFIED fields.** The validator lists all of them by path. All five datasets share these:
- `source.availability`
- `license.value`, `license.attribution_required`, `license.redistribution_of_extracts`
- `snapshot.release_naming`
- `format.encoding`
- `size.expected_compressed`, `size.expected_uncompressed`, `size.expected_record_count`
- `checksums.upstream_published`
- `schema.upstream_schema_version`
- `update_method.incremental`, `update_method.staleness`
- at least one entry in `privacy_notes`

Extra UNVERIFIED fields per dataset:
- **dblp:** `limitations[2]` (DOI coverage rate) and `limitations[3]` (the `Name 0001` homonym suffix convention).
- **openalex:** `source.data_urls_status`; `retrieval.sample_command` (assumes JSON Lines); `retrieval.full_command`; `format.file_format`, `format.compression`, `format.record_boundary`; `schema.upstream_schema`; `limitations[1]`.
- **orcid:** `source.data_urls_status`; `retrieval.sample_command` (no ORCID extractor yet); `format.file_format`, `format.compression`, `format.record_boundary`; `schema.upstream_schema`; `limitations[2]` (check-digit algorithm and allocated iD ranges).
- **crossref:** `source.data_urls_status`; `retrieval.sample_command` (assumes JSON Lines); `retrieval.full_command`; `format.file_format`, `format.compression`, `format.record_boundary`; `schema.upstream_schema`.
- **semantic_scholar:** `source.data_urls_status`; `access_credentials.api_key_note` (whether a key is required, and its header name); `retrieval.sample_command` (assumes JSON Lines); `retrieval.full_command`; `format.file_format`, `format.compression`, `format.record_boundary`; `schema.upstream_schema`; `limitations[1]` (abstract reuse).
- **Global:** `sample_policy.upstream_format_fidelity`.

**PENDING fields** (20; filled by an approved retrieval): `snapshot.snapshot_date`, `snapshot.retrieval_date`, `size.observed` and `checksums.local` for each of the 5 datasets.

**Known unresolved dataset questions** (manifest Q1-Q8):
- Q1: all licenses are unverified. A run allowed to make bounded fetches of license and landing pages must fill them.
- Q2: arXiv, OpenCitations, S2ORC and Papers with Code are not selected (spec line 451). Adding any is a human decision.
- Q3: no snapshot dates are chosen yet.
- Q4: `SCHOLARCHAIN_RAW_BUCKET` is my proposed variable name. It must match domain-engineer's configuration contract.
- Q5: Crossref and possibly OpenAlex may not be distributed over plain HTTPS, so they need a reviewed retrieval method.
- Q6: Semantic Scholar API key — whether one is needed, who requests it, and its Secrets Manager entry (infra-engineer).
- Q7: ORCID retention policy when researchers later hide data (human).
- Q8: upstream record formats are unverified, so parsers must be checked against real bounded extracts.

**Sample files** (all synthetic, fictional names, one linked scenario). Each follows the schema note named after it:
- `samples/dblp/sample.xml` (`schemas/dblp-xml.md`): 5 publications and 1 `www` record.
  - It has its own internal DTD subset declaring 5 entities, so it parses without `dblp.dtd`.
  - Fixtures: a multiline title, Unicode names, homonyms `Pell Ruskin 0001`/`0002`, a record with no year, a repeated author, and a record with no DOI.
- `samples/openalex/works.jsonl` (3 records) and `samples/openalex/authors.jsonl` (4), following `schemas/openalex.md`. They use URL-form IDs: `https://openalex.org/W0000000001`, `A000000000N`.
- `samples/orcid/records.jsonl` (3), following `schemas/orcid.md`. This is a JSON rendering of the ORCID record-summary shape, not a claim about the real bulk file's format.
  - Includes an upper-case DOI.
  - Includes a "Pell Ruskin" record with no works; it must stay unresolved.
- `samples/crossref/works.jsonl` (3), following `schemas/crossref.md`. Bare `DOI` field; includes the unmatched DOI `.0099`.
- `samples/semantic_scholar/papers.jsonl` (3) and `samples/semantic_scholar/authors.jsonl` (4), following `schemas/semantic-scholar.md`. They include `externalids` DOI/DBLP/ArXiv values and ASCII-folded and initial-only names.

**Synthetic identifiers.**
- DOIs use the prefix `10.99999/scholarchain-synthetic.NNNN`.
- ORCID iDs are `0000-0000-0000-001X`, `-0028` and `-0036`. Their check digits were computed this run with ISO 7064 MOD 11-2, which reproduces the check digit of the commonly cited example `0000-0002-1825-0097`. The algorithm is still unconfirmed against ORCID's documentation.
- The validator's S4 check requires every DOI and ORCID-like string in the samples to use these synthetic ranges. I haven't confirmed that these ranges are unregistered.

**Risks and assumptions.**
- The validator needs Python 3.8+ with PyYAML, which isn't pinned anywhere in the repo.
- The DBLP extractor assumes each record starts on a new line (unverified).
- `fetch-sample.sh` handles plain HTTPS only.
- Privacy: all ORCID records are treated as personal data and no real records are committed. API keys are referenced only by the variable name `S2_API_KEY` and passed to curl on stdin.
- No requests outside `datasets/**` were declined.

MANUAL ACTION REQUIRED:
- The human approves (or not) a follow-up dataset-engineer work order that allows bounded fetches of license and landing pages, to resolve Q1 and the format and URL placeholders.
- The human decides Q2, Q6 and Q7.

## 7. Handoff to orchestrator (NEXT GATE)
- Next is domain-engineer (Phase 3, step 2). Paste in the sample-file list above and Q4 so the configuration contract's bucket variable name matches, or ask me to rename it.
- Then code-reviewer checks for invented licenses, identifiers or sources. Check commands:
  - `bash datasets/scripts/validate-datasets.sh`
  - `bash datasets/scripts/selftest.sh`
- `validate-datasets.sh --strict` is expected to fail until the placeholders are resolved. Use it as the gate before the integrated run.
````

## 2. domain-engineer (Phase 3, step 2 of 2)

Orchestrator verification (rerun independently after the report; outputs in `commands.md` when
assembled): `bash .claude/hooks/verify-tests-ran.sh --check` exit 0, `FRESH`;
`git status --short --untracked-files=all` showed only `modules/core/**` besides the
dataset-engineer files and the phase evidence files; `sbt check` exit 0,
`Suites: completed 5, aborted 0`, `Tests: succeeded 127, failed 0, canceled 0, ignored 0, pending 0`,
`markTestRun: all checks passed`.

````text
STATUS: COMPLETE
OWNER: domain-engineer
WORK ORDER: Phase 3, step 2 of 2 (domain-engineer); source docs/agent-runs/phase-03/prompt.md (spec lines 1064-1104)

## 1. Summary
I created the core contracts in `modules/core/**`:
- all 20 required domain records
- the six required enums, plus the graph node and edge types
- stable ID functions
- validation and a JSON wire codec
- a config loader with a classpath reference file
- 21 frozen JSON wire examples
- 127 tests

`sbt check` exited 0 with 127 tests passed and 0 failed, and wrote the marker. I used only the libraries `core` already declares (uPickle 4.1.0 and ScalaTest 3.2.19). No new dependency was needed.

## 2. Artifacts changed (all created; nothing modified or deleted; all under modules/core/)
FILES CREATED:
- Main code, under `C:\Users\konum\Documents\scholarchain\modules\core\src\main\scala\scholarchain\core\`:
  - `model\Enums.scala`
  - `model\SchemaVersions.scala`
  - `model\Records.scala`
  - `ids\StableIds.scala`
  - `validation\Validation.scala`
  - `json\WireCodec.scala`
  - `config\YamlSubset.scala`
  - `config\Config.scala`
- Reference config: `C:\Users\konum\Documents\scholarchain\modules\core\src\main\resources\scholarchain\config\reference-v1.yaml`
- Tests, under `C:\Users\konum\Documents\scholarchain\modules\core\src\test\scala\scholarchain\core\`:
  - `Fixtures.scala`
  - `WireContractSpec.scala`
  - `StableIdsSpec.scala`
  - `ValidationSpec.scala`
  - `ConfigSpec.scala`
  - `EnumWireSpec.scala`
- Frozen wire examples, under `C:\Users\konum\Documents\scholarchain\modules\core\src\test\resources\wire\v1\`:
  - work-record, author-mention, canonical-researcher, authorship-record, publication-team
  - coauthor-pair-candidate, coauthor-edge, researcher-metrics
  - venue, institution, topic
  - match-decision, match-decision-unresolved
  - graph-node, graph-edge
  - evidence-item, evidence-bundle
  - query-plan, answer-claim, answer-response, run-manifest
  - every file is `.json`
FILES MODIFIED: none. `.claude/.last-test-run` was written only by `sbt check`'s markTestRun.

## 3. Tests/commands run
COMMANDS RUN:
- `sbt core/compile`: exit 0, "compiling 8 Scala sources ... done compiling", no warnings.
- `sbt "core/testOnly scholarchain.core.WireContractSpec"`:
  - The first run failed to compile: the text `datasets/**` inside a Scaladoc comment opened a nested comment. I fixed it.
  - The rerun gave "Tests: succeeded 47, failed 21". This was intended: the 21 frozen example files did not exist yet, and each failure printed the current encoding.
  - I reviewed those encodings, corrected one fixture's provenance, and wrote the files by hand.
- `sbt core/test`: exit 0, "Tests: succeeded 127, failed 0, canceled 0, ignored 0, pending 0".
- `sbt core/scalafmtAll`: exit 0. It reformatted only core sources.
- `sbt check`: exit 0. Exact key lines:
  - `verifyBuildPins: 11 dependencies pinned from the ledger`
  - `verifySourceCoverage: all 14 Scala/Java sources are checked`
  - `Total number of tests run: 127`
  - `Suites: completed 5, aborted 0`
  - `Tests: succeeded 127, failed 0, canceled 0, ignored 0, pending 0`
  - `All tests passed.`
  - `markTestRun: all checks passed; wrote C:\Users\konum\Documents\scholarchain\.claude\.last-test-run`
  - `[success] Total time: 2 s, completed Oct 1, 2026, 4:13:35 AM`
- `git status --short --untracked-files=all modules`: lists only the `modules/core/**` files above.

TEST RESULTS: 127 passed, 0 failed, across 5 suites:

| Suite | Tests | What it covers |
|---|---|---|
| WireContractSpec | 68 | 21 frozen round-trips; required-records check; 20 missing/null-provenance rejections; 20 unsupported-schema-version rejections; 6 decode edge cases |
| ValidationSpec | 24 | rejection rules |
| StableIdsSpec | 17 | ID formulas and properties |
| ConfigSpec | 13 | config loading and the YAML subset |
| EnumWireSpec | 5 | frozen enum wire values |

## 4. Gate status (VALIDATION RESULTS)
- Contract and wire-format tests: PASS. All 21 frozen v1 examples match the encoder exactly and decode back to the same record. Missing Option keys, unknown enum values, and malformed JSON are all rejected.
- Provenance validation: PASS. A record with a missing or null `provenance` is rejected with MissingProvenance, both on decode and in validation, for all 20 record types. Incomplete provenance is also rejected: blank record ID or snapshot, malformed runId or contentHash. Answers without a prompt or model version are rejected.
- Schema versions: PASS. Unsupported versions are rejected for every record. A version belonging to another record kind is also rejected.
- Pair ordering: PASS. Reversed CoauthorEdge, CoauthorPairCandidate, and COAUTHORED_WITH GraphEdge pairs give InvalidPairOrder. Self-pairs give SelfPair. Directed edges keep their direction.
- Time windows: PASS. start > end is rejected in YearWindow, CoauthorEdge, ResearcherMetrics, QueryPlan, and the config `graph.windows`. Collaboration years outside the window are also rejected.
- Confidence: PASS. Valid range is [0,1] inclusive. NaN is rejected.
- Malformed stable IDs and ID-formula mismatches: PASS.
- `sbt check`: PASS (see above).
- Code review: pending.

## 5. BLOCKED-ON
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none

## 6. Open issues

### Sample serialized record
Frozen `coauthor-edge.json`:
```json
{"edgeId":"cae:v1:b9f32fed672b1be6e85f01107fd72705","researcherA":"openalex:A0000000002","researcherB":"orcid:0000-0000-0000-001X","window":{"startYear":2015,"endYear":2026},"jointPublicationCount":2,"firstCollaborationYear":2019,"lastCollaborationYear":2022,"representativeWorkIds":["dblp:journals/scsynth/QuorvaneTA19","dblp:conf/scsynthconf/TamarindTQ22"],"policyVersion":"graph-v1","provenance":{"sourceDataset":"scholarchain","sourceRecordId":"openalex:A0000000002|orcid:0000-0000-0000-001X","snapshot":"2024-06-01","runId":"run:v1:7e36b5607eabbe3410136b46ff6d40c9","schemaVersion":"coauthor-edge-v1","policyVersion":"graph-v1","promptVersion":null,"modelVersion":null,"contentHash":null}}
```
The other 20 examples are in `modules/core/src/test/resources/wire/v1/`. `match-decision-unresolved.json` is the fixture where the ORCID record `0000-0000-0000-0036` (Pell Ruskin) stays UNRESOLVED against both homonym identities.

### Wire rules
- Field names are camelCase.
- Every field is always written. Option fields are written as `null`, and a missing key is a decode error.
- Enums are written as frozen wire strings.
- Maps are written as JSON objects.

### Stable ID formulas
Hashed IDs have the form `<prefix>:v1:<first 32 hex of SHA-256>`. The hash input is a domain tag followed by the fields. Each field is encoded as `<utf8-byte-length>:<bytes>;`, so field boundaries cannot collide. No clock, randomness, or environment value goes into any ID.

| ID | Formula |
|---|---|
| Work | `<ns>:<normalized source id>` for ns in dblp, doi, arxiv, openalex, s2. DOIs are lowercased with the resolver or `doi:` prefix removed. OpenAlex IDs are `W\d+` with the URL removed. arXiv IDs have the version suffix removed. Fallback when there is no source ID: `scw:v1:` hash of (policyVersion, normalizedTitle, year or "", author keys in order). |
| Researcher | `orcid:<iD>` (normalized, with the ISO 7064 MOD 11-2 check character), then `openalex:A\d+`. Otherwise `scr:v1:` hash of (identityPolicyVersion, sorted distinct anchor keys). Core checks syntax only; ER decides whether an ID is "validated". |
| Mention | `mnt:v1:` hash of (workId, 1-based position) |
| Coauthor edge | `cae:v1:` hash of (canonical min ID, canonical max ID, startYear, endYear, graph policyVersion). Self-pairs are rejected. |
| Chunk or profile | `chk:v1:` hash of (entityId, sourceVersion, documentType, ordinal or "", textHash). textHash is `sha256:<64 hex>` of the exact UTF-8 bytes. |
| Graph edge | `ge:v1:` hash of (edgeType, endpoints, policyVersion, sorted distinct source evidence IDs). Endpoints are canonically ordered for undirected types and kept as given otherwise. |
| Evidence | `ev:v1:` hash of (evidenceType, basisId, sourceVersion, contentHash or ""). Bundle: `evb:v1:` hash of (queryId, sorted distinct evidence IDs). |
| Run | `run:v1:` hash of RunManifest: (manifestVersion, stage, codeVersion, configDigest, policyVersion, attempt, input count, sorted per-input digests). A deliberate rerun increments `attempt`. |

### Pair canonicalization rule
Members are ordered by unsigned lexicographic UTF-8 byte order. That equals code-point order, Hadoop Text order, and Spark binary string order. It does not equal Java `String.compareTo` order, and a test pins the difference. The first member must sort strictly before the second, and equal members are rejected as a self-pair. The rule applies to CoauthorEdge (researcherA/B), CoauthorPairCandidate (mentionA/B), and COAUTHORED_WITH GraphEdge (fromId/toId).

### Configuration precedence
Lowest to highest:
1. The classpath file `scholarchain/config/reference-v1.yaml`.
2. The file named by `SCHOLARCHAIN_CONFIG_FILE`.
3. Each key's own environment variable.

Each layer is a strict YAML subset parsed in-house, because no YAML or HOCON library is declared for core. Rules:
- Both files must declare `config_version: 1`.
- Unknown keys, blank environment values, sequences, flow collections, anchors, tabs, and duplicate keys are all errors.
- In the reference file, only `config_version` and `environment` (dev) have values. Everything else is null, and a test enforces this.
- Typed section readers (`Settings.aws/storage/stores/graph/matching/bridge/models/queryBounds`) report every missing key, naming its environment variable.
- The raw bucket uses `SCHOLARCHAIN_RAW_BUCKET` exactly, which closes dataset Q4.
- Other variables: SCHOLARCHAIN_ENV, SCHOLARCHAIN_AWS_REGION, SCHOLARCHAIN_AWS_ACCOUNT_ID, SCHOLARCHAIN_CURATED_BUCKET, SCHOLARCHAIN_ARTIFACT_BUCKET, SCHOLARCHAIN_NEPTUNE_ENDPOINT, SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX, SCHOLARCHAIN_VECTOR_BUCKET, SCHOLARCHAIN_OPENSEARCH_ENDPOINT (optional), SCHOLARCHAIN_GRAPH_WINDOWS, SCHOLARCHAIN_GRAPH_POLICY_VERSION, SCHOLARCHAIN_IDENTITY_POLICY_VERSION, SCHOLARCHAIN_MATCH_POLICY_VERSION, SCHOLARCHAIN_MATCH_ACCEPT_THRESHOLD, SCHOLARCHAIN_MATCH_REJECT_THRESHOLD, SCHOLARCHAIN_BRIDGE_ALGORITHM, SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE, SCHOLARCHAIN_BRIDGE_RANDOM_SEED, SCHOLARCHAIN_EMBEDDING_MODEL_ID, SCHOLARCHAIN_SYNTHESIS_MODEL_ID, SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT, SCHOLARCHAIN_QUERY_MAX_VECTOR_LIMIT, SCHOLARCHAIN_QUERY_MAX_PATH_DEPTH.
- No key holds a secret.

### Schema versions
- Records: work-v1, author-mention-v1, canonical-researcher-v1, authorship-v1, publication-team-v1, coauthor-pair-candidate-v1, coauthor-edge-v1, researcher-metrics-v1, venue-v1, institution-v1, topic-v1, match-decision-v1, graph-node-v1, graph-edge-v1, evidence-v1 (matches the spec's example), evidence-bundle-v1, query-plan-v1, answer-claim-v1, answer-response-v1.
- Each record carries its version in `provenance.schemaVersion`.
- Other formats: run-manifest-v1, config contract version 1, ID scheme v1.

### ASSUMPTIONS (where the spec is silent)
- **Provenance on every record.** Every record carries a non-optional Provenance, including the ones the spec sketch shows without it: MatchDecision, ResearcherMetrics, AnswerClaim. In MatchDecision, `runId` lives in provenance.
- **RunManifest is the provenance root.** It has no Provenance field; its `inputs`, each with a sha256, serve as its provenance. It is not one of the 20 required records.
- **Field changes from the spec sketch** (spec line 638 allows differences):
  - `source` and the other enum-like fields are enums, not Strings.
  - ResearcherMetrics uses a `window: YearWindow` instead of two flat year fields, and adds `maximumTeamWorkIds`, `bridgeMethod`, and `metricVersion`.
  - EvidenceItem's `workId` and `score` are Optional. It adds `evidenceType`, `subjectIds`, `textHash`, and `attributes`.
  - GraphEdge adds `policyVersion` and `sourceEvidenceIds`, which are the formula inputs.
  - EvidenceBundle splits evidence into `graphEvidence` and `semanticContext` (TEXT_CHUNK/PROFILE only).
- **Metric semantics.** M_r counts coauthors, so it is the largest team size minus one. Validation checks C ≤ T, M ≤ T, and A = T/P.
- **Years.** Years must have four digits. That is a format rule, not an analysis window.

### RISKS
- **ORCID check.** ORCID check-character validation uses ISO 7064 MOD 11-2. That algorithm is unconfirmed against ORCID documentation (dataset-engineer note). If it is wrong, valid real iDs would be rejected.
- **Upstream ID formats.** The DOI `10.` prefix, OpenAlex `W/A\d+`, arXiv patterns, and S2 alphanumeric IDs are upstream-format assumptions. They are UNVERIFIED (dataset Q8).
- **Hand-rolled YAML subset.** It needs no new dependency, but it is narrower than full YAML. If a full YAML or HOCON library is wanted, that is a build-engineer and dependency-updater change plus human approval of the new dependency.
- **Possible overlap with entity resolution.** `match.*` thresholds and `identity.policy_version` sit in the config contract. entity-resolution-engineer owns the policy values and may ask for changes to this contract.
- **128-bit IDs.** Truncating hashed IDs to 128 bits is a deliberate trade-off.

### Downstream owners that must adapt
No consumer code exists yet; I grepped and found no Scala in other modules. Future work:
- hadoop-engineer: WorkRecord, AuthorMention, CoauthorPairCandidate, WorkId, MentionId, CanonicalOrder, RunId.
- entity-resolution-engineer: MatchDecision, ResearcherId, match and identity config.
- spark-engineer: CoauthorEdge, ResearcherMetrics, PublicationTeam, GraphNode, GraphEdge, and `Settings.graph`/`bridge`.
- storage-engineer: config `stores`/`storage`, ChunkId, WireCodec.
- rag-engineer: QueryPlan, EvidenceBundle, AnswerClaim, AnswerResponse, `Validators.withinBounds`, and `Settings.models`/`queryBounds`.
- service-engineer: the REST models must map to these records.
- dataset-engineer: Q4 is now satisfied, since `SCHOLARCHAIN_RAW_BUCKET` is used verbatim.

### Known unresolved dataset questions
- Q1: licenses unverified.
- Q2: optional datasets not selected (human).
- Q3: snapshot dates not chosen.
- Q4: RESOLVED by this contract.
- Q5: Crossref and OpenAlex retrieval method.
- Q6: S2 API key and secret.
- Q7: ORCID retention policy (human).
- Q8: upstream formats unverified.
- New Q9: is MOD 11-2 the correct ORCID check algorithm?
- New Q10: should DBLP `www` person records with homonym suffixes become an identity anchor namespace (for example `dblp-person:<name>`)? The fixtures assume so; ER and the human decide.

Declined requests: none.

MANUAL ACTION REQUIRED: none. The human reviews and commits the phase.

## 7. Handoff to orchestrator
NEXT GATE: route to code-reviewer (read-only) to review `modules/core/**`, checking these contracts against spec lines 552-668 and the invented-identifier check (all fixtures use the synthetic ranges). Before you accept this report, run `bash .claude/hooks/verify-tests-ran.sh --check` to confirm the marker is fresh.

Human decisions needed:
- Q9 and Q10.
- Whether the in-house YAML subset is acceptable, or a pinned YAML/HOCON library should be requested (needs human approval).
````
