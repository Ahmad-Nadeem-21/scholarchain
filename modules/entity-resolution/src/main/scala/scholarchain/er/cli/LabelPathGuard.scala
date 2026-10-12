package scholarchain.er.cli

import java.nio.file.Path

import scala.jdk.CollectionConverters.*
import scala.util.Try

/** Defence in depth against label leakage: refuses any path that points into a gold-label directory
  * (a path segment named like the human-owned label directory), for every argument of the ER tools
  * except GoldEvalCli's own label argument.
  *
  * What it checks: the lexical absolute, normalized path; and, when the path or one of its
  * ancestors exists, the real path of the nearest existing ancestor (symbolic links resolved,
  * `toRealPath`) joined with the remaining segments. A link that points into the label directory is
  * therefore refused.
  *
  * What it cannot check: label content copied or exported to a path with no label segment, or a
  * link created after the check. It is not the primary control. The primary controls are that
  * matching, features, thresholds, and queue generation never read label files (NoLabelLeakageSpec)
  * and human review of the inputs.
  *
  * This object only inspects path names, tests existence, and resolves links. It never opens,
  * lists, or reads a file (NoLabelLeakageSpec checks that), so it is the one place outside the
  * evaluation package that may name the segment.
  */
object LabelPathGuard:
  private val Segment = "labels"

  private def hasSegment(p: Path): Boolean =
    p.iterator.asScala.exists(_.toString.equalsIgnoreCase(Segment))

  /** Real path of `p`: the nearest existing ancestor resolved with `toRealPath`, joined with the
    * segments below it. None when nothing on the path exists or resolution fails. Package-visible
    * so that it is executed by a test on accounts that cannot create symbolic links (review-03 N4).
    */
  private[er] def realPath(p: Path): Option[Path] =
    val abs = p.toAbsolutePath.normalize
    Iterator.iterate(Option(abs))(_.flatMap(x => Option(x.getParent))).takeWhile(_.isDefined)
      .flatten.find(_.toFile.exists).flatMap { anchor =>
        Try(anchor.toRealPath()).toOption.map(r => r.resolve(anchor.relativize(abs)).normalize)
      }

  def isLabelPath(p: Path): Boolean = isLabelPath(p, realPath)

  /** As above with an explicit real-path resolver (tests substitute one where the platform cannot
    * create symbolic links).
    */
  private[er] def isLabelPath(p: Path, resolveReal: Path => Option[Path]): Boolean =
    hasSegment(p.toAbsolutePath.normalize) || resolveReal(p).exists(hasSegment)

  def refuse(key: String, p: Path): Either[String, Path] =
    Either.cond(
      !isLabelPath(p),
      p,
      s"--$key must not point into a gold-label directory: '$p'"
    )
