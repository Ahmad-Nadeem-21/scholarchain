# Repair 01: service-engineer, S-1 (D-3 /healthz under overload, D-4 access-log numbers)

The orchestrator archived this from the agent's final report on 2026-11-01. It is a summary, not a verbatim copy. The defects come from `test-report-02-t1.md`.

- **STATUS:** COMPLETE. The full `sbt check` was not run.
- **Files modified:**
  - `HttpModel.scala` (`Route.servedWhenOverloaded`);
  - `ApiServer.scala` (dispatch matches the route first, and on overflow serves only exempt GET routes);
  - `OpsRoutes.scala` (`HealthzRoute` is exempt);
  - `Observability.scala` (`accessLine` writes `status` and `durationMs` as `ujson.Num`);
  - `ShellSpec.scala` (the overload probe moves to `/block`, plus 2 new tests).
  - All five have LF line endings.
- **D-3 design:**
  - On overflow, `/healthz` is answered inline on the server's single dispatcher thread. It does constant work and touches no port. It is bounded because it starts no threads and takes no slot.
  - `/readyz` is deliberately not exempt. A saturated instance reporting not-ready is the right signal to shed traffic.
  - Other routes, and `/healthz` on non-GET methods, still return 503.
- **D-4:** a grep of every numeric field written to ujson found only the access log affected.
- **D-1 defence in depth:** services uses fixed error text only, never copies `StorageError` text, never uses `getMessage`, and passes `abstention.summary` through unchanged.
- **Results:**
  - `services/test`: 133 tests, 0 failed;
  - `services/scalafmtCheck` and `services/Test/scalafmtCheck`: pass;
  - `crossModuleTests/testOnly ServicesResilienceSpec ServicesLogRedactionSpec`: EXIT 0, 16 tests, 0 failed. All four KNOWN DEFECT tests now pass (including the two for rag, R-1). `tests/**` was not edited.
- **Follow-up:** the four tests named "KNOWN DEFECT" now pass. Renaming them is test-engineer's call.
