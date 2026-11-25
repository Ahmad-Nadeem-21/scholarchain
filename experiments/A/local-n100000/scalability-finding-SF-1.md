# Scalability finding SF-1: ER reads each input file as one java String (fails at n100000)

Defect description for **entity-resolution-engineer** (Phase 16/17 follow-up). Reported by experiment-engineer, D-41. NOT fixed here: experiment-engineer does not change production code, and no patch is proposed beyond the one-line direction at the end. Label: REAL-DATA (LOCAL), single run.

## Symptom
`scholarchain.er.cli.ResolveCli` (er-policy-v2, `-Xmx8g`) exited 1 after 50 s on the n100000 inputs. Evidence (frozen, `raw/SHA256SUMS`): `raw/exit-codes.tsv:4` (`er	1`), `raw/timings.tsv:7-8` (start 1795495186, end 1795495236 = 50 s), `raw/er-run.log:1`.

## Exact error
`raw/er-run.log:1`: `Exception in thread "main" java.lang.OutOfMemoryError: UTF16 String size is 1294024187, should be less than 1073741823`. Stack (`raw/er-run.log:2-9`): `StringUTF16.newBytesFor` <- `String.<init>(String.java:568)` <- `String.<init>(String.java:1387)` <- `scholarchain.er.io.ErIo$.lines$$anonfun$1(ErIo.scala:44)` <- `ErIo$.lines(ErIo.scala:43)` <- `ErIo$.readRecords(ErIo.scala:50)` <- `ErCli$.load...(ErCli.scala:83)` <- `ResolveCli$.run(ErCli.scala:183)`.

## Location and what the code does
`modules/entity-resolution/src/main/scala/scholarchain/er/io/ErIo.scala`, `ErIo.lines` (lines 42-46, read in this session, unchanged):

```scala
def lines(path: Path): Vector[(Path, Int, String)] =
  dataFiles(path).flatMap { f =>
    new String(Files.readAllBytes(f), UTF_8).linesIterator.zipWithIndex ...   // line 44
```

For every data file it reads the whole file into one `byte[]` and then decodes it into one `java.lang.String`, only then splitting into lines. `ErCli.scala:83` is `(cs, cErr) = ErIo.readRecords[MatchCandidate](cands)`, so the failing read is of the candidates directory (works and profiles, read on lines 81-82, had already been read successfully).

## Cause
A java `String` holds at most 2^30 - 1 = 1,073,741,823 chars on this JVM (`should be less than 1073741823` in the message). This is a limit on String length, not a heap limit: `-Xmx8g` was not exhausted. The reported size equals the file's byte count (below) because JDK 17 sizes the UTF-16 buffer by the byte length when the input contains a non-ASCII byte (the n100000 file contains at least one line with a non-ASCII byte, checked with `grep`; the n10000 candidate files contain none). That the buffer is sized from the byte count is an inference from the stack (`String.<init>` at `String.java:568`), not read from JDK source in this session.

## Which input file, and its size
`.ops/rehearsal-n100000/er-in/candidates/candidateType=MENTION_MENTION/family=mention-normalized-name/part-r-00000`, **1,294,024,187 bytes**, which equals the figure in the error exactly (read-only `find -printf '%s'` of the local run directory, 2026-11-23; the directory listing is not part of the frozen evidence, the error figure is). `dataFiles` sorts by path, and this is the first candidates file in sort order. It was not the only one over the limit: the three sibling files are 1,295,632,839 (`part-r-00001`), 1,295,988,839 (`-00002`) and 1,296,337,157 bytes (`-00003`), all over 1,073,741,823; each would fail the same way. The next largest input file is `candidateType=WORK_WORK/family=work-doi/part-r-00001` at 58,243,342 bytes, and the largest works file is 91,232,156 bytes, both far below the limit.

## Impact on scale
Any ER run whose single candidates part file exceeds 1,073,741,823 chars fails before any decision is made, regardless of heap. The four part files are the Hadoop reducers' outputs (4 reducers per stage in this configuration), so the per-file size is about total/4; raising `-Xmx` does not help. n100000 therefore cannot complete ER with this code and settings, and Spark v2 was SKIPPED (`raw/exit-codes.tsv:5`). The same whole-file pattern is in `ErIo.digest` (line 71). An EMR run at this scale would hit the same limit (not tested).

## Related risk SF-2 (found while reading `ErIo`; ESTIMATE, not observed)
`ErIo.writeLines` (lines 61-63) builds the whole output in one String: `xs.map(x => write(x) + "\n").mkString.getBytes(UTF_8)`. `ErCli.scala:191` writes `decisions.jsonl` this way. At n10000 that file is 861,557,580 bytes (`experiments/A/raw/LOCAL-REHEARSAL/README.md:56`), already 80.2% of the limit, so the write would exceed the limit at roughly 12,000 works (ESTIMATE, from 2,082.6 bytes per decision and a candidate growth exponent of 1.16 measured between n10000 and n100000). It has not been observed, because no run has yet read the n100000 inputs successfully. See `../local-n30000/run-commands.md` for what it implies for the n30000 run. Status (D-43 item 2, `docs/agent-runs/phase-15/decisions.md`): n30000 is PREPARED, NOT RUN. This SF-2 estimate (2.4x to 2.9x the limit at n30000) is the human's stated reason; the run would add only Hadoop data already covered by 10k versus 100k. It stays unrun until the SF-1/SF-2 fix.

## Direction (one line, not a patch)
Stream lines (e.g. `Files.lines` / a `BufferedReader` per file) instead of reading each file into one String, and write output lines through a stream instead of `mkString`.
