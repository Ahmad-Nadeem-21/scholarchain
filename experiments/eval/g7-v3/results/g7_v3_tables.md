# G7 v3: full `sbt check` (p16cs6), result: GREEN

Supersedes the PENDING field of g7-v2. Log `.ops/sbt-check-p16cs6.log` (955749 bytes, sha256 `d8140cedad58866335a5d3d7e9a88810c61235a738de0d38f33e7d36bb0b2bd9`).

Completion: human statement 16:30:56 local; log's own `Nov 29, 2026, 4:30:56 PM`; file mtime `2026-11-29T16:30:56-06:00`.

| block (log order) | tests run | succeeded | failed | canceled | suites completed | suites aborted |
|---|---|---|---|---|---|---|
| 1 | 517 | 517 | 0 | 0 | 28 | 0 |
| 2 | 172 | 172 | 0 | 1 | 16 | 0 |
| 3 | 172 | 172 | 0 | 0 | 24 | 0 |
| 4 | 233 | 233 | 0 | 0 | 17 | 0 |
| 5 | 144 | 144 | 0 | 0 | 20 | 0 |
| 6 | 1963 | 1963 | 0 | 0 | 92 | 0 |
| 7 | 1835 | 1835 | 0 | 0 | 118 | 0 |
| 8 | 868 | 868 | 0 | 0 | 62 | 0 |
| **total** | **5904** | **5904** | **0** | **1** | **377** | **0** |

- error/FAILED lines in excerpt: 0
- scalafmt check lines: 4
- marker line: `[info] markTestRun: all checks passed; wrote <HOME>\Documents\scholarchain\.claude\.last-test-run`
- final line: `[success] Total time: 4073 s (01:07:53.0), completed Nov 29, 2026, 4:30:56 PM`
- marker status at freeze: FRESH

- Project names are not printed in the summary lines; blocks are numbered in log order (the last six were printed together after 'Run completed in 1 hour, 7 minutes, 36 seconds').
- Block 2 has 1 canceled test (not a failure); canceled, ignored and pending are reported separately.
- The SLF4J 'Failed to load class' line is a logging-binder warning, not a test failure.
