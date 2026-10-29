package scholarchain.storage.vectors

import scholarchain.storage.neptune.CredentialRef

/** The credential type of the RUNTIME (read) path to S3 Vectors. It is the only credential the
  * query executor accepts. It maps to an IAM role that holds only the read actions
  * (`s3vectors:QueryVectors`, `s3vectors:GetIndex`, and nothing that writes, puts, creates or
  * deletes); the policy itself is infra-engineer's (Phase 12). The reference is an ARN, never key
  * material ([[CredentialRef]] refuses anything else and redacts itself).
  */
final class VectorReaderCredential private (val ref: CredentialRef):
  override def toString: String = "VectorReaderCredential(<redacted>)"

object VectorReaderCredential:
  def apply(ref: CredentialRef): VectorReaderCredential = new VectorReaderCredential(ref)

/** The credential type of the LOADER path, the only writer of vectors. It is unrelated to
  * [[VectorReaderCredential]] (neither is a subtype of the other) and can be created only inside
  * the `scholarchain.storage` package, so rag and services cannot make one.
  */
final class VectorWriterCredential private (val ref: CredentialRef):
  override def toString: String = "VectorWriterCredential(<redacted>)"

object VectorWriterCredential:
  private[storage] def apply(ref: CredentialRef): VectorWriterCredential =
    new VectorWriterCredential(ref)

/** Everything the RUNTIME path needs to reach S3 Vectors: a read-only credential. A writer
  * credential does not type-check here.
  */
final class ReadOnlyVectorConnection(val credential: VectorReaderCredential):
  override def toString: String = "ReadOnlyVectorConnection(<redacted>)"

/** What the LOADER path needs to write vectors. Only code inside `scholarchain.storage` can
  * construct it, and it takes only a [[VectorWriterCredential]].
  */
final class WriterVectorConnection private[storage] (val credential: VectorWriterCredential):
  override def toString: String = "WriterVectorConnection(<redacted>)"

/** A vector write port that holds its writer connection: what a real S3 Vectors adapter for the
  * loader implements (the Phase 12 adapter must implement it, as for the graph target). The loader
  * accepts a [[VectorWritePort]]; no read-only type is one, so a reader connection cannot be turned
  * into a port the loader accepts.
  */
trait CredentialedVectorWritePort extends VectorWritePort:
  def connection: WriterVectorConnection
