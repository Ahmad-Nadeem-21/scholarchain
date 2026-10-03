package scholarchain.core

import java.nio.file.{Files, Path, Paths}

/** Locates this module's source trees for source-scanning tests, whatever the test working
  * directory is (repository root or `modules/core`).
  */
object CoreSources:
  private val Marker = Paths.get("modules", "core", "src", "test", "scala")

  lazy val repoRoot: Path =
    Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p => Files.isDirectory(p.resolve(Marker)))
      .getOrElse(throw new IllegalStateException("repository root with modules/core not found"))

  lazy val testScala: Path = repoRoot.resolve(Marker)
  lazy val mainScala: Path = repoRoot.resolve("modules/core/src/main/scala")
