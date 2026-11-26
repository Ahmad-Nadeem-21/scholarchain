# entity-resolution

Deterministic, versioned entity resolution (blocking-key definitions, match features, scoring policy,
gold-set evaluation, review-queue generator). Outputs are accepted, rejected, unresolved, conflict.

## Policy notes

- **er-policy-v3** (`rules.duplicateSourceRecord`, reason `duplicate-source-record`): record keys
  (DBLP key, OpenAlex work, S2 paper) of two source records of one work do not conflict when the
  DOI agrees (an arXiv-only agreement never qualifies) and title, year, and authors corroborate.
  The component pass exempts a record-key disagreement only when the members carrying it share a
  DOI and are connected by decided `duplicate-source-record` ACCEPTED pairs or a shared record key.
- **Pinned replay result, no v4 (human decision, Phase 16 change set 2):** the five real M1 DOI
  groups give 18 ACCEPTED / 12 CONFLICT and that is accepted as v3's result. Thresholds must not
  be tuned on those groups: post-hoc tuning of thresholds on evaluation cases is label/evaluation
  leakage into matching logic. See `PolicyV3Spec` test 4.

## Known limitations

- **Bedrock (LLM) adjudication is OFF in the bounded pipeline run (Phase 15 D-01 decision 6).**
  `ErCli.resolver` builds the `Adjudicator` with no model client, adjudication disabled and a zero
  budget, so `ResolveCli` makes no model call. Pairs whose score falls in the LLM band therefore stay
  `unresolved` (reason code `llm-disabled`); they are never guessed. Unresolved rates reported for
  that run are an upper bound on what adjudication could resolve. The adjudication code, strict
  JSON schema (accept/reject/abstain) and cache exist and are unit-tested against a fake client only.
- **`ResolveCli` holds its whole input in memory** (works, profiles, candidates, decisions); there
  is no streaming. Sizing is bounded by the Hadoop `blocking.max-block-size` and
  `pairs.max-team-size` caps; see the Phase 15 er-e1 report for the per-size estimate.
- Data files read from a directory exclude names starting with `.` or `_` and ending in `.crc`,
  at every path component below the given root (`ErIo.dataFiles`).
