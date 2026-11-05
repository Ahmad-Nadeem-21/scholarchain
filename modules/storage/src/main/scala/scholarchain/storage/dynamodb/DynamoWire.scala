package scholarchain.storage.dynamodb

import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.{
  GetItemRequest,
  GetItemResponse,
  PutItemRequest,
  PutItemResponse,
  QueryRequest,
  QueryResponse,
  TransactWriteItemsRequest,
  TransactWriteItemsResponse,
  UpdateItemRequest,
  UpdateItemResponse
}

/** The five DynamoDB wire calls the adapter makes, and nothing else: no delete, scan, batch or
  * table-management call exists here, so the adapter cannot make one. It is the seam between the
  * pure request and error translation ([[DynamoTranslation]]) and the network: a unit test
  * implements it with a stub that records the requests, and [[SdkDynamoWire]] implements it over
  * the real client.
  *
  * Every method makes exactly ONE wire attempt and throws the SDK's exception on failure; mapping
  * the exception to a [[scholarchain.storage.StorageError]] is the adapter's job.
  */
trait DynamoWire:
  def putItem(request: PutItemRequest): PutItemResponse
  def getItem(request: GetItemRequest): GetItemResponse
  def updateItem(request: UpdateItemRequest): UpdateItemResponse
  def query(request: QueryRequest): QueryResponse
  def transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse

/** [[DynamoWire]] over a `DynamoDbClient`. Building it makes no call. */
final class SdkDynamoWire(client: DynamoDbClient) extends DynamoWire:
  def putItem(request: PutItemRequest): PutItemResponse = client.putItem(request)
  def getItem(request: GetItemRequest): GetItemResponse = client.getItem(request)
  def updateItem(request: UpdateItemRequest): UpdateItemResponse = client.updateItem(request)
  def query(request: QueryRequest): QueryResponse = client.query(request)
  def transactWriteItems(request: TransactWriteItemsRequest): TransactWriteItemsResponse =
    client.transactWriteItems(request)

  /** Releases the HTTP resources. */
  def close(): Unit = client.close()
