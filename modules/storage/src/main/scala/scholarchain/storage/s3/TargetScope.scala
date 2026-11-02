package scholarchain.storage.s3

import java.nio.charset.StandardCharsets.UTF_8

import upickle.default.ReadWriter
import upickle.implicits.allowUnknownKeys

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.RunScope
import scholarchain.storage.StorageError

/** The scope an S3 load target records about itself (human decision D-05). The marker's
  * `environment` must be a core deployment environment (`dev` or `staging`); anything else is
  * `Invalid` and the marker is left untouched (D-12 m1).
  *
  * A load target is one bucket in one environment. It records its run scope in one marker object,
  * `scholarchain-target/env=<env>/scope.json` ([[KeyLayout.scopeMarker]]), written once with a
  * conditional put and never replaced. Every S3 load calls [[TargetScope.verifyOrClaim]] before it
  * writes: a run whose scope or environment differs from the marker is refused, so a bounded run
  * and a full run can never share an S3 load target. To run both scopes in one environment, a
  * deployment configures different buckets for them.
  *
  * The marker holds no timestamp and no run ID, so two loaders that claim the same new target at
  * the same time write byte-identical content and the second put is a no-op.
  */
@allowUnknownKeys(false)
final case class TargetScopeMarker(
    markerVersion: String,
    environment: String,
    runScope: String
) derives ReadWriter

object TargetScope:
  val MarkerVersion: String = "s3-target-scope-v1"

  enum Result:
    /** The marker was absent and this call wrote it. */
    case Claimed

    /** The marker was present and agrees with this load. */
    case Verified

  def markerFor(layout: RuntimeKeys): TargetScopeMarker =
    TargetScopeMarker(MarkerVersion, layout.environment.wire, layout.runScope.wire)

  /** Reads the marker for `zone`'s bucket. Absent is `Right(None)`; malformed is an error. */
  def read(
      store: ObjectStore,
      layout: KeyLayout,
      zone: StorageZone
  ): Either[StorageError, Option[TargetScopeMarker]] =
    layout.scopeMarker(zone).flatMap(readAt(store, _))

  def read(
      store: ObjectStore,
      layout: RuntimeKeys,
      zone: RuntimeZone
  ): Either[StorageError, Option[TargetScopeMarker]] =
    layout.scopeMarker(zone).flatMap(readAt(store, _))

  private def readAt(
      store: ObjectStore,
      ref: ObjectRef
  ): Either[StorageError, Option[TargetScopeMarker]] =
    for
      got <- store.get(ref, 4096)
      marker <- got match
        case None => Right(None)
        case Some(o) =>
          parse(o.text, ref.uri).map(Some(_))
    yield marker

  private def parse(text: String, where: String): Either[StorageError, TargetScopeMarker] =
    try
      val m = upickle.default.read[TargetScopeMarker](text)
      val problems =
        (if m.markerVersion != MarkerVersion then
           Vector(
             s"markerVersion ${ObjectStoreRules.show(m.markerVersion)} is not $MarkerVersion"
           )
         else Vector.empty) ++
          (if !DeploymentEnvironment.values.exists(_.wire == m.environment) then
             Vector(
               s"environment ${ObjectStoreRules.show(m.environment)} is not " +
                 DeploymentEnvironment.values.map(_.wire).mkString(" or ")
             )
           else Vector.empty) ++
          (if RunScope.parse(m.runScope).isLeft then
             Vector(s"runScope ${ObjectStoreRules.show(m.runScope)} is not bounded or full")
           else Vector.empty)
      if problems.isEmpty then Right(m) else Left(StorageError.Invalid(where, problems))
    catch
      case scala.util.control.NonFatal(e) =>
        Left(
          StorageError.Invalid(
            where,
            Vector(ObjectStoreRules.show(Option(e.getMessage).getOrElse(e.getClass.getSimpleName)))
          )
        )

  private def compare(
      recorded: TargetScopeMarker,
      layout: RuntimeKeys,
      where: String
  ): Either[StorageError, Unit] =
    val want = markerFor(layout)
    if recorded.environment != want.environment then
      Left(StorageError.ScopeMismatch(
        where + " (environment)",
        want.environment,
        recorded.environment
      ))
    else if recorded.runScope != want.runScope then
      Left(StorageError.ScopeMismatch(where + " (runScope)", want.runScope, recorded.runScope))
    else Right(())

  /** Read-only check: the target must already record this layout's scope and environment. */
  def verify(
      store: ObjectStore,
      layout: KeyLayout,
      zone: StorageZone
  ): Either[StorageError, Unit] =
    layout.scopeMarker(zone).flatMap(verifyAt(store, layout, _))

  def verify(
      store: ObjectStore,
      layout: RuntimeKeys,
      zone: RuntimeZone
  ): Either[StorageError, Unit] =
    layout.scopeMarker(zone).flatMap(verifyAt(store, layout, _))

  private def verifyAt(
      store: ObjectStore,
      layout: RuntimeKeys,
      ref: ObjectRef
  ): Either[StorageError, Unit] =
    readAt(store, ref).flatMap {
      case None => Left(StorageError.TargetNotClaimed(ref.uri))
      case Some(m) => compare(m, layout, ref.uri)
    }

  /** Verifies the marker, or writes it when the target has none. Never replaces a marker. */
  def verifyOrClaim(
      store: ObjectStore,
      layout: KeyLayout,
      zone: StorageZone
  ): Either[StorageError, Result] =
    layout.scopeMarker(zone).flatMap(claimAt(store, layout, _))

  def verifyOrClaim(
      store: ObjectStore,
      layout: RuntimeKeys,
      zone: RuntimeZone
  ): Either[StorageError, Result] =
    layout.scopeMarker(zone).flatMap(claimAt(store, layout, _))

  private def claimAt(
      store: ObjectStore,
      layout: RuntimeKeys,
      ref: ObjectRef
  ): Either[StorageError, Result] =
    readAt(store, ref).flatMap {
      case Some(m) => compare(m, layout, ref.uri).map(_ => Result.Verified)
      case None =>
        val body = upickle.default.write(markerFor(layout), indent = 2).getBytes(UTF_8)
        store.putIfAbsent(ref, body, "application/json", Map.empty).flatMap {
          case PutOutcome.Created(_) => Right(Result.Claimed)
          case PutOutcome.Unchanged(_) => Right(Result.Verified)
        } match
          // Another loader claimed the target between our read and put with a different scope:
          // the put is a conflict; report it as the scope mismatch it is.
          case Left(_: StorageError.ConflictingContent) =>
            readAt(store, ref).flatMap {
              case Some(m) => compare(m, layout, ref.uri).map(_ => Result.Verified)
              case None => Left(StorageError.TargetNotClaimed(ref.uri))
            }
          case other => other
    }
