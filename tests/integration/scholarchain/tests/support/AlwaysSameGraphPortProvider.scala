package scholarchain.tests.support

import scholarchain.rag.graph.{GraphPortProvider, GraphSession}
import scholarchain.storage.StorageError

/** A graph port provider that always answers with one session, for the cross-module tests only. It
  * replaces the `GraphPortProvider.fixed` helper that rag removed from main in Phase 10 (10-0r):
  * `refresh` returns the same session and reopens nothing. It lives under `tests/` on purpose, so
  * that no production source holds a provider that ignores `refresh`. A contract test
  * (ServicesFakeReferenceContractSpec) keeps `modules/services` main sources from naming it.
  */
object AlwaysSameGraphPortProvider:
  def apply(session: GraphSession): GraphPortProvider = new GraphPortProvider:
    def current(): Either[StorageError, GraphSession] = Right(session)
    def refresh(): Either[StorageError, GraphSession] = Right(session)
