package scholarchain.storage

import scholarchain.storage.s3.ObjectStoreRules

/** Failures a storage port or loader can report. Every port method returns
  * `Either[StorageError, _]` instead of throwing, so a caller can tell a refusal from a transient
  * fault.
  *
  * Only `Transient` may be retried, and only under a bounded policy (a loader or adapter concern,
  * never an unbounded loop). Every other case is final for the request that produced it.
  *
  * Message safety (D-09 m2, D-12 m1): a value that came from a manifest, a metrics file, a marker
  * or a file name is shown in a message only through
  * [[scholarchain.storage.s3.ObjectStoreRules.show]] (quoted, `\` and `"` escaped, everything
  * outside printable ASCII written as `\uXXXX`). As a backstop, every `message` here also passes
  * through [[StorageError.ascii]], so no message can carry a control, bidirectional or other
  * non-ASCII character even when a call site forgot to escape a value (URIs, object names, free
  * text). `ascii` is idempotent on text that is already escaped.
  */
sealed trait StorageError:
  def message: String
  def transient: Boolean = false

object StorageError:
  /** Writes every UTF-16 unit outside printable ASCII (U+0020 to U+007E) as `\uXXXX`. Unlike
    * [[scholarchain.storage.s3.ObjectStoreRules.show]] it adds no quotes and leaves `\` and `"`
    * alone, so applying it to already-escaped text changes nothing.
    */
  def ascii(s: String): String =
    if s == null then "null"
    else if s.forall(c => c >= 0x20 && c <= 0x7e) then s
    else
      val sb = new StringBuilder
      s.foreach { c =>
        if c >= 0x20 && c <= 0x7e then sb += c else sb ++= f"\\u${c.toInt}%04X"
      }
      sb.toString

  private def shown(s: String): String = ObjectStoreRules.show(s)

  /** The caller passed a value the port refuses (bad key, bad bucket, bad metadata, bad page size).
    */
  final case class InvalidArgument(text: String) extends StorageError:
    def message: String = ascii(text)

  /** An object or request exceeds a bound. `limit` is the bound that was applied. */
  final case class TooLarge(what: String, actual: Long, limit: Long) extends StorageError:
    def message: String = s"${ascii(what)} is $actual, over the limit of $limit"

  /** A conditional put found an object with this key and DIFFERENT content. The existing object is
    * never replaced (law 3: a key never silently refers to different content).
    */
  final case class ConflictingContent(uri: String, existingHash: String, attemptedHash: String)
      extends StorageError:
    def message: String =
      s"${ascii(uri)} already holds ${ascii(existingHash)}; refusing to replace it with " +
        ascii(attemptedHash)

  /** An object that was required does not exist. */
  final case class NotFound(uri: String) extends StorageError:
    def message: String = s"object not found: ${ascii(uri)}"

  /** A manifest or stored record is missing fields, malformed, or internally inconsistent. */
  final case class Invalid(what: String, problems: Vector[String]) extends StorageError:
    def message: String = s"${ascii(what)} is invalid: ${problems.map(ascii).mkString("; ")}"

  /** The run may not be loaded (not COMPLETE, not loadable, or the completion marker is absent). */
  final case class NotLoadable(reason: String) extends StorageError:
    def message: String = s"run is not loadable: ${ascii(reason)}"

  /** The run's scope or environment does not match what the target records (D-05). The fields hold
    * the raw values; the message shows `expected` and `recorded` quoted and escaped.
    */
  final case class ScopeMismatch(where: String, expected: String, recorded: String)
      extends StorageError:
    def message: String =
      s"scope mismatch at ${ascii(where)}: this load is ${shown(expected)} but the target " +
        s"records ${shown(recorded)}"

  /** The target has no recorded scope and the operation was not allowed to claim it. */
  final case class TargetNotClaimed(where: String) extends StorageError:
    def message: String =
      s"${ascii(where)} has no recorded run scope; it must be claimed before use"

  /** A state change was refused because the stored state is not the one the caller saw: another
    * writer got there first (a version or status mismatch), or the record has expired. Nothing was
    * written. `expected` and `actual` are short state descriptions, shown quoted and escaped.
    */
  final case class StaleState(where: String, expected: String, actual: String) extends StorageError:
    def message: String =
      s"stale state at ${ascii(where)}: expected ${shown(expected)} but found ${shown(actual)}"

  /** A read asked for a window the graph's current run does not serve (D-33 item 3). It is a
    * distinct outcome, not `InvalidArgument`: the request is well formed, the graph just holds no
    * data of that run for that window, and an empty answer would read as "no collaboration". A
    * caller (a service) matches on this case to answer "window not available" instead of "bad
    * request". `window` is the window key (`2015-2019`), `servedWindows` the pointer's window set.
    * Nothing was queried.
    */
  final case class WindowNotServed(window: String, runId: String, servedWindows: Vector[String])
      extends StorageError:
    def message: String =
      s"window ${ascii(window)} is not served: the current run ${ascii(runId)} covers " +
        (if servedWindows.isEmpty then "no window" else servedWindows.map(ascii).mkString(", "))

  /** Content read back does not match what its record says (hash, run ID, or scope disagree). */
  final case class IntegrityFailure(text: String) extends StorageError:
    def message: String = ascii(text)

  /** A vector index that a loader or reader needs does not exist (S4c, D-39 item 4). Indexes are
    * created by Terraform only (infra-engineer, Phase 12), never at run time, so the answer to a
    * missing index is this refusal naming the expected index, not a create call. `index` is
    * `<vector bucket>/<index name>`.
    */
  final case class IndexMissing(index: String) extends StorageError:
    def message: String =
      s"vector index ${shown(index)} does not exist; it is created by Terraform (infra-engineer), " +
        "never at run time"

  /** A vector read has no run to serve: no load has completed, so the shared current-run pointer is
    * absent. Nothing was queried (S4c, D-29 pattern).
    */
  final case class NoCurrentRun(where: String) extends StorageError:
    def message: String =
      s"${ascii(where)} has no current-run pointer: no vector load has completed, so there is " +
        "nothing to serve"

  /** A query vector was produced by a different embedding model (ID, version, dimension or metric)
    * than the one the served run was loaded with. Distances between such vectors mean nothing, so
    * the query is refused before it is sent. `expected` is the served run's model, `got` the
    * query's; both are short fingerprints.
    */
  final case class EmbeddingModelMismatch(expected: String, got: String) extends StorageError:
    def message: String =
      s"query embedding model ${shown(got)} is not the model ${shown(expected)} the served run " +
        "was loaded with"

  /** A fault that may succeed on retry (throttling, timeout, 5xx). Adapters map these only. */
  final case class Transient(text: String) extends StorageError:
    def message: String = ascii(text)
    override def transient: Boolean = true
