package scholarchain.rag.prompt

import scholarchain.core.modelcall.{ModelCallError, ModelCallLimits, StructuredOutputSpec}

/** The structured-output (forced tool) specification of a model stage (phase-14 D-03 item 1: one
  * forced tool per LLM stage). The tool's input schema is derived in ONE place, [[apiSchemaText]],
  * from the stage's output schema text exactly as the manifest-bound [[PromptLibrary]] loaded it.
  * The API-sent copy drops keywords the API does not support; the strict parser and the local
  * schema check on the reply use the full schema and are not touched by this: the tool only
  * constrains decoding, it never widens what is accepted.
  */
object StructuredOutputs:
  val PlannerToolName: String = "submit_query_plan"
  val PlannerToolDescription: String =
    "Submit the structured query plan for the user's question. This is the only way to return the plan."

  val SynthesisToolName: String = "submit_answer_synthesis"
  val SynthesisToolDescription: String =
    "Submit the typed claim records for the question. This is the only way to return the claims."

  /** Keywords the API-sent copy drops (phase-14 D-06 item 1). The full schema keeps them and the
    * local check on the reply still enforces them.
    */
  val DroppedKeywords: Set[String] =
    Set("minimum", "maximum", "minLength", "maxLength", "maxItems", "uniqueItems", "pattern")

  /** The schema text sent to the API, derived from the full schema text. Two changes only: an
    * `enum` that contains `null` and has no `type` gets `type: [<non-null member types>, "null"]`,
    * and [[DroppedKeywords]] are removed everywhere. Keys under `properties`, and `enum`, `const`,
    * `required` and `type` values, are never touched. Deterministic: compact JSON in source key
    * order. A text that is not a JSON object is returned unchanged (the spec check then refuses
    * it).
    */
  def apiSchemaText(spec: PromptSpec): String =
    val parsed = scala.util.Try(ujson.read(spec.outputSchemaText)).toOption
    parsed match
      case Some(o: ujson.Obj) => ujson.write(transform(o))
      case _ => spec.outputSchemaText

  private def jsonType(v: ujson.Value): String = v match
    case _: ujson.Str => "string"
    case _: ujson.Num => "number"
    case ujson.True | ujson.False => "boolean"
    case _: ujson.Arr => "array"
    case _: ujson.Obj => "object"
    case ujson.Null => "null"

  private def transform(schema: ujson.Obj): ujson.Obj =
    val out = ujson.Obj()
    schema.value.foreach { (k, v) =>
      if !DroppedKeywords.contains(k) then
        out.value(k) = k match
          case "properties" =>
            v match
              case p: ujson.Obj =>
                val m = ujson.Obj()
                p.value.foreach((name, sub) => m.value(name) = subschema(sub))
                m
              case other => other
          case "items" | "additionalProperties" | "not" | "if" | "then" | "else" => subschema(v)
          case "anyOf" | "oneOf" | "allOf" =>
            v match
              case a: ujson.Arr => ujson.Arr.from(a.value.map(subschema))
              case other => other
          case "$defs" | "definitions" =>
            v match
              case p: ujson.Obj =>
                val m = ujson.Obj()
                p.value.foreach((name, sub) => m.value(name) = subschema(sub))
                m
              case other => other
          case _ => v
    }
    schema.value.get("enum") match
      case Some(e: ujson.Arr) if !schema.value.contains("type") && e.value.contains(ujson.Null) =>
        val types = e.value.filter(_ != ujson.Null).map(jsonType).distinct
        // "type" goes before "enum" in the copy so the member list stays last.
        val withType = ujson.Obj()
        withType.value("type") = ujson.Arr.from((types :+ "null").map(ujson.Str(_)))
        out.value.foreach((k, v) => withType.value(k) = v)
        withType
      case _ => out

  private def subschema(v: ujson.Value): ujson.Value = v match
    case o: ujson.Obj => transform(o)
    case other => other

  def specFor(
      spec: PromptSpec,
      toolName: String,
      description: String,
      limits: ModelCallLimits
  ): Either[ModelCallError.InvalidInput, StructuredOutputSpec] =
    StructuredOutputSpec.of(toolName, description, apiSchemaText(spec), limits)
