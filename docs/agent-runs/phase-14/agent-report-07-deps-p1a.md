# Agent report 07: dependency-updater, 14-P1a (Parquet 1.15.2 in the ledger)

The orchestrator archived this from the agent's final report on 2026-11-07. It is condensed. The OSV check below was added by the orchestrator.

**STATUS:** COMPLETE. Code review is pending.

## Change
- `project/Versions.scala`: `val parquet = "1.15.2"`, with a comment citing phase-14 D-02 item 1 and D-03 item 2 and the alignment with Spark 4.0.0. Nothing else changed.
- `sbt -batch verifyBuildPins core/compile`: EXIT=0 ("19 dependencies pinned from the ledger"). The entry, not yet referenced by the build, was accepted.
- The agent waited about 20 minutes for the sbt lock held by 14-S1, and never deleted it.

## Vulnerability review
- The agent could not read any advisory source, so its table was from memory and marked UNVERIFIED.
- **The orchestrator then queried OSV on 2026-11-07** (`api.osv.dev/v1/querybatch`, public package coordinates only):

| Artifact | OSV result |
|---|---|
| parquet-hadoop, -column, -common, -encoding, -format-structures, -jackson 1.15.2 | no advisories |
| commons-pool 1.6, javax.annotation-api 1.3.2 | no advisories |
| hadoop-client-api 3.4.1, hadoop-client-runtime 3.4.1 | no advisories (OSV coordinates only; the libraries shaded inside the runtime jar are not resolved by this query) |
| **snappy-java 1.1.10.7** | **3 advisories, fixed in 1.1.10.9:**<br>• GHSA-gwq9-9ffj-mvrv / CVE-2026-93451, HIGH, heap buffer overflow in `Snappy.uncompress*Array`<br>• GHSA-q233-g92q-qxp6 / CVE-2026-108106, HIGH, unbounded allocation from the declared uncompressed length<br>• GHSA-xqrx-qh46-34m7 / CVE-2026-116590, MODERATE, JVM crash from unchecked ranges<br>All three were published 2026-10-27. |
| **aircompressor 2.0.2** | **GHSA-vx9q-rhv9-3jvg / CVE-2025-67721, HIGH.** Malformed Snappy or LZ4 input can read previous buffer contents. Fixed in 2.0.3. |
| snappy-java 1.1.10.9 and 1.1.10.12, aircompressor 2.0.3, parquet-avro 1.15.2 | no advisories |

- Maven Central has snappy-java up to 1.1.10.12 (metadata updated 2026-10-10) and aircompressor up to 2.0.3.
- **Exposure:** the loaders decompress only Parquet that our own Spark job wrote to our own S3 prefix, so attacker-controlled input is unlikely. The advisories are still HIGH and the fixes are patch releases. They are therefore routed as a security patch of the approved closure: a ledger entry for each (dependency-updater) and a version override in the storage dependencies (build-engineer, 14-P1b).
- parquet-avro is not in the closure.
