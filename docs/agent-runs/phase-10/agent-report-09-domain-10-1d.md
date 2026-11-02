# Agent report 09: domain-engineer, 10-1d (four services config keys)

The orchestrator archived this from the agent's final report on 2026-11-01. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE. The core gates passed; the full `sbt check` is the human's gate.
- **FILES MODIFIED:** `Config.scala`, `ServicesConfig.scala`, `reference-v1.yaml` and `ServicesConfigSpec.scala`. The hashes of two files were taken before a formatter pass.
- **New keys** (the defaults are proposals for the human):

  | Key | Field | Bounds | Default |
  |---|---|---|---|
  | `services.max_request_body_bytes` | `maxRequestBodyBytes` | 1024 to 1048576 | 32768 |
  | `services.max_question_chars` | `maxQuestionChars` | 1 to 100000 | 4000 |
  | `services.session_retention_seconds` | `sessionRetentionSeconds` | 60 to 2592000 (equal to the storage TTL bounds) | 86400 |
  | `services.stale_refresh_min_gap_ms` | `staleRefreshMinGapMs` | 0 to 3600000 | 5000 |

- **Cross-key checks:**
  - question chars must not exceed `runtime.prompt_budget_chars`;
  - 6 × question chars must not exceed body bytes;
  - the stale gap must not exceed the refresh interval.
- **Behaviour change:** every `services.*` integer refusal message now names the env var.
- **Results:** `sbt -batch core/test core/scalafmtCheck core/Test/scalafmtCheck services/Test/compile` exited 0. core has 466 tests, 0 failed. The legacy pin and batch digest invariance still pass. The files have LF endings.
- **Guard refusals:** the guard refused a Python heredoc (a secret-read false positive) and a `for` loop that wrote to `$f`. Neither was retried; the agent used the Edit tool instead.
- **Risk:** the question limit drops from 12000 (derived from the prompt budget) to 4000 by default. That is an API behaviour change, and the human decides it.
