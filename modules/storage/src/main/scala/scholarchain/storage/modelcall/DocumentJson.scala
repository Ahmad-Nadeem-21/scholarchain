package scholarchain.storage.modelcall

import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.core.SdkNumber
import software.amazon.awssdk.core.document.Document

import upickle.core.{ArrVisitor, ObjVisitor, StringVisitor, Visitor}

/** Faithful conversion between JSON text and the AWS SDK [[Document]] (Phase 14, M2).
  *
  * Parsing never goes through a double: every number is read from its source text into a
  * `BigDecimal`, so `9007199254740993` and `0.1` come back exactly. Object key order is kept (the
  * SDK map builder is insertion ordered). Writing is compact, keeps the order the Document gives,
  * and escapes strings as JSON requires.
  */
object DocumentJson:

  /** The Document for `json`. Throws on malformed JSON; callers bound and catch. */
  def parse(json: String): Document = ujson.transform(json, DocVisitor)

  /** Compact JSON text for `doc`. Throws [[IllegalArgumentException]] when a number has no JSON
    * form (the message never holds content).
    */
  def write(doc: Document): String =
    val sb = new java.lang.StringBuilder
    put(doc, sb)
    sb.toString

  private val JsonNumber = "-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?".r

  private def put(d: Document, sb: java.lang.StringBuilder): Unit =
    if d == null || d.isNull then sb.append("null")
    else if d.isBoolean then sb.append(if d.asBoolean then "true" else "false")
    else if d.isString then sb.append(ujson.write(ujson.Str(d.asString)))
    else if d.isNumber then
      val n = d.asNumber.stringValue
      if !JsonNumber.matches(n) then throw new IllegalArgumentException("number has no JSON form")
      sb.append(n)
    else if d.isList then
      sb.append('[')
      var first = true
      d.asList.asScala.foreach { e =>
        if !first then sb.append(',')
        first = false
        put(e, sb)
      }
      sb.append(']')
    else if d.isMap then
      sb.append('{')
      var first = true
      d.asMap.asScala.foreach { (k, v) =>
        if !first then sb.append(',')
        first = false
        sb.append(ujson.write(ujson.Str(k))).append(':')
        put(v, sb)
      }
      sb.append('}')
    else throw new IllegalArgumentException("unknown document kind")

  private object DocVisitor extends ujson.JsVisitor[Document, Document]:
    def visitNull(index: Int): Document = Document.fromNull()
    def visitTrue(index: Int): Document = Document.fromBoolean(true)
    def visitFalse(index: Int): Document = Document.fromBoolean(false)
    def visitString(s: CharSequence, index: Int): Document = Document.fromString(s.toString)
    def visitFloat64StringParts(
        s: CharSequence,
        decIndex: Int,
        expIndex: Int,
        index: Int
    ): Document =
      Document.fromNumber(SdkNumber.fromBigDecimal(new java.math.BigDecimal(s.toString)))

    def visitArray(length: Int, index: Int): ArrVisitor[Document, Document] =
      new ArrVisitor[Document, Document]:
        private val items = new java.util.ArrayList[Document]()
        def subVisitor: Visitor[?, ?] = DocVisitor
        def visitValue(v: Document, index: Int): Unit = items.add(v)
        def visitEnd(index: Int): Document = Document.fromList(items)

    def visitJsonableObject(length: Int, index: Int): ObjVisitor[Document, Document] =
      new ObjVisitor[Document, Document]:
        private val fields = new java.util.LinkedHashMap[String, Document]()
        private var key: String = null
        def subVisitor: Visitor[?, ?] = DocVisitor
        def visitKey(index: Int): Visitor[?, ?] = StringVisitor
        def visitKeyValue(s: Any): Unit = key = s.toString
        def visitValue(v: Document, index: Int): Unit = fields.put(key, v)
        def visitEnd(index: Int): Document = Document.fromMap(fields)
