package scholarchain.storage.vectors

import scholarchain.storage.spend.{SpendActivity, SpendLedger, SpendRecord}

/** The laptop load's view of the cross-run [[SpendLedger]]: turns what the load did into charges.
  *
  * Titan: the tokens the service billed per answered call (`titan-billed`; `titan-unusable-billed`
  * for an answer the embedder refused; `titan-unusable-estimated` when that answer carried no count
  * and the loader's own token estimate is charged). S3 Vectors: one `s3vectors-put` charge per
  * PutVectors call the service accepted (by-size basis with the per-PUT minimum
  * [[LoadPricing.putMinBillableBytes]], or the per-vector basis, whichever is larger) and one
  * `s3vectors-storage-month` charge (one month of storage for the bytes put). Planned retrieval
  * queries are not recorded here: they are a projection, and the retrieval program records what it
  * really spends.
  *
  * @param runDir
  *   the output directory of the load (absolute), the ledger line's run directory
  * @param loadKey
  *   what is being loaded, see [[LoadSpend.loadKey]]
  */
final class LoadSpend(
    ledger: SpendLedger,
    pricing: LoadPricing,
    runDir: String,
    loadKey: String
):
  private def rec(kind: String, tokens: Long, calls: Long, usd: BigDecimal) =
    ledger.record(
      SpendRecord(SpendActivity.VectorLoad, kind, runDir, tokens, calls, usd, Some(loadKey))
    ).left.map(e => s"the spend ledger could not be written: ${e.message}")

  def total: BigDecimal = ledger.total

  /** Is the next Titan call (estimated at `nextTokens`) within the cap, counting everything on the
    * ledger?
    */
  def admit(nextTokens: Int): Either[String, Unit] = ledger.admit(pricing.titanUsd(nextTokens))

  def titan(tokens: Int, unusable: Boolean, estimated: Boolean): Either[String, Unit] =
    val kind =
      if !unusable then "titan-billed"
      else if estimated then "titan-unusable-estimated"
      else "titan-unusable-billed"
    rec(kind, tokens.toLong, 1L, pricing.titanUsd(tokens.toLong))

  def put(vectors: Int, batchBytes: Long): Either[String, Unit] =
    for
      _ <- rec("s3vectors-put", 0L, 1L, LoadCost.putCallUsd(pricing, vectors, batchBytes))
      _ <- rec("s3vectors-storage-month", 0L, 0L, LoadCost.storageMonthUsd(pricing, batchBytes))
    yield ()

object LoadSpend:
  /** The identity of a load: the vector bucket, the five index names (sorted) and the embedding
    * model ID and version. Two loads with the same key write the same vectors, so a second output
    * directory for the same key is refused unless it is a declared resume (`--resume-from`).
    */
  def loadKey(
      vectorBucket: String,
      indexNames: Seq[String],
      modelId: String,
      modelVersion: String
  ): String =
    s"bucket=$vectorBucket;indexes=${indexNames.sorted.mkString(",")};model=$modelId@$modelVersion"
