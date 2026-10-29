// ScholarChain dependency version ledger: the single place where versions are pinned.
//
// Ownership: dependency-updater (explicit carve-out from build-engineer's project/*).
// build-engineer created this file once in Phase 2 and handed it off. build.sbt and
// project/plugins.sbt only reference these names; they never repeat a version.
//
// Rules for every entry:
//   - plain `val name = "x.y.z"` String constants, one per line (project/plugins.sbt
//     reads plugin entries from this text, and verifyBuildPins reflects over them);
//   - exact pins only: no SNAPSHOT, latest, ranges, or dynamic versions;
//   - sbtRelease must equal sbt.version in project/build.properties, and scalafmt must
//     equal version in .scalafmt.conf (both checked by verifyBuildPins in sbt check).
// This file is compiled by the sbt meta-build, so it must stay Scala 2.12 syntax.
object Versions {

  // Toolchain
  val sbtRelease = "1.10.11"
  val scala3 = "3.3.6"
  val scalafmt = "3.9.4"
  // Bytecode target for javac and scalac, and the Java major of the runtime image.
  val javaRelease = "17"

  // sbt plugins
  val sbtScalafmtPlugin = "2.5.4"
  val sbtAssemblyPlugin = "2.3.1"

  // Libraries
  val upickle = "4.1.0"
  val scalatest = "3.2.19"
  val slf4j = "2.0.17"
  val logback = "1.5.18"
  val hadoop = "3.4.1"
  val spark = "4.0.0"
  // AWS SDK for Java v2 (s3, dynamodb, s3vectors, neptunedata, apache-client). New dependency
  // approved in D-13 item 2; Maven Central release 2026-09-29 20:54.
  val awsSdk = "2.55.8"

  // Container runtime base image (passed to docker/services/Dockerfile by dockerLocal).
  val javaRuntimeImage = "eclipse-temurin:17.0.16_8-jre-noble"
}
