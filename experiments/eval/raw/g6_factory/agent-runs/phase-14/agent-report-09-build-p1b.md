# Agent report 09: build-engineer, 14-P1b (parquet-hadoop 1.15.2 wiring, overrides, assembly, footprint)

The orchestrator archived this from the agent's final report on 2026-11-07. It is condensed.

**STATUS:** COMPLETE. The full `sbt check` was not run, per the phase rule.

## Changes
- **`build.sbt`:**
  - `commonSettings` gets `dependencyOverrides` for snappy-java (`Versions.snappyJava`) and aircompressor (`Versions.aircompressor`), applied to every project;
  - `hadoopClient` is split into `hadoopClientApi` and `hadoopClientRuntime`. The `hadoop` Provided wiring and the `crossModuleTests` Test wiring are unchanged;
  - new `parquetHadoop`, which excludes zstd-jni;
  - `storage` gets `parquetHadoop`, `hadoopClientApi` (compile, because Parquet's public signatures expose Hadoop types) and `hadoopClientRuntime % Runtime`;
  - the `notice` merge regex now also matches prefixed licence files such as `META-INF/FastDoubleParser-LICENSE`, which clashed between parquet-jackson and the AWS SDK.
- **`project/BuildPolicy.scala`** (owned by build-engineer, not named in the work order):
  - `verifyServicesAssembly` used to forbid every `org/apache/hadoop/` entry. It now forbids only `org/apache/spark/`.
  - It requires `ParquetFileReader`, Hadoop `FileSystem`, snappy-java, and `LocalFileSystem` in the merged `META-INF/services/org.apache.hadoop.fs.FileSystem`.
  - It rejects `com/github/luben/zstd/` and `org/apache/parquet/avro/`.
  - **For review:** this widens the services jar contract.
- No new edge between modules.

## Footprint (D-03 item 2: required before merge)
| | Bytes |
|---|---|
| Services fat jar before | 45,871,161 (43.7 MiB) |
| Services fat jar after | 108,764,198 (103.7 MiB) |
| **Change** | **+62.9 MB** |

New on `services/Runtime/fullClasspath`: 13 jars totalling 61,452,247 bytes (68 jars before, 81 after).

| Artifact | Version | Bytes |
|---|---|---|
| hadoop-client-runtime | 3.4.1 | 30,413,579 |
| hadoop-client-api | 3.4.1 | 19,631,854 |
| parquet-column | 1.15.2 | 3,231,753 |
| snappy-java | 1.1.10.12 | 2,448,671 |
| parquet-jackson | 1.15.2 | 2,389,994 |
| parquet-hadoop | 1.15.2 | 1,182,337 |
| parquet-encoding | 1.15.2 | 849,404 |
| parquet-format-structures | 1.15.2 | 767,181 |
| aircompressor | 2.0.3 | 255,256 |
| parquet-common | 1.15.2 | 124,577 |
| commons-pool | 1.6 | 111,119 |
| javax.annotation-api | 1.3.2 | 26,586 |
| jsr305 | 3.0.2 | 19,936 |

**Resolved versions:**
- Services runtime: snappy-java 1.1.10.12, aircompressor 2.0.3, slf4j-api 2.0.17; no zstd-jni and no avro.
- `crossModuleTests`: Parquet 1.15.2 with no eviction conflict against Spark.
- The `crossModuleTests` and `sparkAnalytics` test classpaths still carry zstd-jni and avro through Spark itself, in test scope only.

## Gates
- `verifyBuildPins`: OK ("24 dependencies pinned from the ledger").
- `Test/compile` passes for storage, services, crossModuleTests and sparkAnalytics.
- `services/assembly` builds, and `verifyServicesAssembly` passes. The first attempt of each failed and was fixed by the regex and policy changes above. `scalafmtSbtCheck` passes.
- `storage/test`: 1472 passed, 0 failed. `crossModuleTests/testOnly scholarchain.tests.contracts.*`: 226 passed, 0 failed.

**Orchestrator check:**
- `git status` shows `build.sbt` and `project/BuildPolicy.scala`. `project/Versions.scala` was already modified by P1a and P1a-2.
- The sbt lock is released.
- The loader adversarial suite (`tests/adversarial/.../LoaderMainsAdversarialSpec.scala:648-726`) pins exit 8 through test rigs. P1c and P1d check whether those pins still hold once a production reader exists.
