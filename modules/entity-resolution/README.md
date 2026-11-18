# entity-resolution

Deterministic, versioned entity resolution (blocking-key definitions, match features, scoring policy,
gold-set evaluation, review-queue generator). Outputs are accepted, rejected, unresolved, conflict.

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
