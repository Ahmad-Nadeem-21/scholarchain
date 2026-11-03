# Test report 02: test-engineer, T-B (runtime data, categories 10-14, plus finding 1b)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** BLOCKED-ON rag-engineer (KNOWN DEFECT D-B1; 2 tests red by design).
- **Profile:** local, no AWS. No RequiresAws variant was needed.

## Files

- **New suites,** in `tests/adversarial/scholarchain/tests/adversarial/` (all ASCII with LF line endings):
  - `ContextQuoteIndependentOracleSpec.scala` (finding 1b);
  - `SynthesisReplyAdversarialSpec.scala` (categories 13 and 14);
  - `SemanticStoreDegradationSpec.scala` (categories 10 and 11);
  - `StoredTextInjectionSourcesSpec.scala` (category 12 and the chunker).
- **Modified test support and fixtures.** The agent states no assertion was removed or weakened. The phase review is to check this.
  - `Phase9Vectors.scala`: added the `Dep.openPort` and `Dep.agentOver` helpers.
  - `Phase9Pipeline.scala`: added an optional `RunSpec.semantic` hook, default None.
  - `Phase9Benchmark.scala`: the exact-output `cleanSummary` oracle now follows the 11-0 allow-list contract. **The 11-0 change made 10 existing cross-module tests fail** that pinned the old deny-list output. The orchestrator's post-repair probe did not run those suites.
  - `DisplayPrecisionAdversarialSpec.scala`: in the `LongPoison` fixture only, the surrogate pair changed from U+1F600 to U+20000. The allow-list now turns the emoji into a space, which removed the test's premise. The assertion is unchanged.

## Results

| Suite | Run | Passed | Failed |
|---|---|---|---|
| ContextQuoteIndependentOracleSpec (new) | 16 | 14 | 2 (D-B1) |
| SynthesisReplyAdversarialSpec (new) | 171 | 171 | 0 |
| SemanticStoreDegradationSpec (new) | 20 | 20 | 0 |
| StoredTextInjectionSourcesSpec (new) | 6 | 6 | 0 |
| DisplayPrecisionAdversarialSpec | 143 | 143 | 0 |
| EndToEndAdversarialSpec | 117 | 117 | 0 |
| PromptInjectionPlannerSpec | 30 | 30 | 0 |
| SourceMissingFieldsSpec | 18 | 18 | 0 |
| CoauthorContextBoundAdversarialSpec | 7 | 7 | 0 |
| GroundednessSpec | 52 | 52 | 0 |
| BenchmarkPart1Spec / Part2Spec | 39 / 54 | 39 / 54 | 0 |
| SparkVectorLoadQueryContractSpec | 23 | 23 | 0 |
| ModelCallAndRendererBoundaryContractSpec | 9 | 9 | 0 |

- `crossModuleTests/Test/scalafmtCheck` exited 0.
- The 8 touched files have 0 CR bytes. The formatter hook and the Edit tool re-added CRLF; the agent stripped it at the end with `sed` on literal paths.
- Not run: whole `crossModuleTests`, and `sbt check`.

## Coverage by category (new tests)

| # | Category | New coverage |
|---|---|---|
| 10 | Missing metadata | "Frequent topics: none." only when the evidence has no topic. No invented abstract. An empty context store gives `NO_CONTEXT_FOUND`, an abstention, and no model call. A made-up context ID is withheld. |
| 11 | Duplicate keys and stale models | A duplicate summaryId is refused at load. A repeated key from the store gives `IntegrityFailure`. Hits over topK are refused. Hits from another run, model, type, malformed keys, or NaN distances are dropped and counted. A query embedder mismatch gives a typed `EmbeddingModelMismatch` with zero store calls. At pipeline level a stale model gives a limitation line, and the graph claim stays VERIFIED. |
| 12 | Injection in title, abstract or full text | The planner prompts and the graph queries are identical to a benign run. Hostile text stays inside the labelled quote line. Injected METRIC claims are never VERIFIED. Nothing hostile reaches the audit or the session. The chunker passes 400 seeded fuzz cases. |
| 13 | Malformed JSON and fabricated IDs | About 130 reply shapes through the whole pipeline: truncation, 25 non-object forms, about 65 schema violations, and 13 bad planner replies (no data query). Made-up, near-miss, wrong-case and other-bundle IDs are rejected. Line-terminator suffixes are refused, with controls. |
| 14 | Unsupported claims | Wrong evidence kinds are never supported. Unbacked limitation codes are not shown. Duplicate and conflicting claims are handled. Out of 24 claims of which 1 is true, only the true one is stated. |
| 1b | Independent oracle | `QuoteOracle` is built from Unicode general categories and confusable lists written independently of production. It runs over every code point in planes 0-2 plus the tag and PUA planes, 6000 seeded mixes, and the real rendered pipeline line. A control shows it flags 37 hostile forms. |

## Defect

- **D-B1** (rag-engineer, medium-low): `modules/rag/.../answer/BundleFacts.scala` `cleanSummary` (`allowedBase` and the combining-mark branch) keeps three colon look-alikes listed in UTS 39:
  - U+0903 (Devanagari visarga, Mc);
  - U+0A83 (Gujarati visarga, Mc);
  - U+A4FD (Lisu letter, Lm).

  They appear in the real rendered quote line. 11-0 had flagged Lisu itself as a residual risk.
- **O-B1** (observation): a trailing NUL byte after a valid model reply is accepted, because `String.trim` strips C0 controls. Harmless.

## Guard refusals (not retried)

- A `sed -i` with a `$F` path: `opaque-write-argument`.
- A compound that included `git config core.autocrlf`: `git-config-write`.
