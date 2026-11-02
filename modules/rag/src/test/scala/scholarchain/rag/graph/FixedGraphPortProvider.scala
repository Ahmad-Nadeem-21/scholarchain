package scholarchain.rag.graph

import scholarchain.storage.StorageError

/** A provider that always returns one session (tests only). It lives in the test tree on purpose:
  * the main classes hold no provider that ignores `refresh`, so production code cannot construct
  * one by mistake (Phase 8 review m1).
  */
object FixedGraphPortProvider:
  def apply(session: GraphSession): GraphPortProvider = new GraphPortProvider:
    def current(): Either[StorageError, GraphSession] = Right(session)
    def refresh(): Either[StorageError, GraphSession] = Right(session)
