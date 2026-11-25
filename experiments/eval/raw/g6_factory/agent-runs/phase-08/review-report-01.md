# Phase 8 step 5: code-reviewer report (one pass, D-02 item 1)

Assembled by the orchestrator from the reviewer's read-only report. This is model output, not a human decision.

**Verdict: APPROVE.** 0 critical, 0 major, 0 security, 2 minor, 2 nit. Under D-02 item 1, the minors and nits go to the backlog. There is no re-review.

**Scope.** The uncommitted Phase 8 diff against HEAD `36485a6`:
- core `modelcall`;
- storage `vectors/` and `s3/SummaryTexts.scala`;
- all of `modules/rag/**` and `prompts/schemas/semantic-context-v1.schema.json`;
- the four contract specs.

## Focus items (the human's five)

1. **One renderer: holds.**
   - rag main holds only regex grammars and a golden loader.
   - `SparkSummaryGoldenContractSpec` runs the real `Summaries.run`. For each of the 24 goldens it requires exactly one row and compares text, `textHash` and `summaryId`. The golden-side hash and ID are computed from the golden text, not copied from Spark.
   - It also checks for no extra rows, the 3 `noDocument` entries, that every Spark text parses, and that `FormatVersion` and `SchemaVersion` match.
   - The change rule says the same thing in all three places.
2. **Metrics never from similarity: holds.**
   - `classify` makes an ID semantic if it appears in the semantic list or has a semantic type, so a semantic item placed in the graph list does not count as graph evidence.
   - Undeclared metrics are caught by declaration plus detection (see m2).
   - `CONTEXT_ONLY` is set on every item and on the context, the schema requires it as a `const`, and the prompt rendering puts the JSON between fixed markers.
   - No Phase 8 main code turns a vector hit into an `EvidenceItem`.
3. **Port boundaries: hold.**
   - No new module edge.
   - Core `modelcall` imports only `java.nio`, `java.security` and core types.
   - rag main has no `InMemory*`, no `NoLedgerForTests`, no `ObjectStore` writes, no `software.amazon` and no Spark.
   - The queue has no purge or delete, and its items cannot carry text.
4. **`textRef` resolution: holds.**
   - The port derives `textRef` from the content-addressed key.
   - Text objects are written by conditional put.
   - The loader runs execute, then the text check over every served record, then the pointer advance.
   - The index side gives `IntegrityFailure`.
   - rag fetches only the references it produced and checks each hash a second time.
5. **Smoke-test non-vacuity: holds.**
   - The smoke tests assert exact orders and include negative controls and a built-in SHA-fake probe, and the corpus is grammar-checked.
   - `SemanticRetrievalSpec` goes through the real writer, loader, port and pointer reader.

## Findings (all for the backlog)

| id | sev | file:line | issue | owner |
|---|---|---|---|---|
| m1 | minor | `modules/rag/src/main/scala/scholarchain/rag/embedding/HashingTextEmbedder.scala:31-36` | A test-only fake embedder in rag MAIN, with the default `ModelCallLimits.ForTests`. It is on the services classpath and could be wired in by mistake in Phase 10. The fake detector does not cover it. | rag-engineer (move to test, or fence it); test-engineer (add it to the detector) |
| m2 | minor | `modules/rag/src/main/scala/scholarchain/rag/verify/MetricGuard.scala:179-203` | The detector misses phrasings such as "12 collaborators", "the 3-core", "a team of 6" and "3 steps apart". An undeclared claim worded like that gives `NotAMetricClaim`. Not exploitable in Phase 8 (no claim producer). | rag-engineer (Phase 9: add the phrasings and make metric declaration mandatory in the synthesis schema) |
| n1 | nit | `modules/rag/src/main/scala/scholarchain/rag/semantic/SemanticContext.scala:176-178` | `fromJson` does not refuse a wrong `schemaVersion`, or a `usage` other than `CONTEXT_ONLY`. | rag-engineer |
| n2 | nit | `modules/rag/src/main/scala/scholarchain/rag/verify/MetricGuard.scala:54-56` | COMMUNITY evidence supports KCore and Bridge claims, which is a loose type fit. It is still deterministic evidence. | rag-engineer (Phase 9) |

**Unverified question 1.** Does `ujson.write` escape U+2028 and U+2029? If not, a retrieved text could hold a line that a model reads as the end marker. This is a Phase 9 prompt-rendering hardening item (rag-engineer).

**Unverified question 2.** The phase's foreground `sbt -batch clean check` and the freshness of the marker. The orchestrator checks the marker before reporting the gate.
