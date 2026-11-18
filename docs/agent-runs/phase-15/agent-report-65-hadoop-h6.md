# Agent report 65: hadoop-engineer, work order hadoop-h6 (Phase 15: local real-data DTD check)

The orchestrator archived this final report from the subagent hand-back (condensed).

Results label (M5): REAL-DATA (local LocalJobRunner on Windows; elapsed times are smoke indicators only). STATUS: COMPLETE. No production defect; no production code changed.

Created modules/hadoop/src/test/scala/scholarchain/hadoop/dblp/RealDataRun.scala: a manual runner in the test tree (not a test) that builds a conf like the EMR step, calls DblpExtractJob.run under LocalJobRunner, prints counters, elapsed time and sha256 of sorted logical output, writing to modules/hadoop/target/real-data/<tag>. Invoked as `sbt "hadoop/Test/runMain scholarchain.hadoop.dblp.RealDataRun <xml> <dtd|-> <maxsize|-> <tag>"` (forked cwd modules/hadoop). Not yet through scalafmtCheckAll.
Inputs: n10000 dblp-subset.xml sha256 cf9f44e7200731945269767685f260b312eef61d42efab25f21fef37869bff6c (5,859,408 bytes); DTD sha256 2d864498f9eef9298662df11e3874171ff24cd4a21ab5974f1369c90acdb1ef6. Prologue ISO-8859-1, `<!DOCTYPE dblp SYSTEM "dblp-2023-06-28.dtd">`, no internal subset. One sbt session, three runMains, exit 0. Settings: max-record-bytes 1048576, max-prologue-bytes 65536, 2 reducers, other PipelineFixture test settings; run ID run:v1:15b725bbb47a48b6af52dc38fa8151ef (snapshot label from the fixture, not the real snapshot date).

| Counter | split6 (1 MiB, 6 splits derived) | split1 | nodtd (1 split) |
|---|---|---|---|
| INPUT_RECORDS | 10000 | 10000 | 10000 |
| ACCEPTED_RECORDS | 10000 | 10000 | 8945 |
| REJECTED_RECORDS | 0 | 0 | 1055 (all MALFORMED_SYNTAX, e.g. `The entity "uuml" was referenced, but not declared.`) |
| CONFLICT/FLAGGED_RECORDS | 68 | 68 | 66 |
| MENTIONS_WRITTEN | 42032 | 42032 | 37136 |
| DERIVED_ENTITIES_WRITTEN | 76 | 76 | 76 |
| Elapsed, job only (ms) | 23247 | 19195 | 15092 |

split6 = split1 exactly (sorted-line sha256): works 10000 7cb6a52371f3674c0e4d54fa70ac2ce0d9616cc8b1e8e813eb3e379726513c2d; mentions 42032 b99ccf0e0e915607f8ff22279bd37c7961864c1d8cd76a876f20934cd8091f3d; venues 76 3195affd5ce0884364ba9b9e1e6d71d2e8884c3aadff32d42cf9af70a24a8ae6; rejects 0; all counters identical. Flags: 34 IDENTIFIER_CONFLICT, 34 DERIVED_ENTITY_CONFLICT (data conflicts). Entities: 41 distinct names used; DTD lists 66 by grep (68 reported earlier, not reconciled); only `amp` (XML predefined) is undeclared. Rolling DTD vs dblp-2023-06-28.dtd equivalence still UNVERIFIED in general; covered for this subset.
Follow-up (format): `sbt -batch "hadoop/Test/scalafmt" "hadoop/scalafmtCheckAll" "hadoop/Test/compile"` exit 0, three [success], no [error] (first attempt exit 2 on the sbt boot lock, retried). RealDataRun.scala header now states it is a manual REAL-DATA local runner, not a test, writing only under modules/hadoop/target/, with runMain usage. Fail-fast on a missing dtd-path not implemented (pending human decision).

Open issues: the EMR step must pass `-D scholarchain.hadoop.dblp.dtd-path=<DTD URI>`; without it 10.55% of records are rejected and the job still succeeds (proposal: fail the job when the DOCTYPE is SYSTEM-only and dtd-path is empty; not implemented). Guard over-blocks (variable runMain args in a loop; cd-then-sbt with relative args) worked around with literal paths. A concurrent sbt lock resolved on retry.
