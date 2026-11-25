# Review report 06: code-reviewer, 14-R6 (Cloud Map `ignore_changes` fallback, D-14)

The orchestrator archived this from the reviewer's final report on 2026-11-10. It is condensed.

**Verdict: APPROVE.** Critical 0, major 0, minor 0, nit 2.

## Answers to the checks
1. **Scope of the ignore list:** `modules/ecs/main.tf:91-93` ignores only `health_check_custom_config`. Drift in `name`, `dns_config` (namespace, routing, records) and tags still plans. The empty block is valid.
2. **The rest of the module** shows nothing changed. `service_registries` (`:177-179`) still references the service ARN. The orchestrator's `git diff` had already confirmed that the only hunk is this block and its comment (report 25).
3. **The test:** it asserts that the block is present (`tftest:181`) and keeps the A record and MULTIVALUE check (`:186`). It honestly states that `ignore_changes` cannot be asserted. The dashboard run is unchanged from the I7 version R5 approved.
4. **ECS registration and health status:** the live service is never modified, and a re-created service gets the empty block's create-time behaviour. No replacement means no `ResourceInUse`. The comment is accurate.

## Findings (backlog, infra-engineer)
- **nit:** rename the run `cloud_map_api_service_declares_failure_threshold_one` (`tftest:151`), which no longer asserts a threshold.
- **nit:** `tftest:180`: describe the plan evidence precisely ("no change or replacement for `aws_service_discovery_service.api`") and cite the re-plan checksum.

## Open questions
- **Q1 (optional, read-only):** was the live Cloud Map service created with `HealthCheckCustomConfig`? If not, ECS cannot report task health to Cloud Map, and DNS returns every registered IP. This does not block: desired count is 0 today, and MULTIVALUE A records still resolve.
- **Q2 (the gate):** the human's re-plan must show no change for `module.stack.module.ecs.aws_service_discovery_service.api`. Archive that plan as the D-14 evidence.
