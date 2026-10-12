# DBLP XML schema note

Schema note version: `dblp-xml-note-v3`. Owner: dataset-engineer.
Sample: `datasets/samples/dblp/sample.xml` (synthetic).

v2 (Phase 4, code-review questions): element and attribute names checked against the
published DTD; answers on `orcid` attributes and on the venue meaning of DBLP keys added.
Nothing in the sample changed.

v3 (Phase 4, bounded real-data read): one approved 1 MiB prefix of `dblp.xml.gz` was read
(S7). Observations from it are recorded below with counts. Statuses changed only where
the observation settles a point. Nothing in the sample changed.

**Representativeness warning.** S7 is the first 1 MiB of a compressed file of unknown
total size. Every record in it is a `reference/` record (encyclopedia chapters), and it
contains no `article`, `inproceedings`, `www`, `phdthesis`, `mastersthesis`, `person` or
`data` record. Counts from S7 describe that prefix only. They are not rates for the full
dump, and "not observed in S7" never means "does not occur".

## Sources read and verification status

| ID | Source | How it was read | Status |
|---|---|---|---|
| S1 | `https://dblp.org/xml/dblp.dtd` | `bash datasets/scripts/fetch-sample.sh --dataset dblp --url https://dblp.org/xml/dblp.dtd --max-bytes 1048576` on 2026-10-02T08:01:43Z. Complete file (13134 bytes, under the cap), sha256 `2d864498f9eef9298662df11e3874171ff24cd4a21ab5974f1369c90acdb1ef6`. Local copy (untracked): `datasets/.work/dblp/dblp.dtd.first-1048576-bytes` with `.sha256` and `.provenance.json`. Header comment says "Date of this DTD file: May 10, 2023". | Read in full |
| S2 | `https://dblp.org/xml/CHANGES.txt` (DTD changelog, linked from S1) | Bounded `curl` (4945 bytes) on 2026-10-02. Latest entry: "DTD changes of June 28, 2023". | Read in full |
| S3 | `https://dblp.org/xml/docu/dblpxml.pdf`: M. Ley, "DBLP - Some Lessons Learned", PVLDB 2009 (version June 18, 2009; early title "dblp.xml - A Documentation") | Bounded `curl` (171415 bytes), text via `pdftotext`. Copyright VLDB Endowment; only short quotes are used here. | Read in full. It is from 2009, so it predates S1; S1 wins on syntax. |
| S4 | `https://dblp.org/xml/release/` | Bounded `curl`; redirects to `https://drops.dagstuhl.de/entities/collection/10.4230/dblp.xml`. Shows "Monthly Snapshot XML Release", collection DOI `10.4230/dblp.xml`, latest listed snapshot DOI `10.4230/dblp.xml.2026-09-01`. | Read (landing text only) |
| S5 | `https://dblp.org/faq/16154937.html` (the XML FAQ linked from S1 and S2) and `https://dblp.org/faq/` | Bounded `curl` returned an "Anubis" bot-challenge page, not the FAQ. The challenge was not bypassed. | **Not read.** Anything that depends on it stays UNVERIFIED. |
| S6 | `docs/course-spec.md` lines 175, 441, 493-514, 1124-1127, 2243 | Read in Phase 3 | Project requirements only, not the upstream format |
| S7 | `https://dblp.org/xml/dblp.xml.gz` (the daily rolling dump, not a pinned monthly snapshot) | Human-approved single bounded fetch: `bash datasets/scripts/fetch-sample.sh --dataset dblp` on 2026-10-02T08:20:24Z. 1048576 bytes written (the cap), sha256 `82261cb8cd9575c5e47ab8afd7c72e76456ea8dfed03cd89678cb39615b6e2f3`. Local copy (untracked): `datasets/.work/dblp/dblp.xml.gz.first-1048576-bytes` with `.sha256` and `.provenance.json`. `gzip -dc` stopped with "unexpected end of file" (expected for a prefix) after producing 9425550 bytes, 196416 lines, kept untracked as `datasets/.work/dblp/dblp.xml.gz.first-1048576-bytes.decompressed-prefix.xml`. Read only with `grep`/`sed`/`awk` aggregations; no names or iDs were printed or recorded. | Read (prefix only; see the representativeness warning) |

Until v3 no record from `dblp.xml.gz` had been read. S7 is the only real-data source. Every
statement below that cites S7 is an observation on that prefix.

### S7 aggregate observations (all counts are for the 1 MiB prefix only)

| Observation | Count / value |
|---|---|
| XML declaration | `<?xml version="1.0" encoding="ISO-8859-1"?>` (line 1) |
| DOCTYPE | `<!DOCTYPE dblp SYSTEM "dblp.dtd">` (line 2) |
| Root start tag | `<dblp>` (line 3), **no `mdate` attribute** in this dump |
| Byte content | Pure ASCII (`file` reports ASCII text); 0 carriage returns. Non-ASCII characters appear only as entity or numeric character references. |
| Record start tags | `incollection` 22120, `book` 102, `proceedings` 2 (22224 total; the last `incollection` is cut off by the truncation, so 22223 complete) |
| Record attribute sets | `incollection mdate key publtype` 20259; `incollection mdate key` 1861; `book mdate key` 102; `proceedings mdate key` 2. No `cdate` observed. |
| `publtype` values | `encyclopedia` 20259 (only value observed) |
| Record start position | 2928 at line start; **19296 on the same line as, directly after, the previous record's close tag** (`</incollection><incollection ...`: 19234; `</book><...`: 60; `</proceedings><...`: 2) |
| Max line length | 180 characters |
| Child element start tags | `author` 22716, `ee` 22477, `year` 22224, `title` 22224, `url` 22223, `booktitle` 22164, `crossref` 19745, `pages` 16917, `editor` 231, `isbn` 160, `publisher` 104, `cite` 46, `series` 11, `volume` 2; inside titles `i` 46, `sup` 13, `sub` 6. **`stream` 0.** `year` and `title` counts equal the record start count; per-record cardinality was not checked. |
| Named entity references | 38 distinct; every one is declared in S1 except `amp` (XML predefined). Most frequent: `eacute` 398, `aacute` 273, `uuml` 244, `iacute` 241, `ouml` 155. Includes `reg` (declared in S1 as `&#174;`). |
| Numeric character references | Present, for example `&#8482;` 6, `&#8727;` 2, `&#8459;` 2 (characters outside ISO-8859-1) |
| `ee` scheme and host | `https://doi.org` 20595, `http://www.igi-global.com` 1155, `http://www.crcnetbase.com` 436, `https://www.wikidata.org` 283, others 9 |
| `ee` attributes | `type="archive"` 83 (only attribute observed) |
| `url` form | `db/reference/...` (dblp-relative) 22223 |
| Author/editor text ending in a space and four digits | 1524 (homonym suffix form, see Q1) |

## License (S1)

The S1 header comment states: "The metadata provided by dblp on its webpages, as well as
their XML, JSON, RDF, RIS, BibTeX, and text export formats available at our website, is
released under the CC0 1.0 Public Domain Dedication license", with the legal code at
`https://creativecommons.org/publicdomain/zero/1.0/legalcode`. Attribution is not
required; dblp asks for a link as a courtesy. Copyright holder named: Schloss Dagstuhl -
Leibniz Center for Informatics. The FAQ (S5) was not read, so a second confirmation is
still open.

## Structure (S1)

- Root element `dblp`, with optional attribute `mdate` (S2, 2016-10-01: date the dump was
  created). VERIFIED.
- Allowed direct children of `dblp`, each a record: `article`, `inproceedings`,
  `proceedings`, `book`, `incollection`, `phdthesis`, `mastersthesis`, `www`, `person`,
  `data`. VERIFIED.
  - `person` was added 2016-10-01 "reserved for future use", as the planned replacement
    of person records kept in `www` (S2). Its content model is
    `((author*, (note|url|cite)*)|crossref)`. Whether current dumps contain any `person`
    records is UNVERIFIED.
  - `data` was added 2016-10-01 for citeable data publications (S2).
  - `datasets/scripts/make-sample.sh --format dblp-xml` recognizes all ten children,
    including `person` and `data` (fixed in Phase 4, extractor script_version 2; see the
    manifest open_questions). An element outside this list makes it exit with an error.
- Every record element has `key CDATA #REQUIRED`, `mdate`, `cdate` (reserved, S2) and
  `publtype NMTOKENS` as optional attributes. `article` also has `reviewid` and `rating`.
- Every publication record element (all except `person`) has the content model
  `(%field;)*`, where `field` is `author|editor|title|booktitle|pages|year|address|journal|
  volume|number|month|url|ee|cdrom|cite|publisher|note|crossref|isbn|series|school|chapter|
  publnr|stream|rel`. So the DTD fixes **no order and no cardinality** for any child, not
  even for `title` or `year`. Parsers must not assume a child appears exactly once.
- `title` is mixed content: `#PCDATA|sub|sup|i|tt|ref` (`ref` has a required `href`).
- Named character entities: S1 declares the ISO 8879 "Added Latin 1" set (`Agrave` ...
  `yuml`, for example `uuml`, `ouml`, `euml`, `Aring`). The ones in our sample (`uuml`,
  `ouml`, `euml`, `Aring`) are declared in S1. **`oelig`, used in our sample, is not
  declared in S1.** A real dump would not contain it unless declared elsewhere; the
  sample declares it in its own internal subset, so it parses, but it is not a realistic
  DBLP entity.
- Encoding and entities, **VERIFIED for S7 (2026-10-02 rolling dump)**: the XML
  declaration is `encoding="ISO-8859-1"`, the file references `dblp.dtd` by a relative
  SYSTEM identifier, and the prefix bytes are pure ASCII. Accented characters are written
  as named entities declared in S1 (38 distinct observed, all declared) and characters
  outside Latin-1 as numeric references. A parser therefore needs the DTD to resolve
  named entities, and must decode as ISO-8859-1, not UTF-8. Recheck on the pinned
  snapshot.
- Root `dblp` carried no `mdate` attribute in S7 (the DTD makes it optional).
- **One record per line start: FALSE (S7).** 19296 of 22224 record start tags follow the
  previous record's close tag on the same line, for example
  `</incollection><incollection mdate=... key=...>`. Only 2928 begin a line. Any splitter
  that looks for a record start only at the beginning of a line will merge or drop
  records (the original `datasets/scripts/lib/extract_sample.py` did: 2928 of 22223
  complete records from S7). Record boundaries must be found by tag, not by line. The
  extractor was fixed in Phase 4 (script_version 2, tag scanner) and returns 22223 from
  S7. Lines are short (max 180
  characters in S7), so one element per line is the typical layout inside a record.

## Record attributes and children

| Name | Kind | Cardinality (DTD) | Maps to | Status |
|---|---|---|---|---|
| record element name | element name | 1 | record type | VERIFIED (S1) |
| `key` | attribute | 1 (`#REQUIRED`) | DBLP key, work ID namespace `dblp:` | VERIFIED (S1) |
| `mdate` | attribute | 0..1 | record modification date | VERIFIED (S1; meaning S2) |
| `cdate` | attribute | 0..1 | creation date, "reserved for future use" (S2, 2016) | VERIFIED (S1, S2) |
| `publtype` | attribute | 0..1, NMTOKENS | publication subtype; full value vocabulary UNVERIFIED (S5 not read). S7 observed only `encyclopedia` (20259 records). | VERIFIED name |
| `author` | child | 0..n (DTD) | author sequence; order is significant | VERIFIED name; ordering meaning from S3 examples |
| `editor` | child | 0..n (DTD) | editors | VERIFIED (S1) |
| `title` | child, mixed | 0..n (DTD) | title | VERIFIED (S1) |
| `year` | child | 0..n (DTD) | year | VERIFIED name |
| `journal` | child | 0..n (DTD) | journal name (articles) | VERIFIED name; meaning S3 |
| `booktitle` | child | 0..n (DTD) | short conference or workshop name (inproceedings), and proceedings | VERIFIED name; meaning S3 |
| `crossref` | child | 0..n (DTD) | key of the parent `proceedings` record; often missing for legacy records (S3) | VERIFIED |
| `volume`, `number`, `pages`, `month`, `address`, `publisher`, `series`, `isbn`, `school`, `chapter`, `cdrom`, `note`, `cite` | child | 0..n (DTD) | bibliographic detail | VERIFIED names |
| `publnr` | child | 0..n (DTD) | article number (S2, 2016) | VERIFIED |
| `stream` | child | 0..n (DTD) | "a reference to a stream, e.g., a specific journal or conference series in which the publication appeared" (S2, 2023-05-10). Value format UNVERIFIED: **0 occurrences in S7** (22224 `reference/` records), so S7 settles nothing about its format. | VERIFIED name and meaning |
| `rel` | child | 0..n (DTD) | key of a related dblp publication; attributes `type`, `label`, `uri`, `sort` (S2, 2023) | VERIFIED |
| `ee` | child | 0..n (DTD) | electronic edition links; attribute `type` (for example `oa`, S2 2017) | VERIFIED name. DOI-in-ee: S7 shows `https://doi.org/<doi>` as the dominant form (20595 of 22477 `ee` in the prefix); other hosts also occur (publisher pages, `https://www.wikidata.org`). `type="archive"` observed (83). Whether DOIs ever appear outside `ee`, and the legacy `http://dx.doi.org/` form in current dumps: UNVERIFIED. |
| `url` | child | 0..n (DTD) | dblp-relative TOC URL such as `db/conf/er/er2008.html#Norrie08` (S3 examples); `www` records hold absolute home page URLs (S3) | VERIFIED by S3 examples (2009) |

## Q1 (Phase 4 review): attributes on `author` and `editor`

Declared in S1:

```
<!ATTLIST author  aux CDATA #IMPLIED  bibtex CDATA #IMPLIED  orcid CDATA #IMPLIED
                  label CDATA #IMPLIED  type NMTOKENS #IMPLIED >
<!ATTLIST editor  aux CDATA #IMPLIED  orcid CDATA #IMPLIED
                  label CDATA #IMPLIED  type NMTOKENS #IMPLIED >
```

- `orcid`: **VERIFIED in the DTD** on both `author` and `editor`, optional, type `CDATA`.
  S2 (2016-10-01): "intended to hold the ORCIDs of the respective authors/editors of the
  given publication".
- **Value form: VERIFIED as the bare iD (S7).** All 2051 `orcid` values in S7 (2010 on
  `author`, 41 on `editor`) match `^[0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9X]$`: four
  hyphen-separated groups, 19 characters, no URL prefix. 187 of them end in an
  upper-case `X`; no lower-case `x` and no `http://` or `https://orcid.org/` form was
  observed. `orcid` was the only attribute seen on `author` and `editor` in S7
  (2010 of 22716 `author` elements, 8.8%, and 41 of 231 `editor` elements, 17.7%,
  carried it; prefix only).
  Not settled by S7: whether the URL form or a lower-case `x` ever occurs elsewhere in
  the dump (`CDATA` does not forbid it, S5 not read). Recommendation, not policy: accept
  the bare form as canonical; reject any other shape with a reason code, rather than
  silently normalize, so that an unexpected form becomes a visible count.
- `aux`: on `author` and `editor` (and most data elements). S2: a key fragment for
  auxiliary records, "Reserved for future use, no productive auxiliary records exist at
  this point" (2016 and 2017 entries). VERIFIED as declared; current use UNVERIFIED.
- `bibtex`: on `author` (and `title`) only. Meaning not documented in S1 or S2.
- `label`, `type`: on most data elements (S2, 2017): `type` is a closed-vocabulary tag
  list, `label` is descriptive text. Vocabularies UNVERIFIED.
- `pid`: **not declared** for `author` or `editor` in S1. A record carrying it would be
  invalid against this DTD. dblp person IDs ("pID") exist as the key of person records
  without the `homepages/` prefix (S3, for example `homepages/45/123`), not as an author
  attribute.
- Homonym suffix, VERIFIED (S3): "We optionally append a space character and a four digit
  number to names", for example `Chen Li 0002`. The number is part of the dblp identity,
  "not printed with the name". Still current practice: S7 has 1524 `author`/`editor`
  values ending in a space and four digits (prefix only; that every such suffix is a
  homonym number was not checked).

## Q2 (Phase 4 review): what the DBLP key says about the venue

From S3 (Ley 2009), section on the `key` attribute:

- "DBLP keys look like slash separated Unix file names. The most important sub-trees in
  the key namespace are conf/* for conference or workshop papers and journals/* for
  articles".
- "The second part of a DBLP key **typically** designates the conference series or
  periodical the papers appeared in."
- "you should not make any assumption about the last part of a key." Keys are stable
  when author names or years are corrected.
- "The DBLP key namespace layout is coarse and sometimes fuzzy: periodicals or conference
  series often are renamed, sometimes they are split or they are joined. ... the mapping
  into the DBLP namespace often is a very helpful sub-categorization, but sometimes it may
  be wrong or controversial." Satellite workshops are a named problem case.

Consequences, each with its status:

1. "Key minus last segment = venue stream" is a **documented heuristic, not a guarantee**
   (S3 says "typically"). It also differs slightly from S3's wording, which speaks of the
   *second* segment; for a key with more than three segments the two rules disagree.
   Whether keys with more than three segments exist is still UNVERIFIED: all 22224 keys
   in S7 have exactly three segments, but S7 holds one prefix family only.
2. Multi-volume proceedings: S3 documents that volumes of one conference event keep one
   key prefix and are told apart in `booktitle` by an appended local number, for example
   "ISVC (1)" / "ISVC (2)". So `booktitle` variants such as "ICSE (1)" and "ICSE (2)"
   under one `conf/icse/` prefix are expected, and `booktitle` is not a stable venue key.
   VERIFIED as a convention (S3); the ICSE case itself was not checked.
3. Proceedings records share the prefix of their papers (`conf/naa/2008` for papers
   `conf/naa/...`; S3). They describe the venue volume, not a paper.
4. Journal volumes published inside a book series (LNCS) are `proceedings` or `book`
   records with a `journals/` key, for example `journals/jods/2008-10` (S3).
5. `homepages/...` keys are person records in `www` elements, not venues (S3: "The key
   always starts with homepages/", `title` is "Home Page"). Their middle segment is a
   numeric bucket (`homepages/45/123`), so "minus last segment" yields a meaningless
   "venue". `www` records must be excluded before deriving a venue ID.
6. Other prefixes. **`reference/` is VERIFIED to occur (S7):** every key in S7 is
   `reference/<segment>/<segment>` (22224 of 22224: `incollection` 22120, `book` 102,
   `proceedings` 2), with 53 distinct second segments. These are encyclopedia and
   reference-work entries (`publtype="encyclopedia"` on 20259, `url` `db/reference/...`).
   `reference/` keys are venue-like (second segment = the reference work), but such
   records are chapters of a reference work, not conference or journal papers. Subset
   policy (not a format fact): by human decision of 2026-10-03, records with a
   `reference/` key are excluded from `dblp-subset-v1` (smoke and integrated run); see
   `datasets/dataset-manifest.yaml`, `datasets.dblp.subset_rule.exclusions`
   (`dblp-reference-keys`). The format facts in this note are unchanged, and parsers must
   still accept `reference/` records.
   `books/`, `phd/`, `tr/`, `series/`, `persons/`, `journals/corr`, `conf/`,
   `journals/`, `homepages/`: **not observed in S7, still UNVERIFIED** from real data.
   S3 names `conf/*`, `journals/*` and `homepages/*`; S1 and S2 say nothing about key
   prefixes; S5 was not readable.
7. Since 2023-05-10 the DTD has an explicit `stream` child: "a reference to a stream,
   e.g., a specific journal or conference series in which the publication appeared. This
   is a supplement to the information contained in the `<booktitle>`, `<journal>`, and
   `<url>` elements in more structured form" (S2). It is the documented, structured venue
   stream. Its value format and how many records carry it remain UNVERIFIED: S7 contains
   **no** `stream` element in 22224 records. A venue derivation must therefore work when
   `stream` is absent.

## Other conventions

- Person records as `www` elements with key prefix `homepages/`, `title` "Home Page", and
  `url` children for home pages; extra `author` children are secondary names; a
  `crossref` to another `homepages/` key marks an equivalent (merged) person ID. VERIFIED
  by S3 (2009). S2 says `person` is the intended replacement.
- The sample uses an internal DTD subset with five entities, so it parses without
  `dblp.dtd`. Real files reference the DTD. `oelig` is not in S1 (see Structure).

## Normalization hints for downstream owners (not policy)

- Author order is the `author` element order. Repeated identical author strings occur
  in the sample (W5) as an adversarial case; deduplication policy is hadoop-engineer's
  and entity-resolution-engineer's decision.
- DOI normalization (lower-case, strip `https://doi.org/` and `http://dx.doi.org/`) is
  required for linkage with OpenAlex, Crossref, ORCID, and Semantic Scholar samples,
  which differ in case and prefix.
