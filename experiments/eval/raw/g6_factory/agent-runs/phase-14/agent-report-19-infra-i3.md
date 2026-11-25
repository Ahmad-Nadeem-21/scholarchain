# Agent report 19: infra-engineer, 14-I3 (graph checks in smoke-test.sh for S10)

The orchestrator archived this from the agent's final report on 2026-11-09. It is condensed.

**STATUS:** COMPLETE for the code and the smoke-test fixtures. The full fixture suite had not finished; the orchestrator is re-running it (result below when it arrives).

## Changes (`scripts/smoke-test.sh`, `scripts/tests/run-fixtures.sh` section G2, `scripts/tests/stubs/curl.sh`)
- **New optional checks `graph-node` and `graph-neighbors`:** they run only when `SCHOLARCHAIN_SMOKE_NODE_ID` is set, after the idempotency checks. The existing checks are unchanged. `query-answered` still FAILs on an abstention (fixture `smoke-graph-abstained-still-fails`).
- **Validation (exit 3 before any call):**
  - the node ID must match `^scr:v2:[0-9a-f]{32}$`. The colons are sent as `%3A`;
  - `SCHOLARCHAIN_SMOKE_WINDOW` must be `YYYY-YYYY` with the start year not after the end year;
  - `SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS` must match `^[1-9][0-9]{0,3}$`.
- **`graph-node`:** 200, and the body's `nodeId` equals the requested ID.
- **`graph-neighbors`:**
  - it counts `"edgeId"`, one per neighbour, and requires the count to equal the expected number;
  - it follows `next` cursors (percent-encoded) for at most 5 pages, and FAILs if more remain;
  - the evidence file records status, window, count, pages and neighbour **IDs** only, never names.
- **Bearer key:** handled as before (`curl --config -` on stdin). It is never in argv, output, the stub log or the evidence file.
- `--dry-run` lists both calls (redacted), and the header documents the new checks and variables.

## Gates
- `bash -n`: passes. `shellcheck -S warning`: clean.
- Fixture sections G and G2 (smoke test): **129 PASS, 0 FAIL.**
  - The first run had 2 FAILs, both in the agent's own new fixture patterns (a trailing space; `printf %q` escaping). Both patterns were fixed.
  - The whole suite was at 581 PASS and 0 FAIL when the agent stopped reading it, with no final total.
- G2 coverage:
  - the checks are skipped when the node ID is unset;
  - PASS for both fixture windows (3 neighbours each);
  - a two-page cursor;
  - an endless cursor stops after 5 calls;
  - a count mismatch, 404, 422, a wrong body ID, and neighbours 404 and 422 each exit 5;
  - bad node IDs (5), windows (5) and counts (6) exit 3 with no tool call;
  - dry-run.

## S10 command lines (the human runs them with the SSO profile)
```
AWS_PROFILE=scholarchain SCHOLARCHAIN_SMOKE_QUESTION="Who are the coauthors of Alma Testfixture and which joint publications support that?" SCHOLARCHAIN_SMOKE_NODE_ID=scr:v2:b6536582f8c652cbe9010d0c377fbdc6 SCHOLARCHAIN_SMOKE_WINDOW=2020-2021 SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh --env dev
AWS_PROFILE=scholarchain SCHOLARCHAIN_SMOKE_QUESTION="Who are the coauthors of Alma Testfixture and which joint publications support that?" SCHOLARCHAIN_SMOKE_NODE_ID=scr:v2:b6536582f8c652cbe9010d0c377fbdc6 SCHOLARCHAIN_SMOKE_WINDOW=2022-2023 SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh --env dev
```
Each run exits 5, because `query-answered` fails (D-07 known issue). Read the `::check:: graph-node` and `::check:: graph-neighbors` lines and the evidence file.

## Follow-ups
- **documentation-engineer:** `README.md:133-136` (the S10 usage block) and `:45` (the step table) should mention the optional graph variables and checks.
- **Risks (from the agent):**
  - the neighbour count relies on one `edgeId` per neighbour object;
  - the response shape was taken from `GraphJson` in `GraphRoutes.scala`, and has not been checked against a live server.
