package scholarchain.spark.common

import org.apache.spark.sql.Row
import org.apache.spark.sql.api.java.{UDF1, UDF2, UDF3, UDF4, UDF5}
import org.apache.spark.sql.expressions.UserDefinedFunction
import org.apache.spark.sql.functions.udf
import org.apache.spark.sql.types.*

import scholarchain.core.ids.{
  CanonicalOrder,
  ChunkId,
  CoauthorEdgeId,
  CommunityId,
  ComponentId,
  ContentHash,
  GraphEdgeId,
  PathId,
  ResearcherAnchor,
  ResearcherId
}
import scholarchain.core.model.{EdgeType, YearWindow}

/** Spark column functions that delegate to the core ID and ordering rules. Nothing here
  * reimplements a core formula: every function calls scholarchain.core.ids. A core function that
  * returns Left (malformed input, self-pair) yields SQL NULL; callers count or reject NULL results,
  * and core validation of the finished record catches anything left over.
  *
  * Researcher IDs are scheme v2 (`scr:v2:`: core ResearcherAnchor, ResearcherId.ofCluster and
  * ResearcherId.unlinked). Component, community, and path IDs are the core ComponentId,
  * CommunityId, and PathId (Phase 6 repair-04: the former Spark-local `SparkIds` / `localId`
  * schemes are gone).
  *
  * The functions are Java UDF interfaces (Scala 3 has no TypeTags for Spark's typed `udf`). They
  * are defined in this object, so closures capture no enclosing instance.
  */
object Udfs:
  private def seq(xs: scala.collection.Seq[String]): Vector[String] =
    if xs == null then Vector.empty else xs.iterator.filter(_ != null).toVector

  /** The elements of a SQL array as they are: NULL elements are kept, so core rejects them instead
    * of this module dropping them. NULL for a NULL array (core rejects that too).
    */
  private def raw(xs: scala.collection.Seq[String]): Vector[String] =
    if xs == null then null else xs.toVector

  val PairType: StructType =
    StructType(Seq(StructField("a", StringType, false), StructField("b", StringType, false)))

  /** CanonicalOrder.pair: struct(a, b) with a strictly before b, or NULL for a self-pair. */
  val canonicalPair: UserDefinedFunction = udf(
    new UDF2[String, String, Row] {
      def call(x: String, y: String): Row =
        if x == null || y == null then null
        else CanonicalOrder.pair(x, y).fold(_ => null, p => Row(p._1, p._2))
    },
    PairType
  )

  /** CoauthorEdgeId.of(a, b, window, policy), or NULL when core rejects the inputs. */
  val coauthorEdgeId: UserDefinedFunction = udf(
    new UDF5[String, String, Integer, Integer, String, String] {
      def call(a: String, b: String, start: Integer, end: Integer, policy: String): String =
        if a == null || b == null || start == null || end == null || policy == null then null
        else
          CoauthorEdgeId.of(a, b, YearWindow(start.intValue, end.intValue), policy)
            .fold(_ => null, identity)
    },
    StringType
  )

  /** GraphEdgeId.of(edgeType, from, to, policy, evidence), or NULL. */
  val graphEdgeId: UserDefinedFunction = udf(
    new UDF5[String, String, String, String, scala.collection.Seq[String], String] {
      def call(
          edgeType: String,
          from: String,
          to: String,
          policy: String,
          evidence: scala.collection.Seq[String]
      ): String =
        EdgeType.values.find(_.wire == edgeType) match
          case None => null
          case Some(t) =>
            if from == null || to == null || policy == null then null
            else GraphEdgeId.of(t, from, to, policy, seq(evidence)).fold(_ => null, identity)
    },
    StringType
  )

  /** ContentHash.of(text): `sha256:<hex>` over the UTF-8 bytes, or NULL for NULL text. */
  val contentHash: UserDefinedFunction = udf(
    new UDF1[String, String] {
      def call(text: String): String = if text == null then null else ContentHash.of(text)
    },
    StringType
  )

  /** ChunkId.of(entityId, formatVersion, documentType, None, textHash), or NULL. `formatVersion`
    * fills core `ChunkId.of`'s source-version slot, into which Summaries passes
    * `Summaries.FormatVersion` (D-02). Summaries is the only caller.
    */
  val chunkId: UserDefinedFunction = udf(
    new UDF4[String, String, String, String, String] {
      def call(entity: String, formatVersion: String, docType: String, hash: String): String =
        if entity == null || formatVersion == null || docType == null || hash == null then null
        else ChunkId.of(entity, formatVersion, docType, None, hash).fold(_ => null, identity)
    },
    StringType
  )

  /** A JSON string literal of `text` (quotes, backslashes, and control characters escaped), or the
    * JSON literal `null` for NULL. Used to delimit untrusted source text in semantic summaries.
    */
  val jsonString: UserDefinedFunction = udf(
    new UDF1[String, String] {
      def call(text: String): String =
        if text == null then "null" else ujson.write(ujson.Str(text))
    },
    StringType
  )

  // ------------------------------------------------------------------ researcher anchors (scr:v2)

  /** ResearcherAnchor.personKeyOrNone(source dataset wire, sourceAuthorId), or NULL. */
  val personKey: UserDefinedFunction = udf(
    new UDF2[String, String, String] {
      def call(sourceDataset: String, sourceAuthorId: String): String =
        ResearcherAnchor.personKeyOrNone(sourceDataset, sourceAuthorId).orNull
    },
    StringType
  )

  val AnchorType: StructType = StructType(Seq(
    StructField("kind", StringType, false),
    StructField("key", StringType, false)
  ))

  /** ResearcherAnchor.choose(uncontested person keys, mention IDs) as struct(kind wire, key), or
    * NULL when core rejects the inputs.
    */
  val clusterAnchor: UserDefinedFunction = udf(
    new UDF2[scala.collection.Seq[String], scala.collection.Seq[String], Row] {
      def call(keys: scala.collection.Seq[String], mentions: scala.collection.Seq[String]): Row =
        ResearcherAnchor.choose(raw(keys), raw(mentions)).fold(
          _ => null,
          anchor => Row(anchor.kind.wire, anchor.key)
        )
    },
    AnchorType
  )

  /** ResearcherId.ofCluster(identityPolicy, uncontested person keys, mention IDs), or NULL. */
  val researcherIdOfCluster: UserDefinedFunction = udf(
    new UDF3[String, scala.collection.Seq[String], scala.collection.Seq[String], String] {
      def call(
          policy: String,
          keys: scala.collection.Seq[String],
          mentions: scala.collection.Seq[String]
      ): String =
        if policy == null then null
        else ResearcherId.ofCluster(policy, raw(keys), raw(mentions)).fold(_ => null, identity)
    },
    StringType
  )

  /** ResearcherId.unlinked(identityPolicy, mentionId), or NULL. */
  val unlinkedResearcherId: UserDefinedFunction = udf(
    new UDF2[String, String, String] {
      def call(policy: String, mentionId: String): String =
        if policy == null || mentionId == null then null
        else ResearcherId.unlinked(policy, mentionId).fold(_ => null, identity)
    },
    StringType
  )

  /** ResearcherId.isAnchored(id): true only for a scheme-v2 (`scr:v2:`) researcher ID. */
  val isAnchoredResearcherId: UserDefinedFunction = udf(
    new UDF1[String, java.lang.Boolean] {
      def call(id: String): java.lang.Boolean = ResearcherId.isAnchored(id)
    },
    BooleanType
  )

  // ------------------------------------------------------------------ window-graph IDs (core)

  private def window(start: Integer, end: Integer): YearWindow =
    if start == null || end == null then null else YearWindow(start.intValue, end.intValue)

  /** ComponentId.of(window, graphPolicy, seed researcher ID), or NULL. */
  val componentId: UserDefinedFunction = udf(
    new UDF4[Integer, Integer, String, String, String] {
      def call(start: Integer, end: Integer, policy: String, seed: String): String =
        ComponentId.of(window(start, end), policy, seed).fold(_ => null, identity)
    },
    StringType
  )

  /** CommunityId.of(window, graphPolicy, metricVersion, label researcher ID), or NULL. */
  val communityId: UserDefinedFunction = udf(
    new UDF5[Integer, Integer, String, String, String, String] {
      def call(start: Integer, end: Integer, policy: String, metric: String, label: String)
          : String =
        CommunityId.of(window(start, end), policy, metric, label).fold(_ => null, identity)
    },
    StringType
  )

  /** PathId.of(window, graphPolicy, node researcher IDs in path order), or NULL. */
  val pathId: UserDefinedFunction = udf(
    new UDF4[Integer, Integer, String, scala.collection.Seq[String], String] {
      def call(
          start: Integer,
          end: Integer,
          policy: String,
          nodes: scala.collection.Seq[String]
      ): String =
        PathId.of(window(start, end), policy, raw(nodes)).fold(_ => null, identity)
    },
    StringType
  )
