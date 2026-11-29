package scholarchain.storage.vectors

/** Unit prices of the laptop vector load, all in US dollars, for ONE Region (see `region`).
  *
  * HONESTY NOTE (review m5). The AWS documentation pages for Titan Text Embeddings V2 and for S3
  * Vectors state limits but NO prices. The figures in [[LoadPricing.RecordedUnverified]] are
  * RECORDED figures: the list prices the project wrote down earlier (Phase 15 infra report) plus
  * the S3 Vectors logical-GB PUT price, the per-TB query data charge and the per-PUT minimum
  * billable size, which were recalled from the public pricing pages and not re-read. NOBODY HAS
  * VERIFIED THEM. `verifiedOn` is `None` until a human compares them with the pricing pages in
  * `sources` and writes the date in; while it is `None` every banner says "prices UNVERIFIED".
  *
  * Every one is a documented conservative choice: where two bases exist for one charge (PUT by
  * logical size, PUT by vector count) the larger result is used.
  *
  * @param titanPer1kInputTokens
  *   Titan Text Embeddings V2 on-demand, per 1,000 input tokens
  * @param putPerLogicalGb
  *   S3 Vectors PUT, per GB of logical vector data uploaded (key + float32 data + metadata)
  * @param putPerThousandVectors
  *   S3 Vectors PUT priced per 1,000 vectors (the project's earlier record); a bound, used when it
  *   gives the larger figure
  * @param putMinBillableBytes
  *   ASSUMPTION: every PutVectors call is billed for at least this many logical bytes (128 KiB;
  *   recalled from the S3 pricing page, unverified). Applied in [[LoadCost.putBillableBytes]],
  *   which the estimate and the per-PUT charge in the spend ledger both use, so a small batch is
  *   not under-estimated
  * @param storagePerGbMonth
  *   S3 Vectors storage, per GB-month of logical data
  * @param queryPerMillion
  *   S3 Vectors QueryVectors, per million API calls
  * @param queryPerTbProcessed
  *   S3 Vectors query data charge, per TB of vector data the query processes
  * @param region
  *   the AWS Region these prices are for
  * @param sources
  *   the pages a human checks the figures against
  * @param verifiedOn
  *   the date a human verified every figure against `sources`; `None` = unverified
  */
final case class LoadPricing(
    titanPer1kInputTokens: BigDecimal,
    putPerLogicalGb: BigDecimal,
    putPerThousandVectors: BigDecimal,
    putMinBillableBytes: Long,
    storagePerGbMonth: BigDecimal,
    queryPerMillion: BigDecimal,
    queryPerTbProcessed: BigDecimal,
    region: String,
    sources: Vector[String],
    verifiedOn: Option[java.time.LocalDate]
):
  def titanUsd(tokens: Long): BigDecimal = titanPer1kInputTokens * BigDecimal(tokens) / 1000

  def isVerified: Boolean = verifiedOn.isDefined

  /** One line for a banner: the Region, the verification state and the date. */
  def verification: String = verifiedOn match
    case Some(d) => s"prices for $region, verified by a human on $d"
    case None => s"prices for $region: prices UNVERIFIED - human re-check required"

object LoadPricing:
  val Sources: Vector[String] = Vector(
    "https://aws.amazon.com/bedrock/pricing/",
    "https://aws.amazon.com/s3/pricing/"
  )

  val RecordedUnverified: LoadPricing = LoadPricing(
    titanPer1kInputTokens = BigDecimal("0.00002"),
    putPerLogicalGb = BigDecimal("0.20"),
    putPerThousandVectors = BigDecimal("0.005"),
    putMinBillableBytes = 131072L,
    storagePerGbMonth = BigDecimal("0.06"),
    queryPerMillion = BigDecimal("2.50"),
    queryPerTbProcessed = BigDecimal("0.004"),
    region = "us-east-1",
    sources = Sources,
    verifiedOn = None
  )

  /** One gigabyte and one terabyte, decimal (the larger charge per byte). */
  val BytesPerGb: BigDecimal = BigDecimal(1000000000L)
  val BytesPerTb: BigDecimal = BigDecimal(1000000000000L)

/** The input-token estimate. Titan Text Embeddings V2 bills per input token and returns the real
  * count (`inputTextTokenCount`) with every answer; this is only the figure used BEFORE a call.
  *
  * Method: no tokenizer is linked, so the bound is [[CharsPerToken]] characters per token (English
  * prose is nearer 4 to 4.5, so this over-estimates by a quarter to a third on prose, and still
  * covers identifier-heavy text, which tokenizes more finely). Rounded up, at least 1.
  */
object TokenEstimator:
  val CharsPerToken: Int = 3

  def estimate(text: String): Int =
    if text == null || text.isEmpty then 1
    else math.max(1, (text.length + CharsPerToken - 1) / CharsPerToken)

/** The most a load may be allowed to cost: USD 0.50 (work order P16-V2-S1). The cap is a parameter
  * that defaults to the maximum and can only be lowered; raising it needs a code change.
  */
object CostCap:
  val MaxUsd: BigDecimal = BigDecimal("0.50")

  def parse(value: Option[String]): Either[String, BigDecimal] =
    value match
      case None => Right(MaxUsd)
      case Some(v) =>
        scala.util.Try(BigDecimal(v)).toOption.filter(_ > 0) match
          case None => Left("--max-cost-usd must be a positive decimal number")
          case Some(n) if n > MaxUsd => Left(s"--max-cost-usd must not be above ${MaxUsd.toString}")
          case Some(n) => Right(n)

/** What a load is expected to cost, by part. All amounts are USD.
  *
  * @param embedTokens
  *   input tokens still to be embedded (an estimate), plus the tokens already spent by earlier runs
  *   in the same ledger (actual)
  * @param putUsd
  *   S3 Vectors PUT for every planned vector (the larger of the logical-GB and per-vector bases)
  * @param storageMonthUsd
  *   one month of S3 Vectors storage for every planned vector
  * @param queryUsd
  *   the planned retrieval queries: S3 Vectors query charges plus the Titan call that embeds each
  *   query text
  * @param per1000QueriesUsd
  *   the same query cost for 1,000 queries
  */
final case class CostBreakdown(
    embedTokens: Long,
    embedUsd: BigDecimal,
    putUsd: BigDecimal,
    storageMonthUsd: BigDecimal,
    plannedQueries: Int,
    queryUsd: BigDecimal,
    per1000QueriesUsd: BigDecimal
):
  def totalUsd: BigDecimal = embedUsd + putUsd + storageMonthUsd + queryUsd

  /** Everything but the embedding of the units not yet embedded: reserved for the whole plan. */
  def reservedUsd: BigDecimal = putUsd + storageMonthUsd + queryUsd

object LoadCost:
  /** Tokens assumed for the text of one retrieval query (a question of a few dozen words). */
  val QueryTokens: Int = 64

  /** The size of one vector as S3 Vectors counts logical data: key, float32 data, metadata JSON. */
  def vectorBytes(key: String, dimension: Int, metadataJson: String): Long =
    key.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong + 4L * dimension +
      metadataJson.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong

  private def money(d: BigDecimal): BigDecimal = d.setScale(6, BigDecimal.RoundingMode.UP)

  /** The logical bytes S3 Vectors bills for ONE PutVectors call carrying `batchBytes`: at least
    * [[LoadPricing.putMinBillableBytes]] (the per-PUT minimum billing assumption).
    */
  def putCallBillableBytes(pricing: LoadPricing, batchBytes: Long): Long =
    math.max(batchBytes, pricing.putMinBillableBytes)

  /** The logical bytes billed for putting `unitBytes` (in plan order, one index after another) in
    * calls of at most `putBatch` vectors: the loader batches inside one index only, so a call never
    * spans two indexes. `indexOf` gives the index of each unit.
    */
  def putBillableBytes[A](
      pricing: LoadPricing,
      units: Seq[A],
      indexOf: A => String,
      bytesOf: A => Long,
      putBatch: Int
  ): (Long, Long) =
    val groups = units.foldLeft(Vector.empty[Vector[A]]) { (acc, u) =>
      if acc.nonEmpty && indexOf(acc.last.head) == indexOf(u) && acc.last.size < putBatch then
        acc.init :+ (acc.last :+ u)
      else acc :+ Vector(u)
    }
    (
      groups.map(g => putCallBillableBytes(pricing, g.map(bytesOf).sum)).sum,
      groups.size.toLong
    )

  /** @param spentTokens
    *   actual tokens of earlier runs; @param remainingTokens estimate to embed
    * @param putBillableBytes
    *   the bytes the PUT calls are billed for, per-PUT minimum applied ([[putBillableBytes]]); the
    *   PUT charge is the larger of this by size and the per-vector basis
    */
  def estimate(
      pricing: LoadPricing,
      spentTokens: Long,
      remainingTokens: Long,
      vectors: Long,
      logicalBytes: Long,
      plannedQueries: Int,
      putBillableBytes: Long = 0L
  ): CostBreakdown =
    val byGb =
      pricing.putPerLogicalGb * BigDecimal(math.max(logicalBytes, putBillableBytes)) /
        LoadPricing.BytesPerGb
    val byCount = pricing.putPerThousandVectors * BigDecimal(vectors) / 1000
    val put = byGb.max(byCount)
    val storage = pricing.storagePerGbMonth * BigDecimal(logicalBytes) / LoadPricing.BytesPerGb
    // each query is assumed to process the whole planned data (all five indexes: an upper bound)
    val perQuery =
      pricing.queryPerMillion / 1000000 +
        pricing.queryPerTbProcessed * BigDecimal(logicalBytes) / LoadPricing.BytesPerTb +
        pricing.titanUsd(QueryTokens)
    CostBreakdown(
      embedTokens = spentTokens + remainingTokens,
      embedUsd = money(pricing.titanUsd(spentTokens + remainingTokens)),
      putUsd = money(put),
      storageMonthUsd = money(storage),
      plannedQueries = plannedQueries,
      queryUsd = money(perQuery * plannedQueries),
      per1000QueriesUsd = money(perQuery * 1000)
    )

  /** The charge of one PutVectors call of `vectors` vectors and `batchBytes` logical bytes: the
    * larger of the by-size basis (per-PUT minimum applied) and the per-vector basis. Used for the
    * spend ledger, one entry per acknowledged call.
    */
  def putCallUsd(pricing: LoadPricing, vectors: Int, batchBytes: Long): BigDecimal =
    val bySize =
      pricing.putPerLogicalGb * BigDecimal(putCallBillableBytes(pricing, batchBytes)) /
        LoadPricing.BytesPerGb
    bySize.max(pricing.putPerThousandVectors * BigDecimal(vectors) / 1000)

  /** One month of storage for `batchBytes` logical bytes. */
  def storageMonthUsd(pricing: LoadPricing, batchBytes: Long): BigDecimal =
    pricing.storagePerGbMonth * BigDecimal(batchBytes) / LoadPricing.BytesPerGb

/** The running cost check of one load (work order: refuse to continue once the cumulative estimated
  * cost would exceed the cap).
  *
  * Cumulative cost = everything the cross-run spend ledger already holds when the run starts (all
  * activities, all output directories) + the charges still to come for the rest of the plan (PUT,
  * storage, planned queries) + Titan at the tokens ACTUALLY billed by this run + the next call's
  * estimated tokens. `admit` is asked before every Titan call and says no, with no call made, as
  * soon as that sum would pass the cap.
  */
final class CostGuard(
    val capUsd: BigDecimal,
    pricing: LoadPricing,
    reservedUsd: BigDecimal,
    spentTokens: Long,
    committedUsd: BigDecimal = BigDecimal(0)
):
  private var runTokens: Long = 0L

  /** Tokens billed: those already in this directory's ledger plus this run's. */
  def actualTokens: Long = synchronized(spentTokens + runTokens)

  /** Titan cost of the tokens billed by THIS run (earlier spend is in `committedUsd`). */
  def embedUsd: BigDecimal = synchronized(pricing.titanUsd(runTokens))

  /** Everything already on the cross-run spend ledger when the run started, the charges reserved
    * for the rest of the plan, and this run's embedding cost so far.
    */
  def cumulativeUsd: BigDecimal = committedUsd + reservedUsd + embedUsd

  def admit(nextEstimatedTokens: Int): Either[String, Unit] = synchronized {
    val projected = committedUsd + reservedUsd + pricing.titanUsd(runTokens + nextEstimatedTokens)
    if projected > capUsd then
      Left(
        s"cost cap reached: the next call would take the estimated cost to " +
          s"USD ${projected.setScale(6, BigDecimal.RoundingMode.UP)}, over the cap of USD $capUsd"
      )
    else Right(())
  }

  /** Adds the tokens a finished (or unusable but billed) Titan call reported. */
  def record(actualTokensOfCall: Int): Unit = synchronized { runTokens += actualTokensOfCall }
