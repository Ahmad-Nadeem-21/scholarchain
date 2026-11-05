package scholarchain.storage.contract

import org.scalactic.source.Position
import org.scalatest.Tag
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.StorageError

/** The ScalaTest tag every live (real AWS) instantiation of a contract suite carries. Its name is
  * the one `sbt check` excludes (`-l scholarchain.RequiresAws` in `build.sbt`), the same name as
  * the `RequiresAws` tag of the cross-module tests.
  */
object RequiresAws extends Tag("scholarchain.RequiresAws")

/** What a store harness can do beyond the port itself. A contract case that needs a capability the
  * harness does not declare is registered as IGNORED, with the missing capability in its name, so a
  * live run lists every case it did not run. A case is never skipped silently.
  */
enum Capability:
  /** The harness counts applied writes and port calls that reached the store (a fake can). */
  case Counters

  /** The harness can make the next port calls fail with a transient fault (a fake can). */
  case FaultInjection

  /** The harness controls time (lease expiry): a fake moves its clock, a live harness would sleep.
    */
  case ControllableClock

  /** The case writes or reads many or large objects and costs real money or time against AWS. A
    * live instantiation enables it only on purpose.
    */
  case Costly

  /** The case checks pure rules or the port's shape and touches no store; one run is enough, so a
    * live instantiation need not repeat it.
    */
  case PureRules

  /** The oversize-merged-update ordering of DynamoDB (decision D-22 Q-A): whether an oversize
    * merged `UpdateItem` is reported before or after the condition is evaluated. The fake reports
    * it before; the live run is what settles it, so a live harness declares this only after it has.
    */
  case OversizeUpdateOrder

  /** The case needs a store built with a deliberately tiny limit (for example an 8-byte object
    * bound); a real service cannot be configured that way.
    */
  case TinyLimits

  /** The harness can show what the store holds out of band (a fake can; a live graph cannot be
    * inspected without a second, privileged connection).
    */
  case Inspection

  /** The case reads and writes through the storage fixtures that the harness seeds (a fake loads
    * them in memory); a live harness declares it once it can seed the same fixture.
    */
  case SeededFixture

  /** The queue recognises a work key sent in an EARLIER call that is still pending (the in-process
    * fake does; an SQS standard queue cannot, so the same work asked twice is two messages).
    */
  case PendingDedupe

  /** The queue tells a spent or superseded receipt from a live one (the in-process fake does; an
    * SQS standard queue accepts a delete with an old but well-formed receipt).
    */
  case StrictReceipts

/** Shared plumbing of the contract suites: capability-gated registration of cases, the extra tags a
  * live instantiation adds, and the `ok`/`err` helpers.
  *
  * A contract suite is an abstract class parameterised by a harness factory. The in-memory fake
  * instantiates it in the default build; a live spec in a later step instantiates it with a real
  * adapter, tagged [[RequiresAws]], with `contractTags = Seq(RequiresAws)`. Every case builds its
  * own harness, so a case never sees another case's state. A live harness isolates a case with a
  * unique key prefix, and offers [[Harness.cleanup]] for the (non-destructive) release of what it
  * holds. Nothing in a contract suite deletes data.
  */
trait ContractSuite extends AnyFunSuite:

  /** What the harness under test can do. A `def`, not a `val`: cases are registered while the
    * abstract class is being constructed.
    */
  def capabilities: Set[Capability] = Capability.values.toSet

  /** Tags added to every case. A live instantiation returns `Seq(RequiresAws)`. */
  def contractTags: Seq[Tag] = Seq.empty

  protected final def has(c: Capability): Boolean = capabilities.contains(c)

  /** Registers a case. When the harness lacks a needed capability, the case is registered as
    * ignored under a name that says which capability is missing.
    */
  protected final def contractTest(name: String, needs: Capability*)(body: => Any)(using
      pos: Position
  ): Unit =
    val missing = needs.filterNot(has)
    if missing.isEmpty then test(name, contractTags*)(body)
    else ignore(s"$name [not run: needs ${missing.mkString(", ")}]", contractTags*)(body)

  /** Runs a part of a case only when the harness has the capability; otherwise says so in the test
    * report. For the secondary assertions of a case whose main subject works on every harness.
    */
  protected final def whenCapable(c: Capability, what: String)(body: => Any): Unit =
    if has(c) then
      body
      ()
    else info(s"not checked ($c missing): $what")

  protected final def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  protected final def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))
