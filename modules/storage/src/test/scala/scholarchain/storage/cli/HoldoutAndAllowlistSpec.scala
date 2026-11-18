package scholarchain.storage.cli

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.time.Instant

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{ConfigError, ConfigValues}
import scholarchain.core.modelcall.DeterministicTextEmbedder
import scholarchain.storage.cli.LoaderTestKit.{Capture, FakeAdapters}
import scholarchain.storage.Fixtures
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.s3.ObjectRef
import scholarchain.storage.vectors.{
  Holdout,
  HoldoutMode,
  InMemoryEmbeddingWorkQueue,
  InMemoryVectorStore,
  KeyAllowlist,
  QueueFixtures,
  RecordSelection,
  VectorFixtures,
  VectorIndexType
}
import scholarchain.storage.vectors.VectorFixtures.VectorRun

/** FIXTURE data: the deterministic hold-out and the key allowlist (D-07 items 4, 15), through the
  * hold-out rule itself, the argument parsers, the batch loader and the enqueue mode.
  */
class HoldoutAndAllowlistSpec extends AnyFunSuite:

  private val QueueUrl = "https://sqs.xx-test-1.amazonaws.com/000000000000/sc-test-embedding-work"
  private def withQueue: Either[Vector[ConfigError], ConfigValues] =
    LoaderTestKit.config(extra = Map("stores.embedding_queue_url" -> QueueUrl))

  private final class Dep:
    val v: VectorRun = VectorFixtures.vectorRun()
    val layout = VectorFixtures.layout()
    val admin = VectorFixtures.admin()
    VectorFixtures.provision(admin, layout)
    val vectors = new InMemoryVectorStore(layout.allIndexes.toSet, VectorFixtures.Model.dimension)
    val embedder = new DeterministicTextEmbedder(VectorFixtures.Model)
    val queue = new InMemoryEmbeddingWorkQueue(
      QueueFixtures.config(maxDepth = 50),
      () => Instant.now()
    )
    val ad = new FakeAdapters(
      LoaderTestKit.combinedStore(v.run),
      rows = Right(v.source),
      vectorStore = Some((vectors, admin)),
      model = Some(embedder),
      queueParts = Some(WorkQueueParts(queue, () => Right(())))
    )
    val keys: Vector[String] = v.rows.map(_("summaryId").str).sorted

    def runLoader(): Int =
      RunLoaderMain.run(
        Seq("--output-root", v.run.outputRoot, "--with-summary-texts"),
        LoaderTestKit.config(),
        () => ad,
        new Capture().out,
        RetryPolicy.NoWait
      )

    def load(cap: Capture, extra: Seq[String] = Seq.empty): Int =
      VectorLoaderMain.run(
        Seq("--output-root", v.run.outputRoot) ++ extra,
        LoaderTestKit.config(),
        () => ad,
        cap.out,
        RetryPolicy.NoWait
      )

    def enqueue(cap: Capture, extra: Seq[String]): Int =
      EnqueueMain.run(
        Seq("--output-root", v.run.outputRoot, "--max-items", "50") ++ extra,
        withQueue,
        () => ad,
        cap.out,
        RetryPolicy.NoWait
      )

    def storedKeys: Set[String] =
      VectorIndexType.values.flatMap(t => vectors.keys(layout.indexRef(t))).toSet

    def queuedKeys: Set[String] =
      Iterator
        .continually(queue.receive(10).toOption.get)
        .takeWhile(_.nonEmpty)
        .flatten
        .map(_.item.vectorKey)
        .toSet

  /** The smallest modulus that holds out some, but not all, of the fixture's keys. */
  private def splitModulus(keys: Vector[String]): Int =
    (2 to 200)
      .find(m =>
        val held = keys.count(RecordSelection.inHoldout(_, m))
        held > 0 && held < keys.size
      )
      .getOrElse(fail("no modulus in 2..200 splits the fixture keys"))

  private def tempFile(lines: Seq[String]): Path =
    val p = Files.createTempFile("keys", ".txt")
    p.toFile.deleteOnExit()
    Files.write(p, lines.mkString("\n").getBytes(StandardCharsets.UTF_8))
    p

  // ------------------------------------------------------------------ the rule

  test("the hold-out rule is sha256 of the key: first 8 bytes, unsigned, modulo m == 0") {
    val keys = (1 to 500).map(i => s"chunk-$i")
    for m <- Seq(2, 7, 11, 1000) do
      keys.foreach { k =>
        val d = MessageDigest.getInstance("SHA-256").digest(k.getBytes(StandardCharsets.UTF_8))
        val expected = (BigInt(1, d.take(8)) % m).toInt
        assert(RecordSelection.bucket(k, m) == expected, s"$k mod $m")
        assert(RecordSelection.inHoldout(k, m) == (expected == 0))
      }
  }

  test("the held-out share is about 1/m, and the same keys are held out on every call") {
    val keys = (1 to 20000).map(i => s"summary-$i")
    val held = keys.filter(RecordSelection.inHoldout(_, 11))
    assert(held.size > 1500 && held.size < 2150, s"expected about 1818, got ${held.size}")
    assert(keys.filter(RecordSelection.inHoldout(_, 11)) == held)
    assert(keys.reverse.filter(RecordSelection.inHoldout(_, 11)).toSet == held.toSet)
  }

  test("Exclude and Only partition any record set exactly: nothing lost, nothing in both") {
    val d = new Dep
    val m = splitModulus(d.keys)
    val ex = RecordSelection(None, Some(Holdout(m, HoldoutMode.Exclude)))
    val only = RecordSelection(None, Some(Holdout(m, HoldoutMode.Only)))
    val kept = d.keys.filter(ex.admits).toSet
    val taken = d.keys.filter(only.admits).toSet
    assert(kept.intersect(taken).isEmpty)
    assert(kept.union(taken) == d.keys.toSet)
    assert(taken.nonEmpty && kept.nonEmpty)
    assert(RecordSelection.All.isAll && RecordSelection.All.admits("anything"))
  }

  test("holdout modulus bounds: 2..1000000") {
    assert(RecordSelection.holdoutProblem(1).isDefined)
    assert(RecordSelection.holdoutProblem(2).isEmpty)
    assert(RecordSelection.holdoutProblem(RecordSelection.MaxHoldoutModulus).isEmpty)
    assert(RecordSelection.holdoutProblem(RecordSelection.MaxHoldoutModulus + 1).isDefined)
  }

  // ------------------------------------------------------------------ the keys file

  test("keys file: comments, blank lines, CRLF and duplicates are handled") {
    assert(
      KeyAllowlist.parse(Seq("# priority list", "", "  a-1  ", "a-1", "b_2", "")) ==
        Right(Set("a-1", "b_2"))
    )
    val p = tempFile(Seq("k1\r", "k2\r", "#c\r", "k1\r"))
    assert(KeyAllowlist.read(p.toString) == Right(Set("k1", "k2")))
  }

  test("keys file: empty, too many, too long, non-ASCII and bad files are refused") {
    assert(KeyAllowlist.parse(Seq("", "# only a comment")).isLeft)
    assert(KeyAllowlist.parse((1 to KeyAllowlist.MaxKeys).map(i => s"k$i")).isRight)
    assert(KeyAllowlist.parse((1 to KeyAllowlist.MaxKeys + 1).map(i => s"k$i")).isLeft)
    assert(KeyAllowlist.parse(Seq("k" * (KeyAllowlist.MaxKeyChars + 1))).isLeft)
    assert(KeyAllowlist.parse(Seq("a b")).isLeft)
    assert(KeyAllowlist.parse(Seq("café")).isLeft)
    assert(KeyAllowlist.read("/no/such/keys-file.txt").isLeft)
    val bad = Files.createTempFile("keys", ".bin")
    bad.toFile.deleteOnExit()
    Files.write(bad, Array[Byte](0x6b, 0xc3.toByte, 0x28))
    assert(KeyAllowlist.read(bad.toString) == Left("the keys file is not valid UTF-8"))
    val big = Files.createTempFile("keys", ".big")
    big.toFile.deleteOnExit()
    Files.write(big, Array.fill[Byte]((KeyAllowlist.MaxFileBytes + 1).toInt)('a'.toByte))
    assert(KeyAllowlist.read(big.toString).isLeft)
    // messages never carry the path or a key
    assert(!KeyAllowlist.read(bad.toString).left.toOption.get.contains(bad.toString))
  }

  // ------------------------------------------------------------------ arguments

  test(
    "vector loader flags: defaults off, both forms, ranges, repeats, and only for the vector loader"
  ) {
    val root = "s3://sc-test-curated/graph/env=dev/scope=bounded/run=r1"
    val none = LoaderArgs.parse(Seq("--output-root", root), false, allowVectorOptions = true)
    assert(none == Right(LoaderArgs(root, false)))
    assert(none.toOption.get.vector == VectorLoadOptions())
    val all = LoaderArgs
      .parse(
        Seq(
          "--output-root",
          root,
          "--max-requests-per-minute",
          "55",
          "--holdout-modulus=11",
          "--only-keys-file",
          "/tmp/keys.txt"
        ),
        false,
        allowVectorOptions = true
      )
      .toOption
      .get
    assert(all.vector == VectorLoadOptions(Some(55), Some(11), Some("/tmp/keys.txt")))
    Seq(
      Seq("--max-requests-per-minute", "0"),
      Seq("--max-requests-per-minute", "6001"),
      Seq("--max-requests-per-minute", "x"),
      Seq("--holdout-modulus", "1"),
      Seq("--holdout-modulus", "1000001"),
      Seq("--max-requests-per-minute", "5", "--max-requests-per-minute", "6"),
      Seq("--holdout-modulus"),
      Seq("--only-keys-file")
    ).foreach(extra =>
      assert(
        LoaderArgs
          .parse(Seq("--output-root", root) ++ extra, false, allowVectorOptions = true)
          .isLeft,
        extra.mkString(" ")
      )
    )
    // the graph and run loaders do not accept them
    assert(
      LoaderArgs.parse(Seq("--output-root", root, "--holdout-modulus", "11"), false).isLeft
    )
  }

  test("enqueue flags: --only-holdout needs the modulus; the keys file and modulus parse") {
    val root = "s3://sc-test-curated/graph/env=dev/scope=bounded/run=r1"
    val base = Seq("--output-root", root, "--max-items", "10")
    val d = EnqueueArgs.parse(base).toOption.get
    assert(d.holdoutModulus.isEmpty && !d.onlyHoldout && d.onlyKeysFile.isEmpty)
    val a = EnqueueArgs
      .parse(base ++ Seq("--holdout-modulus", "11", "--only-holdout", "--only-keys-file", "k.txt"))
      .toOption
      .get
    assert(a.holdoutModulus.contains(11) && a.onlyHoldout && a.onlyKeysFile.contains("k.txt"))
    assert(EnqueueArgs.parse(base ++ Seq("--only-holdout")).isLeft)
    assert(EnqueueArgs.parse(base ++ Seq("--holdout-modulus", "1")).isLeft)
    assert(EnqueueArgs.parse(base ++ Seq("--only-holdout=yes")).isLeft)
  }

  test("embedder flag --max-requests-per-minute: default none, range 1..6000") {
    assert(EmbedderArgs.parse(Seq.empty).toOption.get.maxRequestsPerMinute.isEmpty)
    assert(
      EmbedderArgs
        .parse(Seq("--max-requests-per-minute", "13"))
        .toOption
        .get
        .maxRequestsPerMinute
        .contains(13)
    )
    assert(EmbedderArgs.parse(Seq("--max-requests-per-minute=0")).isLeft)
    assert(EmbedderArgs.parse(Seq("--max-requests-per-minute", "6001")).isLeft)
    assert(EmbedderArgs.parse(Seq("--max-requests-per-minute")).isLeft)
  }

  // ------------------------------------------------------------------ the batch loader

  test("hold-out: the loader never embeds the held-out set, and a rerun is stable and free") {
    val d = new Dep
    assert(d.runLoader() == LoaderExit.Ok)
    val m = splitModulus(d.keys)
    val held = d.keys.filter(RecordSelection.inHoldout(_, m)).toSet
    val cap = new Capture
    assert(d.load(cap, Seq("--holdout-modulus", m.toString)) == LoaderExit.Ok, cap.all)
    assert(d.embedder.calls == d.keys.size - held.size, "only the not-held-out are embedded")
    assert(d.storedKeys == d.keys.toSet -- held, "no held-out vector reached the index")
    assert(d.storedKeys.intersect(held).isEmpty)
    assert(cap.stdout.contains(s"deselected=${held.size} allowlistUnmatched=0"), cap.stdout)
    // a rerun with the same modulus: the same set is left out, nothing is embedded or put again
    val calls = d.embedder.calls
    val puts = d.vectors.putCalls
    val again = new Capture
    assert(d.load(again, Seq("--holdout-modulus", m.toString)) == LoaderExit.Ok, again.all)
    assert(d.embedder.calls == calls && d.vectors.putCalls == puts)
    assert(again.stdout.contains(s"deselected=${held.size}"), again.stdout)
    assert(d.storedKeys == d.keys.toSet -- held)
  }

  test("hold-out: enqueue --only-holdout selects exactly the set the loader skipped") {
    val d = new Dep
    assert(d.runLoader() == LoaderExit.Ok)
    val m = splitModulus(d.keys)
    val held = d.keys.filter(RecordSelection.inHoldout(_, m)).toSet
    assert(d.load(new Capture, Seq("--holdout-modulus", m.toString)) == LoaderExit.Ok)
    val loaderStored = d.storedKeys
    val cap = new Capture
    assert(
      d.enqueue(cap, Seq("--holdout-modulus", m.toString, "--only-holdout")) == LoaderExit.Ok,
      cap.all
    )
    assert(cap.stdout.contains(s"enqueued=${held.size}"), cap.stdout)
    assert(cap.stdout.contains(s"deselected=${d.keys.size - held.size}"), cap.stdout)
    val queued = d.queuedKeys
    assert(queued == held, "the queue holds exactly the held-out keys")
    assert(queued.intersect(loaderStored).isEmpty && queued.union(loaderStored) == d.keys.toSet)
  }

  test("enqueue with only a modulus leaves the held-out set out (the loader's side)") {
    val d = new Dep
    assert(d.runLoader() == LoaderExit.Ok)
    val m = splitModulus(d.keys)
    val held = d.keys.filter(RecordSelection.inHoldout(_, m)).toSet
    assert(d.enqueue(new Capture, Seq("--holdout-modulus", m.toString)) == LoaderExit.Ok)
    assert(d.queuedKeys == d.keys.toSet -- held)
  }

  test("allowlist: the loader embeds only the listed keys; unknown keys are counted") {
    val d = new Dep
    assert(d.runLoader() == LoaderExit.Ok)
    val chosen = d.keys.take(2)
    val file = tempFile("# priority" +: (chosen :+ "no-such-key"))
    val cap = new Capture
    assert(d.load(cap, Seq("--only-keys-file", file.toString)) == LoaderExit.Ok, cap.all)
    assert(d.embedder.calls == 2)
    assert(d.storedKeys == chosen.toSet)
    assert(
      cap.stdout.contains(s"deselected=${d.keys.size - 2} allowlistUnmatched=1"),
      cap.stdout
    )
  }

  test("allowlist: enqueue sends only the listed keys") {
    val d = new Dep
    assert(d.runLoader() == LoaderExit.Ok)
    val chosen = d.keys.takeRight(3)
    val file = tempFile(chosen)
    val cap = new Capture
    assert(d.enqueue(cap, Seq("--only-keys-file", file.toString)) == LoaderExit.Ok, cap.all)
    assert(cap.stdout.contains("enqueued=3"), cap.stdout)
    assert(d.queuedKeys == chosen.toSet)
  }

  test("allowlist and hold-out together: a record must pass both") {
    val d = new Dep
    assert(d.runLoader() == LoaderExit.Ok)
    val m = splitModulus(d.keys)
    val held = d.keys.filter(RecordSelection.inHoldout(_, m)).toSet
    val file = tempFile(d.keys)
    assert(
      d.load(
        new Capture,
        Seq("--only-keys-file", file.toString, "--holdout-modulus", m.toString)
      ) ==
        LoaderExit.Ok
    )
    assert(d.storedKeys == d.keys.toSet -- held)
  }

  test("an unreadable or empty keys file exits 3 and embeds and writes nothing") {
    val d = new Dep
    assert(d.runLoader() == LoaderExit.Ok)
    val empty = tempFile(Seq("# nothing"))
    for f <- Seq("/no/such/keys-file.txt", empty.toString) do
      val cap = new Capture
      assert(d.load(cap, Seq("--only-keys-file", f)) == LoaderExit.Usage, cap.all)
      assert(!cap.all.contains(f), "the path is not echoed")
    assert(d.embedder.calls == 0 && d.vectors.putCalls == 0)
  }

  test("without the options nothing changes: everything is embedded, deselected=0") {
    val d = new Dep
    assert(d.runLoader() == LoaderExit.Ok)
    val cap = new Capture
    assert(d.load(cap) == LoaderExit.Ok, cap.all)
    assert(d.embedder.calls == d.keys.size && d.storedKeys == d.keys.toSet)
    assert(cap.stdout.contains("deselected=0 allowlistUnmatched=0"), cap.stdout)
    assert(!cap.stdout.contains("budget "), "no budget line without the flag")
  }

  // ------------------------------------------------------------------ the rate budget in the loader

  test("--max-requests-per-minute wraps the embedder: same result, and the budget line is shown") {
    val d = new Dep
    assert(d.runLoader() == LoaderExit.Ok)
    val cap = new Capture
    // 6000 per minute is a 10 ms slot: the test stays fast
    assert(d.load(cap, Seq("--max-requests-per-minute", "6000")) == LoaderExit.Ok, cap.all)
    assert(d.embedder.calls == d.keys.size && d.storedKeys == d.keys.toSet)
    assert(cap.stdout.contains("budget maxRequestsPerMinute=6000"), cap.stdout)
    assert(cap.stdout.contains("budgetWaits="), cap.stdout)
  }

  test("the embedder service takes --max-requests-per-minute and reports its budget at stop") {
    val d = new Dep
    assert(d.runLoader() == LoaderExit.Ok)
    assert(d.enqueue(new Capture, Seq.empty) == LoaderExit.Ok)
    val cap = new Capture
    val code = EmbedderMain.run(
      Seq("--idle-exit-seconds", "0", "--max-requests-per-minute", "6000"),
      withQueue,
      () => d.ad,
      cap.out,
      RetryPolicy.NoWait,
      (_, _) => ()
    )
    assert(code == LoaderExit.Ok, cap.all)
    assert(d.storedKeys == d.keys.toSet)
    assert(cap.stdout.contains("maxRequestsPerMinute=6000"), cap.stdout)
    assert(cap.stdout.contains("budget budgetWaits="), cap.stdout)
    val none = new Capture
    EmbedderMain.run(
      Seq("--idle-exit-seconds", "0"),
      withQueue,
      () => new Dep().ad,
      none.out,
      RetryPolicy.NoWait,
      (_, _) => ()
    )
    assert(none.stdout.contains("maxRequestsPerMinute=none"), none.stdout)
    assert(!none.stdout.contains("budget budgetWaits="), none.stdout)
  }

  test(
    "resumable across selections: a priority load, then the full hold-out load, embeds only the rest"
  ) {
    val d = new Dep
    assert(d.runLoader() == LoaderExit.Ok)
    val m = splitModulus(d.keys)
    val held = d.keys.filter(RecordSelection.inHoldout(_, m)).toSet
    val open = d.keys.filterNot(held.contains)
    val priority = open.take(math.min(2, open.size))
    // step 1 (the first session): only the prioritised keys, with the same hold-out
    val file = tempFile(priority)
    assert(
      d.load(
        new Capture,
        Seq("--only-keys-file", file.toString, "--holdout-modulus", m.toString)
      ) ==
        LoaderExit.Ok
    )
    assert(d.embedder.calls == priority.size && d.storedKeys == priority.toSet)
    // step 2 (the laptop run): everything but the hold-out; the stored ones are skipped by key and
    // content hash, so only the remainder is embedded
    val cap = new Capture
    assert(d.load(cap, Seq("--holdout-modulus", m.toString)) == LoaderExit.Ok, cap.all)
    assert(d.embedder.calls == open.size, "each open key is embedded exactly once over both loads")
    assert(d.storedKeys == open.toSet)
    assert(cap.stdout.contains(s"unchanged=${priority.size}"), cap.stdout)
    assert(cap.stdout.contains(s"embedCalls=${open.size - priority.size} "), cap.stdout)
  }

  // ------------------------------------------------------------------ the keys file in S3 (storage-s8)

  private def s3Uri(name: String) =
    s"s3://${Fixtures.CuratedBucket}/graph/env=dev/scope=bounded/$name"

  private def putKeys(d: Dep, name: String, bytes: Array[Byte]): String =
    val ref = ObjectRef(Fixtures.CuratedBucket, s"graph/env=dev/scope=bounded/$name")
    d.ad.objectStore.putIfAbsent(ref, bytes, "text/plain", Map.empty).toOption.get
    s3Uri(name)

  private def utf8(lines: Seq[String]): Array[Byte] =
    lines.mkString("\n").getBytes(StandardCharsets.UTF_8)

  test("an s3:// keys file: the loader embeds only the listed keys, same as a local file") {
    val d = new Dep
    assert(d.runLoader() == LoaderExit.Ok)
    val chosen = d.keys.take(2)
    val uri = putKeys(d, "priority.txt", utf8("# priority" +: (chosen :+ "no-such-key")))
    val cap = new Capture
    assert(d.load(cap, Seq("--only-keys-file", uri)) == LoaderExit.Ok, cap.all)
    assert(d.embedder.calls == 2 && d.storedKeys == chosen.toSet)
    assert(cap.stdout.contains(s"deselected=${d.keys.size - 2} allowlistUnmatched=1"), cap.stdout)
    assert(!cap.all.contains(uri), "the URI is not echoed")
  }

  test("an s3:// keys file: enqueue sends only the listed keys; the --flag=value form works") {
    val d = new Dep
    assert(d.runLoader() == LoaderExit.Ok)
    val chosen = d.keys.takeRight(2)
    val uri = putKeys(d, "priority.txt", utf8(chosen))
    val cap = new Capture
    assert(d.enqueue(cap, Seq(s"--only-keys-file=$uri")) == LoaderExit.Ok, cap.all)
    assert(cap.stdout.contains("enqueued=2"), cap.stdout)
    assert(d.queuedKeys == chosen.toSet)
  }

  test("an s3:// keys file with the hold-out: a record must pass both") {
    val d = new Dep
    assert(d.runLoader() == LoaderExit.Ok)
    val m = splitModulus(d.keys)
    val held = d.keys.filter(RecordSelection.inHoldout(_, m)).toSet
    val uri = putKeys(d, "all.txt", utf8(d.keys))
    assert(
      d.load(new Capture, Seq("--only-keys-file", uri, "--holdout-modulus", m.toString)) ==
        LoaderExit.Ok
    )
    assert(d.storedKeys == d.keys.toSet -- held)
  }

  test("an s3:// keys file that cannot be used exits 3 with a fixed text and no echo") {
    val d = new Dep
    assert(d.runLoader() == LoaderExit.Ok)
    val marker = "KEYMARKER-do-not-echo"
    val tooMany = utf8((1 to KeyAllowlist.MaxKeys + 1).map(i => s"k$i"))
    val tooBig = Array.fill[Byte]((KeyAllowlist.MaxFileBytes + 1).toInt)('a'.toByte)
    val cases = Seq(
      "missing" -> s3Uri("secret-prefix-xyz/missing.txt"),
      "empty" -> putKeys(d, "empty.txt", utf8(Seq("# nothing"))),
      "bad utf8" -> putKeys(d, "bad.txt", Array[Byte](0x6b, 0xc3.toByte, 0x28)),
      "bad key" -> putKeys(d, "badkey.txt", utf8(Seq(marker + " with space"))),
      "too many" -> putKeys(d, "many.txt", tooMany),
      "too big" -> putKeys(d, "big.txt", tooBig),
      "bucket only" -> s"s3://${Fixtures.CuratedBucket}",
      "bad bucket" -> "s3://Not_A_Bucket/secret-prefix-xyz/keys.txt",
      "no such bucket" -> "s3://sc-no-such-bucket/secret-prefix-xyz/keys.txt"
    )
    cases.foreach { (name, uri) =>
      val cap = new Capture
      assert(d.load(cap, Seq("--only-keys-file", uri)) == LoaderExit.Usage, s"$name: ${cap.all}")
      assert(!cap.all.contains(uri) && !cap.all.contains("secret-prefix-xyz"), name)
      assert(!cap.all.contains(marker), name)
      val ecap = new Capture
      assert(d.enqueue(ecap, Seq("--only-keys-file", uri)) == LoaderExit.Usage, s"$name enqueue")
      assert(!ecap.all.contains("secret-prefix-xyz") && !ecap.all.contains(marker), name)
    }
    assert(d.embedder.calls == 0 && d.vectors.putCalls == 0)
  }

  test("exactly the bounds are accepted: 5000 keys, and a file of exactly 1 MiB") {
    val d = new Dep
    val keys5000 = utf8((1 to KeyAllowlist.MaxKeys).map(i => s"k$i"))
    assert(
      KeyAllowlist.readFrom(putKeys(d, "k5000.txt", keys5000), d.ad.objectStore).map(_.size) ==
        Right(KeyAllowlist.MaxKeys)
    )
    // exactly MaxFileBytes: comment lines padded to the limit are within the byte bound
    val pad = ("#" + "x" * 98 + "\n").getBytes(StandardCharsets.UTF_8) // 100 bytes a line
    val body = Array.concat(
      Array.fill((KeyAllowlist.MaxFileBytes / 100).toInt)(pad).flatten,
      Array.fill[Byte]((KeyAllowlist.MaxFileBytes % 100).toInt)('\n'.toByte),
      Array.empty[Byte]
    )
    assert(body.length == KeyAllowlist.MaxFileBytes.toInt)
    val r = KeyAllowlist.readFrom(putKeys(d, "exact.txt", body), d.ad.objectStore)
    assert(r == Left("the keys file holds no key"), "read in full, then refused for holding no key")
  }

  test("a local path still works through readFrom, and an s3 URI never touches the disk") {
    val d = new Dep
    val local = tempFile(Seq("a-1", "b-2"))
    assert(KeyAllowlist.readFrom(local.toString, d.ad.objectStore) == Right(Set("a-1", "b-2")))
    assert(KeyAllowlist.readFrom("/no/such/file", d.ad.objectStore).isLeft)
    // the scheme is matched without regard to case; an unknown bucket is a fixed refusal
    val r = KeyAllowlist.readFrom("S3://sc-no-such-bucket/x.txt", d.ad.objectStore)
    assert(r.isLeft && !r.left.toOption.get.contains("sc-no-such-bucket"))
  }
