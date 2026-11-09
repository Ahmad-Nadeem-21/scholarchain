package scholarchain.storage.tables

import org.apache.parquet.example.data.simple.NanoTime
import org.apache.parquet.hadoop.metadata.CompressionCodecName
import org.apache.parquet.io.api.Binary
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.StorageError
import scholarchain.storage.s3.{InMemoryObjectStore, ObjectStoreLimits, S3Location}
import scholarchain.storage.tables.ParquetTestKit.{put, table, write}

/** The production table reader over the in-memory object store: every Parquet file here is written
  * by parquet-mr's own writer, so the bytes are what a real writer produces.
  */
class ParquetGraphRowSourceSpec extends AnyFunSuite:

  private val Bucket = "sc-test-spark-out"
  private val Root = S3Location(Bucket, "run=run_v1_abc")
  private def newStore(limits: ObjectStoreLimits = ObjectStoreLimits.Default) =
    new InMemoryObjectStore(Set(Bucket), limits)
  private def source(s: InMemoryObjectStore, b: ParquetBounds = ParquetBounds.Default) =
    new ParquetGraphRowSource(s, b)

  private def refusal[A](r: Either[StorageError, A]): StorageError.Invalid =
    r match
      case Left(e: StorageError.Invalid) => e
      case other => fail(s"expected an Invalid refusal, got $other")

  private val Part = "part-00000-uuid-c000.snappy.parquet"

  private val Scalars =
    """message spark_schema {
      |  optional binary id (STRING);
      |  optional int32 year;
      |  optional int64 big;
      |  optional float f;
      |  optional double d;
      |  optional boolean b;
      |  optional group provenance { optional binary runId (STRING); optional binary promptVersion (STRING); }
      |}""".stripMargin

  test("strings, int32, int64, float, double, boolean, a nested struct and nulls are decoded") {
    val s = newStore()
    put(
      s,
      Root,
      s"t/$Part",
      write(Scalars) { f =>
        val g1 = f.newGroup()
        g1.append("id", "r1").append("year", 2011).append("big", 9007199254740992L)
          .append("f", 0.1f).append("d", 2.5).append("b", true)
        val p = g1.addGroup("provenance")
        p.append("runId", "run-1")
        val g2 = f.newGroup() // everything absent
        Seq(g1, g2)
      }
    )
    val rows = source(s).rows(Root, table("t", 2)).toOption.get
    assert(
      rows(0) == ujson.Obj(
        "id" -> "r1",
        "year" -> 2011,
        "big" -> ujson.Num(9007199254740992.0),
        "f" -> ujson.Num(0.1),
        "d" -> 2.5,
        "b" -> true,
        "provenance" -> ujson.Obj("runId" -> "run-1", "promptVersion" -> ujson.Null)
      )
    )
    assert(
      rows(1) == ujson.Obj(
        "id" -> ujson.Null,
        "year" -> ujson.Null,
        "big" -> ujson.Null,
        "f" -> ujson.Null,
        "d" -> ujson.Null,
        "b" -> ujson.Null,
        "provenance" -> ujson.Null
      )
    )
    assert(rows(0).value.keys.toVector == Vector("id", "year", "big", "f", "d", "b", "provenance"))
  }

  test("an int64 beyond 2^53 is refused, not rounded, and the value is not echoed") {
    val s = newStore()
    val schema = "message m { optional int64 big; }"
    put(s, Root, s"t/$Part", write(schema)(f => Seq(f.newGroup().append("big", 9007199254740993L))))
    val e = refusal(source(s).rows(Root, table("t", 1)))
    assert(e.message.contains("2^53"), e.message)
    assert(!e.message.contains("9007199254740993"))
  }

  test("both LIST forms decode: standard 3-level and legacy 2-level, null list vs empty list") {
    val s = newStore()
    val schema =
      """message m {
        |  optional group a (LIST) { repeated group list { optional binary element (STRING); } }
        |  optional group legacy (LIST) { repeated binary array (STRING); }
        |  optional group bag (LIST) { repeated group bag { optional binary array (STRING); } }
        |  optional group structs (LIST) { repeated group list { optional group element { optional binary x (STRING); optional int32 n; } } }
        |  optional group tuple (LIST) { repeated group array { optional binary x (STRING); } }
        |}""".stripMargin
    put(
      s,
      Root,
      s"t/$Part",
      write(schema) { f =>
        val g = f.newGroup()
        val a = g.addGroup("a")
        a.addGroup("list").append("element", "x")
        a.addGroup("list") // a null element
        a.addGroup("list").append("element", "z")
        val l = g.addGroup("legacy")
        l.append("array", "p")
        l.append("array", "q")
        val bag = g.addGroup("bag")
        bag.addGroup("bag").append("array", "k")
        val st = g.addGroup("structs")
        val e1 = st.addGroup("list").addGroup("element")
        e1.append("x", "s1").append("n", 1)
        st.addGroup("list").addGroup("element").append("x", "s2")
        g.addGroup("tuple").addGroup("array").append("x", "t1")
        val empty = f.newGroup()
        empty.addGroup("a") // present and empty
        Seq(g, empty)
      }
    )
    val rows = source(s).rows(Root, table("t", 2)).toOption.get
    assert(rows(0)("a") == ujson.Arr("x", ujson.Null, "z"))
    assert(rows(0)("legacy") == ujson.Arr("p", "q"))
    assert(rows(0)("bag") == ujson.Arr("k"))
    assert(
      rows(0)("structs") == ujson.Arr(
        ujson.Obj("x" -> "s1", "n" -> 1),
        ujson.Obj("x" -> "s2", "n" -> ujson.Null)
      )
    )
    assert(rows(0)("tuple") == ujson.Arr(ujson.Obj("x" -> "t1")))
    assert(rows(1)("a") == ujson.Arr(), "present and empty is an empty array")
    assert(rows(1)("legacy") == ujson.Null, "absent is null")
  }

  private val MapSchema =
    """message m {
      |  optional group ext (MAP) { repeated group key_value { required binary key (STRING); optional binary value (STRING); } }
      |}""".stripMargin

  test("a map with string keys becomes an object") {
    val s = newStore()
    put(
      s,
      Root,
      s"t/$Part",
      write(MapSchema) { f =>
        val g = f.newGroup()
        val m = g.addGroup("ext")
        m.addGroup("key_value").append("key", "orcid").append("value", "0000")
        m.addGroup("key_value").append("key", "dblp") // null value
        Seq(g, f.newGroup())
      }
    )
    val rows = source(s).rows(Root, table("t", 2)).toOption.get
    assert(rows(0)("ext") == ujson.Obj("orcid" -> "0000", "dblp" -> ujson.Null))
    assert(rows(1)("ext") == ujson.Null)
  }

  test("a map with a duplicate key is refused") {
    val s = newStore()
    put(
      s,
      Root,
      s"t/$Part",
      write(MapSchema) { f =>
        val g = f.newGroup()
        val m = g.addGroup("ext")
        m.addGroup("key_value").append("key", "k").append("value", "1")
        m.addGroup("key_value").append("key", "k").append("value", "2")
        Seq(g)
      }
    )
    assert(refusal(source(s).rows(Root, table("t", 1))).message.contains("duplicate key"))
  }

  test("a map with non-string keys is refused") {
    val s = newStore()
    val schema =
      """message m {
        |  optional group ext (MAP) { repeated group key_value { required int32 key; optional binary value (STRING); } }
        |}""".stripMargin
    put(s, Root, s"t/$Part", write(schema)(f => Seq(f.newGroup())))
    assert(refusal(source(s).rows(Root, table("t", 1))).message.contains("keys are not strings"))
  }

  test("types outside the Spark schemas are refused with a fixed text") {
    val unsupported = Vector(
      "optional int96 c;",
      "optional int32 c (DECIMAL(5,2));",
      "optional int64 c (TIMESTAMP(MILLIS,true));",
      "optional int32 c (DATE);",
      "optional binary c;",
      "optional int32 c (INT_16);",
      "optional fixed_len_byte_array(4) c;"
    )
    unsupported.foreach { col =>
      val s = newStore()
      put(
        s,
        Root,
        s"t/$Part",
        write(s"message m { $col }") { f =>
          val g = f.newGroup()
          if col.contains("int96") then g.append("c", new NanoTime(0, 0L))
          Seq(g)
        }
      )
      val e = refusal(source(s).rows(Root, table("t", 1)))
      assert(e.problems == Vector("a part file has a column of an unsupported Parquet type"), col)
    }
  }

  test("a string that is not valid UTF-8 is refused") {
    val s = newStore()
    put(
      s,
      Root,
      s"t/$Part",
      write("message m { optional binary c (STRING); }") { f =>
        Seq(f.newGroup().append("c", Binary.fromConstantByteArray(Array(0xff.toByte, 0xfe.toByte))))
      }
    )
    assert(refusal(source(s).rows(Root, table("t", 1))).message.contains("UTF-8"))
  }

  test("only SNAPPY and UNCOMPRESSED are accepted; GZIP is refused") {
    val schema = "message m { optional binary c (STRING); }"
    Vector(CompressionCodecName.SNAPPY, CompressionCodecName.UNCOMPRESSED).foreach { codec =>
      val s = newStore()
      put(s, Root, s"t/$Part", write(schema, codec)(f => Seq(f.newGroup().append("c", "v"))))
      assert(source(s).rows(Root, table("t", 1)).isRight, codec.toString)
    }
    val s = newStore()
    put(
      s,
      Root,
      s"t/$Part",
      write(schema, CompressionCodecName.GZIP)(f => Seq(f.newGroup().append("c", "v")))
    )
    val e = refusal(source(s).rows(Root, table("t", 1)))
    assert(e.problems.head.contains("SNAPPY or UNCOMPRESSED"), e.message)
    assert(ParquetRowDecoder.AcceptedCodecs.size == 2)
  }

  test("bytes that are not Parquet are refused with a fixed text") {
    val s = newStore()
    put(s, Root, s"t/$Part", "secret-value-123".getBytes("UTF-8"))
    val e = refusal(source(s).rows(Root, table("t", 1)))
    assert(e.problems == Vector("a part file is not a readable Parquet file"))
    assert(!e.message.contains("secret-value-123"))
  }

  private val One = "message m { optional binary c (STRING); }"
  private def one(v: String) = write(One)(f => Seq(f.newGroup().append("c", v)))

  test("a multi-part table is read whole in key order; markers and .crc files are ignored") {
    val s = newStore()
    put(s, Root, "t/part-00001-u-c000.snappy.parquet", one("b"))
    put(s, Root, "t/part-00000-u-c000.snappy.parquet", one("a"))
    put(s, Root, "t/_SUCCESS", Array.emptyByteArray)
    put(s, Root, "t/_RUN_SUCCESS", Array.emptyByteArray)
    put(s, Root, "t/.part-00000-u-c000.snappy.parquet.crc", Array[Byte](1, 2))
    put(s, Root, "t/._SUCCESS.crc", Array[Byte](1))
    val rows = source(s).rows(Root, table("t", 2)).toOption.get
    assert(rows.map(_("c").str) == Vector("a", "b"))
  }

  test("a nested table path and an empty root prefix both work") {
    val s = newStore()
    put(s, Root, s"nodes/researchers/$Part", one("a"))
    assert(source(s).rows(Root, table("nodes/researchers", 1)).isRight)
    val top = S3Location(Bucket, "")
    s.putIfAbsent(
      scholarchain.storage.s3.ObjectRef(Bucket, s"x/$Part"),
      one("a"),
      "application/octet-stream",
      Map.empty
    )
    assert(source(s).rows(top, table("x", 1)).isRight)
  }

  test("the part files of a table must share one schema") {
    val s = newStore()
    put(s, Root, "t/part-00000-u-c000.snappy.parquet", one("a"))
    put(
      s,
      Root,
      "t/part-00001-u-c000.snappy.parquet",
      write("message m { optional binary other (STRING); }")(f =>
        Seq(f.newGroup().append("other", "x"))
      )
    )
    assert(refusal(source(s).rows(Root, table("t", 2))).message.contains("one schema"))
  }

  test(
    "a table with no part files holds zero rows, and a manifest that says otherwise is refused"
  ) {
    val s = newStore()
    put(s, Root, "t/_SUCCESS", Array.emptyByteArray)
    assert(source(s).rows(Root, table("t", 0)) == Right(Vector.empty))
    assert(refusal(source(s).rows(Root, table("t", 3))).message.contains("number of rows"))
  }

  test("a row count different from the manifest's is refused, in both directions") {
    val s = newStore()
    put(s, Root, s"t/$Part", one("a"))
    assert(refusal(source(s).rows(Root, table("t", 2))).message.contains("number of rows"))
    val e = refusal(source(s).rows(Root, table("t", 0)))
    assert(e.message.contains("more rows"), e.message)
  }

  test("an unexpected object under the table path is refused, and its name is not echoed") {
    Vector(
      "t/_metadata",
      "t/notes.txt",
      "t/_temporary/0/x.parquet",
      "t/sub/part-0.parquet"
    ).foreach {
      key =>
        val s = newStore()
        put(s, Root, s"t/$Part", one("a"))
        put(s, Root, key, Array[Byte](1))
        val e = refusal(source(s).rows(Root, table("t", 1)))
        assert(
          e.problems == Vector("an unexpected object is stored under the table path") ||
            e.problems.head.contains("partition"),
          key
        )
        assert(!e.message.contains("notes.txt"))
    }
  }

  test("a sibling table below another path is not read") {
    val s = newStore()
    put(s, Root, s"t/$Part", one("a"))
    put(s, Root, s"t2/$Part", one("zzz"))
    assert(source(s).rows(Root, table("t", 1)).toOption.get.map(_("c").str) == Vector("a"))
  }

  test("a partitioned table restores windowKey as a string from the directory name") {
    val s = newStore()
    put(s, Root, s"t/windowKey=2015-2019/$Part", one("b"))
    put(s, Root, s"t/windowKey=2010-2014/$Part", one("a"))
    put(s, Root, "t/_SUCCESS", Array.emptyByteArray)
    val rows = source(s).rows(Root, table("t", 2, Vector("windowKey"))).toOption.get
    assert(rows.map(_("windowKey")) == Vector(ujson.Str("2010-2014"), ujson.Str("2015-2019")))
    assert(rows.map(_("c").str) == Vector("a", "b"))
    assert(
      rows.head.value.keys.toVector == Vector("c", "windowKey"),
      "the partition column is last"
    )
  }

  test("a partition value is percent-decoded") {
    val s = newStore()
    put(s, Root, s"t/windowKey=a%2Fb%20c%C3%A9/$Part", one("a"))
    val rows = source(s).rows(Root, table("t", 1, Vector("windowKey"))).toOption.get
    assert(rows.head("windowKey").str == "a/b c" + 0xe9.toChar)
  }

  test("two partition levels follow the manifest's column order") {
    val s = newStore()
    put(s, Root, s"t/year=2011/windowKey=w/$Part", one("a"))
    val rows = source(s).rows(Root, table("t", 1, Vector("year", "windowKey"))).toOption.get
    assert(rows.head("year") == ujson.Str("2011") && rows.head("windowKey") == ujson.Str("w"))
    put(s, Root, s"u/windowKey=w/year=2011/$Part", one("a"))
    assert(source(s).rows(Root, table("u", 1, Vector("year", "windowKey"))).isLeft)
  }

  test("partition refusals: a file that also holds the column, a bad value, a wrong level") {
    // the file holds a column named like the partition column
    val s1 = newStore()
    put(
      s1,
      Root,
      s"t/windowKey=w/$Part",
      write("message m { optional binary windowKey (STRING); }")(f =>
        Seq(f.newGroup().append("windowKey", "x"))
      )
    )
    assert(
      refusal(source(s1).rows(Root, table("t", 1, Vector("windowKey")))).message
        .contains("named like a partition column")
    )
    // empty, malformed escape, hive null placeholder, control character, invalid UTF-8
    Vector(
      "windowKey=",
      "windowKey=%ZZ",
      "windowKey=%4",
      "windowKey=__HIVE_DEFAULT_PARTITION__",
      "windowKey=%00",
      "windowKey=%FF"
    ).foreach { dir =>
      val s = newStore()
      put(s, Root, s"t/$dir/$Part", one("a"))
      val e = refusal(source(s).rows(Root, table("t", 1, Vector("windowKey"))))
      assert(e.message.contains("partition"), dir)
    }
    // an unexpected extra directory level, a missing level, another column name
    Vector(s"t/windowKey=w/extra=1/$Part", s"t/$Part", s"t/other=w/$Part").foreach { key =>
      val s = newStore()
      put(s, Root, key, one("a"))
      assert(source(s).rows(Root, table("t", 1, Vector("windowKey"))).isLeft, key)
    }
    // a directory level for a table that declares no partition columns
    val s2 = newStore()
    put(s2, Root, s"t/windowKey=w/$Part", one("a"))
    assert(source(s2).rows(Root, table("t", 1)).isLeft)
  }

  test("a malformed partition column in the manifest is refused") {
    val s = newStore()
    Vector(Vector("a=b"), Vector("x", "x"), Vector("")).foreach { cols =>
      assert(source(s).rows(Root, table("t", 0, cols)).isLeft, cols.toString)
    }
  }

  test("bounds: rows, stored bytes, object bytes and object count are enforced") {
    val s = newStore()
    put(s, Root, s"t/$Part", one("a"))
    val d = ParquetBounds.Default
    // the manifest's row count over the bound is refused before anything is read
    val rows = source(s, d.copy(maxRows = 0)).rows(Root, table("t", 1))
    assert(rows.left.exists(_.isInstanceOf[StorageError.TooLarge]), rows.toString)
    val bytes = source(s, d.copy(maxTableBytes = 10)).rows(Root, table("t", 1))
    assert(bytes.left.exists(_.isInstanceOf[StorageError.TooLarge]), bytes.toString)
    val obj = source(s, d.copy(maxObjectBytes = 10)).rows(Root, table("t", 1))
    assert(obj.left.exists(_.isInstanceOf[StorageError.TooLarge]), obj.toString)
    val count = source(s, d.copy(maxObjects = 0)).rows(Root, table("t", 1))
    assert(count.left.exists(_.isInstanceOf[StorageError.TooLarge]), count.toString)
    val unc = source(s, d.copy(maxUncompressedObjectBytes = 1)).rows(Root, table("t", 1))
    assert(unc.left.exists(_.message.contains("uncompressed")), unc.toString)
    // the store's own object limit applies too
    val tight = newStore(ObjectStoreLimits.Default.copy(maxObjectBytes = 100000))
    put(tight, Root, s"t/$Part", one("a"))
    assert(source(tight).rows(Root, table("t", 1)).isRight)
  }

  test("a transient store fault passes through as Transient, so the caller's retry applies") {
    val s = newStore()
    put(s, Root, s"t/$Part", one("a"))
    s.injectTransientFaults(1)
    val r = source(s).rows(Root, table("t", 1))
    assert(r.left.exists(_.transient), r.toString)
    assert(source(s).rows(Root, table("t", 1)).isRight)
  }

  test("a part file that vanished between listing and reading is NotFound") {
    val s = newStore()
    put(s, Root, s"t/$Part", one("a"))
    val racing = new scholarchain.storage.s3.ObjectStore:
      def limits = s.limits
      def putIfAbsent(
          r: scholarchain.storage.s3.ObjectRef,
          b: Array[Byte],
          c: String,
          m: Map[String, String]
      ) =
        s.putIfAbsent(r, b, c, m)
      def head(r: scholarchain.storage.s3.ObjectRef) = s.head(r)
      def get(r: scholarchain.storage.s3.ObjectRef, max: Long) = Right(None)
      def list(b: String, p: String, c: Option[String], n: Int) = s.list(b, p, c, n)
    val r = new ParquetGraphRowSource(racing).rows(Root, table("t", 1))
    assert(r.left.exists(_.isInstanceOf[StorageError.NotFound]), r.toString)
  }

  test("a table name from the manifest is shown escaped in a refusal") {
    val s = newStore()
    put(s, Root, "t/_metadata", Array[Byte](1))
    val e = refusal(
      source(s).rows(Root, table("t", 0).copy(name = "t" + 0x202e.toChar))
    )
    assert(e.message.forall(c => c >= 0x20 && c <= 0x7e), e.message)
  }

  test("decodeValue unit cases") {
    assert(ParquetGraphRowSource.decodeValue("2015-2019").contains("2015-2019"))
    assert(ParquetGraphRowSource.decodeValue("a+b").contains("a+b"))
    assert(ParquetGraphRowSource.decodeValue("%41").contains("A"))
    assert(ParquetGraphRowSource.decodeValue("").isEmpty)
    assert(ParquetGraphRowSource.decodeValue("%").isEmpty)
  }
