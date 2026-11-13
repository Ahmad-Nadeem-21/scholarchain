package scholarchain.storage.neptune

import scala.collection.mutable.ArrayBuffer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{EdgeType, NodeType}
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.PropValue.*

/** The write-batch splitter and the compact ID structures of the streamed load. FIXTURE. */
class BatchSinkSpec extends AnyFunSuite:

  private def props(es: (String, PropValue)*) = GraphProps.of(es).toOption.get
  private def topic(i: Int, extra: (String, PropValue)*) =
    GraphNodeRecord(NodeType.Topic, s"openalex:T$i", props(("name" -> Text(s"t$i")) +: extra*))
  private def edge(i: Int) =
    GraphEdgeRecord(
      EdgeType.HasTopic,
      s"ge:$i",
      s"dblp:w$i",
      s"openalex:T$i",
      props("evidenceCount" -> Whole(1))
    )

  private final class Rig(limit: Int, failOn: Int = 0):
    val batches = ArrayBuffer.empty[GraphWriteBatch]
    val steps = ArrayBuffer.empty[Int]
    val sink = new BatchSink(
      limit,
      b =>
        batches += b
        if failOn > 0 && batches.size == failOn then Left(StorageError.IntegrityFailure("boom"))
        else Right(GraphWriteResult(b.nodes.size, 0, b.edges.size, 0))
      ,
      n => steps += n
    )

  test("batches split at the boundaries: limit-1, limit, limit+1 and 2*limit records") {
    Vector(
      4 -> Vector(4),
      5 -> Vector(5),
      6 -> Vector(5, 1),
      10 -> Vector(5, 5),
      11 -> Vector(5, 5, 1)
    )
      .foreach { (n, sizes) =>
        val r = new Rig(5)
        (1 to n).foreach(i => assert(r.sink.node(topic(i)).isRight))
        assert(r.sink.end().isRight)
        assert(r.batches.map(_.size).toVector == sizes, s"n=$n")
        assert(r.sink.batches == sizes.size && r.steps.toVector == (1 to sizes.size).toVector)
      }
  }

  test(
    "a batch holds nodes or relationships, never both; nodes are flushed before the first edge"
  ) {
    val r = new Rig(5)
    (1 to 3).foreach(i => r.sink.node(topic(i)))
    r.sink.endNodes()
    (1 to 3).foreach(i => r.sink.edge(edge(i)))
    r.sink.end()
    assert(r.batches.size == 2)
    assert(r.batches(0).edges.isEmpty && r.batches(0).nodes.size == 3)
    assert(r.batches(1).nodes.isEmpty && r.batches(1).edges.size == 3)
  }

  test("no batch is sent for nothing, and end is idempotent") {
    val r = new Rig(5)
    assert(r.sink.end().isRight && r.sink.end().isRight && r.batches.isEmpty && r.sink.batches == 0)
  }

  test("two partial records of one node in a batch are merged: a batch never repeats an ID") {
    val r = new Rig(5)
    r.sink.node(topic(1))
    r.sink.node(GraphNodeRecord(NodeType.Topic, "openalex:T1", props("m_2010_2014_x" -> Whole(7))))
    r.sink.end()
    assert(r.batches.size == 1 && r.batches.head.nodes.size == 1)
    val n = r.batches.head.nodes.head
    assert(n.properties.keySet == Set("name", "m_2010_2014_x"))
    assert(r.sink.sentNodes("Topic") == 2, "both records were sent, as one")
  }

  test("a failed batch stops the load and is not retried by the sink; nothing is sent after it") {
    val r = new Rig(2, failOn = 2)
    // the caller (the streamed write) stops at the first Left
    val results = (1 to 6).iterator.map(i => r.sink.node(topic(i))).takeWhile(_.isRight).toVector
    assert(results.size == 3, "records 1 to 3 were accepted; the 4th flushed the failing batch")
    assert(r.batches.size == 2, "the failing batch was the last one attempted")
    assert(r.sink.result.nodesCreated == 2, "only the first batch counted")
  }

  test("sent counts are kept per label and per type") {
    val r = new Rig(100)
    (1 to 3).foreach(i => r.sink.node(topic(i)))
    r.sink.endNodes()
    (1 to 2).foreach(i => r.sink.edge(edge(i)))
    r.sink.end()
    assert(r.sink.sentNodes.toMap == Map("Topic" -> 3L))
    assert(r.sink.sentEdges.toMap == Map("HAS_TOPIC" -> 2L))
  }

  // ------------------------------------------------------------------ compact structures

  test("LongSet and LongIndex grow past their first capacity without losing a member") {
    val set = new LongSet(16)
    val idx = new LongIndex(16)
    val n = 5000
    (0 until n).foreach { i =>
      val h = IdHash.of(s"id-$i")
      assert(set.add(h), i)
      assert(idx.add(h) == i)
    }
    assert(set.size == n && idx.size == n)
    (0 until n).foreach { i =>
      val h = IdHash.of(s"id-$i")
      assert(set.contains(h) && idx.ordinalOf(h) == i)
      assert(!set.add(h), "a second add reports the duplicate")
      assert(idx.add(h) == -i - 1, "a second add names the existing ordinal")
    }
    assert(!set.contains(IdHash.of("absent")) && idx.ordinalOf(IdHash.of("absent")) == -1)
    assert(set.size == n && idx.size == n)
  }

  test("an ID hash is stable, never zero, and differs between different IDs") {
    assert(IdHash.of("a") == IdHash.of("a") && IdHash.of("a") != IdHash.of("b"))
    assert((0 until 2000).forall(i => IdHash.of(s"scr:v2:$i") != 0L))
    assert((0 until 20000).map(i => IdHash.of(s"scr:v2:$i")).toSet.size == 20000)
  }
