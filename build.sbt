// ScholarChain sbt multi-project build. Owner: build-engineer (docs/agents.md).
//
// Version ledger: every dependency, plugin, tool, and base-image version is pinned once in
// project/Versions.scala (owner: dependency-updater after Phase 2). This file only references
// Versions.* names. verifyBuildPins (run by `sbt check`) fails the build when a library or
// override version (any project, any configuration) is not an exact pin or not a ledger value,
// when any *.sbt or project/*.scala file other than the ledger contains a version-shaped string
// literal (the only exception is `ThisBuild / version`), or when build.properties or
// .scalafmt.conf drift.
//
// Environment input surface: this build reads NO environment variables. The sbt launcher and
// the JVM honour their own variables (JAVA_HOME, SBT_OPTS, JAVA_OPTS, JAVA_TOOL_OPTIONS); they
// choose the toolchain but change nothing defined here. dockerLocal runs `docker` from PATH.
// Any new environment input must be documented in this comment before the build reads it.
// No secrets, cloud endpoints, account IDs, bucket names, or deployment steps belong here.
//
// Commands (aliases at the end of this file):
//   sbt fmt           format Scala sources, build.sbt, and project/*.scala
//   sbt check         definition of done: build-file format, source format, version pins,
//                     source coverage (every non-build Scala file must belong to a checked
//                     project), Test/compile, then markTestRun (runs every test that needs no AWS,
//                     including contract tests, and only then writes .claude/.last-test-run)
//   sbt Test/compile  compile main and test sources
//   sbt packageJobs   build the Hadoop, entity-resolution, and Spark job jars (assembly)
//   sbt dockerLocal   build the local services image scholarchain-services:local
//
// Module edges follow CLAUDE.md exactly: core has no internal dependency; hadoop,
// entityResolution, sparkAnalytics, and storage depend on core; rag on core and storage;
// services on core, storage, and rag. Nothing depends on hadoop, sparkAnalytics, or services
// except the test-only crossModuleTests project under tests/.

ThisBuild / organization := "scholarchain"
// The project's own release version (not a dependency version, so not in the ledger).
ThisBuild / version := "0.1.0"
ThisBuild / scalaVersion := Versions.scala3

// ---------------------------------------------------------------- keys

lazy val markTestRun = taskKey[File](
  "Run format and pin checks and every test that needs no AWS; only if all pass, write the marker"
)
lazy val verifyBuildPins = taskKey[Unit](
  "Fail unless every version is an exact pin taken from project/Versions.scala"
)
lazy val verifySourceCoverage = taskKey[Unit](
  "Fail when a watched Scala file is outside every project that sbt check compiles"
)
lazy val verifyServicesAssembly = taskKey[File](
  "Assemble the services jar and fail unless its contents (SDK, merged files, prompts) are right"
)
lazy val dockerBuildLocal = taskKey[Unit](
  "Build the local services image from docker/services/Dockerfile"
)

// ---------------------------------------------------------------- shared settings

// Tests that need live AWS carry this ScalaTest tag name. `sbt check` excludes them.
lazy val requiresAwsTag = "scholarchain.RequiresAws"

lazy val commonSettings = Seq(
  scalacOptions ++= Seq(
    "-deprecation",
    "-feature",
    "-unchecked",
    "-Wunused:all",
    "-java-output-version",
    Versions.javaRelease
  ),
  javacOptions ++= Seq("--release", Versions.javaRelease),
  libraryDependencies += "org.scalatest" %% "scalatest" % Versions.scalatest % Test,
  // Security overrides (phase-14 P1a-2) of parquet-hadoop's transitive snappy-java and
  // aircompressor. dependencyOverrides are per project, so every project that may resolve them
  // (storage, rag, services, crossModuleTests, ...) gets them from here. They only force the
  // version the project resolves itself. Spark and Hadoop provided by EMR at run time are not
  // affected: Provided jars are never packaged, and the cluster brings its own copies.
  dependencyOverrides ++= Seq(
    "org.xerial.snappy" % "snappy-java" % Versions.snappyJava,
    "io.airlift" % "aircompressor" % Versions.aircompressor
  ),
  Test / testOptions += Tests.Argument(TestFrameworks.ScalaTest, "-l", requiresAwsTag, "-oD"),
  publish / skip := true
)

// Java 17+ module opens that Spark and Hadoop need when they run inside forked tests.
lazy val jvmModuleOpens = Seq(
  "--add-opens=java.base/java.lang=ALL-UNNAMED",
  "--add-opens=java.base/java.lang.invoke=ALL-UNNAMED",
  "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
  "--add-opens=java.base/java.io=ALL-UNNAMED",
  "--add-opens=java.base/java.net=ALL-UNNAMED",
  "--add-opens=java.base/java.nio=ALL-UNNAMED",
  "--add-opens=java.base/java.util=ALL-UNNAMED",
  "--add-opens=java.base/java.util.concurrent=ALL-UNNAMED",
  "--add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED",
  "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
  "--add-opens=java.base/sun.nio.cs=ALL-UNNAMED",
  "--add-opens=java.base/sun.security.action=ALL-UNNAMED",
  "--add-opens=java.base/sun.util.calendar=ALL-UNNAMED",
  "-Djdk.reflect.useDirectMethodHandle=false",
  "-Dio.netty.tryReflectionSetAccessible=true"
)

// Heap cap for every forked test JVM (D-03 item 9). Change this one value to tune it. Tests run
// one forked JVM at a time (sbt's default Tags.ForkedTestGroup limit of 1), so the machine sees
// at most this heap plus the sbt JVM at once.
lazy val testJvmMaxHeap = "-Xmx4g"

lazy val forkedTestSettings = Seq(
  Test / fork := true,
  Test / javaOptions ++= testJvmMaxHeap +: jvmModuleOpens
)

// Spark publishes only Scala 2.13 artifacts. Scala 3 links them through
// CrossVersion.for3Use2_13. ScalaTest's scala-xml_3 would then clash with Spark's
// scala-xml_2.13 (conflicting cross-version suffixes), so the _3 copy is excluded and the
// binary-compatible _2.13 copy is used on the test classpath.
lazy val sparkScala3Settings = Seq(
  excludeDependencies += "org.scala-lang.modules" % "scala-xml_3"
)

// Hadoop is consumed only through its Java API (shaded client jars), so no Scala binary
// assumption is involved. The EMR runtime supplies it: Provided.
lazy val hadoopClientApi = "org.apache.hadoop" % "hadoop-client-api" % Versions.hadoop
lazy val hadoopClientRuntime = "org.apache.hadoop" % "hadoop-client-runtime" % Versions.hadoop
lazy val hadoopClient = Seq(hadoopClientApi, hadoopClientRuntime)

// Parquet reader for the storage loaders (phase-14 D-02 item 1, D-03 item 2). Spark writes snappy,
// so zstd-jni is excluded (other codecs are refused). parquet-avro and other modules are not added.
// Unlike the batch jobs, the ECS Fargate runtime supplies no Hadoop, so Hadoop is NOT Provided here:
// hadoop-client-api is compile (parquet's signatures expose Hadoop API types), and the shaded
// hadoop-client-runtime is Runtime.
lazy val parquetHadoop =
  ("org.apache.parquet" % "parquet-hadoop" % Versions.parquet)
    .exclude("com.github.luben", "zstd-jni")

lazy val sparkSql =
  ("org.apache.spark" %% "spark-sql" % Versions.spark).cross(CrossVersion.for3Use2_13)

lazy val slf4jApi = "org.slf4j" % "slf4j-api" % Versions.slf4j

// AWS SDK v2 store clients (D-13 item 2). Used only by the storage project (CLAUDE.md rule 4).
lazy val awsS3 = "software.amazon.awssdk" % "s3" % Versions.awsSdk
lazy val awsDynamoDb = "software.amazon.awssdk" % "dynamodb" % Versions.awsSdk
lazy val awsS3Vectors = "software.amazon.awssdk" % "s3vectors" % Versions.awsSdk
lazy val awsNeptuneData = "software.amazon.awssdk" % "neptunedata" % Versions.awsSdk
lazy val awsBedrockRuntime = "software.amazon.awssdk" % "bedrockruntime" % Versions.awsSdk
// Phase 12 (decisions D-02 item 6): SQS queue port adapter and Secrets Manager adapter, storage only.
lazy val awsSqs = "software.amazon.awssdk" % "sqs" % Versions.awsSdk
lazy val awsSecretsManager = "software.amazon.awssdk" % "secretsmanager" % Versions.awsSdk
lazy val awsApacheClient = "software.amazon.awssdk" % "apache-client" % Versions.awsSdk
lazy val awsSso = "software.amazon.awssdk" % "sso" % Versions.awsSdk
lazy val awsSsoOidc = "software.amazon.awssdk" % "ssooidc" % Versions.awsSdk

// Fat-jar packaging shared by job and service artifacts. Provided dependencies are left out.
// Merge rules (first match wins; anything else keeps the plugin default):
//   module-info.class, META-INF/versions/*/module-info.class -> discard (a fat jar is not a module)
//   META-INF/MANIFEST.MF, INDEX.LIST                          -> discard (assembly writes its own manifest;
//                                                                a merged index would list stale jars)
//   META-INF/*.SF, *.DSA, *.RSA, *.EC                         -> discard (signatures no longer match)
//   META-INF/services/**                                      -> filterDistinctLines (ServiceLoader
//                                                                files from many jars must all survive)
//   **/execution.interceptors (AWS SDK global and per-service)-> filterDistinctLines (same reason)
//   META-INF/io.netty.versions.properties                     -> filterDistinctLines (one entry set per jar)
//   META-INF/[prefix-]LICENSE*, NOTICE*, DEPENDENCIES* (e.g. FastDoubleParser-LICENSE)
//                                                             -> rename (keep every notice, no clash)
//   mime.types                                                -> first (identical copies)
//   reference.conf                                            -> concat (HOCON defaults of every jar)
lazy val packagingSettings = Seq(
  assembly / assemblyJarName := s"scholarchain-${name.value}-${version.value}.jar",
  assembly / assemblyMergeStrategy := {
    val previous = (assembly / assemblyMergeStrategy).value
    val signature = """(?i)meta-inf/[^/]+\.(sf|dsa|rsa|ec)""".r
    val notice = """(?i)meta-inf/(?:[^/]*[-_.])?(?:license|notice|dependencies)[^/]*""".r

    {
      case "module-info.class" => MergeStrategy.discard
      case PathList("META-INF", "versions", _, "module-info.class") => MergeStrategy.discard
      case "META-INF/MANIFEST.MF" | "META-INF/INDEX.LIST" => MergeStrategy.discard
      case signature() => MergeStrategy.discard
      case path if path.startsWith("META-INF/services/") => MergeStrategy.filterDistinctLines
      case path if path.endsWith("/execution.interceptors") => MergeStrategy.filterDistinctLines
      case "META-INF/io.netty.versions.properties" => MergeStrategy.filterDistinctLines
      case notice() => MergeStrategy.rename
      case "mime.types" => MergeStrategy.first
      case "reference.conf" => MergeStrategy.concat
      case other => previous(other)
    }
  }
)

// ---------------------------------------------------------------- modules

lazy val core = (project in file("modules/core"))
  .settings(commonSettings)
  .settings(
    name := "core",
    // The one project-wide JSON library. core owns the wire contracts.
    libraryDependencies += "com.lihaoyi" %% "upickle" % Versions.upickle
  )

lazy val hadoop = (project in file("modules/hadoop"))
  .dependsOn(core)
  .settings(commonSettings, forkedTestSettings, packagingSettings)
  .settings(
    name := "hadoop",
    libraryDependencies ++= hadoopClient.map(_ % Provided)
  )

lazy val entityResolution = (project in file("modules/entity-resolution"))
  .dependsOn(core)
  .settings(commonSettings, packagingSettings)
  .settings(
    name := "entity-resolution"
  )

lazy val sparkAnalytics = (project in file("modules/spark"))
  .dependsOn(core)
  .settings(commonSettings, forkedTestSettings, sparkScala3Settings, packagingSettings)
  .settings(
    name := "spark-analytics",
    libraryDependencies += sparkSql % Provided,
    // The Spark runtime supplies scala-library 2.13; the job jar carries scala3-library only.
    assembly / assemblyExcludedJars := {
      val cp = (assembly / fullClasspath).value
      cp.filter(_.data.getName.startsWith("scala-library-"))
    }
  )

lazy val storage = (project in file("modules/storage"))
  .dependsOn(core)
  .settings(commonSettings, forkedTestSettings)
  .settings(
    name := "storage",
    libraryDependencies ++= Seq(
      slf4jApi,
      awsS3,
      awsDynamoDb,
      awsS3Vectors,
      awsNeptuneData,
      awsBedrockRuntime,
      awsSqs,
      awsSecretsManager,
      // The synchronous HTTP client is needed only when the clients run.
      awsApacheClient % Runtime,
      // SSO profile credential resolution for the laptop mains (sso, ssooidc), runtime only.
      awsSso % Runtime,
      awsSsoOidc % Runtime,
      parquetHadoop,
      hadoopClientApi,
      hadoopClientRuntime % Runtime
    )
  )

lazy val rag = (project in file("modules/rag"))
  .dependsOn(core, storage)
  .settings(commonSettings, forkedTestSettings)
  .settings(
    name := "rag",
    libraryDependencies += slf4jApi,
    // C-10: package prompts/runtime/** and prompts/schemas/** as classpath resources under
    // scholarchain/prompts/{runtime,schemas}/. The repository files stay the single source: they
    // are copied into target/ at build time and no copy is committed. They live in rag so the
    // PromptLibrary classpath loader and its tests see them, and the services jar (which depends
    // on rag) carries them.
    Compile / resourceGenerators += Def.task {
      val root = (ThisBuild / baseDirectory).value
      val out = (Compile / resourceManaged).value
      IO.delete(out / BuildPolicy.promptResourceRoot)
      BuildPolicy.promptResources(root).map { case (resource, source) =>
        val target = out / resource
        IO.copyFile(source, target, preserveLastModified = true)
        target
      }
    }.taskValue
  )

lazy val services = (project in file("modules/services"))
  .dependsOn(core, storage, rag)
  .settings(commonSettings, forkedTestSettings, packagingSettings)
  .settings(
    name := "services",
    libraryDependencies ++= Seq(
      slf4jApi,
      // SSO profile credential resolution (sso, ssooidc), runtime only.
      awsSso % Runtime,
      awsSsoOidc % Runtime,
      // The logging implementation stays in Runtime scope.
      "ch.qos.logback" % "logback-classic" % Versions.logback % Runtime
    ),
    // Opens the built fat jar and fails with a message per problem. Standalone, and run by
    // dockerBuildLocal (so `sbt dockerLocal`). Not part of `check` or `packageJobs`: it needs a
    // full services assembly, which is too slow for the gate.
    verifyServicesAssembly := {
      val log = streams.value.log
      val jar = assembly.value
      val problems = BuildPolicy.servicesJarProblems((ThisBuild / baseDirectory).value, jar)
      problems.foreach(p => log.error(s"verifyServicesAssembly: $p"))
      if (problems.nonEmpty)
        throw new MessageOnlyException(
          s"verifyServicesAssembly: ${problems.size} problem(s) in ${jar.getName}"
        )
      log.info(s"verifyServicesAssembly: ${jar.getName} is as expected")
      jar
    },
    dockerBuildLocal := {
      val log = streams.value.log
      val jar = verifyServicesAssembly.value
      val repo = (ThisBuild / baseDirectory).value
      val context = target.value / "docker-context"
      IO.delete(context)
      IO.createDirectory(context)
      IO.copyFile(jar, context / "app.jar")
      val command = Seq(
        "docker",
        "build",
        "--file",
        (repo / "docker" / "services" / "Dockerfile").getAbsolutePath,
        "--build-arg",
        s"JAVA_RUNTIME_IMAGE=${Versions.javaRuntimeImage}",
        "--tag",
        "scholarchain-services:local",
        context.getAbsolutePath
      )
      log.info(command.mkString(" "))
      val output = scala.sys.process.ProcessLogger(line => log.info(line), line => log.info(line))
      val exit = scala.sys.process.Process(command).!(output)
      if (exit != 0) throw new MessageOnlyException(s"docker build failed with exit code $exit")
    }
  )

// Test-only aggregate owned by test-engineer (tests/**). It may depend on any module, in test
// scope only. tests/end-to-end is intentionally not wired: it needs a live environment. Until
// test-engineer requests wiring, verifySourceCoverage fails `sbt check` on any Scala file there.
lazy val crossModuleTests = (project in file("tests"))
  .dependsOn(
    core % "test->compile",
    hadoop % "test->compile",
    entityResolution % "test->compile",
    sparkAnalytics % "test->compile",
    storage % "test->compile",
    rag % "test->compile",
    services % "test->compile"
  )
  .settings(commonSettings, forkedTestSettings, sparkScala3Settings)
  .settings(
    name := "cross-module-tests",
    Compile / unmanagedSourceDirectories := Nil,
    Compile / unmanagedResourceDirectories := Nil,
    Test / unmanagedSourceDirectories := {
      val base = baseDirectory.value
      Seq(base / "contracts", base / "integration", base / "adversarial")
    },
    Test / unmanagedResourceDirectories := Seq(baseDirectory.value / "resources"),
    libraryDependencies ++= (hadoopClient :+ sparkSql).map(_ % Test)
  )

// ---------------------------------------------------------------- root

lazy val modulesFilter = ScopeFilter(inAggregates(ThisProject, includeRoot = false))
// Every project, in the Zero configuration and every declared configuration (Compile, Test, ...).
lazy val everyScope = ScopeFilter(inAnyProject, inZeroConfiguration || inAnyConfiguration)

lazy val root = (project in file("."))
  .aggregate(
    core,
    hadoop,
    entityResolution,
    sparkAnalytics,
    storage,
    rag,
    services,
    crossModuleTests
  )
  .settings(
    name := "scholarchain",
    publish / skip := true,
    // Root is only an aggregate. It compiles no sources of its own, so a stray ./src/** file is
    // never compiled or tested here; verifySourceCoverage then fails check on it (fail closed).
    Compile / unmanagedSourceDirectories := Nil,
    Compile / unmanagedResourceDirectories := Nil,
    Test / unmanagedSourceDirectories := Nil,
    Test / unmanagedResourceDirectories := Nil,
    // Checks libraryDependencies and dependencyOverrides in every project and configuration,
    // and scans every *.sbt and project/*.scala file (except the ledger) for version literals.
    verifyBuildPins := {
      val log = streams.value.log
      val base = (ThisBuild / baseDirectory).value
      val deps =
        libraryDependencies.all(everyScope).value.flatten.map("libraryDependencies" -> _) ++
          dependencyOverrides.all(everyScope).value.flatten.map("dependencyOverrides" -> _)
      val problems = BuildPolicy.pinProblems(base, deps)
      problems.foreach(p => log.error(p))
      if (problems.nonEmpty)
        throw new MessageOnlyException(s"verifyBuildPins: ${problems.size} problem(s)")
      log.info(s"verifyBuildPins: ${deps.distinct.size} dependencies pinned from the ledger")
    },
    verifySourceCoverage := {
      val log = streams.value.log
      val base = (ThisBuild / baseDirectory).value
      val compiled =
        (Compile / unmanagedSources).all(modulesFilter).value.flatten ++
          (Test / unmanagedSources).all(modulesFilter).value.flatten
      val stray = BuildPolicy.uncompiledSources(base, compiled)
      stray.foreach(p => log.error(s"verifySourceCoverage: $p is not compiled by sbt check"))
      if (stray.nonEmpty)
        throw new MessageOnlyException(
          s"verifySourceCoverage: ${stray.size} Scala file(s) outside every checked project; " +
            "wire them into a project (build-engineer) or move them"
        )
      log.info(s"verifySourceCoverage: all ${compiled.size} Scala/Java sources are checked")
    },
    // Every check below is a task dependency, so all of them run and must succeed before the
    // body writes the marker. A failing test, format check, pin check, or coverage check fails
    // this task and leaves .claude/.last-test-run untouched. Running markTestRun alone cannot
    // skip a check.
    markTestRun := {
      verifyBuildPins.value
      verifySourceCoverage.value
      (Compile / scalafmtSbtCheck).value
      scalafmtCheckAll.all(modulesFilter).value
      (Test / test).all(modulesFilter).value
      val marker = BuildPolicy.writeMarker((ThisBuild / baseDirectory).value)
      streams.value.log.info(s"markTestRun: all checks passed; wrote $marker")
      marker
    }
  )

// ---------------------------------------------------------------- aliases

addCommandAlias("fmt", "; scalafmtSbt; scalafmtAll")
addCommandAlias(
  "check",
  "; scalafmtSbtCheck; scalafmtCheckAll; verifyBuildPins; verifySourceCoverage" +
    "; Test/compile; markTestRun"
)
addCommandAlias(
  "packageJobs",
  "; hadoop/assembly; entityResolution/assembly; sparkAnalytics/assembly"
)
addCommandAlias("dockerLocal", "; services/dockerBuildLocal")
