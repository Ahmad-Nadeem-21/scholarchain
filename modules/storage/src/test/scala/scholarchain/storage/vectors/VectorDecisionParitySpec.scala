package scholarchain.storage.vectors

import java.time.{Duration, Instant}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.vectors.QueueFixtures.config
import scholarchain.storage.vectors.VectorFixtures.*

/** FIXTURE data: the batch loader and the embedder service decide identically for every stored
  * state of a key, because both use `VectorDecision`. Includes the stored embedding of the wrong
  * size, where the two used to differ in their own bookkeeping.
  */
class VectorDecisionParitySpec extends AnyFunSuite:

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private val Zero = "sha256:" + "0" * 64

  /** A deployment with every vector stored by the batch loader, then one stored vector changed. */
  private final class Side(mutate: (Side, VectorIndexRef, StoredVector) => Unit):
    val d = new Deployment
    val v = vectorRun()
    ok(d.loadTexts(v))
    ok(d.loader(v, d.realTexts).load(v.run.outputRoot).result)
    val summaryId: String = v.rows.map(_("summaryId").str).sorted.head
    val ref: VectorIndexRef = d.l.allIndexes.find(r => d.vectors.keys(r).contains(summaryId)).get
    mutate(this, ref, d.vectors.stored(ref, summaryId).get)
    val base: Int = d.embedder.calls

    def put(sv: StoredVector, m: VectorMetadata, e: Vector[Float]): Unit =
      d.vectors.seed(ref, Vector(VectorToPut(sv.key, e, m)))

  private def md(sv: StoredVector): VectorMetadata =
    VectorMetadata.fromJson(sv.metadata.obj).toOption.get

  private val cases: Vector[(String, (Side, VectorIndexRef, StoredVector) => Unit)] = Vector(
    "unchanged" -> ((_, _, _) => ()),
    "other model version" -> ((s, _, sv) =>
      s.put(sv, md(sv).copy(embeddingModelVersion = "old"), sv.embedding.get)
    ),
    "other run, stored embedding usable" -> ((s, _, sv) =>
      s.put(sv, md(sv).copy(runId = md(sv).runId + "-old"), sv.embedding.get)
    ),
    "other run, stored embedding of the wrong size" -> ((s, _, sv) =>
      s.put(sv, md(sv).copy(runId = md(sv).runId + "-old"), Vector(0.1f, 0.2f, 0.3f))
    ),
    "other text hash" -> ((s, _, sv) => s.put(sv, md(sv).copy(textHash = Zero), sv.embedding.get)),
    "other entity" -> ((s, _, sv) =>
      s.put(sv, md(sv).copy(entityId = "dblp:other"), sv.embedding.get)
    ),
    "unreadable metadata" -> ((s, r, sv) =>
      s.d.vectors.seedRaw(r, sv.key, ujson.Obj("junk" -> 1))
    )
  )

  for (name, m) <- cases do
    test(s"loader and embedder decide the same: $name") {
      val a = new Side(m)
      val b = new Side(m)

      val attempt = a.d.loader(a.v, a.d.realTexts).load(a.v.run.outputRoot)

      val now = Instant.parse("2026-11-13T10:00:00Z")
      val queue = new InMemoryEmbeddingWorkQueue(config(), () => now)
      val enq = new EmbeddingEnqueuer(
        b.v.run.store,
        b.v.source,
        b.d.l,
        b.d.admin,
        b.d.vectors,
        Model,
        b.d.realTexts,
        queue,
        RetryPolicy.NoWait
      )
      val svc = new EmbedderService(
        queue,
        b.d.embedder,
        new ObjectStoreEmbeddingTextSource(b.d.textStore),
        b.d.vectors,
        b.d.l,
        EmbedderSettings.Default.copy(emptyPollPause = Duration.ZERO),
        RetryPolicy.NoWait,
        () => now
      )
      ok(enq.enqueue(b.v.run.outputRoot, 10, ignoreStored = true))
      var n = svc.pollOnce()
      while n > 0 do n = svc.pollOnce()

      attempt.result match
        case Left(_: StorageError.IntegrityFailure) =>
          assert(svc.metrics.poisoned == 1, s"$name: the embedder must refuse too")
        case Left(e) => fail(s"unexpected loader error: ${e.message}")
        case Right(r) =>
          assert(svc.metrics.poisoned == 0, name)
          assert(a.d.embedder.calls - a.base == b.d.embedder.calls - b.base, s"$name: embed calls")
          assert(svc.metrics.unchanged.toInt == r.counts.unchanged, s"$name: unchanged")
          a.d.vectors.keys(a.ref).foreach { k =>
            val x = a.d.vectors.stored(a.ref, k).get
            val y = b.d.vectors.stored(b.ref, k).get
            assert(x.embedding == y.embedding && x.metadata == y.metadata, s"$name: $k")
          }
    }
