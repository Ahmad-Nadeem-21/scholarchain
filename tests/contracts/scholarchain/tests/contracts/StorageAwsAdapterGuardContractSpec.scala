package scholarchain.tests.contracts

import java.nio.file.Path

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.tests.support.{MrFixture, SourceScan}

/** Phase 12 app track, A7 (decisions D-01 item 2, D-02; backlog D-23 2(c); review 1 Q6). Three
  * architecture tests over the real AWS adapters in `modules/storage` main and its consumers. No
  * AWS call is made; every test reads source text.
  *
  *   1. `modules/services` main code never names an in-memory storage fake. The fakes declared in
  *      storage main are enumerated by name pattern and PINNED: a new fake changes the list and
  *      fails the pin until a human adds it here on purpose.
  *   2. Every SDK client built in storage main uses `AwsRetryStrategy.doNotRetry()` (one wire
  *      attempt per call; the port policy owns retries). No `Client.create()` (default retries), no
  *      other retry strategy, and a new SDK client type must be added to the pinned list.
  *   3. No `*Wire` seam (and no `ConverseClient`) in storage main declares or calls a destructive
  *      operation: delete, remove, purge, drop, terminate, create, reset, cancel, batchDelete.
  *
  * Needles are assembled at run time where this file's own text could match its scans.
  */
class StorageAwsAdapterGuardContractSpec extends AnyFunSuite:
  private val repo: Path = MrFixture.repoRoot
  private val storageMain = repo.resolve("modules/storage/src/main")
  private val servicesMain = repo.resolve("modules/services/src/main")

  private def rel(p: Path): String = repo.relativize(p).toString.replace('\\', '/')
  private def lineOf(text: String, idx: Int): Int = text.take(idx).count(_ == '\n') + 1

  // ------------------------------------------------------------------ 1. services never fake

  private val FakeDecl =
    ("""\b(?:class|object|trait|enum)\s+((?:InMemory|Fake|Stub|Mock|Spy|Dummy|Recording|""" +
      """Noop|Scripted|Deterministic|Test)[A-Z][A-Za-z0-9_]*|[A-Za-z0-9_]*ForTests?)\b""").r

  /** The pinned fakes of storage main (decision D-23 2(c)). */
  private val PinnedStorageFakes: Set[String] = Set(
    "Dynamo" + "Store",
    "Graph" + "RowSource",
    "Graph" + "Target",
    "Graph" + "QueryExecutor",
    "Object" + "Store",
    "Embedding" + "WorkQueue",
    "Vector" + "IndexAdmin",
    "Vector" + "QueryExecutor",
    "Vector" + "Store"
  ).map("InMemory" + _)

  def declaredFakes(src: String): Set[String] =
    FakeDecl.findAllMatchIn(SourceScan.code(src, blankStrings = true)).map(_.group(1)).toSet

  /** `file:line name` for each whole-identifier occurrence of a name in `names`. */
  def references(file: String, src: String, names: Set[String]): Vector[String] =
    val id = """[A-Za-z_][A-Za-z0-9_]*""".r
    id.findAllMatchIn(src).filter(m => names.contains(m.matched))
      .map(m => s"$file:${lineOf(src, m.start)} ${m.matched}").toVector

  private lazy val storageFakes: Set[String] =
    SourceScan.scalaFiles(storageMain).flatMap(p => declaredFakes(SourceScan.read(p))).toSet

  test("the fake detector finds planted declarations and skips near misses") {
    val src = "object " + "InMemory" + "Foo\nclass " + "Fake" + "Bar\nobject RealStore\n"
    assert(declaredFakes(src) == Set("InMemory" + "Foo", "Fake" + "Bar"))
    // A declaration inside a comment or string is not a declaration.
    assert(
      declaredFakes("// object " + "InMemory" + "X\nval s = \"class " + "Fake" + "Y\"").isEmpty
    )
    val names = Set("InMemory" + "Foo")
    assert(references("a.scala", "val x = new " + "InMemory" + "Foo()\n", names).size == 1)
    assert(references("a.scala", "val x = InMemory" + "FooBar\n", names).isEmpty)
  }

  test("the in-memory fakes declared in modules/storage main are exactly the pinned list") {
    info(storageFakes.toVector.sorted.mkString(", "))
    assert(
      storageFakes == PinnedStorageFakes,
      s"new: ${(storageFakes -- PinnedStorageFakes).toVector.sorted}; " +
        s"gone: ${(PinnedStorageFakes -- storageFakes).toVector.sorted}"
    )
  }

  test("modules/services main code never references a storage in-memory fake or test double") {
    val files = SourceScan.scalaFiles(servicesMain)
    assert(files.nonEmpty, "services main has no source: the scan would be vacuous")
    info(s"services main files scanned: ${files.size}")
    val forbidden = storageFakes ++ PinnedStorageFakes
    val found = files.flatMap(p => references(rel(p), SourceScan.read(p), forbidden))
    assert(found.isEmpty, found.mkString("; "))
  }

  // ------------------------------------------------------------------ 2. doNotRetry everywhere

  private val sdkPrefix = Vector("software", "amazon", "awssdk").mkString(".")
  private val KnownClientTypes: Set[String] = Set(
    "S3Client",
    "DynamoDbClient",
    "NeptunedataClient",
    "S3VectorsClient",
    "BedrockRuntimeClient",
    "SqsClient",
    "SecretsManagerClient"
  )

  /** Client types whose builder chain the scan must have seen in the current storage main. */
  private val BuiltNow: Set[String] =
    Set(
      "S3Client",
      "DynamoDbClient",
      "NeptunedataClient",
      "S3VectorsClient",
      "BedrockRuntimeClient",
      "SqsClient",
      "SecretsManagerClient"
    )

  private val ClientBuilder = """\b([A-Z]\w*Client)\s*\.\s*builder\s*\(\s*\)""".r
  private val OverrideBuilder = """\bClientOverrideConfiguration\s*\.\s*builder\s*\(\s*\)""".r
  private val DoNotRetry =
    """\.\s*retryStrategy\s*\(\s*AwsRetryStrategy\s*\.\s*doNotRetry\s*\(\s*\)\s*\)""".r
  private val BuildCall = """\.\s*build\s*\(\s*\)""".r

  /** The chain text from `from` to the first `.build()` after it. */
  private def chainFrom(code: String, from: Int): String =
    BuildCall.findFirstMatchIn(code.substring(from)).fold(code.substring(from))(m =>
      code.substring(from, from + m.start)
    )

  /** The text from `from` (just after an opening parenthesis) to its matching close, trimmed. */
  private def balancedArg(text: String, from: Int): String =
    var depth = 1
    var i = from
    while i < text.length && depth > 0 do
      text.charAt(i) match
        case '(' => depth += 1
        case ')' => depth -= 1
        case _ => ()
      i += 1
    text.substring(from, if depth == 0 then i - 1 else i).trim

  /** Problems of the client-building code in one file (already stripped of comments/strings). */
  def retryProblems(file: String, code: String): Vector[String] =
    val clients = ClientBuilder.findAllMatchIn(code).toVector
    val clientProblems = clients.flatMap { m =>
      val chain = chainFrom(code, m.end)
      val withOverride = """\.\s*overrideConfiguration\s*\(""".r.findFirstMatchIn(chain)
      withOverride match
        case None =>
          Vector(s"$file:${lineOf(code, m.start)} ${m.group(1)} has no overrideConfiguration")
        case Some(o) =>
          val arg = balancedArg(chain, o.end)
          val viaFactory = arg.matches("""(?:AwsClientOptions\s*\.\s*)?clientOverride\s*\(.*\)""")
          val viaVal = arg.matches("""[A-Za-z_]\w*""") &&
            ("""\bval\s+""" + arg + """\s*=\s*ClientOverrideConfiguration\b""").r
              .findFirstIn(code).isDefined
          if viaFactory || viaVal then Vector.empty
          else Vector(s"$file:${lineOf(code, m.start)} ${m.group(1)} override is '$arg'")
    }
    val overrideProblems = OverrideBuilder.findAllMatchIn(code).toVector.flatMap { m =>
      if DoNotRetry.findFirstIn(chainFrom(code, m.end)).isDefined then Vector.empty
      else Vector(s"$file:${lineOf(code, m.start)} ClientOverrideConfiguration without doNotRetry")
    }
    val create = """\b([A-Z]\w*Client)\s*\.\s*create\s*\(""".r.findAllMatchIn(code).toVector
      .map(m => s"$file:${lineOf(code, m.start)} ${m.group(1)}.create() uses default retries")
    val strategies = """\.\s*retryStrategy\s*\(""".r.findAllMatchIn(code).toVector.flatMap { m =>
      val tail = code.substring(m.end).dropWhile(_.isWhitespace)
      if tail.startsWith("AwsRetryStrategy") && DoNotRetry.findPrefixMatchOf(
          code.substring(m.start)
        ).isDefined
      then Vector.empty
      else
        Vector(s"$file:${lineOf(code, m.start)} retryStrategy is not AwsRetryStrategy.doNotRetry()")
    }
    val other = """\bAwsRetryStrategy\s*\.\s*(standard|legacy|adaptive)\w*|\bRetryMode\b""".r
      .findAllMatchIn(code).toVector
      .map(m => s"$file:${lineOf(code, m.start)} forbidden retry setting ${m.matched.trim}")
    clientProblems ++ overrideProblems ++ create ++ strategies ++ other

  private lazy val storageCode: Vector[(String, String)] =
    SourceScan.scalaFiles(storageMain).map(p =>
      rel(p) -> SourceScan.code(SourceScan.read(p), blankStrings = true)
    )

  test("the retry detector flags a client without doNotRetry and accepts the shared options") {
    val good =
      """val c = FooClient.builder().overrideConfiguration(AwsClientOptions.clientOverride(5)).build()
        |def clientOverride(t: Int) = ClientOverrideConfiguration.builder()
        |  .retryStrategy(AwsRetryStrategy.doNotRetry()).build()
        |""".stripMargin
    assert(retryProblems("good", good).isEmpty, retryProblems("good", good).toString)
    val noOverride = "val c = FooClient.builder().region(r).build()\n"
    assert(retryProblems("a", noOverride).size == 1)
    val weak = "val o = ClientOverrideConfiguration.builder().apiCallTimeout(t).build()\n"
    assert(retryProblems("b", weak).size == 1)
    val std = "val o = ClientOverrideConfiguration.builder()" +
      ".retryStrategy(AwsRetryStrategy.standardRetryStrategy()).build()\n"
    assert(retryProblems("c", std).nonEmpty)
    assert(retryProblems("d", "val c = FooClient.create()\n").size == 1)
    val rogue = "val c = FooClient.builder().overrideConfiguration(somethingElse()).build()\n"
    assert(retryProblems("e", rogue).size == 1)
  }

  test("every SDK client built in modules/storage main is configured with doNotRetry") {
    assert(storageCode.size >= 40, s"storage main files seen: ${storageCode.size}")
    val problems = storageCode.flatMap((f, c) => retryProblems(f, c))
    assert(problems.isEmpty, problems.mkString("; "))
  }

  test("the scan sees a builder chain for each client type storage builds today") {
    val built = storageCode.flatMap((_, c) => ClientBuilder.findAllMatchIn(c).map(_.group(1))).toSet
    info(s"client builder chains seen for: ${built.toVector.sorted.mkString(", ")}")
    assert(BuiltNow.subsetOf(built), s"missing: ${(BuiltNow -- built).toVector.sorted}")
    val overrides = storageCode.map((_, c) => OverrideBuilder.findAllMatchIn(c).size).sum
    assert(overrides >= 3, s"ClientOverrideConfiguration chains seen: $overrides")
  }

  test("an SDK client type that is not on the pinned list cannot enter storage main unnoticed") {
    val importLine = ("""import\s+""" + sdkPrefix.replace(".", "\\.") +
      """\.services\.\w+\.(?:\{([^}]*)\}|(\w+))""").r
    val imported = storageCode.flatMap { (_, c) =>
      importLine.findAllMatchIn(c).flatMap { m =>
        Option(m.group(2)).toVector ++
          Option(m.group(1)).toVector.flatMap(_.split(",").map(_.trim.split("\\s+").head))
      }
    }.filter(_.endsWith("Client")).toSet
    info(s"SDK client types imported in storage main: ${imported.toVector.sorted.mkString(", ")}")
    assert(imported.nonEmpty)
    val unknown = imported -- KnownClientTypes
    assert(unknown.isEmpty, s"unpinned SDK client type(s): ${unknown.toVector.sorted}")
  }

  // ------------------------------------------------------------------ 3. no destructive wire call

  private val Destructive =
    """(?i)delete|remove|purge|drop|terminate|create|reset|cancel|batchdelete""".r
  private val WireDecl =
    """(?m)^([ \t]*)(?:(?:private(?:\[\w+\])?|protected|final|sealed|open|abstract)\s+)*(?:trait|class|object)\s+(\w*Wire|ConverseClient)\b""".r

  /** (wire type name, def names, `client.xxx(` call names) for each wire seam declared in `code`.
    */
  def wireSeams(code: String): Vector[(String, Set[String], Set[String])] =
    val lines = code.split("\n", -1).toVector
    WireDecl.findAllMatchIn(code).toVector.map { m =>
      val startLine = lineOf(code, m.start) - 1
      val indent = m.group(1).length
      val body = lines.drop(startLine + 1).takeWhile { l =>
        l.trim.isEmpty || l.length - l.dropWhile(c => c == ' ' || c == '\t').length > indent
      }
      val text = (lines(startLine) +: body).mkString("\n")
      val defs = """\bdef\s+(\w+)""".r.findAllMatchIn(text).map(_.group(1)).toSet
      val calls = """\bclient\s*\.\s*(\w+)\s*\(""".r.findAllMatchIn(text).map(_.group(1)).toSet
      (m.group(2), defs, calls)
    }

  private lazy val seams: Vector[(String, String, Set[String], Set[String])] =
    storageCode.flatMap((f, c) => wireSeams(c).map((n, d, k) => (f, n, d, k)))

  test("the wire detector finds planted destructive methods and ignores a nested sibling") {
    val src =
      """trait XWire:
        |  def putThing(r: Int): Int
        |  def deleteThing(r: Int): Int
        |final class SdkXWire(client: C) extends XWire:
        |  def putThing(r: Int): Int = client.putThing(r)
        |  def purgeAll(): Unit = client.purgeQueue(1)
        |object Other:
        |  def removeEverything(): Unit = ()
        |""".stripMargin
    val found = wireSeams(src)
    assert(found.map(_._1) == Vector("XWire", "SdkXWire"), found.map(_._1).toString)
    assert(found(0)._2 == Set("putThing", "deleteThing"))
    assert(found(1)._2 == Set("putThing", "purgeAll"))
    assert(found(1)._3 == Set("putThing", "purgeQueue"))
    val bad = found.flatMap((_, d, k) => (d ++ k).filter(n => Destructive.findFirstIn(n).isDefined))
    assert(bad.toSet == Set("deleteThing", "purgeAll", "purgeQueue"), bad.toString)
  }

  test("no *Wire seam in modules/storage main declares or calls a destructive operation") {
    val names = seams.map(_._2).toSet
    info(s"wire seams: ${seams.map((_, n, d, _) => s"$n(${d.size} defs)").mkString(", ")}")
    val expected = Set(
      "DynamoWire",
      "S3Wire",
      "S3VectorsWire",
      "NeptuneQueryWire",
      "NeptuneLoaderWire",
      "ConverseClient",
      "SqsWire",
      "SdkSqsWire",
      "SecretsWire",
      "SdkSecretsWire",
      "InvokeModelWire",
      "SdkInvokeModelWire"
    )
    assert(
      expected.subsetOf(names),
      s"wire seams not found: ${(expected -- names).toVector.sorted}"
    )
    assert(
      seams.forall(_._3.nonEmpty),
      s"a wire seam with no methods: ${seams.filter(_._3.isEmpty)}"
    )
    val bad = destructiveFindings(seams.map((f, n, d, k) => (f, n, d, k)))
    assert(bad.isEmpty, bad.mkString("; "))
  }

  /** The single allowed destructive name: the SQS ack deletes only a received message, by its
    * receipt handle. It is allowed as a CALL in exactly `SdkSqsWire`; nothing else is.
    */
  private val AckWire = "Sdk" + "Sqs" + "Wire"
  private val AckCall = "delete" + "Message"

  def destructiveFindings(
      all: Vector[(String, String, Set[String], Set[String])]
  ): Vector[String] =
    all.flatMap { (f, n, d, k) =>
      val hits = (d ++ k).filter(x => Destructive.findFirstIn(x).isDefined)
      hits.filterNot(x => n == AckWire && x == AckCall && !d.contains(x)).map(x => s"$f $n.$x")
    }

  test("the SQS ack call is the only destructive name allowed, and only in SdkSqsWire") {
    val sqs = seams.filter(_._2 == AckWire)
    assert(sqs.size == 1, s"expected one $AckWire, saw ${sqs.size}")
    assert(sqs.head._4.contains(AckCall), "the ack call is no longer a deleteMessage call")
    assert(destructiveFindings(sqs).isEmpty)
  }

  test("planted purgeQueue, deleteQueue or createQueue in a wire is still caught") {
    def planted(wire: String, call: String) =
      wireSeams(
        s"final class $wire(client: C) extends Y:\n  def ok(r: Int): Int = client.$call(r)\n"
      )
        .map((n, d, k) => ("planted.scala", n, d, k))
    // The legitimate ack in the ack wire passes.
    assert(destructiveFindings(planted(AckWire, AckCall)).isEmpty)
    // Every other destructive name fails, even inside the ack wire.
    for call <- Vector("purge" + "Queue", "delete" + "Queue", "create" + "Queue") do
      val found = destructiveFindings(planted(AckWire, call))
      assert(found == Vector(s"planted.scala $AckWire.$call"), s"$call: $found")
    // The ack name is not allowed in any other wire.
    val other = destructiveFindings(planted("SdkOtherWire", AckCall))
    assert(other == Vector(s"planted.scala SdkOtherWire.$AckCall"), other.toString)
    // Nor as a declared method, even in the ack wire.
    val declared = wireSeams(s"final class $AckWire(client: C):\n  def $AckCall(r: Int): Int = 1\n")
      .map((n, d, k) => ("planted.scala", n, d, k))
    assert(destructiveFindings(declared) == Vector(s"planted.scala $AckWire.$AckCall"))
  }

  test("the read-and-write surface of the wire seams is the expected one (a new method is seen)") {
    val allDefs = seams.flatMap(_._3).toSet - "close"
    val expected = Set(
      "executeOpenCypher",
      "startLoaderJob",
      "getLoaderJobStatus",
      "putVectors",
      "getVectors",
      "listVectors",
      "queryVectors",
      "getIndex",
      "listTagsForResource",
      "putObject",
      "headObject",
      "getObject",
      "listObjectsV2",
      "putItem",
      "getItem",
      "updateItem",
      "query",
      "transactWriteItems",
      "converse",
      "sendMessageBatch",
      "receiveMessage",
      "acknowledgeMessage",
      "changeMessageVisibility",
      "getQueueAttributes",
      "invokeModel",
      "getSecretValue"
    )
    assert(
      allDefs == expected,
      s"new: ${(allDefs -- expected).toVector.sorted}; gone: ${(expected -- allDefs).toVector.sorted}"
    )
  }
