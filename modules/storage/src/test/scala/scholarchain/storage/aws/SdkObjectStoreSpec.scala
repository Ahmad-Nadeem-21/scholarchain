package scholarchain.storage.aws

import java.nio.charset.StandardCharsets.UTF_8

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import software.amazon.awssdk.core.exception.{ApiCallTimeoutException, SdkClientException}
import software.amazon.awssdk.services.s3.model.{
  GetObjectRequest,
  GetObjectResponse,
  HeadObjectRequest,
  HeadObjectResponse,
  ListObjectsV2Request,
  PutObjectRequest,
  PutObjectResponse
}

import scholarchain.core.config.AwsSettings
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.s3.*

/** The S3 adapter's translation layer and error mapping with no network, over a stub wire that
  * records the exact requests. Runs in `sbt check`. The live behaviour is checked by
  * [[S3ObjectStoreLiveSpec]] (tag `scholarchain.RequiresAws`, never run by `sbt check`).
  */
class SdkObjectStoreSpec extends AnyFunSuite:

  private val bucket = "sc-test-artifacts"
  private def ref(k: String) = ObjectRef(bucket, k)
  private def bytes(s: String) = s.getBytes(UTF_8)

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)
  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private def fresh(owner: Option[String] = None) =
    val w = new FakeS3Wire(Set(bucket))
    (w, new SdkObjectStore(w, ObjectStoreLimits.Default, owner))

  // ---------------------------------------------------------------- the put request

  test("a put is one conditional PutObject: If-None-Match, SHA-256 checksum, hash, no SSE header") {
    val (w, s) = fresh(Some("123456789012"))
    ok(s.putIfAbsent(ref("a/b.txt"), bytes("hello"), "text/plain", Map("sc-run-id" -> "r1")))
    assert(w.puts.size == 1)
    val r = w.puts.head
    assert(r.ifNoneMatch() == "*")
    val hash = ObjectHash.ofText("hello")
    assert(r.checksumSHA256() == S3Translation.checksumOf(hash))
    assert(r.metadata().asScala.toMap == Map(
      "sc-run-id" -> "r1",
      ObjectStore.ContentHashKey -> hash
    ))
    assert(r.serverSideEncryption() == null && r.ssekmsKeyId() == null, "bucket default encryption")
    assert(r.contentLength() == 5L && r.contentType() == "text/plain")
    assert(r.expectedBucketOwner() == "123456789012")
    assert(r.bucket() == bucket && r.key() == "a/b.txt")
  }

  test("the checksum is the base64 of the raw SHA-256 digest and round-trips to the hash") {
    val hash = ObjectHash.ofText("hello")
    val sum = S3Translation.checksumOf(hash)
    assert(sum == "LPJNul+wow4m6DsqxbninhsWHlwfp0JecwQzYpOLmCQ=")
    assert(S3Translation.hashOfChecksum(sum).contains(hash))
    assert(S3Translation.hashOfChecksum(sum + "-3").isEmpty, "a multipart composite is not a hash")
    assert(S3Translation.hashOfChecksum("not base64!").isEmpty && S3Translation.hashOfChecksum(
      null
    ).isEmpty)
  }

  test(
    "user metadata at the 2 KB bound leaves no room for the hash entry; the checksum still goes"
  ) {
    val (w, s) = fresh()
    ok(s.putIfAbsent(ref("m"), bytes("x"), "text/plain", Map("k" -> ("v" * 2047))))
    val r = w.puts.head
    assert(!r.metadata().containsKey(ObjectStore.ContentHashKey))
    assert(r.checksumSHA256() != null)
    assert(
      ok(s.head(ref("m"))).get.contentHash == ObjectHash.ofText("x"),
      "hash comes from the checksum"
    )
  }

  test("without a configured account no expected bucket owner is sent") {
    val (w, s) = fresh(None)
    ok(s.putIfAbsent(ref("k"), bytes("x"), "text/plain", Map.empty))
    assert(w.puts.head.expectedBucketOwner() == null)
  }

  // ---------------------------------------------------------------- conditional-write conflicts

  test(
    "412: the same content is Unchanged, other content is ConflictingContent, nothing replaced"
  ) {
    val (w, s) = fresh()
    ok(s.putIfAbsent(ref("k"), bytes("first"), "text/plain", Map.empty))
    assert(ok(s.putIfAbsent(
      ref("k"),
      bytes("first"),
      "text/plain",
      Map.empty
    )).isInstanceOf[PutOutcome.Unchanged])
    err(s.putIfAbsent(ref("k"), bytes("second"), "text/plain", Map.empty)) match
      case c: StorageError.ConflictingContent =>
        assert(c.existingHash == ObjectHash.ofText("first") && c.attemptedHash == ObjectHash.ofText(
          "second"
        ))
      case other => fail(other.message)
    assert(w.written == 1 && ok(s.get(ref("k"), 100)).get.text == "first")
  }

  private final class Scripted extends S3Wire:
    var onPut: () => PutObjectResponse = () => PutObjectResponse.builder().build()
    var onHead: () => HeadObjectResponse = () => throw S3Errors.service(404, "NoSuchKey")
    var heads = 0
    def putObject(r: PutObjectRequest, b: Array[Byte]): PutObjectResponse = onPut()
    def headObject(r: HeadObjectRequest): HeadObjectResponse = { heads += 1; onHead() }
    def getObject(r: GetObjectRequest, n: Long): S3Body = throw S3Errors.service(404, "NoSuchKey")
    def listObjectsV2(r: ListObjectsV2Request) = throw S3Errors.service(500, "InternalError")

  private def headOf(hash: String, size: Long = 3L): HeadObjectResponse =
    HeadObjectResponse
      .builder()
      .contentLength(size)
      .contentType("text/plain")
      .metadata(Map(ObjectStore.ContentHashKey -> hash).asJava)
      .build()

  test("409 (a conflicting write in flight): settled when the object is visible, else Transient") {
    val w = new Scripted
    val s = new SdkObjectStore(w)
    w.onPut = () => throw S3Errors.service(409, "ConditionalRequestConflict")
    val same = ObjectHash.ofText("abc")
    w.onHead = () => headOf(same)
    assert(ok(s.putIfAbsent(
      ref("k"),
      bytes("abc"),
      "text/plain",
      Map.empty
    )).isInstanceOf[PutOutcome.Unchanged])
    w.onHead = () => headOf(ObjectHash.ofText("zzz"))
    assert(err(s.putIfAbsent(
      ref("k"),
      bytes("abc"),
      "text/plain",
      Map.empty
    )).isInstanceOf[StorageError.ConflictingContent])
    w.onHead = () => throw S3Errors.service(404, "NoSuchKey")
    val e = err(s.putIfAbsent(ref("k"), bytes("abc"), "text/plain", Map.empty))
    assert(e.isInstanceOf[StorageError.Transient] && e.transient)
  }

  test("the retry decorator retries only transient errors, with counts, and is bounded") {
    val (w, s) = fresh()
    val retrying = S3Adapters.retrying(s, RetryPolicy.NoWait)
    w.injectFaults(1)
    assert(ok(retrying.putIfAbsent(
      ref("k"),
      bytes("x"),
      "text/plain",
      Map.empty
    )).isInstanceOf[PutOutcome.Created])
    assert(retrying.retries == 1 && retrying.exhaustedCalls == 0)
    w.injectFaults(10)
    assert(err(retrying.get(ref("k"), 10)).transient)
    assert(retrying.exhaustedCalls == 1 && retrying.retries == 1 + 3)
  }

  // ---------------------------------------------------------------- foreign objects, bounded reads

  test("an object written by another tool: head and get settle the hash from checksum or bytes") {
    val (w, s) = fresh()
    w.seedForeign(bucket, "spark/part-0", bytes("rows"), withChecksum = true)
    w.seedForeign(bucket, "spark/part-1", bytes("more"), withChecksum = false)
    assert(ok(s.head(ref("spark/part-0"))).get.contentHash == ObjectHash.ofText("rows"))
    assert(w.gets.isEmpty, "the checksum was enough")
    assert(ok(s.head(ref("spark/part-1"))).get.contentHash == ObjectHash.ofText("more"))
    assert(w.gets.size == 1, "no hash recorded: the bytes were read, bounded")
    val got = ok(s.get(ref("spark/part-1"), 100)).get
    assert(got.text == "more" && got.head.contentHash == ObjectHash.ofText("more"))
    assert(got.head.userMetadata.isEmpty)
  }

  test("a recorded hash that does not match the bytes is an IntegrityFailure, without the key") {
    val wrong = ObjectHash.ofText("other")
    val bad = GetObjectResponse
      .builder()
      .contentLength(3L)
      .contentType("text/plain")
      .metadata(Map(ObjectStore.ContentHashKey -> wrong).asJava)
      .build()
    val liar = new S3Wire:
      def putObject(r: PutObjectRequest, b: Array[Byte]) = PutObjectResponse.builder().build()
      def headObject(r: HeadObjectRequest) = headOf(wrong)
      def getObject(r: GetObjectRequest, n: Long) = S3Body(bad, bytes("abc"), overflow = false)
      def listObjectsV2(r: ListObjectsV2Request) = throw new IllegalStateException
    val e = err(new SdkObjectStore(liar).get(ref("secret/key"), 10))
    assert(e.isInstanceOf[StorageError.IntegrityFailure] && !e.message.contains("secret/key"))
  }

  test("a malformed recorded hash is an IntegrityFailure") {
    val w = new Scripted
    w.onHead = () => headOf("md5:nope")
    assert(err(new SdkObjectStore(w).head(ref("k"))).isInstanceOf[StorageError.IntegrityFailure])
  }

  test("reads are bounded: the wire reads at most min(maxBytes, port limit); beyond is TooLarge") {
    val (w, s) = fresh()
    ok(s.putIfAbsent(ref("big"), bytes("123456789"), "text/plain", Map.empty))
    assert(err(s.get(ref("big"), 4)).isInstanceOf[StorageError.TooLarge])
    assert(w.gets.last._2 == 4L)
    ok(s.get(ref("big"), Long.MaxValue))
    assert(w.gets.last._2 == ObjectStoreLimits.Default.maxObjectBytes, "capped at the port limit")
    val before = w.wireCalls
    assert(err(s.get(ref("big"), -1)).isInstanceOf[StorageError.InvalidArgument])
    assert(w.wireCalls == before)
  }

  test("a missing key is None for head and get; a missing bucket is a refusal") {
    val (_, s) = fresh()
    assert(ok(s.head(ref("nope"))).isEmpty && ok(s.get(ref("nope"), 10)).isEmpty)
    assert(err(s.head(ObjectRef("sc-other-test", "k"))).isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.list("sc-other-test", "", None, 10)).isInstanceOf[StorageError.InvalidArgument])
  }

  // ---------------------------------------------------------------- refusals cost nothing

  test("refused arguments send nothing: key, bucket, metadata, content type, size, page size") {
    val (w, s) = fresh()
    val tiny = new SdkObjectStore(w, ObjectStoreLimits.Default.copy(maxObjectBytes = 4))
    val refused = Vector(
      s.putIfAbsent(ref("a//b"), bytes("x"), "text/plain", Map.empty),
      s.putIfAbsent(ObjectRef("UPPER", "k"), bytes("x"), "text/plain", Map.empty),
      s.putIfAbsent(ref("k"), bytes("x"), "text/plain", Map(ObjectStore.ContentHashKey -> "x")),
      s.putIfAbsent(ref("k"), bytes("x"), "not a type", Map.empty),
      s.putIfAbsent(ref("k"), null, "text/plain", Map.empty),
      tiny.putIfAbsent(ref("k"), bytes("12345"), "text/plain", Map.empty)
    )
    assert(refused.forall(_.isLeft))
    assert(s.list(bucket, "", None, 0).isLeft && s.list(bucket, "", None, 1001).isLeft)
    assert(s.list(bucket, "a//b", None, 5).isLeft && s.list(bucket, "", Some(""), 5).isLeft)
    assert(w.wireCalls == 0)
  }

  // ---------------------------------------------------------------- listing

  test(
    "a listing sends prefix, page size and token, and reports the continuation only when truncated"
  ) {
    val (w, s) = fresh()
    (1 to 5).foreach(i => ok(s.putIfAbsent(ref(s"p/$i"), bytes("x"), "text/plain", Map.empty)))
    val p1 = ok(s.list(bucket, "p/", None, 2))
    val r = w.lists.head
    assert(r.prefix() == "p/" && r.maxKeys() == 2 && r.continuationToken() == null)
    assert(p1.entries.map(_.ref.key) == Vector("p/1", "p/2") && p1.nextToken.isDefined)
    val p2 = ok(s.list(bucket, "p/", p1.nextToken, 2))
    assert(w.lists.last.continuationToken() == p1.nextToken.get)
    val p3 = ok(s.list(bucket, "p/", p2.nextToken, 2))
    assert(p3.entries.map(_.ref.key) == Vector("p/5") && p3.nextToken.isEmpty)
  }

  // ---------------------------------------------------------------- error mapping

  private def mapped(t: Throwable): StorageError =
    val w = new Scripted
    w.onPut = () => throw t
    err(new SdkObjectStore(w).putIfAbsent(ref("secret-key"), bytes("x"), "text/plain", Map.empty))

  test("throttling, 5xx and slow-down are Transient; nothing of the service message is echoed") {
    Vector(
      S3Errors.service(503, "SlowDown"),
      S3Errors.service(500, "InternalError"),
      S3Errors.service(400, "RequestTimeout"),
      S3Errors.service(502, "BadGateway")
    ).foreach { t =>
      val e = mapped(t)
      assert(e.isInstanceOf[StorageError.Transient] && e.transient, t.toString)
      assert(!e.message.contains("SECRET-DETAIL") && !e.message.contains("secret-key"))
      assert(e.message.contains("status") && e.message.contains("code"))
    }
  }

  test("access denied, a missing bucket, validation and unknown failures are permanent") {
    val denied = mapped(S3Errors.service(403, "AccessDenied"))
    assert(denied.isInstanceOf[StorageError.InvalidArgument] && denied.message.contains(
      "access denied; permanent"
    ))
    assert(!denied.transient && !denied.message.contains("SECRET-DETAIL"))
    val nobucket = mapped(S3Errors.service(404, "NoSuchBucket"))
    assert(nobucket.isInstanceOf[StorageError.InvalidArgument] && !nobucket.transient)
    assert(!mapped(S3Errors.service(400, "InvalidRequest")).transient)
    val client = mapped(new IllegalStateException("SECRET-DETAIL"))
    assert(!client.transient && client.message.contains("client-side"))
    assert(!client.message.contains("SECRET-DETAIL"))
  }

  test("a timeout and an I/O failure under the SDK are Transient; missing credentials are not") {
    assert(mapped(ApiCallTimeoutException.create(1000)).transient)
    assert(
      mapped(SdkClientException.builder().cause(new java.io.IOException("x")).build()).transient
    )
    assert(
      !mapped(SdkClientException.builder().message("Unable to load credentials").build()).transient
    )
  }

  test("a hostile service error code is escaped in the message") {
    val hostile = "Bad" + new String(Character.toChars(7)) + "Code" +
      new String(Character.toChars(0x202e)) + "X"
    val e = mapped(S3Errors.service(400, hostile))
    assert(e.message.forall(c => c >= ' ' && c <= '~'))
  }

  // ---------------------------------------------------------------- shape and configuration

  test("the wire and the adapter have no delete, copy, multipart or overwrite call") {
    assert(classOf[S3Wire].getMethods.map(_.getName).toSet ==
      Set("putObject", "headObject", "getObject", "listObjectsV2"))
    val names = (classOf[SdkObjectStore].getMethods ++ classOf[RetryingObjectStore].getMethods)
      .map(_.getName.toLowerCase).toSet
    val forbidden =
      Vector("delete", "remove", "purge", "truncate", "copy", "multipart", "overwrite")
    assert(names.forall(n => !forbidden.exists(n.contains)), names.toString)
  }

  test("client options: SDK retries off, the configured timeout on the call and each attempt") {
    val o = AwsClientOptions.clientOverride(2500)
    assert(o.retryStrategy().isPresent && o.retryStrategy().get().maxAttempts() == 1)
    assert(
      o.apiCallTimeout().get().toMillis == 2500 && o.apiCallAttemptTimeout().get().toMillis == 2500
    )
  }

  test("fromConfig refuses a missing Region, a bad account or an out-of-range timeout") {
    val aws = AwsSettings("us-east-1", "123456789012")
    assert(S3Adapters.check(aws, 5000).isEmpty)
    assert(S3Adapters.check(AwsSettings("us-east-1", ""), 5000).isEmpty, "no account is allowed")
    assert(S3Adapters.fromConfig(AwsSettings("", ""), 5000).isLeft)
    assert(S3Adapters.fromConfig(null, 5000).isLeft)
    assert(S3Adapters.fromConfig(AwsSettings("us-east-1", "12345"), 5000).isLeft)
    assert(S3Adapters.fromConfig(aws, 99).isLeft && S3Adapters.fromConfig(aws, 600001).isLeft)
  }
