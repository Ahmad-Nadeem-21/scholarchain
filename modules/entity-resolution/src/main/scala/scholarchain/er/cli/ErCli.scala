package scholarchain.er.cli

import java.nio.file.{Path, Paths}

import upickle.default.ReadWriter

import scholarchain.core.ids.SnapshotLabel
import scholarchain.core.model.{MatchCandidate, MatchOutcome, SourceAuthorProfile, WorkRecord}
import scholarchain.core.validation.Validators.given
import scholarchain.er.adjudication.{Adjudicator, InMemoryAdjudicationCache, PromptTemplate}
import scholarchain.er.io.{ErIo, ErRun}
import scholarchain.er.model.{EntityKind, ErContext, ErDecision, MatchPath}
import scholarchain.er.policy.{MatchPolicy, ResolutionError, Resolver}

/** Shared argument handling and input loading for the ER command-line tools. */
object ErCli:
  final case class Args(values: Map[String, String]):
    def get(k: String): Option[String] = values.get(k)
    def req(k: String): Either[String, String] = get(k).toRight(s"missing --$k")
    def path(k: String): Either[String, Path] = req(k).map(Paths.get(_))

    /** A path argument that must not point into a gold-label directory (LabelPathGuard). */
    def safePath(k: String): Either[String, Path] = path(k).flatMap(LabelPathGuard.refuse(k, _))

  def parse(args: Array[String]): Either[String, Args] =
    if args.length % 2 != 0 then Left("arguments must be --key value pairs")
    else
      val pairs = args.grouped(2).toVector.map(a => a(0) -> a(1))
      pairs.find(!_._1.startsWith("--")) match
        case Some((k, _)) => Left(s"unexpected argument '$k'")
        case None => Right(Args(pairs.map((k, v) => k.stripPrefix("--") -> v).toMap))

  final case class Loaded(
      ctx: ErContext,
      candidates: Vector[MatchCandidate],
      policy: MatchPolicy,
      runId: String,
      decidedAt: String,
      inputErrors: Vector[String],
      snapshot: String
  )

  /** The policy named by `--policy <version>` (classpath) or `--policy-file <path>`. One of them is
    * required: no policy version is defaulted in code.
    */
  def policyOf(a: Args): Either[String, MatchPolicy] =
    a.get("policy-file") match
      case Some(_) =>
        a.safePath("policy-file").flatMap(p => MatchPolicy.fromFile(p).left.map(_.mkString("; ")))
      case None =>
        a.req("policy").left.map(_ => "missing --policy (or --policy-file)")
          .flatMap(v => MatchPolicy.fromResource(v).left.map(_.mkString("; ")))

  /** `--snapshot`, checked with the shared core rule `SnapshotLabel.parse` (Phase 7 D-13 item 3): a
    * plain label (ASCII, `[A-Za-z0-9][A-Za-z0-9._-]{0,63}`), returned unchanged. A `+` snapshot-set
    * label, whitespace, control, format, or non-ASCII characters, leading punctuation, or more than
    * 64 characters are a usage error (exit 1 in every ER CLI), reported before any output is
    * written. The message shows the value only escaped (printable ASCII). The value stays the plain
    * label in `RunInput.snapshot`, so run IDs are unchanged.
    */
  def snapshotOf(a: Args): Either[String, String] =
    a.req("snapshot").flatMap(s => SnapshotLabel.parse(s).left.map(e => s"--snapshot: $e"))

  /** Loads policy, records, and candidates; derives the run ID. Record-level decode errors are
    * collected and reported (and make the tool exit non-zero), never skipped silently. No input
    * path may point into a gold-label directory.
    */
  def load(a: Args): Either[String, Loaded] =
    for
      works <- a.safePath("works")
      profiles <- a.safePath("profiles")
      cands <- a.safePath("candidates")
      snapshot <- snapshotOf(a)
      code <- a.req("code-version")
      decidedAt <- a.req("decided-at")
      _ <- scala.util.Try(java.time.Instant.parse(decidedAt)).toEither.left
        .map(_ => s"--decided-at must be an ISO-8601 instant, got '$decidedAt'")
      attempt <- a.get("attempt").getOrElse("1").toIntOption.filter(_ >= 1)
        .toRight("--attempt must be a positive integer")
      policy <- policyOf(a)
      (ws, wErr) = ErIo.readRecords[WorkRecord](works)
      (ps, pErr) = ErIo.readRecords[SourceAuthorProfile](profiles)
      (cs, cErr) = ErIo.readRecords[MatchCandidate](cands)
      ctx <- ErContext.build(ws, ps).left.map(_.mkString("; "))
    yield
      val m = ErRun.manifest(
        code,
        policy,
        Vector(
          (snapshot, "works", works),
          (snapshot, "profiles", profiles),
          (snapshot, "candidates", cands)
        ),
        attempt
      )
      Loaded(ctx, cs, policy, ErRun.runId(m), decidedAt, wErr ++ pErr ++ cErr, snapshot)

  /** A resolver with LLM adjudication disabled: the CLI has no model client (no live calls). */
  def resolver(l: Loaded): Either[String, Resolver] =
    PromptTemplate.load().map { pt =>
      val adj = Adjudicator(
        None,
        InMemoryAdjudicationCache(),
        pt,
        l.policy.policyVersion,
        false,
        0,
        l.policy.llm.maxPromptChars,
        l.policy.llm.maxResponseChars
      )
      Resolver(l.ctx, l.policy, l.runId, l.decidedAt, adj)
    }

  final case class CountRow(entityKind: String, matchPath: String, outcome: String, count: Int)
      derives ReadWriter

  final case class RunSummary(
      runId: String,
      policyVersion: String,
      candidates: Int,
      distinctPairs: Int,
      decisions: Int,
      errors: Int,
      inputErrors: Int,
      counts: Vector[CountRow],
      unresolvedRate: Map[String, Double],
      conflictRate: Map[String, Double],
      componentViolations: Int,
      componentDowngradedEdges: Int
  ) derives ReadWriter

  def summarize(
      l: Loaded,
      pairs: Int,
      ds: Vector[ErDecision],
      errs: Vector[ResolutionError],
      componentViolations: Int,
      componentDowngradedEdges: Int
  ): RunSummary =
    val counts =
      for
        k <- EntityKind.values.toVector
        p <- MatchPath.values.toVector
        o <- MatchOutcome.values.toVector
        n = ds.count(d => d.entityKind == k && d.matchPath == p && d.decision.decision == o)
        if n > 0
      yield CountRow(k.wire, p.wire, o.wire, n)
    def rate(o: MatchOutcome)(xs: Vector[ErDecision]) =
      if xs.isEmpty then 0.0 else xs.count(_.decision.decision == o).toDouble / xs.size
    val groups = EntityKind.values.toVector.map(k => k.wire -> ds.filter(_.entityKind == k)) :+
      ("ALL" -> ds)
    RunSummary(
      l.runId,
      l.policy.policyVersion,
      l.candidates.size,
      pairs,
      ds.size,
      errs.size,
      l.inputErrors.size,
      counts,
      groups.map((k, xs) => k -> rate(MatchOutcome.Unresolved)(xs)).toMap,
      groups.map((k, xs) => k -> rate(MatchOutcome.Conflict)(xs)).toMap,
      componentViolations,
      componentDowngradedEdges
    )

  def exitWith(code: Int, msg: String): Nothing =
    if code == 0 then System.out.println(msg) else System.err.println(msg)
    sys.exit(code)

/** Resolves every consolidated candidate pair and writes `decisions.jsonl` (er-decision-v2),
  * `errors.jsonl`, and `summary.json` to `--output`.
  */
object ResolveCli:
  def main(argv: Array[String]): Unit =
    val (code, msg) = run(argv)
    ErCli.exitWith(code, msg)

  /** Exit code and message: 0 written; 1 usage or input error; 3 written with record errors. */
  def run(argv: Array[String]): (Int, String) =
    val result =
      for
        a <- ErCli.parse(argv)
        out <- a.safePath("output")
        l <- ErCli.load(a)
        r <- ErCli.resolver(l)
      yield
        val (groups, bad) = Resolver.consolidate(l.candidates)
        val res = r.resolveAll(groups)
        val errs = bad ++ res.errors
        ErIo.writeLines(out.resolve("decisions.jsonl"), res.decisions)
        ErIo.writeLines(out.resolve("errors.jsonl"), errs)
        val s = ErCli.summarize(
          l,
          groups.size,
          res.decisions,
          errs,
          res.componentViolations,
          res.componentDowngradedEdges
        )
        ErIo.writeText(out.resolve("summary.json"), upickle.default.write(s, indent = 2) + "\n")
        (s, l.inputErrors)
    result match
      case Left(e) => (1, s"ResolveCli: $e")
      case Right((s, inputErrors)) =>
        val body = upickle.default.write(s, indent = 2)
        if inputErrors.nonEmpty || s.errors > 0 then
          (3, (body +: inputErrors.map(e => s"input error: $e")).mkString(System.lineSeparator))
        else (0, body)
