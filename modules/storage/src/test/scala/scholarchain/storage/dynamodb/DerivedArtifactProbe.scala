package scholarchain.storage.dynamodb

import scala.compiletime.testing.{typeCheckErrors, Error}

/** Compiles constructor calls from inside the package `scholarchain.storage.dynamodb`, where the
  * former `private[dynamodb]` constructor was reachable (D-21 n-1). Test scope only.
  */
object DerivedArtifactProbe:
  /** Errors for building a `DerivedArtifact` by hand from this package: must be an access error. */
  def construct: List[Error] =
    typeCheckErrors("new ArtifactRegistry.DerivedArtifact(null)")

  def constructSubclass: List[Error] =
    typeCheckErrors("new ArtifactRegistry.DerivedArtifact(null) { }")

  /** Positive control: the type and the null descriptor type-check from this package. */
  def control: List[Error] =
    typeCheckErrors("val x: ArtifactRegistry.DerivedArtifact = null")
