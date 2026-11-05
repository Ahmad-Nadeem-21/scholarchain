package scholarchain.storage.aws

import software.amazon.awssdk.services.s3vectors.S3VectorsClient
import software.amazon.awssdk.services.s3vectors.model.{
  GetIndexRequest,
  GetIndexResponse,
  GetVectorsRequest,
  GetVectorsResponse,
  ListTagsForResourceRequest,
  ListTagsForResourceResponse,
  ListVectorsRequest,
  ListVectorsResponse,
  PutVectorsRequest,
  PutVectorsResponse,
  QueryVectorsRequest,
  QueryVectorsResponse
}

/** The six S3 Vectors wire calls the adapters make, and nothing else. There is no CreateIndex,
  * DeleteIndex, DeleteVectors, tagging or bucket call here: indexes are made by Terraform only
  * (D-39 item 4), and removal is a human-approved operation outside this module (law 10). A unit
  * test implements it with a stub that records the requests. Every method makes exactly ONE wire
  * attempt and throws the SDK's exception on failure.
  */
trait S3VectorsWire:
  def putVectors(request: PutVectorsRequest): PutVectorsResponse
  def getVectors(request: GetVectorsRequest): GetVectorsResponse
  def listVectors(request: ListVectorsRequest): ListVectorsResponse
  def queryVectors(request: QueryVectorsRequest): QueryVectorsResponse
  def getIndex(request: GetIndexRequest): GetIndexResponse
  def listTagsForResource(request: ListTagsForResourceRequest): ListTagsForResourceResponse

/** [[S3VectorsWire]] over an `S3VectorsClient`. Building it makes no call. */
final class SdkS3VectorsWire(client: S3VectorsClient) extends S3VectorsWire:
  def putVectors(request: PutVectorsRequest): PutVectorsResponse = client.putVectors(request)
  def getVectors(request: GetVectorsRequest): GetVectorsResponse = client.getVectors(request)
  def listVectors(request: ListVectorsRequest): ListVectorsResponse = client.listVectors(request)
  def queryVectors(request: QueryVectorsRequest): QueryVectorsResponse =
    client.queryVectors(request)
  def getIndex(request: GetIndexRequest): GetIndexResponse = client.getIndex(request)
  def listTagsForResource(request: ListTagsForResourceRequest): ListTagsForResourceResponse =
    client.listTagsForResource(request)

  /** Releases the HTTP resources. */
  def close(): Unit = client.close()
