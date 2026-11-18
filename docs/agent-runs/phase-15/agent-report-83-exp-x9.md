# Agent report 83: experiment-engineer, work order exp-x9 (Phase 15: hash computation, HEAD-blob hash table, LF self-tests, D-16)

The orchestrator archived this final report from the subagent hand-back (condensed). Read-only in the repository; no sbt, AWS or git writes; scratch copies under the session scratchpad (lf2).

Root cause on this side: patch scripts used Python text mode (`open(p, "w", encoding=...)`), which writes CRLF on Windows; future edits write with `newline="\n"` or binary.
1. Hashing: load-tests/query_load.py:84 `raw = path.read_bytes()`, :110 `sha256_bytes(raw)` (:75-76), recorded at :445 as plan_sha256 — working-copy bytes (CRLF D-plan.json dea69c95..., LF bc740252...); experiments/D/manifest.yaml:18 approved_plan_sha256 comment "sha256sum load-tests/plans/D-plan.json" (working-copy bytes); load-tests/tests/test_query_load.py:341-352 use read_text and CR-tolerant regexes (EOL-insensitive); experiments/E/tools/run_e.py:117 and experiments/A/tools/collect_a.py:46-47, :103 hash raw bytes (unaffected); A tests hash bytes they create; the S1 run sheet has no code (uses run-experiment.sh dry-run values, sha256sum of the template, plan.sh checksums); run-experiment.sh:188-199, 405-411 as in agent-report-81. The exp-a manifests and the template are LF on disk.
2. Hash table at HEAD 0d07616:

| Path | HEAD blob sha256 | Working copy sha256 | Working copy |
|---|---|---|---|
| load-tests/plans/D-plan.json | bc740252629812a0ca30e525d1d1ae23daa4383bba6ed036551557e5d2b7feb4 | dea69c957d327dc784a7f1fb1941a6401c116ab54e4b8c88c26765b92c300164 | CRLF |
| experiments/A/manifest.yaml | f6f7328b0c459a41e83f16c6a9e017c7f2be06314fad4ec83828b887dcfea126 | f9aef2fdfd234d10f9ec623f3c006ada73a7e02472f5bfcc3eccab8dfde8c77d | CRLF |
| experiments/C/manifest.yaml | 089f7c9ce58d733849a6ef2929982039ce931f2f0ab07f82a6a031c720d48b27 | 653eeba6de6e3ef7ecbf6acf07ec1d6d703d9095fdf816a0f227c6f23c8ec8fe | CRLF |
| experiments/D/manifest.yaml | 84341cfcbbd9a8f18b7b955a06c373dc89c6d1498104e5c156769456c5eef9b8 | 55eb179133469cfe1a96f88d1849ecdead4517200c05b0e23dd67f6fb514ba45 | CRLF |
| experiments/E/manifest.yaml | 178c6f700157d5e249dba31889c61bc444b78cbb29927491a9c87d2011e0dd96 | 5aeed303e0090423275dbab24b74e250cf67c6700cbb914448f3b4095c9c142a | CRLF |
| experiments/F/manifest.yaml | f634f35100bc786304acd7f4723ab0fb56e795bd5f6b6b79118b7f6802c8c0b4 | same | LF |
| experiments/S2/session.yaml | 73ca7c8f098d2e26cf8b0efae7a470da4fbbe5d1884f2cbfcc8889d968cf0a4d | e6af03884595ce2ad561276b230ee7c649ffcc2281a0e14fe75b17064b8d2eef | CRLF |
| experiments/S1/run-sheet.md | 1a220bdb50f4942a61adb32e23707730c6a2030324c4806af4b892f438b5b593 | 9018fe9e483e96190874541ead58c7c4cb50dc9f5ad337b842091b6643729d78 | CRLF |
| experiments/exp-a-emr/exp-a-emr.manifest | dc13698a7d1b091891a9e6db24889c9a88b204e5e628bda124252e083733433d | same | LF |
| experiments/exp-a-smoke/exp-a-smoke.manifest | 318b7239820f27bedabde2f59ff7af1c6f8d933109e4ad080ec587e838bc09b1 | same | LF |
| experiments/exp-s2-scaling/exp-s2-scaling.manifest | a368bed93ff0fc444e6ec674f1faf22ae6d3f244fcea7531283573aea235d117 | same | LF |
| experiments/S2/demo-capture-checklist.yaml | 345ef96a0894520f0ca94916fcb1e81a7b6f1f338bccb227b30ff768b61e3c3f | same | LF |
| experiments/A/commands-s1.txt | 96009cfe2db287e655e09836885ed3cc4fc56d38215ce379bd356e034eb27d7c | same | LF |
| load-tests/query_load.py | c7aee4b7ccfb8b011b5d4935814e096abe7042f47e837dc2c130106f8ec5272b | 1f79e587b9e2a96fb3ae85be68d60171be8ee21aaf64ab34b4bb3c71c3ae45dd | CRLF |
| datasets/dataset-manifest.yaml | 05565c36b11892cc51d1534afe7903004dfcb288678d26b548d3c8a347df7542 | same | (eol not checked) |

For all eight CRLF files, stripping CRs gives exactly the HEAD blob (line endings only). Seven more CRLF files outside the table: experiments/A/tools/neighbour_probe.py, experiments/D/tools/analyze_d.py, experiments/common/cw-export-plan.yaml, experiments/common/cw_export_commands.txt, experiments/common/tests/test_analysis_tools.py, load-tests/tests/stub_server.py, load-tests/tests/test_query_load.py.
3. LF self-tests: HEAD blobs written to scratch in binary (34 blobs, 0 with CR); `git archive` not usable (CRLF-converts under the HEAD .gitattributes and core.autocrlf=true: 22 of 33 got CRs). Results, all exit 0: test_query_load.py 20 OK (incl. manifest/plan agreement vs LF manifests); test_analysis_tools.py 3 OK; test_collect_a.py 4 OK; test_emr_phase_cost.py 3 OK; test_neighbour_probe.py 1 OK; test_run_e.py 1 OK; test_score_e.py 3 OK. `query_load.load_plan` on the LF D-plan.json: levels [1, 5, 10], plan_sha256 bc740252..., llm_limits cap 1 and 5 starts/min.
Consequence: after renormalisation the HEAD column is the table to approve; the D manifest's approved_plan_sha256 must use bc740252....
