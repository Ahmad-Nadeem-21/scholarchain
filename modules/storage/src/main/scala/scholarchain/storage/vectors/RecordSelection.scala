package scholarchain.storage.vectors

import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}
import java.nio.file.{Files, Paths}
import java.security.MessageDigest

import scala.util.control.NonFatal

import scholarchain.storage.StorageError
import scholarchain.storage.s3.{ObjectRef, ObjectStore, S3Location}

/** Which side of the deterministic hold-out a selection takes. */
enum HoldoutMode:
  /** The loader's side: every record EXCEPT the held-out ones. */
  case Exclude

  /** The enqueue side (experiment C): ONLY the held-out ones. */
  case Only

/** A deterministic hold-out: a record is held out when `bucket(vectorKey, modulus) == 0`.
  *
  * @param modulus
  *   2 to [[RecordSelection.MaxHoldoutModulus]]; about `1/modulus` of the records are held out
  */
final case class Holdout(modulus: Int, mode: HoldoutMode)

/** What a [[RecordSelection]] did to a list of records.
  *
  * @param kept
  *   the admitted records, in their original order
  * @param deselected
  *   records left out by the hold-out or the allowlist
  * @param allowlistUnmatched
  *   allowlist keys that name no record of the run (a stale or mistyped list); 0 without one
  */
final case class Selected(
    kept: Vector[SummaryRecord],
    deselected: Int,
    allowlistUnmatched: Int
)

/** The records of a run that a loader or an enqueue is allowed to touch (D-07 items 4 and 15).
  *
  * Two independent filters, both off by default (`RecordSelection.All` changes nothing):
  *
  *   - an ALLOWLIST of vector keys (the prioritised works for the first session): only those
  *     records are admitted;
  *   - a deterministic HOLD-OUT by key hash: [[Holdout]] with [[HoldoutMode.Exclude]] (the batch
  *     loader never embeds the held-out records) or [[HoldoutMode.Only]] (the enqueue takes exactly
  *     them, for the scale-out experiment).
  *
  * The rule is a pure function of the vector key and the modulus, so it is stable across runs,
  * machines and record order, and the Exclude and Only sides partition the records exactly:
  * `bucket(key, m) = unsigned(first 8 bytes of SHA-256(UTF-8 key)) mod m`; held out when it is 0.
  * With both filters, a record must pass both.
  */
final case class RecordSelection(
    allowlist: Option[Set[String]] = None,
    holdout: Option[Holdout] = None
):
  def isAll: Boolean = allowlist.isEmpty && holdout.isEmpty

  /** Whether `key` is in the held-out set of the configured modulus (false without a hold-out). */
  def isHeldOut(key: String): Boolean =
    holdout.exists(h => RecordSelection.inHoldout(key, h.modulus))

  def admits(key: String): Boolean =
    allowlist.forall(_.contains(key)) && holdout.forall { h =>
      val held = RecordSelection.inHoldout(key, h.modulus)
      h.mode match
        case HoldoutMode.Exclude => !held
        case HoldoutMode.Only => held
    }

  def apply(records: Vector[SummaryRecord]): Selected =
    if isAll then Selected(records, 0, 0)
    else
      val kept = records.filter(r => admits(r.vectorKey))
      val unmatched = allowlist.fold(0) { keys =>
        val present = records.iterator.map(_.vectorKey).filter(keys.contains).toSet
        keys.size - present.size
      }
      Selected(kept, records.size - kept.size, unmatched)

object RecordSelection:
  val All: RecordSelection = RecordSelection()

  val MinHoldoutModulus: Int = 2
  val MaxHoldoutModulus: Int = 1000000

  /** The hash bucket of a vector key, in `[0, modulus)`. */
  def bucket(key: String, modulus: Int): Int =
    require(modulus >= 1, "modulus must be positive")
    val digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8))
    val head = ByteBuffer.wrap(digest, 0, 8).getLong
    java.lang.Long.remainderUnsigned(head, modulus.toLong).toInt

  def inHoldout(key: String, modulus: Int): Boolean = bucket(key, modulus) == 0

  def holdoutProblem(modulus: Int): Option[String] =
    Option.when(modulus < MinHoldoutModulus || modulus > MaxHoldoutModulus)(
      s"the hold-out modulus must be a whole number in $MinHoldoutModulus..$MaxHoldoutModulus"
    )

/** A file of vector keys: the allowlist of the prioritised works.
  *
  * Format: UTF-8 text, one key per line; blank lines and lines starting with `#` are ignored; a key
  * is 1 to [[MaxKeyChars]] printable ASCII characters with no space. Bounded: at most [[MaxKeys]]
  * keys and [[MaxFileBytes]] bytes; an empty list is refused (it would select nothing). Messages
  * name the problem, never a key or the path.
  */
object KeyAllowlist:
  val MaxKeys: Int = 5000
  val MaxKeyChars: Int = 256
  val MaxFileBytes: Long = 1024L * 1024L

  def parse(lines: Iterable[String]): Either[String, Set[String]] =
    val keys = lines.iterator
      .map(_.trim)
      .filter(l => l.nonEmpty && !l.startsWith("#"))
      .toVector
    if keys.exists(k => k.length > MaxKeyChars || !k.forall(c => c >= '!' && c <= '~')) then
      Left(
        s"a key in the keys file is not 1 to $MaxKeyChars printable ASCII characters without spaces"
      )
    else
      val distinct = keys.toSet
      if distinct.isEmpty then Left("the keys file holds no key")
      else if distinct.size > MaxKeys then
        Left(s"the keys file holds ${distinct.size} keys, the limit is $MaxKeys")
      else Right(distinct)

  /** The keys at `source`: an `s3://bucket/key` URI (read through `store`, at most
    * [[MaxFileBytes]]) or a local file path. Every refusal is a fixed text that never repeats the
    * URI, the path or a key (the S3 error text is dropped too: it may echo the key).
    */
  def readFrom(source: String, store: ObjectStore): Either[String, Set[String]] =
    if source != null && source.regionMatches(true, 0, "s3://", 0, 5) then readS3(source, store)
    else read(source)

  private def readS3(uri: String, store: ObjectStore): Either[String, Set[String]] =
    val ref = S3Location.parse(uri).toOption.filter(_.prefix.nonEmpty).flatMap(l =>
      ObjectRef.of(l.bucket, l.prefix).toOption
    )
    ref match
      case None => Left("the keys file location is not a valid s3://bucket/key")
      case Some(r) =>
        val got =
          try store.get(r, MaxFileBytes)
          catch case NonFatal(_) => Left(StorageError.Transient("keys file read"))
        got match
          case Left(_: StorageError.TooLarge) => Left(s"the keys file is over $MaxFileBytes bytes")
          case Left(_) => Left("the keys file could not be read from S3")
          case Right(None) => Left("the keys file does not exist")
          case Right(Some(o)) => decode(o.bytes)

  private def decode(bytes: Array[Byte]): Either[String, Set[String]] =
    try
      val decoder = StandardCharsets.UTF_8
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
      val text = decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString
      parse(text.split("\r?\n", -1).toVector)
    catch case _: CharacterCodingException => Left("the keys file is not valid UTF-8")

  def read(path: String): Either[String, Set[String]] =
    try
      val p = Paths.get(path)
      if !Files.isRegularFile(p) then Left("the keys file does not exist or is not a file")
      else if Files.size(p) > MaxFileBytes then
        Left(s"the keys file is over $MaxFileBytes bytes")
      else
        decode(Files.readAllBytes(p))
    catch case NonFatal(_) => Left("the keys file could not be read")
