package scholarchain.storage.neptune

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer

import scholarchain.core.model.{EdgeType, NodeType}
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.PropValue.*
import scholarchain.storage.s3.{ObjectStoreRules, S3Location}

// ---------------------------------------------------------------------------------------------
// Compact structures for a run too large to hold: an ID is kept as a 64-bit SHA-256 prefix.
// ---------------------------------------------------------------------------------------------

/** 64-bit identity of an ID string (the first 8 bytes of its SHA-256; never 0, which marks an empty
  * slot). A collision between two different IDs in one run is about 1 in 10^6 for 5 million IDs and
  * can only make a check refuse a valid run (a false duplicate), or let a missing endpoint pass
  * only if it collides with one of the loaded IDs (about 10^-13 per edge); the second case is
  * accepted knowingly for the streamed path and recorded in the report's open issues.
  */
private[neptune] object IdHash:
  private val digest = new ThreadLocal[MessageDigest]:
    override def initialValue(): MessageDigest = MessageDigest.getInstance("SHA-256")

  def of(s: String): Long =
    val d = digest.get()
    d.reset()
    val b = d.digest(s.getBytes(UTF_8))
    var h = 0L
    var i = 0
    while i < 8 do
      h = (h << 8) | (b(i) & 0xffL)
      i += 1
    if h == 0L then 1L else h

  /** An independent mix of a hash, for order-independent set fingerprints. */
  def mix(h: Long): Long =
    var z = h + 0x9e3779b97f4a7c15L
    z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L
    z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL
    z ^ (z >>> 31)

/** An open-addressing set of non-zero 64-bit keys. 8 bytes per slot, at most 75% full. */
private[neptune] class LongSet(initialCapacity: Int = 1024):
  private var cap = LongSet.pow2(initialCapacity)
  private var keys = new Array[Long](cap)
  private var n = 0

  def size: Int = n

  private def start(h: Long, mask: Int): Int = (h ^ (h >>> 32)).toInt & mask

  def contains(h: Long): Boolean =
    val mask = cap - 1
    var i = start(h, mask)
    var found = false
    var done = false
    while !done do
      val k = keys(i)
      if k == 0L then done = true
      else if k == h then
        found = true
        done = true
      else i = (i + 1) & mask
    found

  /** True when `h` was added, false when it was already there. */
  def add(h: Long): Boolean =
    if (n + 1).toLong * 4 > cap.toLong * 3 then grow()
    val mask = cap - 1
    var i = start(h, mask)
    var added = false
    var done = false
    while !done do
      val k = keys(i)
      if k == 0L then
        keys(i) = h
        n += 1
        added = true
        done = true
      else if k == h then done = true
      else i = (i + 1) & mask
    added

  private def grow(): Unit =
    val old = keys
    cap = cap * 2
    keys = new Array[Long](cap)
    val mask = cap - 1
    var j = 0
    while j < old.length do
      val h = old(j)
      if h != 0L then
        var i = start(h, mask)
        while keys(i) != 0L do i = (i + 1) & mask
        keys(i) = h
      j += 1

private[neptune] object LongSet:
  def pow2(want: Int): Int =
    var c = 16
    while c < want && c < (1 << 30) do c <<= 1
    c

/** A [[LongSet]] that also numbers its members 0, 1, 2, ... in insertion order, so a caller can
  * keep per-member data in plain arrays.
  */
private[neptune] final class LongIndex(initialCapacity: Int = 1024):
  private var cap = LongSet.pow2(initialCapacity)
  private var keys = new Array[Long](cap)
  private var ords = new Array[Int](cap)
  private var n = 0

  def size: Int = n

  private def start(h: Long, mask: Int): Int = (h ^ (h >>> 32)).toInt & mask

  /** The ordinal of `h`, or -1. */
  def ordinalOf(h: Long): Int =
    val mask = cap - 1
    var i = start(h, mask)
    var r = -1
    var done = false
    while !done do
      val k = keys(i)
      if k == 0L then done = true
      else if k == h then
        r = ords(i)
        done = true
      else i = (i + 1) & mask
    r

  /** The new ordinal when `h` was added; `-(existing ordinal) - 1` when it was already there. */
  def add(h: Long): Int =
    if (n + 1).toLong * 4 > cap.toLong * 3 then grow()
    val mask = cap - 1
    var i = start(h, mask)
    var result = 0
    var done = false
    while !done do
      val k = keys(i)
      if k == 0L then
        keys(i) = h
        ords(i) = n
        result = n
        n += 1
        done = true
      else if k == h then
        result = -ords(i) - 1
        done = true
      else i = (i + 1) & mask
    result

  private def grow(): Unit =
    val oldK = keys
    val oldO = ords
    cap = cap * 2
    keys = new Array[Long](cap)
    ords = new Array[Int](cap)
    val mask = cap - 1
    var j = 0
    while j < oldK.length do
      val h = oldK(j)
      if h != 0L then
        var i = start(h, mask)
        while keys(i) != 0L do i = (i + 1) & mask
        keys(i) = h
        ords(i) = oldO(j)
      j += 1

/** Growable primitive columns (no boxing). */
private[neptune] final class LongCol:
  private var a = new Array[Long](1024)
  private var n = 0
  def size: Int = n
  def append(v: Long): Unit =
    if n == a.length then a = java.util.Arrays.copyOf(a, a.length * 2)
    a(n) = v
    n += 1
  def apply(i: Int): Long = a(i)
  def update(i: Int, v: Long): Unit = a(i) = v

private[neptune] final class IntCol:
  private var a = new Array[Int](1024)
  private var n = 0
  def size: Int = n
  def append(v: Int): Unit =
    if n == a.length then a = java.util.Arrays.copyOf(a, a.length * 2)
    a(n) = v
    n += 1
  def apply(i: Int): Int = a(i)
  def update(i: Int, v: Int): Unit = a(i) = v

private[neptune] final class DoubleCol:
  private var a = new Array[Double](1024)
  private var n = 0
  def append(v: Double): Unit =
    if n == a.length then a = java.util.Arrays.copyOf(a, a.length * 2)
    a(n) = v
    n += 1
  def apply(i: Int): Double = a(i)

/** Maps a small set of distinct strings (statuses, outcomes) to small integers. */
private[neptune] final class Interner:
  private val codes = mutable.HashMap.empty[String, Int]
  private val words = ArrayBuffer.empty[String]
  def code(s: String): Int = codes.getOrElseUpdate(s, { words += s; words.size - 1 })
  def word(c: Int): String = words(c)

/** Accumulates records into bounded write batches and hands each full batch to `upsert`. Node
  * records with the same ID inside one batch are merged (a researcher's base record and its
  * per-window metrics records are partial records of one node), so a batch never repeats an ID.
  * Nodes are flushed before the first relationship ([[endNodes]]); a batch never mixes the two.
  *
  * @param limit
  *   records per batch (the load-job size)
  * @param onBatch
  *   called with the 1-based batch number just before it is sent
  */
private[neptune] final class BatchSink(
    limit: Int,
    upsert: GraphWriteBatch => Either[StorageError, GraphWriteResult],
    onBatch: Int => Unit
):
  private val nodes = mutable.LinkedHashMap.empty[String, GraphNodeRecord]
  private val edges = ArrayBuffer.empty[GraphEdgeRecord]
  private var sentBatches = 0
  private var sum = GraphWriteResult.Zero
  val sentNodes: mutable.Map[String, Long] = mutable.TreeMap.empty
  val sentEdges: mutable.Map[String, Long] = mutable.TreeMap.empty

  def batches: Int = sentBatches
  def result: GraphWriteResult = sum

  def node(r: GraphNodeRecord): Either[StorageError, Unit] =
    sentNodes(r.nodeType.wire) = sentNodes.getOrElse(r.nodeType.wire, 0L) + 1
    nodes.get(r.id) match
      case Some(o) => nodes(r.id) = GraphNodeRecord(o.nodeType, o.id, o.properties ++ r.properties)
      case None => nodes(r.id) = r
    if nodes.size >= limit then flushNodes() else Right(())

  def edge(r: GraphEdgeRecord): Either[StorageError, Unit] =
    sentEdges(r.edgeType.wire) = sentEdges.getOrElse(r.edgeType.wire, 0L) + 1
    edges += r
    if edges.size >= limit then flushEdges() else Right(())

  def endNodes(): Either[StorageError, Unit] = flushNodes()
  def end(): Either[StorageError, Unit] = flushNodes().flatMap(_ => flushEdges())

  private def flushNodes(): Either[StorageError, Unit] =
    if nodes.isEmpty then Right(())
    else
      val b = GraphWriteBatch(nodes.values.toVector, Vector.empty)
      nodes.clear()
      send(b)

  private def flushEdges(): Either[StorageError, Unit] =
    if edges.isEmpty then Right(())
    else
      val b = GraphWriteBatch(Vector.empty, edges.toVector)
      edges.clear()
      send(b)

  private def send(b: GraphWriteBatch): Either[StorageError, Unit] =
    sentBatches += 1
    onBatch(sentBatches)
    upsert(b).map(r => sum = sum + r)

/** The result of the streamed validation: compact indexes plus what the write pass needs. It holds
  * no row, record or ID string beyond the first few offenders named in a refusal.
  */
private[neptune] final class StreamedRun(
    d: GraphRunDecoder,
    manifest: NeptuneLoadManifest,
    root: S3Location,
    source: GraphRowSource,
    scope: LoadScope
):
  import GraphDecodeLimits.*

  private def show(s: String): String = ObjectStoreRules.show(s)

  val problems = new Problems(MaxProblems)

  // ---- node indexes: one per loaded node type
  private val researchers = new LongIndex()
  private val works = new LongIndex()
  private val mentions = new LongIndex()
  private val venues = new LongIndex()
  private val institutions = new LongIndex()
  private val topics = new LongIndex()
  private val nodeIndex: Map[NodeType, LongIndex] = Map(
    NodeType.Researcher -> researchers,
    NodeType.Work -> works,
    NodeType.AuthorMention -> mentions,
    NodeType.Venue -> venues,
    NodeType.Institution -> institutions,
    NodeType.Topic -> topics
  )
  private val edgeIds = new LongSet()

  // ---- per-researcher columns (index = researcher ordinal)
  private val rCount = new LongCol
  private val rStatus = new IntCol
  private val rListed = new IntCol
  private val rListedSum = new LongCol
  private val rListedXor = new LongCol
  private val rResolving = new IntCol
  private val rResSum = new LongCol
  private val rResXor = new LongCol
  private val rMentionRows = new IntCol
  private val rOffCluster = new IntCol
  private val rStatusMismatch = new IntCol
  private val offClusterExample = mutable.HashMap.empty[Int, String]
  private val statusExample = mutable.HashMap.empty[Int, String]

  // ---- per-mention columns (index = mention ordinal)
  private val mResearcher = new LongCol
  private val mOutcome = new IntCol
  private val mStatus = new IntCol
  private val mConfidence = new DoubleCol
  private val mResolves = new IntCol
  private val mIsDblp = new IntCol

  private val words = new Interner

  private val metricKeys = new LongSet()
  private val metricWindows = mutable.TreeSet.empty[String]
  private val coauthorWindows = mutable.TreeSet.empty[String]
  private val tableRows = mutable.LinkedHashMap.empty[String, Long]
  private val edgeCount = mutable.TreeMap.empty[String, Long]

  private val EndpointTypes: Map[EdgeType, (NodeType, NodeType)] = Map(
    EdgeType.Authored -> (NodeType.Researcher -> NodeType.Work),
    EdgeType.ResolvesTo -> (NodeType.AuthorMention -> NodeType.Researcher),
    EdgeType.PublishedIn -> (NodeType.Work -> NodeType.Venue),
    EdgeType.HasTopic -> (NodeType.Work -> NodeType.Topic),
    EdgeType.AffiliatedWith -> (NodeType.Researcher -> NodeType.Institution),
    EdgeType.CoauthoredWith -> (NodeType.Researcher -> NodeType.Researcher)
  )

  // ------------------------------------------------------------------ reading

  /** Streams a table; returns the rows read and records them against the manifest row count.
    *
    * Ordering caveat (review minor 5): the row-count comparison of a later read (the write pass,
    * the explanation rescans) can only run AFTER the table has been streamed, because the count is
    * known only at the end. When a table changed between the validation read and a later read, the
    * `IntegrityFailure` below therefore comes after that pass has already sent rows to the target.
    * That is safe: the run pointer does not advance on a failed load, and the target is written by
    * merge-by-ID, so the rows already sent are idempotent and a rerun converges.
    */
  private def stream(spec: NeptuneTableSpec, p: Problems, record: Boolean)(
      f: (Vector[ujson.Obj], Long) => Either[StorageError, Unit]
  ): Either[StorageError, Long] =
    val nt = manifest.table(spec).getOrElse(
      throw new IllegalStateException("the reader admits no manifest without " + spec.name)
    )
    var offset = 0L
    source.foreachChunk(root, nt.table) { chunk =>
      val r = f(chunk, offset)
      offset += chunk.size
      r
    }.flatMap { n =>
      if record then
        tableRows(spec.name) = n
        if n != nt.table.rowCount then
          p.add(s"${spec.name}: read $n row(s) but the manifest says ${nt.table.rowCount}")
        Right(n)
      else
        // a later read (write pass, explanation rescans) must see the rows pass 1 saw
        tableRows.get(spec.name) match
          case Some(first) if first != n =>
            Left(
              StorageError.IntegrityFailure(
                s"the input changed between the validation read and a later read: " +
                  s"${spec.name} had $first row(s), now $n"
              )
            )
          case _ => Right(n)
    }

  private def each[A](spec: NeptuneTableSpec, p: Problems)(
      one: (ujson.Obj, String, Problems) => Option[A]
  )(use: A => Either[StorageError, Unit]): Either[StorageError, Long] =
    val record = p eq problems
    stream(spec, p, record) { (chunk, off) =>
      val items = d.decodeAll(spec, chunk, p, off)(one)
      val it = items.iterator
      var r: Either[StorageError, Unit] = Right(())
      while r.isRight && it.hasNext do r = use(it.next())
      r
    }

  private def containsNode(t: NodeType, h: Long): Boolean =
    nodeIndex.get(t).exists(_.ordinalOf(h) >= 0)

  /** Registers a node ID; `-1` when it is a duplicate (reported), else the ordinal in its type. */
  private def register(t: NodeType, id: String): Int =
    val h = IdHash.of(id)
    val elsewhere = nodeIndex.keys.exists(o => o != t && containsNode(o, h))
    val ord = nodeIndex(t).add(h)
    if ord < 0 then
      problems.add(s"node ID ${show(id)} appears more than once")
      -1
    else
      // a new member of its own type: columns stay aligned with the ordinal even when the same ID
      // is also loaded as another node type, which is reported
      if elsewhere then problems.add(s"node ID ${show(id)} appears more than once")
      ord

  // ------------------------------------------------------------------ pass 1: validate

  def validate(): Either[StorageError, Unit] =
    val linked = GraphColumnContract.MultiMentionStatuses
    val result =
      for
        _ <- each(NeptuneTables.Researchers, problems)(d.researcherNode) { dr =>
          val ord = register(NodeType.Researcher, dr.node.id)
          if ord >= 0 then
            rCount.append(dr.node.properties.get("mentionCount").collect { case Whole(v) =>
              v
            }.getOrElse(0L))
            rStatus.append(
              words.code(dr.node.properties.get("identityStatus").collect { case Text(v) =>
                v
              }.getOrElse(""))
            )
            rListed.append(dr.mentionIds.size)
            rListedSum.append(dr.mentionIds.map(m => IdHash.of(m)).sum)
            rListedXor.append(dr.mentionIds.foldLeft(0L)((a, m) => a ^ IdHash.mix(IdHash.of(m))))
            rResolving.append(0)
            rResSum.append(0L)
            rResXor.append(0L)
            rMentionRows.append(0)
            rOffCluster.append(0)
            rStatusMismatch.append(0)
          Right(())
        }
        _ <- each(NeptuneTables.Works, problems)(d.workNode) { n =>
          register(NodeType.Work, n.id)
          Right(())
        }
        _ <- each(NeptuneTables.AuthorMentions, problems)(d.mentionNode) { dm =>
          val f = dm.facts
          val ord = register(NodeType.AuthorMention, f.mentionId)
          if (f.clusterSize > 1) != (f.resolutionStatus == "LINKED") then
            problems.add(
              s"AuthorMention ${show(f.mentionId)}: resolutionStatus ${show(f.resolutionStatus)} does not fit clusterSize ${f.clusterSize}"
            )
          if ord >= 0 then
            mResearcher.append(IdHash.of(f.researcherId))
            mOutcome.append(words.code(f.matchOutcome))
            mStatus.append(words.code(f.resolutionStatus))
            mConfidence.append(f.confidence)
            mResolves.append(0)
            mIsDblp.append(
              if dm.node.properties.get(
                  "prov_sourceDataset"
                ).contains(Text(LoadScope.MentionSourceKept))
              then 1
              else 0
            )
            val r = researchers.ordinalOf(IdHash.of(f.researcherId))
            if r >= 0 then
              rMentionRows(r) = rMentionRows(r) + 1
              if f.clusterSize != rCount(r) then
                rOffCluster(r) = rOffCluster(r) + 1
                offClusterExample.getOrElseUpdate(r, f.mentionId)
              if words.word(rStatus(r)) != f.resolutionStatus then
                rStatusMismatch(r) = rStatusMismatch(r) + 1
                statusExample.getOrElseUpdate(r, f.mentionId)
          Right(())
        }
        _ <- each(NeptuneTables.Venues, problems)(d.venueNode) { n =>
          register(NodeType.Venue, n.id); Right(())
        }
        _ <- each(NeptuneTables.Institutions, problems)(d.institutionNode) { n =>
          register(NodeType.Institution, n.id); Right(())
        }
        _ <- each(NeptuneTables.Topics, problems)(d.topicNode) { n =>
          register(NodeType.Topic, n.id); Right(())
        }
        _ <- edges(NeptuneTables.Authored, EdgeType.Authored)
        _ <- edges(NeptuneTables.ResolvesTo, EdgeType.ResolvesTo)
        _ <- edges(NeptuneTables.PublishedIn, EdgeType.PublishedIn)
        _ <- edges(NeptuneTables.HasTopic, EdgeType.HasTopic)
        _ <- edges(NeptuneTables.AffiliatedWith, EdgeType.AffiliatedWith)
        _ <- edges(NeptuneTables.Coauthor, EdgeType.CoauthoredWith)
        _ <- metricsPass()
        _ <- crossChecks(linked)
      yield ()
    result.flatMap { _ =>
      if problems.isEmpty then Right(())
      else Left(StorageError.Invalid("load-manifests/neptune.json tables", problems.result))
    }

  private def edges(spec: NeptuneTableSpec, t: EdgeType): Either[StorageError, Long] =
    val uri = root.child(spec.name).map(_.uri).getOrElse(s"${root.uri}/${spec.name}")
    val supportUri =
      root.child(manifest.coauthorSupport.table.path).map(_.uri)
        .getOrElse(s"${root.uri}/${manifest.coauthorSupport.table.path}")
    val decode: (ujson.Obj, String, Problems) => Option[GraphEdgeRecord] =
      if t == EdgeType.CoauthoredWith then (r, p, q) => d.coauthorEdge(supportUri)(r, p, q)
      else (r, p, q) => d.relationship(t, uri)(r, p, q)
    each(spec, problems)(decode) { e =>
      edgeCount(t.wire) = edgeCount.getOrElse(t.wire, 0L) + 1
      if !edgeIds.add(IdHash.of(e.id)) then
        problems.add(s"relationship ID ${show(e.id)} appears more than once")
      val (fromT, toT) = EndpointTypes(e.edgeType)
      if !containsNode(fromT, IdHash.of(e.fromId)) then
        problems.add(
          s"${e.edgeType.wire} ${show(e.id)}: start ${show(e.fromId)} is not a loaded ${fromT.wire} node"
        )
      if !containsNode(toT, IdHash.of(e.toId)) then
        problems.add(
          s"${e.edgeType.wire} ${show(e.id)}: end ${show(e.toId)} is not a loaded ${toT.wire} node"
        )
      t match
        case EdgeType.ResolvesTo => resolves(e)
        case EdgeType.CoauthoredWith => coauthor(e)
        case _ => ()
      Right(())
    }

  private def resolves(e: GraphEdgeRecord): Unit =
    val m = mentions.ordinalOf(IdHash.of(e.fromId))
    if m >= 0 then
      val label = s"AuthorMention ${show(e.fromId)}"
      mResolves(m) = mResolves(m) + 1
      if mResolves(m) > 1 then
        if mResolves(m) == 2 then
          problems.add(s"$label: more than one RESOLVES_TO relationship, one is expected")
      else
        val toH = IdHash.of(e.toId)
        if toH != mResearcher(m) then
          problems.add(
            s"$label: researcherId is not the end of its RESOLVES_TO relationship ${show(e.toId)}"
          )
        def text(k: String) = e.properties.get(k).collect { case Text(v) => v }
        if !text("matchOutcome").contains(words.word(mOutcome(m))) then
          problems.add(s"$label: matchOutcome differs from its RESOLVES_TO relationship")
        if !text("resolutionStatus").contains(words.word(mStatus(m))) then
          problems.add(s"$label: resolutionStatus differs from its RESOLVES_TO relationship")
        if !e.properties.get("confidence").contains(Real(mConfidence(m))) then
          problems.add(s"$label: confidence differs from its RESOLVES_TO relationship")
      val r = researchers.ordinalOf(IdHash.of(e.toId))
      if r >= 0 then
        val mh = IdHash.of(e.fromId)
        rResolving(r) = rResolving(r) + 1
        rResSum(r) = rResSum(r) + mh
        rResXor(r) = rResXor(r) ^ IdHash.mix(mh)

  private def coauthor(e: GraphEdgeRecord): Unit =
    e.properties.get("window").collect { case Text(w) => w }.foreach(coauthorWindows += _)
    e.properties.get("representativeWorkIdsJson").foreach {
      case Text(js) =>
        val missing =
          scala.util.Try(ujson.read(js).arr.map(_.str).toVector).getOrElse(Vector.empty)
            .filterNot(w => works.ordinalOf(IdHash.of(w)) >= 0)
        if missing.nonEmpty then
          problems.add(
            s"COAUTHORED_WITH ${show(e.id)}: evidence work(s) " +
              s"${missing.take(3).map(show).mkString(", ")} are not loaded Work nodes"
          )
      case _ => ()
    }

  private def metricsPass(): Either[StorageError, Long] =
    each(NeptuneTables.ResearcherMetrics, problems)(d.metricsRow) { m =>
      metricWindows += m.window
      if !metricKeys.add(IdHash.of(s"${m.researcherId}|${m.window}")) then
        problems.add(
          s"researcher metrics repeat (researcher|window) ${show(m.researcherId + "|" + m.window)}"
        )
      if researchers.ordinalOf(IdHash.of(m.researcherId)) < 0 then
        problems.add(
          s"researcher metrics name ${show(m.researcherId)}, which is not a loaded Researcher node"
        )
      val missing = m.workIds.filterNot(w => works.ordinalOf(IdHash.of(w)) >= 0)
      if missing.nonEmpty then
        problems.add(
          s"researcher metrics ${show(m.researcherId)} window ${m.window}: " +
            s"maximum-team work(s) ${missing.take(3).map(show).mkString(", ")} " +
            "are not loaded Work nodes"
        )
      Right(())
    }

  /** The checks that need every table read (C1, C2, C6 and the window caps). */
  private def crossChecks(linked: Set[String]): Either[StorageError, Unit] =
    if metricWindows.size > MaxMetricWindows then
      problems.add(
        s"researcher metrics span ${metricWindows.size} windows, over the limit of $MaxMetricWindows"
      )
    else
      val served = (metricWindows ++ coauthorWindows).size
      if served > MaxMetricWindows then
        problems.add(
          s"researcher metrics and coauthor edges span $served windows, over the limit of $MaxMetricWindows"
        )
    // C1: a mention with no RESOLVES_TO relationship; named by a second read of the mention table
    val noResolve = (0 until mResolves.size).count(i => mResolves(i) == 0)
    val badResearchers =
      (0 until rCount.size).filter(r => researcherProblems(r, "?", linked).nonEmpty)
    if noResolve == 0 && badResearchers.isEmpty then Right(())
    else
      val bad = badResearchers.toSet
      for
        _ <-
          if noResolve == 0 then Right(0L)
          else
            each(NeptuneTables.AuthorMentions, new Problems(MaxProblems))(d.mentionNode) { dm =>
              val o = mentions.ordinalOf(IdHash.of(dm.facts.mentionId))
              if o >= 0 && mResolves(o) == 0 then
                problems.add(
                  s"AuthorMention ${show(dm.facts.mentionId)}: has no RESOLVES_TO relationship"
                )
              Right(())
            }
        _ <-
          if bad.isEmpty then Right(0L)
          else
            each(NeptuneTables.Researchers, new Problems(MaxProblems))(d.researcherNode) { dr =>
              val o = researchers.ordinalOf(IdHash.of(dr.node.id))
              if o >= 0 && bad.contains(o) then
                researcherProblems(
                  o,
                  s"Researcher ${show(dr.node.id)}",
                  linked
                ).foreach(problems.add)
              Right(())
            }
      yield ()

  /** C2 and C6 for one researcher, from the columns. The label is the message prefix. */
  private def researcherProblems(r: Int, label: String, linked: Set[String]): Vector[String] =
    val out = Vector.newBuilder[String]
    val count = rCount(r)
    val status = words.word(rStatus(r))
    if rListed(r) != rResolving(r) || rListedSum(r) != rResSum(r) || rListedXor(r) != rResXor(r)
    then
      out += s"$label: mentionIds do not match the mentions whose RESOLVES_TO ends at it " +
        s"(listed ${rListed(r)}, resolving ${rResolving(r)})"
    if rMentionRows(r).toLong != count then
      out += s"$label: mentionCount $count but ${rMentionRows(r)} mention(s) resolve to it"
    if rOffCluster(r) > 0 then
      out += s"$label: mentionCount $count differs from the clusterSize of ${rOffCluster(r)} mention(s), " +
        s"for example ${show(offClusterExample.getOrElse(r, ""))}"
    if count > 1 then
      if !linked.contains(status) then
        out += s"$label: identityStatus ${show(status)} does not fit $count mentions"
    else
      if linked.contains(status) then
        out += s"$label: identityStatus ${show(status)} needs more than one mention"
      if rStatusMismatch(r) > 0 then
        out += s"$label: identityStatus ${show(status)} is not the status of its only mention " +
          show(statusExample.getOrElse(r, ""))
    out.result()

  // ------------------------------------------------------------------ what the run holds

  def rowCounts: Vector[(String, Long)] =
    manifest.loadedTables.flatMap(nt => tableRows.get(nt.spec.name).map(nt.spec.name -> _))

  def totalRows: Long = tableRows.values.sum

  /** All window keys of the run (metrics and coauthor edges), sorted. */
  def windows: Vector[String] = (metricWindows ++ coauthorWindows).toVector.sorted

  def nodeCounts: Map[String, Long] =
    nodeIndex.map((t, i) => t.wire -> i.size.toLong)
  def edgeCounts: Map[String, Long] = edgeCount.toMap

  /** The window a REDUCED load writes: the configured one, which must be a window of the run, or
    * the latest. `None` when the run has no window at all.
    */
  def chosenWindow: Either[StorageError, Option[String]] =
    if !scope.isReduced then Right(None)
    else
      scope.reducedWindow match
        case Some(w) if windows.contains(w) => Right(Some(w))
        case Some(w) =>
          Left(
            StorageError.InvalidArgument(
              s"the reduced window ${show(w)} is not a window of this run (${windows.mkString(", ")})"
            )
          )
        case None => Right(windows.lastOption)

  /** The window set the current-run pointer will hold for what is written. */
  def pointerWindows(chosen: Option[String]): Vector[String] =
    if scope.isReduced then windows.filter(chosen.contains) else windows

  // ------------------------------------------------------------------ pass 2: write

  /** Skips caused by the load scope, per label. */
  val skippedNodes: mutable.Map[String, Long] = mutable.TreeMap.empty
  val skippedEdges: mutable.Map[String, Long] = mutable.TreeMap.empty

  /** Reads the tables again and hands every record in scope to `sink`: non-researcher nodes, then
    * researcher nodes (base record, then one partial record per metrics window), then relationships
    * with COAUTHORED_WITH last. A row that no longer decodes cleanly, or whose count differs from
    * the validation read, means the input changed between the two reads: refused.
    */
  def write(sink: BatchSink): Either[StorageError, Unit] =
    chosenWindow.flatMap { chosen =>
      val p2 = new Problems(MaxProblems)
      def nodes[A](spec: NeptuneTableSpec, dec: (ujson.Obj, String, Problems) => Option[A])(
          rec: A => Option[GraphNodeRecord]
      ) =
        each(spec, p2)(dec)(a => rec(a).fold[Either[StorageError, Unit]](Right(()))(sink.node))
      def mention(dm: d.DecodedMention): Option[GraphNodeRecord] =
        val keep = !scope.isReduced ||
          dm.node.properties.get("prov_sourceDataset").contains(Text(LoadScope.MentionSourceKept))
        if keep then Some(dm.node)
        else
          skippedNodes(NodeType.AuthorMention.wire) =
            skippedNodes.getOrElse(NodeType.AuthorMention.wire, 0L) + 1
          None
      def relationships(spec: NeptuneTableSpec, t: EdgeType) =
        val uri = root.child(spec.name).map(_.uri).getOrElse(s"${root.uri}/${spec.name}")
        val supportUri =
          root.child(manifest.coauthorSupport.table.path).map(_.uri)
            .getOrElse(s"${root.uri}/${manifest.coauthorSupport.table.path}")
        val decode: (ujson.Obj, String, Problems) => Option[GraphEdgeRecord] =
          if t == EdgeType.CoauthoredWith then (r, p, q) => d.coauthorEdge(supportUri)(r, p, q)
          else (r, p, q) => d.relationship(t, uri)(r, p, q)
        each(spec, p2)(decode) { e =>
          val keep = t match
            case EdgeType.ResolvesTo =>
              !scope.isReduced || {
                val m = mentions.ordinalOf(IdHash.of(e.fromId))
                m >= 0 && mIsDblp(m) == 1
              }
            case EdgeType.CoauthoredWith =>
              !scope.isReduced ||
              e.properties.get("window").collect { case Text(w) => w }.exists(chosen.contains)
            case _ => true
          if keep then sink.edge(e)
          else
            skippedEdges(t.wire) = skippedEdges.getOrElse(t.wire, 0L) + 1
            Right(())
        }
      val done =
        for
          _ <- nodes(NeptuneTables.Works, d.workNode)(Some(_))
          _ <- nodes(NeptuneTables.AuthorMentions, d.mentionNode)(mention)
          _ <- nodes(NeptuneTables.Venues, d.venueNode)(Some(_))
          _ <- nodes(NeptuneTables.Institutions, d.institutionNode)(Some(_))
          _ <- nodes(NeptuneTables.Topics, d.topicNode)(Some(_))
          _ <- sink.endNodes()
          _ <- nodes(NeptuneTables.Researchers, d.researcherNode)(dr => Some(dr.node))
          _ <- each(NeptuneTables.ResearcherMetrics, p2)(d.metricsRow) { m =>
            if scope.isReduced && !chosen.contains(m.window) then Right(())
            else
              GraphProps.of(m.props) match
                case Right(props) =>
                  sink.node(GraphNodeRecord(NodeType.Researcher, m.researcherId, props))
                case Left(e) => Left(e)
          }
          _ <- sink.endNodes()
          _ <- relationships(NeptuneTables.Authored, EdgeType.Authored)
          _ <- relationships(NeptuneTables.ResolvesTo, EdgeType.ResolvesTo)
          _ <- relationships(NeptuneTables.PublishedIn, EdgeType.PublishedIn)
          _ <- relationships(NeptuneTables.HasTopic, EdgeType.HasTopic)
          _ <- relationships(NeptuneTables.AffiliatedWith, EdgeType.AffiliatedWith)
          _ <- relationships(NeptuneTables.Coauthor, EdgeType.CoauthoredWith)
          _ <- sink.end()
        yield ()
      done.flatMap { _ =>
        if p2.isEmpty then Right(())
        else
          Left(
            StorageError.IntegrityFailure(
              "the input changed between the validation read and the write read: " +
                p2.result.headOption.getOrElse("")
            )
          )
      }
    }
