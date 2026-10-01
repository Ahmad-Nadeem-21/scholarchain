// sbt plugins for the ScholarChain build. Owner: build-engineer.
//
// Plugin versions live only in the ledger, project/Versions.scala. That file is compiled
// as part of this same meta-build, so this file cannot refer to Versions.* directly.
// ledgerVersion reads the pinned value from the ledger text instead and refuses to load
// the build when the entry is missing, duplicated, or not an exact version.
// The meta-build is loaded with the repository root as the working directory.
def ledgerVersion(key: String): String = {
  val ledger = file("project/Versions.scala")
  val entry = ("""val\s+""" + key + """\s*=\s*"([^"]*)"""").r
  val found = entry.findAllMatchIn(IO.read(ledger)).map(_.group(1)).toList
  val exact = """\d+(\.\d+)*(-[A-Za-z0-9.]+)?"""
  found match {
    case List(v) if v.matches(exact) && !v.toUpperCase.contains("SNAPSHOT") => v
    case _ =>
      val seen = found.mkString(", ")
      sys.error(s"project/Versions.scala needs one exact pin for '$key' (found: $seen)")
  }
}

addSbtPlugin("org.scalameta" % "sbt-scalafmt" % ledgerVersion("sbtScalafmtPlugin"))
addSbtPlugin("com.eed3si9n" % "sbt-assembly" % ledgerVersion("sbtAssemblyPlugin"))

// Built into sbt 1.4+; provides dependencyTree and related inspection tasks. No version.
addDependencyTreePlugin
