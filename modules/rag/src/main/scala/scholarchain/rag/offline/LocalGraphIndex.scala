package scholarchain.rag.offline

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.collection.mutable
import scala.util.control.NonFatal

import scholarchain.storage.manifest.ManifestTable
import scholarchain.storage.s3.{LocalDirObjectStore, S3Location}
import scholarchain.storage.tables.ParquetGraphRowSource

/** The deterministic graph facts of ONE local Spark run, held in memory: who authored which work,
  * which works carry which topic or venue, the coauthor counts per window, and the community of a
  * researcher per window. Every number a lookup returns is a count over these tables; nothing is
  * estimated and no model is involved. Rows come from the run's Parquet tables through storage's
  * table reader over a read-only local directory.
  *
  * Windows are the Spark window keys (`2015-2023`). A coauthor pair appears once per window row;
  * counts of the same pair and window are summed and the pair is visible from both sides.
  *
  * Accepted local adapters (package `scholarchain.rag.offline`). This class uses three classes of
  * the `storage` module that are not ports: `LocalDirObjectStore` (a read-only object store over a
  * local directory), `ParquetGraphRowSource` (reads the run's Parquet tables through that store)
  * and `ManifestTable` (a manifest table record). They are non-AWS adapters: they read local files
  * only and make no network call and no AWS call. Using them is a human-accepted exception to the
  * rule that `rag` uses `storage` ports only, granted for offline evaluation (human decision on
  * review-08, 2026-11-27). The exception covers exactly these classes; any AWS, SDK, `storage.aws`
  * or `storage.modelcall` adapter stays forbidden (see OfflineModesAndSpendSpec).
  */
final class LocalGraphIndex private (
    val runId: String,
    workYear: Map[String, Int],
    worksOfResearcher: Map[String, Vector[String]],
    authorsOfWork: Map[String, Vector[String]],
    topicWorks: Map[String, Set[String]],
    venueWorks: Map[String, Set[String]],
    coauthors: Map[String, Map[String, Vector[(String, Long)]]],
    community: Map[(String, String), String],
    known: Set[String]
):
  /** Coauthors of `researcher` in `window`, most joint publications first, then by ID. */
  def coauthorsOf(researcher: String, window: String): Vector[(String, Long)] =
    coauthors.getOrElse(window, Map.empty).getOrElse(researcher, Vector.empty)

  def communityOf(researcher: String, window: String): Option[String] =
    community.get((researcher, window))

  def worksOfTopic(topic: String): Set[String] = topicWorks.getOrElse(topic, Set.empty)

  def worksOfVenue(venue: String): Set[String] = venueWorks.getOrElse(venue, Set.empty)

  /** Researchers with at least one of `works` published in `window`, with how many of them, most
    * first, then by ID.
    */
  def researchersByWorks(works: Set[String], window: String): Vector[(String, Int)] =
    window.split("-") match
      case Array(a, b) =>
        val (lo, hi) = (a.toInt, b.toInt)
        val counts = mutable.Map.empty[String, Int]
        works.foreach { w =>
          if workYear.get(w).exists(y => y >= lo && y <= hi) then
            authorsOfWork.getOrElse(w, Vector.empty).foreach(r =>
              counts.update(r, counts.getOrElse(r, 0) + 1)
            )
        }
        counts.toVector.sortBy((r, n) => (-n, r))
      case _ => Vector.empty

  def knowsResearcher(researcher: String): Boolean =
    known.contains(researcher)

  /** Row counts for the dry-run report. */
  def sizes: Map[String, Int] = Map(
    "works" -> workYear.size,
    "authoredResearchers" -> worksOfResearcher.size,
    "topics" -> topicWorks.size,
    "venues" -> venueWorks.size,
    "coauthorWindows" -> coauthors.size,
    "communityAssignments" -> community.size
  )

object LocalGraphIndex:
  private val VirtualBucket = "local-graph-run"
  private val VirtualPrefix = "graph-run"
  private val ManifestPath = "load-manifests/neptune.json"

  private val Needed =
    Vector(
      "nodes/works",
      "edges/authored",
      "edges/has_topic",
      "edges/published_in",
      "edges/coauthor",
      "metrics/researcher"
    )

  /** Builds an index from plain rows (tests and small fixtures). */
  def fromRows(
      runId: String,
      works: Vector[(String, Int)],
      authored: Vector[(String, String)],
      hasTopic: Vector[(String, String)],
      publishedIn: Vector[(String, String)],
      coauthor: Vector[(String, String, String, Long)],
      communities: Vector[(String, String, String)]
  ): LocalGraphIndex =
    val builder = new Builder(runId)
    works.foreach((w, y) => builder.work(w, y))
    authored.foreach((r, w) => builder.authored(r, w))
    hasTopic.foreach((w, t) => builder.hasTopic(w, t))
    publishedIn.foreach((w, v) => builder.publishedIn(w, v))
    coauthor.foreach((a, b, window, n) => builder.coauthor(a, b, window, n))
    communities.foreach((r, window, c) => builder.community(r, window, c))
    builder.result()

  /** Reads the tables of the run directory named by the run's own `neptune.json` manifest (its
    * table paths and row counts are checked by the reader). Read-only; no AWS client is built.
    */
  def load(runDir: Path): Either[String, LocalGraphIndex] =
    try
      val manifestFile = runDir.resolve(ManifestPath)
      if !Files.isRegularFile(manifestFile) then
        Left(s"$ManifestPath is missing in the run directory")
      else
        ujson.read(new String(Files.readAllBytes(manifestFile), UTF_8)) match
          case m: ujson.Obj =>
            val runId = m.value.get("runId") match
              case Some(ujson.Str(s)) if s.nonEmpty => Right(s)
              case _ => Left("the manifest has no runId")
            runId.flatMap(id => read(runDir, id, tablesOf(m)))
          case _ => Left("the manifest is not a JSON object")
    catch case NonFatal(e) => Left(s"cannot read the graph run (${e.getClass.getSimpleName})")

  private def tablesOf(m: ujson.Obj): Map[String, ManifestTable] =
    m.value.get("tables") match
      case Some(ujson.Arr(items)) =>
        items.toVector.collect { case t: ujson.Obj =>
          def s(k: String) = t.value.get(k).collect { case ujson.Str(v) => v }
          val parts = t.value.get("partitionColumns") match
            case Some(ujson.Arr(p)) => p.toVector.collect { case ujson.Str(v) => v }
            case _ => Vector.empty
          ManifestTable(
            s("name").getOrElse(""),
            s("path").getOrElse(""),
            t.value.get("rowCount").collect { case ujson.Num(n) => n.toLong }.getOrElse(-1L),
            parts,
            s("schemaVersion").getOrElse(""),
            s("role").getOrElse(""),
            s("label"),
            s("idColumn"),
            s("fromColumn"),
            s("toColumn")
          )
        }.map(t => t.name -> t).toMap
      case _ => Map.empty

  private def read(
      runDir: Path,
      runId: String,
      tables: Map[String, ManifestTable]
  ): Either[String, LocalGraphIndex] =
    val store = new LocalDirObjectStore(runDir, VirtualBucket, VirtualPrefix)
    val source = new ParquetGraphRowSource(store)
    val root = S3Location(VirtualBucket, VirtualPrefix)
    val b = new Builder(runId)

    def scan(name: String)(f: ujson.Obj => Unit): Either[String, Unit] =
      tables.get(name) match
        case None => Left(s"the manifest lists no table $name")
        case Some(t) =>
          try
            source.foreachChunk(root, t)(chunk =>
              chunk.foreach(f)
              Right(())
            ).left.map(e => s"table $name: ${e.message}").map(_ => ())
          catch
            case e: RowShape => Left(s"table $name: ${e.getMessage}")
            case NonFatal(e) => Left(s"table $name: ${e.getClass.getSimpleName}")

    val steps: Vector[() => Either[String, Unit]] = Vector(
      () => scan("nodes/works")(o => b.work(str(o, "canonicalWorkId"), int(o, "year"))),
      () => scan("edges/authored")(o => b.authored(str(o, "fromId"), str(o, "toId"))),
      () => scan("edges/has_topic")(o => b.hasTopic(str(o, "fromId"), str(o, "toId"))),
      () => scan("edges/published_in")(o => b.publishedIn(str(o, "fromId"), str(o, "toId"))),
      () =>
        scan("edges/coauthor")(o =>
          b.coauthor(
            str(o, "researcherA"),
            str(o, "researcherB"),
            str(o, "windowKey"),
            long(o, "jointPublicationCount")
          )
        ),
      () =>
        scan("metrics/researcher") { o =>
          o.value.get("communityId") match
            case Some(ujson.Str(c)) if c.nonEmpty =>
              b.community(str(o, "researcherId"), str(o, "windowKey"), c)
            case _ => ()
        }
    )
    Needed.diff(tables.keys.toVector).headOption match
      case Some(missing) => Left(s"the manifest lists no table $missing")
      case None =>
        steps.foldLeft[Either[String, Unit]](Right(()))((acc, s) => acc.flatMap(_ => s()))
          .map(_ => b.result())

  private final class RowShape(msg: String) extends RuntimeException(msg)

  private def str(o: ujson.Obj, k: String): String =
    o.value.get(k) match
      case Some(ujson.Str(s)) if s.nonEmpty => s
      case _ => throw new RowShape(s"column $k is missing or not text")

  private def long(o: ujson.Obj, k: String): Long =
    o.value.get(k) match
      case Some(ujson.Num(n)) if n.isWhole && n >= 0 => n.toLong
      case _ => throw new RowShape(s"column $k is missing or not a count")

  private def int(o: ujson.Obj, k: String): Int =
    o.value.get(k) match
      case Some(ujson.Num(n)) if n.isWhole => n.toInt
      case Some(ujson.Null) | None => Int.MinValue
      case _ => throw new RowShape(s"column $k is not a year")

  /** Accumulates rows; `result` freezes them with the deterministic orders the lookups promise. */
  private final class Builder(runId: String):
    private val years = mutable.Map.empty[String, Int]
    private val works = mutable.Map.empty[String, mutable.LinkedHashSet[String]]
    private val authors = mutable.Map.empty[String, mutable.LinkedHashSet[String]]
    private val topics = mutable.Map.empty[String, mutable.Set[String]]
    private val venues = mutable.Map.empty[String, mutable.Set[String]]
    private val pairs = mutable.Map.empty[(String, String, String), Long]
    private val communities = mutable.Map.empty[(String, String), String]

    def work(id: String, year: Int): Unit = if year != Int.MinValue then years(id) = year

    def authored(researcher: String, work: String): Unit =
      works.getOrElseUpdate(researcher, mutable.LinkedHashSet.empty) += work
      authors.getOrElseUpdate(work, mutable.LinkedHashSet.empty) += researcher

    def hasTopic(work: String, topic: String): Unit =
      topics.getOrElseUpdate(topic, mutable.Set.empty) += work

    def publishedIn(work: String, venue: String): Unit =
      venues.getOrElseUpdate(venue, mutable.Set.empty) += work

    def coauthor(a: String, b: String, window: String, n: Long): Unit =
      if a != b then
        val k = (window, a, b)
        pairs.update(k, pairs.getOrElse(k, 0L) + n)

    def community(researcher: String, window: String, id: String): Unit =
      communities((researcher, window)) = id

    def result(): LocalGraphIndex =
      val byWindow =
        mutable.Map.empty[String, mutable.Map[String, mutable.ArrayBuffer[(String, Long)]]]
      pairs.foreach { case ((w, a, b), n) =>
        val m = byWindow.getOrElseUpdate(w, mutable.Map.empty)
        m.getOrElseUpdate(a, mutable.ArrayBuffer.empty) += ((b, n))
        m.getOrElseUpdate(b, mutable.ArrayBuffer.empty) += ((a, n))
      }
      val frozen = byWindow.map((w, m) =>
        w -> m.map((r, xs) =>
          r -> xs.toVector.groupMapReduce(_._1)(_._2)(_ + _).toVector.sortBy((id, n) => (-n, id))
        ).toMap
      ).toMap
      new LocalGraphIndex(
        runId,
        years.toMap,
        works.map((r, ws) => r -> ws.toVector).toMap,
        authors.map((w, rs) => w -> rs.toVector.sorted).toMap,
        topics.map((t, ws) => t -> ws.toSet).toMap,
        venues.map((v, ws) => v -> ws.toSet).toMap,
        frozen,
        communities.toMap,
        works.keySet.toSet ++ communities.keysIterator.map(_._1) ++ frozen.valuesIterator
          .flatMap(_.keysIterator)
      )
