# Phase 16 change set 2: code-reviewer pass on the review-03 repair (P16-CS2-R2), assembled by the orchestrator

Scope: the working tree against HEAD b49b41f, focused on the repair of review-03. The reviewer ran no commands.

**Verdict: APPROVE** (critical 0, major 0, minor 0, nit 3). The verdict covers code review only. Phase acceptance still needs a full `sbt check` and a fresh marker.

Status of the review-03 findings:
- **F1 closed.** The exemption is DOI-only, in both the pairwise rule (`Resolver.scala:343-352`) and the component pass (`:814-817`). Tests 4b-1 and 4b-2 cover the CoRR-vs-conference case.
- **F2 closed in code.** Line 182 is wrapped, and no CR remains under `modules/entity-resolution`. The `sbt check` evidence is still open.
- **F3 closed.** The component exemption now requires a connection through decided duplicate-source-record edges or a shared record key (`:777-782`, `:817`). Test 4c covers it.
  - The reviewer judged the chain connectivity acceptable. Under the shipped v3 thresholds (1.0, 1.0, equal year), corroboration is transitive.
- **F4 closed.** `docs/evaluation.md:198-201` is updated. The `--policy er-policy-v3` selector was verified in `ErCli.scala:46-52` and `MatchPolicy.scala:297-301`.
- **F5 closed.** `run-er-v3-spark.sh:99-118` checks that the jar is current. Residual weakness: the mtime check sends `find` errors to /dev/null.
- **F6 and F7 closed.**

Other checks:
- `scripts/verify-raw-evidence.sh`: verified. `EXPECTED-UNVERIFIABLE` parsing matches the `SHA256SUMS:36` entry. An expected entry that is present but wrong still FAILS. The script deletes only its own mktemp dir.
- The 1 canceled ER test is pre-existing: `NoLabelLeakageSpec.scala:240`, symlink creation on Windows.
- A-5 is a pure narrowing and is consistent across `docs/agents.md` and the two agent files.
- The leakage rationale is recorded in `PolicyV3Spec.scala:154-162`, the ER `README.md:13-16`, and `docs/evaluation.md:201`.

Nits, all owned by entity-resolution-engineer and optional this phase:
- **N1.** The `Resolver.scala:81-83` doc says "non-record-key identifier" where the code requires a DOI.
- **N2.** The `MatchPolicy.scala:95-101` Scaladoc is ambiguous, and a sentence at line 101 is unfinished.
- **N3.** The transitivity assumption behind the connectivity exemption is not documented at `Resolver.scala:810-817` or in the README.

Observation (documentation-engineer, optional): the `docs/evaluation.md:197` citation `Resolver.scala:777-838` covers only part of `enforceComponents`, which is now at `:764-891`.

Open: review-03 question (e), whether a run script under `experiments/**` is compatible with control rule 5. That stays with the human.
