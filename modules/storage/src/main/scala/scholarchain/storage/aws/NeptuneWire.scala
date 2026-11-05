package scholarchain.storage.aws

import software.amazon.awssdk.services.neptunedata.NeptunedataClient
import software.amazon.awssdk.services.neptunedata.model.{
  ExecuteOpenCypherQueryRequest,
  ExecuteOpenCypherQueryResponse,
  GetLoaderJobStatusRequest,
  GetLoaderJobStatusResponse,
  StartLoaderJobRequest,
  StartLoaderJobResponse
}

/** The RUNTIME (read) wire to Neptune: one call, `ExecuteOpenCypherQuery`, and nothing else. The
  * read-only factory builds only this type, so a read path has no loader call, no data-plane write
  * call and no management call to reach. The runtime IAM role holds `neptune-db:ReadDataViaQuery`
  * only (contract 7.1), so the service refuses a write statement too; this seam keeps the code from
  * trying.
  *
  * A unit test implements it with a stub that records requests. Every method makes exactly ONE wire
  * attempt (the SDK's own retries are off) and throws the SDK's exception on failure; the port
  * policy is the only retry layer.
  */
trait NeptuneQueryWire:
  def executeOpenCypher(request: ExecuteOpenCypherQueryRequest): ExecuteOpenCypherQueryResponse

/** The LOADER wire: the query call plus the two bulk-loader calls the loader needs. There is no
  * `CancelLoaderJob`, `ListLoaderJobs`, `ExecuteGremlin...`, `ResetDatabase`, `DeleteStatistics` or
  * any other management call here, so the adapter cannot make one (a reflection test pins it). Only
  * the loader factory builds this type.
  */
trait NeptuneLoaderWire extends NeptuneQueryWire:
  def startLoaderJob(request: StartLoaderJobRequest): StartLoaderJobResponse
  def getLoaderJobStatus(request: GetLoaderJobStatusRequest): GetLoaderJobStatusResponse

/** [[NeptuneQueryWire]] over a `NeptunedataClient`. Building it makes no call. */
class SdkNeptuneQueryWire(client: NeptunedataClient) extends NeptuneQueryWire:
  def executeOpenCypher(request: ExecuteOpenCypherQueryRequest): ExecuteOpenCypherQueryResponse =
    client.executeOpenCypherQuery(request)

  /** Releases the HTTP resources. */
  def close(): Unit = client.close()

/** [[NeptuneLoaderWire]] over a `NeptunedataClient`. */
final class SdkNeptuneLoaderWire(client: NeptunedataClient)
    extends SdkNeptuneQueryWire(client)
    with NeptuneLoaderWire:
  def startLoaderJob(request: StartLoaderJobRequest): StartLoaderJobResponse =
    client.startLoaderJob(request)

  def getLoaderJobStatus(request: GetLoaderJobStatusRequest): GetLoaderJobStatusResponse =
    client.getLoaderJobStatus(request)
