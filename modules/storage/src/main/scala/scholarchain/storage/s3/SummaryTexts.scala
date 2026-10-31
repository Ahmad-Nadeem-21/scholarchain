package scholarchain.storage.s3

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.storage.StorageError

/** The text of one Spark semantic summary, as the S3 load receives it.
  *
  * @param summaryId
  *   Spark's `summaryId` (core `ChunkId`); it names the object ([[KeyLayout.summaryText]])
  * @param text
  *   the summary text
  * @param textHash
  *   the record's `textHash`; the writer verifies that the bytes it writes hash to it
  */
final case class SummaryText(summaryId: String, text: String, textHash: String)

/** The summary texts of one run, with where they were read from.
  *
  * @param sourceUri
  *   the table the texts came from (provenance, written to the object metadata)
  * @param schemaVersion
  *   the table's schema version (provenance)
  */
final case class SummaryTextBatch(
    sourceUri: String,
    schemaVersion: String,
    texts: Vector[SummaryText]
)

/** Where the S3 load gets the summary texts of a run. The adapter (`S3VectorsSummaryTexts` in the
  * vectors package) reads the run's `semantic/summaries` rows through the same row source and the
  * same strict decoder the vector loader uses, after the same admission (COMPLETE, loadable,
  * `_RUN_SUCCESS`, run scope). This package does not depend on the vectors package.
  */
trait SummaryTextSource:
  /** The texts of the run at `root`, or the refusal. `runId` is the run the S3 load admitted; a
    * source whose manifest names another run must refuse.
    */
  def read(root: S3Location, runId: String): Either[StorageError, SummaryTextBatch]

/** What the text writer did in one S3 load.
  *
  * @param total
  *   summaries whose text object now exists with the right content
  * @param created
  *   objects this load wrote
  * @param unchanged
  *   objects that already held exactly this text (a no-op)
  * @param keys
  *   the first [[SummaryTextWriter.MaxReportedKeys]] object keys, in summary ID order
  */
final case class SummaryTextReport(
    total: Int,
    created: Int,
    unchanged: Int,
    keys: Vector[String]
)

/** Everything decided about the texts of one run, before the first write. Only
  * [[SummaryTextWriter.plan]] makes one.
  */
final class SummaryTextPlan private[s3] (private[s3] val items: Vector[SummaryTextPlan.Item])

object SummaryTextPlan:
  /** One planned object. `missing` is what `head` found at planning time. */
  private[s3] final case class Item(
      ref: ObjectRef,
      bytes: Array[Byte],
      meta: Map[String, String],
      missing: Boolean
  )

/** Writes each summary's text to its stable key, `KeyLayout.summaryText(summaryId)` (D-40 item 2).
  *
  * The key is content-addressed: the summary ID already contains the text hash, so one key can only
  * ever name one text. The write is a conditional put ([[ObjectStore.putIfAbsent]]): write-once, an
  * existing key with identical bytes is a no-op, an existing key with different bytes is
  * [[StorageError.ConflictingContent]]. Nothing is overwritten or deleted.
  *
  * Two steps, so that a refusal writes nothing:
  *   1. [[plan]] checks every text (the bytes hash to the record's `textHash`, the key is valid,
  *      the metadata fits S3's limit) and reads, with `head`, what each key already holds. A key
  *      that holds other content refuses the whole plan.
  *   2. [[write]] puts what is missing. A rerun finds every object and writes nothing.
  *
  * Provenance metadata, as on the other registered objects: the run ID, run scope, environment,
  * source dataset (`scholarchain`), source record (the summary ID), snapshot, schema version and
  * the table the text came from. The text is shared by every run that produces the same summary, so
  * the metadata is the one of the run that wrote the object first.
  */
final class SummaryTextWriter(target: ObjectStore, layout: KeyLayout):
  import SummaryTextWriter.*

  def plan(
      batch: SummaryTextBatch,
      runId: String,
      snapshot: String
  ): Either[StorageError, SummaryTextPlan] =
    val common = Map(
      "sc-run-id" -> runId,
      "sc-run-scope" -> layout.runScope.wire,
      "sc-environment" -> layout.environment.wire,
      "sc-source-dataset" -> "scholarchain",
      "sc-snapshot" -> snapshot,
      "sc-schema-version" -> batch.schemaVersion,
      "sc-source-uri" -> batch.sourceUri
    )
    val ordered = batch.texts.sortBy(_.summaryId)
    if ordered.map(_.summaryId).distinct.size != ordered.size then
      Left(StorageError.IntegrityFailure("the summary texts of the run repeat a summary ID"))
    else
      ordered
        .foldLeft[Either[StorageError, Vector[SummaryTextPlan.Item]]](Right(Vector.empty)) {
          (acc, t) => acc.flatMap(done => item(t, common).map(done :+ _))
        }
        .map(new SummaryTextPlan(_))

  private def item(
      t: SummaryText,
      common: Map[String, String]
  ): Either[StorageError, SummaryTextPlan.Item] =
    val bytes = t.text.getBytes(UTF_8)
    val hash = ObjectHash.of(bytes)
    for
      ref <- layout.summaryText(t.summaryId)
      _ <- Either.cond(
        hash == t.textHash,
        (),
        StorageError.IntegrityFailure(
          s"the text of summary ${ObjectStoreRules.show(t.summaryId)} does not hash to its textHash"
        )
      )
      meta = common + ("sc-source-record-id" -> t.summaryId)
      _ <- ObjectStoreRules.checkMetadata(meta, target.limits)
      held <- target.head(ref)
      missing <- held match
        case None => Right(true)
        case Some(h) if h.contentHash == hash => Right(false)
        case Some(h) => Left(StorageError.ConflictingContent(ref.uri, h.contentHash, hash))
    yield SummaryTextPlan.Item(ref, bytes, meta, missing)

  /** Puts every planned object that was missing. The put is conditional, so an object that appeared
    * since [[plan]] is a no-op when identical and a refusal when it differs.
    */
  def write(p: SummaryTextPlan): Either[StorageError, SummaryTextReport] =
    p.items
      .filter(_.missing)
      .foldLeft[Either[StorageError, Int]](Right(0)) { (acc, i) =>
        acc.flatMap { created =>
          target.putIfAbsent(i.ref, i.bytes, ContentType, i.meta).map {
            case _: PutOutcome.Created => created + 1
            case _: PutOutcome.Unchanged => created
          }
        }
      }
      .map { created =>
        SummaryTextReport(
          p.items.size,
          created,
          p.items.size - created,
          p.items.take(MaxReportedKeys).map(_.ref.key)
        )
      }

object SummaryTextWriter:
  /** Object keys kept in a [[SummaryTextReport]]; the counts are always complete. */
  val MaxReportedKeys: Int = 1000

  val ContentType: String = "text/plain; charset=utf-8"

/** The vector loader's read-only question about summary text (D-40 item 2): does the object that a
  * served hit's `textRef` names exist, with exactly the text the record hashes? The loader asks
  * before it advances the shared pointer, so a `textRef` it serves always resolves.
  *
  * A check states the (environment, run scope) of the key layout it uses; the loader refuses a
  * mismatch with its own layout before it does anything.
  */
trait SummaryTextCheck:
  def environment: scholarchain.core.config.DeploymentEnvironment
  def runScope: scholarchain.core.model.RunScope

  /** `Right` when the text object of `summaryId` exists and holds `textHash`;
    * [[StorageError.NotFound]] when it does not; [[StorageError.IntegrityFailure]] when it holds
    * other content. Reads only.
    */
  def verify(summaryId: String, textHash: String): Either[StorageError, Unit]

  /** The ordinary-S3 object that holds the text of `summaryId` (`KeyLayout.summaryText`): the
    * reference an embedding work item carries instead of the text. Pure, no read.
    */
  def textRef(summaryId: String): Either[StorageError, ObjectRef]

/** The check over ordinary S3: one `head` per summary. It calls `head` and nothing else. */
final class ObjectStoreSummaryTextCheck(store: ObjectStore, layout: KeyLayout)
    extends SummaryTextCheck:
  def environment: scholarchain.core.config.DeploymentEnvironment = layout.environment
  def runScope: scholarchain.core.model.RunScope = layout.runScope

  def textRef(summaryId: String): Either[StorageError, ObjectRef] =
    layout.summaryText(summaryId)

  def verify(summaryId: String, textHash: String): Either[StorageError, Unit] =
    for
      ref <- layout.summaryText(summaryId)
      held <- store.head(ref)
      _ <- held match
        case None => Left(StorageError.NotFound(ref.uri))
        case Some(h) if h.contentHash == textHash => Right(())
        case Some(h) =>
          Left(
            StorageError.IntegrityFailure(
              s"${ObjectStoreRules.show(ref.uri)} holds ${ObjectStoreRules.show(h.contentHash)}, " +
                s"not the text hash ${ObjectStoreRules.show(textHash)} of the summary"
            )
          )
    yield ()
