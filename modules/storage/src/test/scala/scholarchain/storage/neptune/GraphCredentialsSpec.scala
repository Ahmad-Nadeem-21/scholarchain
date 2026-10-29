package scholarchain.storage.neptune

import java.lang.reflect.Modifier

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.StorageError

/** The credential model: references only (never key material), redacted in every `toString`, and a
  * reader type that is unrelated to the writer type. The compile-time separation is tested from
  * outside the storage package in `scholarchain.consumer.ReadOnlySeparationSpec`.
  */
class GraphCredentialsSpec extends AnyFunSuite:

  private val RoleArn = "arn:aws:iam::123456789012:role/scholarchain-runtime-graph-read"
  private val SecretArn =
    "arn:aws:secretsmanager:eu-west-1:123456789012:secret:scholarchain/neptune-AbCdEf"

  private def ref(text: String = RoleArn): CredentialRef =
    CredentialRef.parse(text).fold(e => fail(e.message), identity)

  private def endpoint = GraphEndpoint.parse("graph.example.internal:8182").toOption.get

  test("a role ARN and a secret ARN are accepted as references") {
    assert(CredentialRef.parse(RoleArn).isRight)
    assert(CredentialRef.parse(SecretArn).isRight)
    assert(CredentialRef.parse("arn:aws-us-gov:iam::123456789012:role/path/to/role").isRight)
  }

  test("anything that is not an ARN is refused, and the refusal never repeats the text") {
    val bad = Vector(
      "AKIAIOSFODNN7EXAMPLE",
      "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
      "hunter2-password",
      "",
      "arn:aws:s3:::some-bucket",
      "arn:aws:iam::123456789012:user/someone",
      RoleArn + "\nextra",
      "arn:aws:iam::123456789012:role/" + ("a" * 600)
    )
    bad.foreach { b =>
      CredentialRef.parse(b) match
        case Left(e: StorageError.InvalidArgument) =>
          assert(b.isEmpty || !e.message.contains(b), s"the message repeats the text: ${e.message}")
          assert(e.message.forall(c => c >= 0x20 && c <= 0x7e))
        case other => fail(s"expected a refusal for a bad reference, got $other")
    }
    assert(CredentialRef.parse(null).isLeft)
  }

  test("toString of every credential and connection type is redacted") {
    val r = ref()
    val reader = ReaderCredential(r)
    val writer = WriterCredential(r)
    val shown = Vector[Any](
      r,
      reader,
      writer,
      new ReadOnlyGraphConnection(endpoint, reader),
      new WriterGraphConnection(endpoint, writer)
    ).map(_.toString)
    shown.foreach { s =>
      assert(!s.contains("123456789012"), s)
      assert(!s.contains("scholarchain-runtime-graph-read"), s)
      assert(!s.contains("arn:"), s)
      assert(s.contains("redacted"), s)
    }
    // interpolating a credential into a log line is safe too
    assert(!s"connect with $reader and $writer".contains("123456789012"))
  }

  test("no model type has a field that could carry key material") {
    val classes = Vector[Class[?]](
      classOf[CredentialRef],
      classOf[ReaderCredential],
      classOf[WriterCredential],
      classOf[ReadOnlyGraphConnection],
      classOf[WriterGraphConnection],
      classOf[GraphEndpoint]
    )
    val suspicious =
      "(?i).*(secret|password|passwd|token|accesskey|privatekey|apikey|keymaterial|signature).*"
    classes.foreach { c =>
      c.getDeclaredFields.filterNot(f => Modifier.isStatic(f.getModifiers)).foreach { f =>
        assert(!f.getType.isArray, s"${c.getSimpleName}.${f.getName} is an array")
        assert(!f.getName.matches(suspicious), s"${c.getSimpleName}.${f.getName}")
        val t = f.getType
        assert(
          t == classOf[String] || t == classOf[Int] || classes.contains(t),
          s"${c.getSimpleName}.${f.getName} has type ${t.getName}"
        )
      }
    }
    // the only String fields are the ARN reference and the host name
    val strings = classes.flatMap(c =>
      c.getDeclaredFields.filter(_.getType == classOf[String]).map(f =>
        s"${c.getSimpleName}.${f.getName}"
      )
    )
    assert(strings.toSet == Set("CredentialRef.reference", "GraphEndpoint.host"), strings.toString)
  }

  test("the reader and writer credential types are unrelated, and each connection takes its own") {
    assert(!classOf[ReaderCredential].isAssignableFrom(classOf[WriterCredential]))
    assert(!classOf[WriterCredential].isAssignableFrom(classOf[ReaderCredential]))
    assert(classOf[ReadOnlyGraphConnection].getMethod(
      "credential"
    ).getReturnType == classOf[ReaderCredential])
    assert(classOf[WriterGraphConnection].getMethod(
      "credential"
    ).getReturnType == classOf[WriterCredential])
    assert(!classOf[GraphTarget].isAssignableFrom(classOf[ReadOnlyGraphConnection]))
    assert(
      classOf[CredentialedGraphTarget].getMethod("connection").getReturnType ==
        classOf[WriterGraphConnection]
    )
  }

  test("the endpoint parses host and port and refuses malformed text") {
    assert(GraphEndpoint.parse("graph.example.internal").map(_.port) == Right(8182))
    assert(GraphEndpoint.parse("graph.example.internal:8183").map(_.port) == Right(8183))
    Vector(
      "",
      "UPPER.example",
      "host:0",
      "host:65536",
      "host:abc",
      "ho st",
      "host:",
      "a'b",
      ":8182"
    )
      .foreach(t => assert(GraphEndpoint.parse(t).isLeft, t))
    assert(GraphEndpoint.parse(null).isLeft)
    assert(GraphEndpoint.parse("h\u202E.example").left.exists(_.message.forall(_ <= 0x7e)))
  }
