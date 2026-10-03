package scholarchain.hadoop.dblp

import java.io.StringReader
import javax.xml.stream.{XMLInputFactory, XMLStreamConstants, XMLStreamException}

import scala.util.control.NonFatal

/** Fields of one DBLP record as they appear in the XML, before normalization. Repeated
  * single-valued fields are kept so the normalizer can reject them instead of choosing one.
  */
final case class DblpRecord(
    recordType: String,
    key: Option[String],
    mdate: Option[String],
    authors: Vector[String],
    editors: Vector[String],
    titles: Vector[String],
    years: Vector[String],
    journals: Vector[String],
    booktitles: Vector[String],
    ees: Vector[String],
    urls: Vector[String],
    crossrefs: Vector[String],
    authorOrcids: Vector[Option[String]]
):
  /** The `orcid` attribute of the author at each position (aligned with `authors`; None when the
    * attribute is absent). The value is as given (whitespace-collapsed), not yet validated.
    */
  def authorOrcid(i: Int): Option[String] = authorOrcids.lift(i).flatten

/** Parses one raw DBLP record with the JDK's built-in StAX parser.
  *
  * The record is wrapped in a document whose internal DTD subset re-declares the accepted entities
  * (DblpEntities). External entities and external DTDs are disabled. Child element text is the
  * concatenation of all character data below the child (so inline markup inside a title is kept as
  * text), with whitespace runs collapsed.
  */
final class DblpRecordParser(entitySubset: String):
  private val factory: XMLInputFactory =
    val f = XMLInputFactory.newDefaultFactory()
    f.setProperty(XMLInputFactory.SUPPORT_DTD, java.lang.Boolean.TRUE)
    f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, java.lang.Boolean.FALSE)
    f.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, java.lang.Boolean.TRUE)
    f.setProperty(XMLInputFactory.IS_COALESCING, java.lang.Boolean.TRUE)
    f.setProperty(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD, "")
    f

  def parse(record: String): Either[String, DblpRecord] =
    val name = """^<([A-Za-z]+)""".r.findFirstMatchIn(record).map(_.group(1))
    name match
      case None => Left("record does not start with an element tag")
      case Some(n) =>
        val doc =
          s"<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE $n [\n$entitySubset\n]>\n" +
            record
        try Right(read(doc))
        catch
          case e: XMLStreamException => Left(Option(e.getMessage).getOrElse("XML error"))
          case NonFatal(e) => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}")

  private def read(doc: String): DblpRecord =
    val r = factory.createXMLStreamReader(new StringReader(doc))
    try
      while r.next() != XMLStreamConstants.START_ELEMENT do ()
      val recordType = r.getLocalName
      val key = Option(r.getAttributeValue(null, "key"))
      val mdate = Option(r.getAttributeValue(null, "mdate"))
      val children = Vector.newBuilder[(String, String)]
      val orcids = Vector.newBuilder[Option[String]]
      var depth = 1
      var child: String = null
      val text = new StringBuilder
      while depth > 0 do
        r.next() match
          case XMLStreamConstants.START_ELEMENT =>
            depth += 1
            if depth == 2 then
              child = r.getLocalName
              text.clear()
              // The DTD declares an optional CDATA `orcid` attribute on `author`; see
              // datasets/schemas/dblp-xml.md Q1. Human-approved decision (Phase 4, repair-05):
              // parse it and accept both the bare iD and the orcid.org URL forms.
              if child == "author" then
                orcids += Option(r.getAttributeValue(null, "orcid")).map(collapse)
          case XMLStreamConstants.END_ELEMENT =>
            if depth == 2 then children += child -> text.toString
            depth -= 1
          case XMLStreamConstants.CHARACTERS | XMLStreamConstants.CDATA |
              XMLStreamConstants.SPACE =>
            if depth >= 2 then text.append(r.getText)
          case _ => ()
      // Anything after the record element other than whitespace or comments is an error.
      while r.hasNext do
        r.next() match
          case XMLStreamConstants.START_ELEMENT =>
            throw new XMLStreamException("content after the record element")
          case _ => ()
      val cs = children.result().map((n, t) => n -> collapse(t))
      def all(n: String) = cs.collect { case (`n`, t) => t }
      DblpRecord(
        recordType,
        key,
        mdate,
        all("author"),
        all("editor"),
        all("title"),
        all("year"),
        all("journal"),
        all("booktitle"),
        all("ee"),
        all("url"),
        all("crossref"),
        orcids.result()
      )
    finally r.close()

  private def collapse(s: String): String = s.replaceAll("\\s+", " ").trim
