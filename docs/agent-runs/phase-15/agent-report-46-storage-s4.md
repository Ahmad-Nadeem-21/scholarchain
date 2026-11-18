# Agent report 46: storage-engineer, work order storage-s4 (Phase 15, change set 2 repair: review m3, m6)

The orchestrator archived this final report from the subagent hand-back (condensed).

Results label (M5): FIXTURE. STATUS: BLOCKED-ON. BLOCKED-ON OWNER: human (sbt check / marker only).

m3: `EmbedderMain.recordedRole` (EmbedderMain.scala 245, 254) now records `arn:aws:iam::<acct>:role/scholarchain-<env>-<scope>-embedder-task` (= `${name_prefix}-embedder-task`, infra/terraform/modules/iam/main.tf), derived from account, environment and scope like `VectorLoaderMain.recordedRole`; doc comment fixed. Pin test in EmbedderMainSpec asserts `arn:aws:iam::000000000000:role/scholarchain-dev-bounded-embedder-task` and refusal of a bad account.

m6: `VectorDecision.ofMetadata(md, model, old)` returns MetadataOnly (KeyConflict(fields), Reembed, Unchanged, Rewrite) — the only place the metadata rules live. `VectorDecision.of` (embedder, enqueuer) calls it and turns Rewrite into Reembed when the stored embedding has the wrong size. `S3VectorsRunLoader.classify` now calls `VectorDecision.ofMetadata`, keeping its own error text, so existing loader tests are unchanged. Loader behaviour change: none — the loader's inventory carries metadata only, classifies Rewrite, then finds the wrong-size stored embedding in `resolve` and re-embeds (counted `reembedded`, one embed call); the embedder decides Reembed directly; same outcome (documented in the classify comment). New VectorDecisionParitySpec (7 cases on identical preparation: unchanged; other model version; other run with usable stored embedding; other run with wrong-size stored embedding; other text hash; other entity; unreadable metadata): both refuse conflicts (loader IntegrityFailure, embedder poison), equal embed calls, equal unchanged counts, identical final stored embeddings and metadata for every key.

Commands (output seen by the agent): `sbt -batch -Dsbt.server.forcestart=true "storage/scalafmt" "storage/Test/scalafmt" "storage/test"`: exit 0; Total 1642; Suites 106, aborted 0; succeeded 1642, failed 0 (1635 + 7 parity). `"storage/scalafmtCheckAll" "storage/Test/scalafmtCheck"`: exit 0. Default profile, fakes only.

Files modified (modules/storage/src/.../scholarchain/storage/): vectors/VectorDecision.scala, vectors/S3VectorsRunLoader.scala, cli/EmbedderMain.scala, test cli/EmbedderMainSpec.scala. Created: test vectors/VectorDecisionParitySpec.scala.
Carry-over: the embedder runs as `<prefix>-embedder-task`, not embedding-worker-task; storage-s3 risk 4 (duplicate rules) closed.
