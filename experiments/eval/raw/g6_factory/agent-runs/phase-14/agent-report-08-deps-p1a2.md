# Agent report 08: dependency-updater, 14-P1a-2 (snappy-java and aircompressor override pins)

The orchestrator archived this from the agent's final report on 2026-11-07. It is condensed.

**STATUS:** COMPLETE. Code review is pending.

- `project/Versions.scala` gains two pins:
  - `val snappyJava = "1.1.10.12"` (the 1.1.10 line, patch only);
  - `val aircompressor = "2.0.3"` (the 2.0 line, patch only).
  Each has a comment naming the advisories (see report 07) and "override of the parquet-hadoop 1.15.2 transitive version (phase-14 P1a-2)". No other file changed.
- `sbt -batch verifyBuildPins core/compile`: EXIT=0 ("19 dependencies pinned from the ledger"). The count only covers ledger entries the build references, so the two new pins are not in it yet.
- The pins have no effect until 14-P1b adds them to the build as overrides.
