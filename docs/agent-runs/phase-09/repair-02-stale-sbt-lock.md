# Repair 02: stale sbt lock

Assembled by the orchestrator, 2026-10-31.

**Event.** rag-engineer (9c) reported that `mkdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock` kept failing: the lock directory dated 2026-10-31 13:40:53 was still present at 14:16, with no sbt running. It did not remove it (per the work-order rule) and returned BLOCKED-ON. Its final `rag/scalafmtCheck` / `rag/Test/scalafmtCheck` re-run after a formatting-only edit could not start.

**Inventory (14:17:59).**
- Lock mtime 13:40:53.087.
- `tasklist` java.exe: only PIDs 18648 and 51308, the long-running Metals/Bloop JVMs seen since Phase 8 (no sbt JVM).
- Waiting bash loops (sleeping, so not holders): PID 83 (9c's own waiter, started 13:40:59), PIDs 935 (13:50:59) and 2184 (14:10:43), presumably test-engineer T1's.
- Likely cause (not proven): an sbt chain `mkdir && { sbt ...; rmdir }` whose sbt was killed (tool timeout or interruption) before `rmdir`, leaving the lock.
- A `wmic` command to list JVM command lines was refused by the guard (`windows-shell-denied`); not retried.

**Orchestrator action (14:18:16).** Removed the stale lock (`rmdir`), as in Phase 8 D-05. One of the waiting loops then takes it. Backlog for factory-engineer (with repair-01's lock item): a lock helper that records the holder PID and start time, so staleness is provable and agents can clear a dead holder's lock.

**Recurrence (14:49).** The lock taken at 14:18:22 was again held with no sbt JVM running (only 18648 and 51308). The earlier waiting loops (PIDs 83, 935, 2184) were gone; one new waiting loop (PID 3710, from 14:40) remained. Probable cause: a background waiter loop belonging to an agent that had already finished (9c's PID 83) took the lock and was killed with its task before `rmdir`. The orchestrator removed the lock again at 14:49:37 (one combined command was first refused by the guard as `unknown-cwd-target` and was split, not retried as is). Work-order rule from now on: agents run sbt in the foreground only, never in a background waiter loop that can outlive the agent.
