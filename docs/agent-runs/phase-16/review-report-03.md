# Phase 16 change set 2: code-reviewer pass (P16-CS2-R), assembled by the orchestrator

Scope: the uncommitted working tree against HEAD b49b41f (ER v3 and streaming ErIo, the Spark SameDoiWorkMergeSpec, `.gitattributes`, `docs/limitations.md` section 21, `docs/evaluation.md` row 28, the G2 M1 check, the v3 run script, and the gold v2-vs-v3 comparison). The reviewer ran no commands, and GitHub MCP returned 401, so HEAD was not compared.

**Verdict: REQUEST_CHANGES** (BLOCKER 0, MAJOR 2, MINOR 3, NIT 2)

| # | Sev | Owner | Finding |
|---|---|---|---|
| 1 | MAJOR | entity-resolution-engineer | `Resolver.scala:347-348`, `:807-811`: the exemption accepts any agreeing non-record-key authoritative id, including arXiv, not only DOI. Two DBLP records (CoRR `abs-X` and `conf/iclr/X`) that agree only on arXiv, with equal title, year and authors, become ACCEPTED `duplicate-source-record`. That merges a preprint with its version of record. v2 gave CONFLICT. No test covers it. Fix: restrict the rule to DOI (or refuse it when preprint evidence is present), in both the pairwise rule and the component pass, and add tests. |
| 2 | MAJOR | entity-resolution-engineer | `PolicyV3Spec.scala:182` is about 125 columns, and `maxColumn = 100` makes `scalafmtCheckAll` fail. Six ER files have CRLF line endings in the working copy. There is no full `sbt check` evidence. |
| 3 | MINOR | entity-resolution-engineer | `Resolver.scala:805-813`: the component exemption does not check corroboration. Two OpenAlex records that share a DOI, with no decided pair between them, would merge transitively. This depends on whether work-doi blocks can be capped. |
| 4 | MINOR | documentation-engineer | `docs/evaluation.md:198` still says v3 "is not implemented here". |
| 5 | MINOR | experiment-engineer | `run-er-v3-spark.sh:97-99`: the jar check proves only that `er-policy-v3.json` is present. It does not prove the jar is current. |
| 6 | NIT | build-engineer | `.gitattributes:27` is redundant, because line 26 (`**/raw/**`) already covers it. Rule precedence is correct. |
| 7 | NIT | entity-resolution-engineer | The `ExactIdentifiers.scala:242-244` comment is outdated. |

Verified clean: v2 behaviour and config digest are unchanged, and the switch defaults to false. Thresholds come from the policy. Native conflicts still bind. ErIo streaming is byte- and digest-equivalent, with seams that catch whole-file materialization. The fixture has no label leakage. The run script never overwrites and is bounded, with no AWS or model calls. `compare_er_policies.py` exits cleanly without labels.

Open questions: (d) who owns `experiments/gold-set-v2/labels/` (only `modules/entity-resolution/gold/labels/**` is a human carve-out), which goes to factory-engineer; (e) a run script under `experiments/**` written by experiment-engineer, measured against control rule 5.

Other measured facts from the owners' reports: the v3 replay on the 5 real M1 DOI groups gives 18 ACCEPTED / 12 CONFLICT (3 of 5 groups merge; one fails on author overlap 0.943 < 1.0, the other on years 1 apart). The Spark CONFLICT counter-test gives weight 4, not 3, because of the fixture design. One SHA256SUMS entry (`plan.tfplan`) cannot verify from a clone, because `.gitignore` excludes `*.tfplan`.
