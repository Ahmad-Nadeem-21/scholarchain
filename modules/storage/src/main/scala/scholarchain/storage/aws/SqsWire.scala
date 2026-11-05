package scholarchain.storage.aws

import software.amazon.awssdk.services.sqs.SqsClient
import software.amazon.awssdk.services.sqs.model.{
  ChangeMessageVisibilityRequest,
  ChangeMessageVisibilityResponse,
  DeleteMessageRequest,
  DeleteMessageResponse,
  GetQueueAttributesRequest,
  GetQueueAttributesResponse,
  ReceiveMessageRequest,
  ReceiveMessageResponse,
  SendMessageBatchRequest,
  SendMessageBatchResponse
}

/** The five SQS wire calls the embedding work queue adapter makes, and nothing else. There is no
  * queue creation, purge, tagging or policy call: queues and their redrive policy are Terraform
  * artifacts, and the dead-letter side is never emptied by this module (law 10).
  *
  * `acknowledgeMessage` is the SQS `DeleteMessage` of ONE message the caller itself received and
  * processed, addressed by its receipt handle: it is the consumer's acknowledgement, not an admin
  * call, and it is the only place the SDK's `deleteMessage` appears. A unit test implements the
  * seam with a model that records the requests. Every method makes exactly ONE wire attempt and
  * throws the SDK's exception on failure.
  */
trait SqsWire:
  def sendMessageBatch(request: SendMessageBatchRequest): SendMessageBatchResponse
  def receiveMessage(request: ReceiveMessageRequest): ReceiveMessageResponse
  def acknowledgeMessage(request: DeleteMessageRequest): DeleteMessageResponse
  def changeMessageVisibility(
      request: ChangeMessageVisibilityRequest
  ): ChangeMessageVisibilityResponse
  def getQueueAttributes(request: GetQueueAttributesRequest): GetQueueAttributesResponse

/** [[SqsWire]] over an `SqsClient`. Building it makes no call. */
final class SdkSqsWire(client: SqsClient) extends SqsWire:
  def sendMessageBatch(request: SendMessageBatchRequest): SendMessageBatchResponse =
    client.sendMessageBatch(request)
  def receiveMessage(request: ReceiveMessageRequest): ReceiveMessageResponse =
    client.receiveMessage(request)
  def acknowledgeMessage(request: DeleteMessageRequest): DeleteMessageResponse =
    client.deleteMessage(request)
  def changeMessageVisibility(
      request: ChangeMessageVisibilityRequest
  ): ChangeMessageVisibilityResponse = client.changeMessageVisibility(request)
  def getQueueAttributes(request: GetQueueAttributesRequest): GetQueueAttributesResponse =
    client.getQueueAttributes(request)

  /** Releases the HTTP resources. */
  def close(): Unit = client.close()
