# Template spec and golden texts: `spark-summary-format-v1`

Owner: rag-engineer (Phase 8, decision D-04 Q1). Spark is the only renderer
(`modules/spark/.../pipeline/Summaries.scala`, `Summaries.FormatVersion = spark-summary-format-v1`,
record schema `spark-semantic-summary-v2`). rag owns this spec and the golden texts, and adopts the
Spark format version as its template version (`SummaryTemplate.FormatVersion`). rag does not render
summaries.

## Change rule

A change to summary text generation is a spark-engineer change. If it must re-embed every summary
even where a text is unchanged, spark-engineer bumps `Summaries.FormatVersion` (a new
`spark-summary-format-vN`), which re-keys every `summaryId` because the version is the source-version
slot of core `ChunkId.of(entityId, formatVersion, documentType, None, textHash)`. rag then updates,
in the same phase: `SummaryTemplate` (version and grammar), this README, `inputs.json`, `manifest.json`
and `texts/*.txt`, and renames this directory. A text change without a bump still changes `textHash`
and so the key, but the goldens must follow. The cross-module contract test fails if goldens and
Spark disagree.

The template version is independent of the embedding model version: the template version is in the
`summaryId`; the model fingerprint is stored with the vector (see `EmbeddingVersioning`).

## Files and how test-engineer uses them

```
inputs.json      logical slices of the tables Summaries.run reads (Spark column names), k = 3
manifest.json    one entry per golden document + documents that must NOT exist
texts/<name>.txt exact expected text, UTF-8, no trailing line break
```

Load with `scholarchain.rag.templates.SummaryGoldens.load()` (classpath resources under
`/scholarchain/rag/templates/spark-summary-format-v1/`). It returns `SummaryGoldenSet(manifest,
inputs, documents)`; each `GoldenDocument` has `entry` (name, documentType, entityId, windowKey,
queryId, branches), `text`, `textHash` (= core `ContentHash.of(text)`) and `summaryId` (= core
`ChunkId.of(entityId, "spark-summary-format-v1", documentType, None, textHash)`).

Contract test recipe: build DataFrames from `inputs.json` with the Spark column names
(`identity.researchers/canonicalWorks/workMap/authorship`, `graph.edges`, `analytics.metrics/
metricWorks/communityMembers/communities/windowSummary`, `paths.results/hops`, `topics`),
set `summaryTopK = inputs.summaryTopK`, call `Summaries.run`, then for every golden document find
the output row by `(documentType, entityId, windowKey, queryId)` (queryId is part of a collaboration
path text; match path rows by the `Collaboration path <pathId> for query <queryId>` prefix) and
compare `text`, `textHash` and `summaryId` byte for byte. Assert that no other row exists
(`manifest.noDocument` lists what must be absent). Inputs are slices, not a consistent graph: metric
values are given, nothing is recomputed. The slices contain a few extra rows on purpose (a
non-primary source record, a non-FOUND path, researchers without metrics).

The goldens were derived by hand from Summaries.scala, not produced by a Spark run. rag cannot run
Spark. rag's own suite proves the files agree with each other (see `SummaryGoldensSpec`: grammar,
delimiting, every number and ranked list recomputed from `inputs.json`). The first byte-for-byte
Spark comparison is test-engineer's step; a mismatch is a defect in either the golden (rag) or the
template (spark-engineer), to be routed by the orchestrator.

Fixture analogues in Spark's tests (`modules/spark/src/test/.../PipelineSpec.scala`, `Fixture.scala`)
are named per document in `manifest.json` (`fixtureAnalogue`); the golden inputs are a separate,
self-contained set because Fixture's researcher IDs are hashes and its metrics come out of the
algorithms.

## Common rules

* Sentences are joined by one space (`concat_ws(" ", ...)`). No document has a line break.
* `source_<field>=` is followed by one JSON string literal made by `ujson.write(ujson.Str(v))`:
  `"` and `\` escaped, control characters escaped (`\n`, `\u001f`, ...), non-ASCII left as is. All
  names, titles, venue names and topic names appear ONLY this way (fields `name`, `title`, `venue`,
  `topic`). A NULL source value is the JSON literal `null`, so it reads `source_name=null`
  (a venue that is NULL is not rendered as `source_venue=null` in paper documents: see Paper).
* `%.3f` numbers are Java `Formatter` with `Locale.US`: `1.500`, `0.000`, `0.490`; HALF_UP on the
  shortest decimal form of the double. The goldens avoid exact ties.
* `%d` numbers have no grouping separator and no sign padding. Counts are never pluralised: the
  words `joint publications`, `works`, `communities` and `canonical works` are fixed (`1 works`,
  `1 joint publications`, `in 1 other communities`).
* A list is the ranked items joined by `"; "` (profile, community, topic, path hops) or `", "`
  (paper authors, paper topics, work IDs). An empty list is the word `none` (path hops: `none (same
  researcher)`).
* Ranking = Spark `row_number` over the stated order, keeping the first k = `summaryTopK` rows. Text
  tie-breaks use Spark binary string order (UTF-8 bytes; core `CanonicalOrder`).
* Where Spark joins a name table with an inner join, an item without a name row is dropped.

## Researcher profile (`researcher-profile`, per researcher and window; `windowKey` = window key)

```
Researcher profile. Name: source_name=<J>. Researcher ID: <researcherId>.
Window: <startYear>-<endYear> (inclusive; works without a year are not counted).
Publications (P): <d>. Distinct coauthors (C): <d>. Coauthor occurrences (T): <d>.
Average coauthors per paper (A): <%.3f>. Maximum coauthors on one paper (M): <d>, on <d> work(s) including <ids>.
Weighted degree (W): <%.3f>.
Connected component <componentId> of size <d>[, the largest in this window]. Community <communityId> of size <d>. Coreness: <d>.
(Bridge measure <method>: <%.3f>; coauthors in <d> other communities. | Bridge measure: not defined (no coauthor edges in this window).)
Top coauthors by joint publications: <list|none>. Frequent venues: <list|none>. Frequent topics: <list|none>.
Identity status: <identityStatus>, from <d> author mention(s).
```

(The sentences above are separate sentences of ONE line; line breaks are shown for reading only.)

* `<ids>` = `maximumTeamWorkIds` joined by `", "`, in stored order (at most `representativeWorkLimit`
  of them); the first `<d>` after `on` is `maximumTeamWorkCount`, the full count.
* `, the largest in this window` appears iff `inLargestComponent`.
* The bridge sentence with a score appears iff `bridgeScore` is not NULL (zero is a defined score).
* Coauthor item: `source_name=<J> (<coauthorId>, <n> joint publications)`; order `n` desc, coauthor
  ID asc; coauthors come from both ends of the window's edges; a coauthor without a name row is
  dropped.
* Venue item: `source_venue=<J> (<n> works)` over the researcher's metric works of the window with a
  non-NULL venue name; order `n` desc, venue name asc.
* Topic item: `source_topic=<J> (<n> works)` over the metric works' topic IDs that have a topic name;
  order `n` desc, topic ID asc (not name order).

## Community (`community`, per community and window)

```
Community <communityId> in window <startYear>-<endYear> (label propagation, deterministic tie-breaking).
Members: <size>. Internal coauthor edges: <d> (joint publications <d>). Edges to other communities: <d> (joint publications <d>).
Connected component: <componentId>.
Members with the highest weighted degree: <list|none>. Frequent venues: <list|none>.
```

* Member item: `source_name=<J> (<researcherId>, weighted degree <%.3f>)`; order weighted degree
  desc, researcher ID asc; members need a metrics row for the window and a name row.
* Venue item: `source_venue=<J> (<n> works)`; `n` counts DISTINCT works across all members (a work
  shared by two members counts once); order `n` desc, venue name asc.

## Collaboration path (`collaboration-path`, one per FOUND benchmark result row; `windowKey` = window key)

```
Collaboration path <pathId> for query <queryId> in window <windowKey>: shortest coauthorship path from source_name=<J> (<sourceId>) to source_name=<J> (<targetId>) of length <d> (bidirectional breadth-first search, maximum depth <d>). Hops: <hops|none (same researcher)>.
```

* One document per result row, so two queries that find the same path (same `pathId`) give two
  documents that differ in the query ID. Hop rows (which carry the query ID) are de-duplicated by
  `(pathId, hop, edgeId, item, representativeWorkIds)` before joining.
* Hop item: `source_name=<J> (<fromId>) and source_name=<J> (<toId>): <n> joint publications,
  <firstYear>-<lastYear>, for example <workIds joined ", ">`; hops ordered by `hop` (0-based), joined
  by `"; "`. A path of length 0 (same researcher) has no hop rows: `none (same researcher)`.
* A missing name (left join) reads `source_name=null`.

## Paper (`paper`, per canonical work; no window)

```
Work <canonicalWorkId>: source_title=<J>. Year: <year|not given>. Venue: <source_venue=<J>|not given>. Authors: <list|none>. Topics: <list|none>. Source records: <memberWorkIds joined ", ">.
```

* Authors come from the PRIMARY source record of the canonical work only (a non-primary record's
  authorship is ignored); author item `source_name=<J> (<researcherId>)`; order `position` asc; the
  same researcher in two positions appears twice; joined by `", "`.
* Topics: `source_topic=<J>` for each topic ID that has a name, sorted by the RENDERED literal text
  (binary order), joined by `", "`.
* `Source records` = `memberWorkIds` in stored order. A NULL title reads `source_title=null`.

## Topic (`topic`, per topic; no window)

```
Topic source_topic=<J> (<topicId>): <d> canonical works. Researchers with the most works on it: <list|none>.
```

* `<d>` counts canonical works listing the topic (0 for an unused topic).
* Item `source_name=<J> (<researcherId>, <n> works)`; `n` counts works (a researcher in several
  author slots of one work counts once for it); order `n` desc, researcher ID asc.

## Golden coverage (see `manifest.json` for the per-document branch list)

No bridge measure; zero bridge score; no coauthors; no venue; no topics; no year; no authors; same
researcher path; largest and non-largest component; truncation to k with ties broken by ID or name;
a work shared inside a community; a non-primary source record; a second query on the same path;
rounding up and down; names, titles with quote, backslash, newline and a non-ASCII letter; an
adversarial title; a topic without works; a non-FOUND path and researchers without metrics (no
document).
