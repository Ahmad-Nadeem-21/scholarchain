# Agent report 04: build-engineer, 10-0b assembly rules (Q-c), prompts as resources (C-10)

The orchestrator archived this from the agent's final report on 2026-11-01. It is a summary, not a verbatim copy.

- **STATUS:** BLOCKED-ON human (the full `sbt check` gate). The agent verified its work in a scratch copy (`git archive HEAD` plus its two build files), because storage did not compile in the live tree at the time.
- **FILES MODIFIED:**
  - `build.sbt` (sha256 `444de2a2…`)
  - `project/BuildPolicy.scala` (sha256 `3c52940d…`)
  - No dependency was added. `Versions.scala` is untouched. Both files have 0 CR bytes.
- **Scratch-copy runs:**
  - `sbt -batch scalafmtSbtCheck verifyBuildPins services/verifyServicesAssembly` returned EXIT 0 ("17 dependencies pinned"; "scholarchain-services-0.1.0.jar is as expected").
  - `sbt -batch packageJobs` returned EXIT 0.
- **Live-tree runs:**
  - `show services/Runtime/fullClasspath` lists `apache-client-2.55.8.jar`, and `verifyBuildPins` passes.
  - The live assembly run failed in storage `QuerySession.scala:254` (E081) and `:392` (E008). Both lines are storage-engineer's in-progress code.
- **Merge rules (first match wins):**
  - discard: module-info, `MANIFEST.MF`, `INDEX.LIST`, and the signature files;
  - filterDistinctLines: `META-INF/services/**`, `**/execution.interceptors` (none in SDK 2.55.8, so this rule only guards future versions) and `io.netty.versions.properties`;
  - rename: license, notice and dependencies files;
  - first: `mime.types`;
  - concat: `reference.conf`;
  - everything else keeps the plugin default.
  - The job jars are unchanged in practice, because none of them carries the SDK.
- **Jar check:**

  | Jar | Size | SDK entries | Hadoop | Spark | module-info |
  |---|---|---|---|---|---|
  | hadoop | 11.2 MB | 0 | 0 | 0 | 0 |
  | entity-resolution | 11.5 MB | 0 | 0 | 0 | 0 |
  | spark-analytics | 4.7 MB | 0 | 0 | 0 | 0 |
  | services | 42.2 MB | 9232 | 0 | 0 | 0 |

  The services jar contains `ApacheHttpClient.class`.
- **C-10:**
  - A `rag` resource generator copies `prompts/runtime/*` and `prompts/schemas/*` into `scholarchain/prompts/{runtime,schemas}/`. The services jar picks them up through its dependency on rag (16 entries).
  - The manifest is at `scholarchain/prompts/runtime/manifest.json`.
  - No copies are committed.
- **`services/verifyServicesAssembly`:** checks that apache-client is present, that the `SdkHttpService` service file lists Apache, that no service file has duplicate lines, that the prompt files are byte-identical, that no Hadoop or Spark classes are bundled, and that there is no module-info or signature file. It is wired into `dockerLocal`, not `check`, because it needs a full assembly.
- **Follow-ups:**
  - Rerun `services/verifyServicesAssembly packageJobs` in the live tree once storage compiles.
  - rag-engineer 10-0r adds the `PromptLibrary` classpath loader, using the paths above.
