package scholarchain.hadoop.testkit

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration

import scholarchain.core.ids.{ContentHash, Digest, RunId}
import scholarchain.core.model.{RunInput, RunManifest, SchemaVersions, SourceType}
import scholarchain.hadoop.common.{JobNames, SettingKeys}

/** Local pipeline configuration over the committed synthetic samples (datasets/samples/).
  *
  * Every threshold, partition count, path, run ID, and snapshot label is passed explicitly here;
  * production code has no defaults. The run ID is the core RunId of a run manifest whose inputs are
  * the sample files with their SHA-256, so identical inputs give the identical run ID.
  */
object PipelineFixture:
  /** Snapshot label for the synthetic samples. Not a dataset snapshot date: the manifest's snapshot
    * dates are PENDING, so no date is invented.
    */
  val Snapshot = "synthetic-sample"

  lazy val repoRoot: Path =
    Iterator.iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p => Files.isRegularFile(p.resolve("datasets/samples/dblp/sample.xml")))
      .getOrElse(throw new IllegalStateException("cannot find datasets/samples from the test cwd"))

  def sample(rel: String): Path = repoRoot.resolve("datasets/samples").resolve(rel)

  /** Input kind → (dataset, sample file). */
  val inputs: Vector[(String, SourceType, String)] = Vector(
    ("dblp-xml", SourceType.Dblp, "dblp/sample.xml"),
    ("openalex-works", SourceType.OpenAlex, "openalex/works.jsonl"),
    ("openalex-authors", SourceType.OpenAlex, "openalex/authors.jsonl"),
    ("crossref-works", SourceType.Crossref, "crossref/works.jsonl"),
    ("orcid-records", SourceType.Orcid, "orcid/records.jsonl"),
    ("s2-papers", SourceType.SemanticScholar, "semantic_scholar/papers.jsonl"),
    ("s2-authors", SourceType.SemanticScholar, "semantic_scholar/authors.jsonl")
  )

  val elements =
    "article,inproceedings,proceedings,book,incollection,phdthesis,mastersthesis,www,data"
  val selected = "article,inproceedings,proceedings,book,incollection,phdthesis,mastersthesis"

  /** Job settings other than run ID, output root, and inputs. */
  def settings(reducers: Int = 2, maxTeam: Int = 50, maxBlock: Int = 50, maxGroup: Int = 50)
      : Map[String, String] =
    Map(
      SettingKeys.IntermediateCodec -> "org.apache.hadoop.io.compress.DefaultCodec",
      SettingKeys.DblpRecordElements -> elements,
      SettingKeys.DblpSelectedTypes -> selected,
      SettingKeys.DblpMaxRecordBytes -> "65536",
      SettingKeys.DblpMaxPrologueBytes -> "65536",
      SettingKeys.MaxTeamSize -> maxTeam.toString,
      SettingKeys.MaxBlockSize -> maxBlock.toString,
      SettingKeys.MaxIdentifierGroupSize -> maxGroup.toString,
      SettingKeys.BlockingFamilies -> families
    ) ++ SourceType.values.filter(_ != SourceType.Scholarchain)
      .map(ds => SettingKeys.snapshot(ds) -> Snapshot) ++
      Vector(
        JobNames.DblpExtract,
        JobNames.SourceNormalize,
        JobNames.IdentifierKeys,
        JobNames.Blocking,
        JobNames.MatchCandidates,
        JobNames.TeamPairs
      ).map(j => SettingKeys.reducers(j) -> reducers.toString)

  /** Every implemented blocking family. */
  val families: String =
    "mention-normalized-name,mention-surname-initial,mention-orcid," +
      "work-normalized-title,work-normalized-title-year,work-doi"

  def sha256(p: Path): String = "sha256:" + Digest.sha256Hex(Files.readAllBytes(p))

  /** Core run ID of a manifest over the given input files and settings. */
  def runId(files: Vector[(SourceType, Path)], settingsMap: Map[String, String]): String =
    val digest = ContentHash.of(settingsMap.toVector.sorted.map((k, v) => s"$k=$v").mkString("\n"))
    RunId.of(RunManifest(
      SchemaVersions.RunManifest,
      "hadoop",
      "working-tree-test",
      digest,
      None,
      files.map((ds, p) =>
        RunInput(ds, Snapshot, repoRoot.relativize(p).toString.replace('\\', '/'), sha256(p))
      ),
      1
    ))

  /** Configuration for the full sample pipeline writing below `outRoot`. */
  def sampleConf(outRoot: Path, extra: Map[String, String] = Map.empty): Configuration =
    val s = settings() ++ extra
    val files = inputs.map((_, ds, rel) => (ds, sample(rel)))
    val conf = LocalHadoop.conf()
    s.foreach((k, v) => conf.set(k, v))
    inputs.foreach((kind, _, rel) => conf.set(SettingKeys.input(kind), sample(rel).toUri.toString))
    conf.set(SettingKeys.RunIdKey, runId(files, s))
    conf.set(SettingKeys.OutputRoot, outRoot.toUri.toString)
    conf

  /** Every file below `dir` (relative path with `/` → bytes), excluding checksum side files. */
  def files(dir: Path): Map[String, Array[Byte]] =
    if !Files.exists(dir) then Map.empty
    else
      Files.walk(dir).iterator().asScala.filter(Files.isRegularFile(_))
        .filterNot(_.getFileName.toString.endsWith(".crc"))
        .map(p => dir.relativize(p).toString.replace('\\', '/') -> Files.readAllBytes(p)).toMap

  /** JSON lines of every `part-*` file below `dir/<sub>` in path order. */
  def lines(dir: Path, sub: String): Vector[String] =
    files(dir.resolve(sub)).toVector.sortBy(_._1)
      .filter(_._1.split('/').last.startsWith("part-"))
      .flatMap((_, b) => new String(b, UTF_8).split("\n").toVector.filter(_.nonEmpty))

  def tempDir(prefix: String): Path =
    val base = repoRoot.resolve("modules/hadoop/target/test-runs")
    Files.createDirectories(base)
    Files.createTempDirectory(base, prefix)
