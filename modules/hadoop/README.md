# modules/hadoop: Hadoop MapReduce stage

Owner: hadoop-engineer. Depends only on `core`. Hadoop client jars are `Provided` (EMR supplies
them). Entry point: `scholarchain.hadoop.HadoopPipeline` (Hadoop `Tool`; `-D key=value` settings,
optional stage names as arguments).

## Job graph

```
dblp-extract ─────┐ works/ ┌─> identifier-keys   exact DOI / arXiv / DBLP / OpenAlex / S2 / ORCID groups
                  ├───────>├─> blocking ──blocks/──> match-candidates   MatchCandidate records
source-normalize ─┘        └─> team-pairs        mention teams, coauthor pair candidates, oversize teams
```

All six are real MapReduce jobs (mapper, shuffle, reducer). There is no combiner, by design:
reducers must see every value to count duplicates and conflicts, and Hadoop may run a combiner
zero or more times, which would make counters nondeterministic.

| Job | Input format | Map output key → value | Reducer | Outputs |
|---|---|---|---|---|
| `dblp-extract` | `DblpXmlInputFormat` (offset → raw record bytes) | `work\t<workId>` → WorkRecord; `venue\t<id>` → Venue; `reject\|flag\t...` → RejectRecord | `EntityReducer` | `works/`, `mentions/`, `venues/`, `rejects/`, `flags/` |
| `source-normalize` | `TextInputFormat` via `MultipleInputs`, one mapper per file kind | as above, plus `profile\t<profileKey>` → SourceAuthorProfile, `institution\t<id>`, `topic\t<id>` | `EntityReducer` | as above, plus `profiles/`, `institutions/`, `topics/` |
| `identifier-keys` | `TextInputFormat` over curated `works/` | `idkey\t<ns>\t<value>` → MemberRef | `IdentifierKeysReducer` | `identifier-groups/namespace=<ns>/`, `oversize-identifier-groups/`, `flags/` |
| `blocking` | `TextInputFormat` over curated `works/` | `block\t<family>\t<key>` → BlockMember | `BlockingReducer` | `blocks/family=<f>/`, `oversize-blocks/family=<f>/` |
| `match-candidates` | `TextInputFormat` over `blocking/blocks/` | `cand\t<candidateId>` → MatchCandidate; `oversize\t<family>\t<key>` → OversizeGroup; `reject\t...` | `MatchCandidateReducer` | `match-candidates/candidateType=<t>/family=<f>/`, `oversize-blocks/family=<f>/`, `rejects/` |
| `team-pairs` | `TextInputFormat` over curated `works/` | `team\t<workId>` → PublicationMentionTeam; `pair\t<mentionA>\t<mentionB>` → CoauthorPairCandidate; `oversize\t<workId>` → OversizeTeam | `TeamPairReducer` | `teams/`, `pairs/`, `oversize-teams/`, `rejects/` |

Partitioning: `StableKeyPartitioner` hashes the complete shuffle key bytes
(`WritableComparator.hashBytes`) modulo the configured reducer count, so placement is
deterministic. Intermediate (map output) compression is always on, with the configured codec.

Duplicates and conflicts (`KeyedRecords`): identical copies of one keyed record (work, profile,
team, pair, candidate) are written once and counted in `DUPLICATE_RECORDS`; different contents
under one key are a conflict (`CONFLICT_RECORDS`), and every version goes to `rejects/` with
`CONFLICTING_DUPLICATE`.

## DBLP reader: record boundaries and encodings (Phase 4 repair-02)

- `dblp/DblpRecordScanner.scala` is a small byte-level XML lexer. It recognises comments, CDATA
  sections, processing instructions, the DOCTYPE with its internal subset, and quoted attribute
  values of a record's start tag; record-like text inside any of these is data, never a record. A
  record ends at its end tag, which may have whitespace before `>` (`</article >`), or at `/>`.
- A record belongs to the split that contains the offset of its `<`. Each split's reader lexes
  the file from byte 0 and returns only its own records, so a split that begins inside a comment
  or CDATA section is read correctly and every split point gives the whole-file records. Cost:
  split k re-reads the bytes before its start (no buffering). Compressed files are not split.
- A record longer than `dblp.max-record-bytes` keeps its first bytes, is lexed through its real
  end, and is rejected as RECORD_TOO_LARGE; its tail is never misread as new records.
- Encodings (`dblp/DblpEncoding.scala`), decided from the file's first bytes (the same for every
  split): UTF-8 (default, BOM allowed), US-ASCII, and ISO-8859-1 are decoded as declared and
  strictly. Invalid bytes reject the record with INVALID_ENCODING (rejects show them as `\xHH`);
  any other declared encoding rejects every record with UNSUPPORTED_ENCODING; a UTF-16/32 file
  fails the job. Nothing is replaced with U+FFFD.
- Entities: a declared value is accepted only if it is plain text plus character references that
  do not decode to `&` or `<` (so `&#38;a;` cannot nest an expansion).
- Entity declarations are found by a lexer (`dblp/DblpEntities.scala`, repair-03), never by text
  search. The prologue lexer skips the XML declaration, PIs, comments, and whitespace; the first
  real `<!DOCTYPE` before the root element is the document type declaration, and its internal
  subset ends at the first `]` outside every declaration, comment, PI, and quoted literal. A
  DOCTYPE or `<!ENTITY` inside a comment, PI, quoted literal, or parameter-entity literal is data.
  The first real declaration of a name wins, as in XML, even when it is not accepted (an external
  or unsafe first declaration blocks later ones). Single- and double-quoted values are both read.
  The decision depends only on the file's first `dblp.max-prologue-bytes` bytes, so it is the same
  for every split. If those bytes end inside the prologue and the file goes on, the job fails
  (the bound is too small to decide); if the file itself ends there, no entity is declared and the
  unterminated construct is rejected (next item).
- Unterminated top-level markup. Human-approved decision (Phase 4, repair-03): "reject and count". A comment, CDATA
  section, PI, or declaration outside every record that is never closed runs to the end of the
  file. The reader returns it once, from the split that contains its `<`, and the mapper rejects it
  with UNTERMINATED_MARKUP (counted in `INPUT_RECORDS`, `REJECTED_RECORDS`,
  `SCHEMA_FAILURE_RECORDS`); `raw` holds the construct and what it swallowed, cut at
  `dblp.max-record-bytes`. Records before it are processed normally. Markup left open inside a
  record makes that record incomplete instead (MALFORMED_SYNTAX or RECORD_TOO_LARGE).

## Output layout and idempotency

`<output-root>/run=<run id with ':' replaced by '_'>/<job>/<kind>/dataset=<source>/snapshot=<snapshot>/part-r-NNNNN`
(JSON lines). Match candidates span sources, so they use
`<job>/match-candidates/candidateType=<WORK_WORK|MENTION_MENTION>/family=<family>/`. Run IDs are core
`RunId`s (`run:v1:...`), derived from the run manifest, so a run ID names one immutable input set.
A job whose output directory has `_SUCCESS` is skipped on rerun; a directory without `_SUCCESS`
makes the job fail without touching it (partial output: a human decides). Reducers sort values
before use, and every map-valued field (`externalIds`, `features`, oversize source counts) is
written in key order, so outputs are byte-identical for identical inputs.

Run-inputs record (repair-05, Human-approved decision (Phase 4, repair-05): inputs check plus
documentation). The first `HadoopPipeline` run into a run directory writes
`run=<id>/_RUN_INPUTS.json` (`hadoop-run-inputs-v1`, `common/RunInputs.scala`): every
`input.<kind>` path the caller set (and `dblp.dtd-path`), the snapshot labels, and a content hash
of the settings that decide logical output (`dblp.record-elements`, `dblp.selected-types`,
`dblp.max-record-bytes`, `dblp.max-prologue-bytes`, `pairs.max-team-size`,
`blocking.max-block-size`, `blocking.key-families`, `identifiers.max-group-size`). Every later
pipeline run into the same directory compares its own record with the file **before skipping or
starting any job** and fails on a difference, naming the differing fields. A run directory that
holds job output but no record is refused too. Reducer counts, the intermediate codec, and split
sizes are execution parameters and are not recorded (reducer-count independence is tested).
- Byte-identity: input paths are stored relative to the input root (the deepest directory holding
  every input path, the D12 rule of `common/InputRoot.scala`), never absolute, so runs in other
  output roots or on other machines write the same bytes. Residual risk: the same relative layout
  under a different input root is accepted as the same inputs; the run ID (from a run manifest
  with content hashes) is what names input content.
- Scope: the check is in `HadoopPipeline.run`, the only production entry point
  (`HadoopPipelineTool`). Calling a job object directly (tests) does not write or check it.

**Deviation from the work order's wording (stated explicitly, repair-05).** The cross-source
outputs `blocking/blocks/`, `blocking/oversize-blocks/`, `match-candidates/match-candidates/`,
`match-candidates/oversize-blocks/`, `identifier-keys/identifier-groups/`, and
`identifier-keys/oversize-identifier-groups/` deliberately have no
`snapshot=` segment: each of their records can combine several datasets' snapshots, so no single
label fits a directory. The run ID together with `_RUN_INPUTS.json` identifies the snapshots of
every output of the run; per-record snapshot labels stay in the records (for example a
MatchCandidate's provenance snapshot is the members' labels joined with `+`).

Zero-result stage (repair-05). When the blocking job of the run completed (`_SUCCESS`) without
writing any block (every block key was a singleton or oversize), `blocking/blocks/` does not
exist. The pipeline then records match-candidates as completed with zero results instead of
failing: its output directory gets `_NO_INPUT_BLOCKS.json` (`hadoop-empty-stage-v1`: job, run ID,
reason `NO_INPUT_BLOCKS`, the missing input relative to the run directory) and then `_SUCCESS`;
its result reports the ten required counters (all 0), `MATCH_CANDIDATES_GENERATED` and
`MATCH_CANDIDATES_WRITTEN` (0), and `EMPTY_INPUT_STAGES` = 1. team-pairs runs as usual, and a
rerun skips both. If blocking has not completed at all, match-candidates fails with a message
saying so.

### Files for Spark (graph export preparation)

| Kind | Path below the run directory | Record |
|---|---|---|
| works | `{dblp-extract,source-normalize}/works/` | core WorkRecord (`work-v2`) |
| author-paper records | `{dblp-extract,source-normalize}/mentions/` | core AuthorMention (`author-mention-v2`) |
| source author profiles | `source-normalize/profiles/` | core SourceAuthorProfile (`source-author-profile-v1`) |
| venues, institutions, topics | `*/venues/`, `source-normalize/institutions/`, `source-normalize/topics/` | core Venue, Institution, Topic |
| mention teams | `team-pairs/teams/` | core PublicationMentionTeam (`publication-mention-team-v1`) |
| coauthor pair candidates | `team-pairs/pairs/` | core CoauthorPairCandidate (`coauthor-pair-candidate-v2`) |
| match candidates (for entity resolution) | `match-candidates/match-candidates/` | core MatchCandidate (`match-candidate-v1`) |

## Settings (all required unless noted; no defaults in code)

| Key (`scholarchain.hadoop.` prefix) | Meaning |
|---|---|
| `run-id` | core run ID of this run |
| `output-root` | output base URI |
| `snapshot.<dataset>` | snapshot label per source dataset with input (path-safe token) |
| `reducers.<job>` | reducer count per job (six jobs) |
| `intermediate-codec` | map-output compression codec class |
| `input.dblp-xml`, `input.openalex-works`, `input.openalex-authors`, `input.crossref-works`, `input.orcid-records`, `input.s2-papers`, `input.s2-authors` | input paths (comma-separated; source kinds optional, at least one for source-normalize) |
| `input.curated-works` | optional; defaults to the two `works/` outputs when run through HadoopPipeline |
| `input.blocks` | optional; defaults to `blocking/blocks/` of the same run when run through HadoopPipeline |
| `dblp.record-elements` | XML element names that start a DBLP record (record boundaries) |
| `dblp.selected-types` | record types ingested; others are rejected as UNSUPPORTED_RECORD_TYPE |
| `dblp.max-record-bytes` | record-size bound of the DBLP reader |
| `dblp.max-prologue-bytes` | bound for reading a file's internal DTD subset and the DTD file |
| `dblp.dtd-path` | optional DTD file for named entities |
| `pairs.max-team-size` | teams above this are reported in `oversize-teams/`, not expanded; blocking also uses it as the bound on per-mention coauthor context (repair-05, below) |
| `blocking.max-block-size` | blocks above this are reported in `oversize-blocks/`; also bounds match-candidates input blocks |
| `blocking.key-families` | blocking families to run (see below) |
| `identifiers.max-group-size` | identifier groups above this are reported, not listed |

## Counters (group `scholarchain`)

Category counters: a reject counts in `MISSING_KEY_RECORDS`, `UNSUPPORTED_RECORDS`,
`CONFLICT_RECORDS`, or `SCHEMA_FAILURE_RECORDS` by reason. A flag on an accepted record counts only
in `FLAGGED_RECORDS` (and in `CONFLICT_RECORDS` when it reports a conflict); it is never a schema
failure (repair-02).

Oversize groups (`hadoop-oversize-group-v2`): reducers keep at most cap + 1 distinct members of a
key, the smallest in serialized order, so the sampled per-source counts do not depend on input
order or reducer count (repair-02; v1 kept the first ones in arrival order).

Required, always reported (zero included): `INPUT_RECORDS`, `ACCEPTED_RECORDS`,
`REJECTED_RECORDS`, `DUPLICATE_RECORDS`, `CONFLICT_RECORDS`, `OVERSIZE_BLOCKS`,
`OVERSIZE_AUTHOR_TEAMS`, `EMITTED_PAIRS`, `MISSING_KEY_RECORDS`, `SCHEMA_FAILURE_RECORDS`. Detail
counters are listed in `common/Counters.scala`. `EMITTED_PAIRS` counts all n(n-1)/2 generated
pairs before consolidation; `PAIRS_WRITTEN` counts pairs written after it, and
`PAIRS_SAME_SOURCE_AUTHOR` counts generated pairs whose two mentions carry the same source author
key. `ACCEPTED_RECORDS` counts the job's primary records: works and profiles (ingestion jobs),
pairs (team-pairs; teams are in `TEAMS_WRITTEN`), and candidates (match-candidates).

## Hadoop-owned record formats

`hadoop-reject-v1` (RejectRecord; `rejects/` with disposition REJECTED, `flags/` with FLAGGED;
INVALID_ENCODING and UNSUPPORTED_ENCODING were added in repair-02, UNTERMINATED_MARKUP in
repair-03, additively). `inputFile` is the input file's path relative to the job's input root
(repair-03; it was the base name, so two inputs `in/2024-01/dblp.xml` and `in/2024-02/dblp.xml`
gave the same locator): the root is the deepest directory containing every configured input path
of the job (`common/InputRoot.scala`), so a single input file gives its base name, and the locator
holds no machine-specific absolute path (runs over the same layout elsewhere are byte-identical).
Inputs on different file systems share no root; their locator is the full URI. Every reject or
flag is written: reducers no longer merge identical reject lines, so `REJECTED_RECORDS` and the
category counters (counted at map time) always equal the reject lines,
`hadoop-oversize-team-v1`, `hadoop-oversize-group-v2`, and two **hadoop-internal intermediates**
that are not cross-module contracts: `hadoop-identifier-group-v1` and `hadoop-block-v3` (block
members carry the fields feature construction reads; v1 had references only; v3, repair-05, made
`coauthorNames` optional, `null` above the team-size bound). Also hadoop-owned:
`hadoop-run-inputs-v1` (`_RUN_INPUTS.json`) and `hadoop-empty-stage-v1` (`_NO_INPUT_BLOCKS.json`),
described under "Output layout and idempotency".

## Decisions that are not match policy

- Normalization `hadoop-normalize-v2` (`common/TextNorm.scala`) fills core `normalizedName` and
  `normalizedTitle`; recorded in `provenance.policyVersion`. v2 (repair-02): NFKD; remove
  default-ignorable characters (zero-width characters, U+FEFF, soft hyphen, bidi marks, variation
  selectors) without breaking tokens; Latin and Greek diacritics are folded; other scripts keep
  their marks. Human-approved decision (Phase 4, repair-02). A combining mark is removed after a Latin or
  Greek letter (`é`→`e`, `ώ`→`ω`, `ϊ`→`ι`) or when it has no letter base, and kept after letters
  of every other script, so Cyrillic `й` and `ё` stay distinct from `и` and `е`, and Devanagari
  vowel signs stay (`कोमल` is not `कमल`); lower-case; fold `ß`, `ẞ`, `œ`, `æ`, `ø`, `ł`, `đ`,
  `ð`, `þ`, `ı`, and Greek final sigma `ς`→`σ` (Human-approved decision (Phase 4, repair-03): Java lower-cases `Σ`
  by context, so `Γ.Σ.` and `Γ. Σ.` differed; now every sigma is `σ`, and `Παπαδόπουλος` gives
  `παπαδοπουλοσ`); non-word runs to one space; NFC. Idempotent. The Greek folding refines the same
  unreleased version: the version stays `hadoop-normalize-v2` because no v2 output has been
  accepted or published yet (an earlier repair-02 draft kept Greek marks).
- **Human-approved decision (Phase 4, repair-02): Phase 4 baseline, not match policy;
  entity-resolution may replace it in Phase 5.** The baseline is the blocking families below
  (including the exact-key families `mention-surname-initial`, `mention-orcid`, `work-doi`), the
  `hadoop-mc-features-v1` feature list, and the MatchCandidate provenance convention below.
- Blocking families are exact equality of normalized fields or a fixed projection of them:
  `mention-normalized-name`, `mention-surname-initial` (`<last token>|<first letter>`),
  `mention-orcid`, `work-normalized-title`, `work-normalized-title-year`, `work-doi`. They exist to
  produce bounded candidates; entity-resolution-engineer owns the real blocking policy (Phase 5),
  and families are chosen by configuration.
- Coauthor context bound (repair-05). A mention block member carries `coauthorNames` (the work's
  other authors) only when its work has at most `pairs.max-team-size` authors; above that it is
  `null`, so `coauthor.shared_names` is absent ("not comparable"), and the blocking mapper counts
  `COAUTHOR_CONTEXT_OMITTED_WORKS` and `COAUTHOR_CONTEXT_OMITTED_MENTIONS`. Before, n mention
  members each carried n - 1 names: about 30 MB of map output for n = 1000, 750 MB for n = 5000.
  The existing team bound is reused on purpose: a team too large to expand into pairs is too large
  to repeat on each mention, and one setting keeps the two bounds consistent. Work members keep
  their full (linear) author list.
- Derived entities (venue, institution, topic) are streamed in the reducer (repair-05): only the
  distinct contents and a count are held, so a hot key such as every `journals/corr/*` venue costs
  memory for its distinct versions only. Output and conflict flags are unchanged.
- Match features `hadoop-mc-features-v1` (`matching/MatchFeatures.scala`) are mechanical
  comparisons, defined there in full. A feature is present only when both records carry its
  inputs. MatchCandidate carries no score, threshold, or decision.
  - WORK_WORK: `doi.equal`, `arxiv.equal`, `dblp_key.equal`, `title.normalized.equal`,
    `year.delta`, `venue.id.equal`, `coauthor.shared_names`.
  - MENTION_MENTION: `name.normalized.equal`, `initials.compatible`, `orcid.equal`,
    `source_author_id.equal` (same source dataset only), `work.same`, `title.normalized.equal`,
    `year.delta`, `venue.id.equal`, `coauthor.shared_names`.
- MatchCandidate provenance: dataset `scholarchain`, source record ID = left member ID, snapshot =
  the members' distinct snapshot labels sorted and joined with `+`, content hash over both members'
  feature inputs (documented on core's `MatchCandidate`; part of the human-approved baseline above).
- MatchCandidate features depend on a run setting (N1). Under `hadoop-mc-features-v1`, the presence
  of the MENTION_MENTION `coauthor.shared_names` feature is a function of the run setting
  `pairs.max-team-size` (see "Coauthor context bound" above). That setting is not part of
  `featureVersion`, `candidateId`, or `provenance.policyVersion`, so two runs over the same inputs
  with different caps can emit MatchCandidates with the same `candidateId` and `featureVersion` but
  different feature maps; their `provenance.contentHash` differs. Consumers comparing candidates
  across runs must use `runId` or `provenance.contentHash` together with `candidateId`. Each run's
  `_RUN_INPUTS.json` records the setting. **Human-approved decision (Phase 4, repair-06): N1
  resolved by documentation; no ID or version change.**
- Numeric source IDs (for example S2 `corpusid`) are exact below 2^53; a JSON number at or above
  2^53 may already be rounded by the JSON reader, so it is rejected as MALFORMED_FIELD (repair-02).
  The same ID given as a JSON string is kept exactly.
- A coauthor pair whose two mentions carry the same non-empty source author key (for example a
  DBLP name repeated on one paper) is generated, counted in `PAIRS_SAME_SOURCE_AUTHOR`, and written
  to `pairs/` with `sameSourceAuthor = true` (Human-approved decision (Phase 4, repair-01)). Whether the two
  mentions are one person is entity resolution's call.
- A work with no author mention gets no team (core requires `teamSize >= 1`); an oversize team gets
  a team record but no pairs.
- DBLP venue IDs come from core `VenueId.fromDblpKey`; OpenAlex venue IDs from
  `VenueId.fromSource(OpenAlex, ...)`. Crossref and S2 give a venue name only. A DBLP person record
  (`www` or `person` element, or a `homepages/` key) never yields a venue ID or Venue, even when
  its type is selected (datasets/schemas/dblp-xml.md, Q2 item 5). The DTD's `stream` child is not
  read yet (deferred).
- DBLP `<author orcid="...">` (Human-approved decision (Phase 4, repair-05)): the attribute is in
  the DTD (CDATA). A bare iD and `https://orcid.org/...` or `http://orcid.org/...` are accepted
  and normalized with core `ResearcherId.normalizeOrcid` into `AuthorMention.orcid`, which feeds
  the `mention-orcid` blocking family and `orcid.equal`. A malformed or empty value keeps the
  mention without an iD and flags the record MALFORMED_IDENTIFIER_DROPPED (FLAGGED_RECORDS only,
  never a schema failure). `editor` ORCIDs are not read.

## Source fields without a core field

They stay in the raw record, whose hash is `provenance.contentHash`: DBLP `crossref`, `mdate`,
`pages`, `editor`; OpenAlex author `works_count`, `updated_date`; S2 author `papercount`; ORCID
record works list and employment dates. DBLP `www` (person) records are not in the selected types
of the sample configuration and are rejected as UNSUPPORTED_RECORD_TYPE.

## Local runs

Tests run the jobs with Hadoop's LocalJobRunner over `datasets/samples/` and write only under
`modules/hadoop/target/test-runs/`. On Windows without Hadoop native binaries, the test-only
`testkit/LocalHadoop` and `testkit/PermissionlessLocalFs` let the LocalJobRunner run; production
code never uses them.
