package scholarchain.rag.offline.api

import scholarchain.rag.offline as impl

/** Public offline-evaluation API for the services composition root; stable for Experiment E.
  *
  * This package is the ONE place `services` imports the offline retriever from. It re-exports
  * (aliases, no copy, no behavior of its own) exactly the types the composition root needs to build
  * the ports and run the session:
  *
  *   - `OfflineRetrievalApp`: the run entry point (`run(args, in, out, err, factory)` and `log`)
  *   - `PortsFactory`: the function the composition root supplies to open the ports
  *   - `PortsRequest`: what the factory is given (the run ID, the key-index windows, a log
  *     function, and the two bounds `maxVectorTopK` and `requestsPerMinute`; the settings record
  *     itself is rag's internal and is not part of this API)
  *   - `OfflinePorts` and `VectorPorts`: the ports the factory returns (vector side, spend hook,
  *     close)
  *   - `SpendHook` and `Refusal`: the spend guard the retriever asks before every wire call
  *
  * Everything else in `scholarchain.rag.offline` (the retriever, the local graph index, settings,
  * fusion, query and result models) is rag's internal and must not be imported by `services`. The
  * `fused`, clock and sleep fields of `OfflinePorts` keep their defaults and are not named by a
  * caller. A change to this surface is a change of the Experiment E contract.
  */
type OfflineRetrievalApp = impl.OfflineRetrievalApp.type
val OfflineRetrievalApp: impl.OfflineRetrievalApp.type = impl.OfflineRetrievalApp

type PortsFactory = impl.PortsFactory

type PortsRequest = impl.PortsRequest
val PortsRequest: impl.PortsRequest.type = impl.PortsRequest

type OfflinePorts = impl.OfflinePorts
val OfflinePorts: impl.OfflinePorts.type = impl.OfflinePorts

type VectorPorts = impl.VectorPorts
val VectorPorts: impl.VectorPorts.type = impl.VectorPorts

type SpendHook = impl.SpendHook
val SpendHook: impl.SpendHook.type = impl.SpendHook

type Refusal = impl.Refusal
val Refusal: impl.Refusal.type = impl.Refusal
