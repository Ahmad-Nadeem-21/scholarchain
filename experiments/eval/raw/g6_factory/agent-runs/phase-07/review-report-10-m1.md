# Phase 7 S3: code-reviewer scoped re-review of M1 (D-32, D-33)

Assembled by the orchestrator from the subagent's final report. This is model output (Opus, read-only), not a human decision.

**Verdict: REQUEST_CHANGES.** Critical 0, major 1, minor 2, nit 1.

## Confirmed

1. **Pointer ordering.**
   - The scope claim is written once (`GraphTarget.scala:203-211`), and every write is scope-guarded (`:268-270`).
   - `expected` is read at the start (`NeptuneRunLoader.scala:241`). The pointer advances only after every batch (`:250-251`), and the load fails fast at the first failed upsert (`:331-338`).
   - The compare-and-set never overwrites a different value (`GraphTarget.scala:236-257`). The AlreadyCurrent and unchanged-rerun paths can mask only identical data.
   - Tested: a fault at each of the 10 upserts, a race, and a lost acknowledgement (`NeptuneRunPointerLoadSpec:195-347`).
2. **Run filter.**
   - All `-v2` templates bind `$runId` as a parameter, and their text stays constant. The neighbourhood query filters every node and edge on the path (`GraphQuery.scala:86-118`). `current-run-v1` is constant. This is tested lexically.
   - The decoder refuses another run's node (`GraphReadPort.scala:425-426`).
   - `prov_runId` is hashed, so `covers` cannot skip a B record that is otherwise unchanged. Tested from run A to run B.
3. **Present list.** It is enforced within a window that the run produces for that researcher (`GraphReadPort.scala:535-545`).
4. **Write order.** Served records are written last. No path combines an A edge with B nodes.
5. **RunLedger.**
   - Pre-write refusals give `NotRecorded`, and a CAS conflict is recorded.
   - A ledger fault never replaces the load result.
   - Writes are idempotent, and a lost acknowledgement on update is recognised.
6. **WindowNotServed.** It is distinct, typed, zero-query and ASCII, and it can be told apart outside the package.
7. **Probes.** Meaningful for their targets. None can detect F1, because every fixture gives every researcher every window.

## Findings

### F1 (major, human decision; adds a stored graph property): per-researcher stale windows served as current

**Where.**
- `GraphReadPort.scala:433-449` (`:441`) filters windows only by `run.windows.contains(...)`.
- Metrics are merged into the node with no per-node window list (`GraphRunDecoder.scala:269-281`).
- The pointer's windows are run-wide (`:48-50, 258-261`).

**Scenario.** Spark writes a metrics row only when P > 0 (`Analytics.scala:27`).
1. In run A, researcher R has W1 and W2.
2. In run B, R has only W2, while other researchers keep W1, so the pointer for B is {W1, W2}.
3. R's node now carries `prov_runId = B` but still holds all of A's `m_W1_*` keys, including A's present list.
4. `researcher(R)` therefore serves A's W1 metrics as run B's data.

The same happens for a window that is in the pointer only through coauthor edges, and when an older run is reloaded.

**Impact.** This breaks D-33's "never a mix", D-32's "only data of the pointer's run" and provenance. It is M1 scenario 1 again, one level down.

**Reviewer's options.**
- (i) A required per-node `metricWindowsJson` written on every run, with reads limited to the intersection of the pointer's windows and the node's list.
- (ii) A per-window `m_<w>_runId`, with a window served only when it equals the pointer's runId.

Add a test of run A then run B where one researcher loses a window that the run keeps, plus a probe.

**Owners.** storage-engineer. test-engineer adds a real-Spark pin case if a fixture can produce one.

### F2 (minor, auto-fixable): `GraphLoadLedger.Unconfigured` default

**Where.** `NeptuneRunLoader.scala:148`, with `load` at `:153-154` returning only `.result`.

**Scenario.** A composition root builds a loader without a ledger, so failed loads are recorded nowhere. Even with a ledger wired in, `load` drops `LedgerOutcome.Failed`.

**Impact.** D-33's condition holds only if each caller opts in. Today it is latent, because only tests build a loader.

**Fix.**
- Make the ledger a required parameter. Tests pass it explicitly, for example as a renamed `NoLedgerForTests`.
- Make the loader's result surface the ledger outcome.
- Add a compile-time check that a loader cannot be built without naming a ledger.

**Owner.** storage-engineer.

### F3 (minor; fix now, or record as an accepted risk; the fix may be a contract change): ABA in the pointer CAS

**Where.** The comparison is on (runId, windows) (`GraphTarget.scala:244-247`; `NeptuneRunLoader.scala:241, 313`).

**Scenario.**
1. Load X of run C reads A.
2. Load Y moves the pointer A→B.
3. Load W reloads A and moves B→A, rewriting some of C's records back to A.
4. X's CAS succeeds, so the pointer becomes C while some nodes carry A. Readers then get "nothing" for those nodes, and the ledger says LOADED.

This needs three overlapping loads in one scope.

**Fix.** Add a generation counter or per-load token to the pointer and compare on it. Alternatively, record the ABA as an accepted risk alongside the D-33 item 4 backlog.

**Owner.** storage-engineer.

### N1 (nit, auto-fixable): stale doc comment

`GraphReadPort.scala:132-134` still says out-of-set windows get `InvalidArgument`. Owner: storage-engineer.

## Questions for the human (not findings)

- **Q1.** During a partial load, a reader pinned to A can get a coauthor list that is a strict subset of A's. The test accepts this (`NeptuneRunPointerLoadSpec:224-226`). The reviewer reads this as covered by D-33's accepted "A or nothing".
- **Q2.** The ledger record is keyed by the run being loaded. Someone looking at the current pointer's run (A) will not find B's failed load. A per-target "last load attempt" record would make it easier to find. D-33 does not require this.
