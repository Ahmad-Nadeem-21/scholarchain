package scholarchain.storage.modelcall

import scholarchain.core.modelcall.{ModelCallError, TextEmbedder}

/** What a Titan call cost, whatever its outcome (review m4: an answer that is unusable is still
  * billed per input token).
  */
enum Billing:
  /** No answer came back (throttled, timed out, refused, input never sent): nothing was billed. */
  case NotBilled

  /** The service answered and reported this many input tokens (`inputTextTokenCount`). */
  case Counted(tokens: Int)

  /** The service answered but the token count could not be read from the answer: the call WAS
    * billed, and the caller charges its own estimate for it.
    */
  case AnsweredUncounted

/** A Titan call's result together with what it cost. */
final case class TitanAnswer(result: Either[ModelCallError, TitanEmbedding], billing: Billing)

/** A [[TextEmbedder]] that also reports what the call cost in input tokens (the model is billed per
  * input token). [[TitanTextEmbedder]] is one; the laptop vector load tracks its spend with it and
  * falls back to an estimate for an embedder that is not.
  */
trait TokenCountingEmbedder extends TextEmbedder:
  def embedCounted(text: String): Either[ModelCallError, TitanEmbedding]

  /** [[embedCounted]] with the billing of the call, also when it failed. The default knows a
    * success only; an embedder that can tell an unusable answer from no answer overrides it.
    */
  def embedBilled(text: String): TitanAnswer =
    embedCounted(text) match
      case Right(e) => TitanAnswer(Right(e), Billing.Counted(e.inputTokens))
      case Left(err) => TitanAnswer(Left(err), Billing.NotBilled)
