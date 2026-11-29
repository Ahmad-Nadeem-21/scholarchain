#!/usr/bin/env python3
"""Python bridge between experiments/E/tools/run_retrieval.py and the Scala offline retriever (rag-engineer).

run_retrieval.py loads a Python class `<module>:<Class>` (no-argument constructor, `meta()`, `retrieve(query, mode, k)`).
The retrieval logic is Scala (modules/rag, scholarchain.rag.offline.OfflineRetrievalApp), so this class starts that JVM
once, as a child process, and speaks the JSON-lines stdio protocol documented in OfflineProtocol.scala: one request line
in, one response line out, stdout carrying protocol lines only (the child's logs go to this process's stderr).

It contains NO retrieval logic, NO AWS client and NO model call. It only forwards. rag itself builds no AWS client either:
the vector modes run only under the services entry point (scholarchain.services.offline.OfflineRetrievalServiceMain), which builds
the adapters from the CALLER's own profile and passes their ports to rag. The calls it makes (Titan query embeddings, S3 Vectors
QueryVectors) are the human-run, capped activity. The retriever must not run at the same time as the vector loader.

Use:  PYTHONPATH=modules/rag/tools python experiments/E/tools/run_retrieval.py ... --retriever offline_retriever_bridge:ScalaRetriever ...

Environment (names only; the human sets the values):
  SCHOLARCHAIN_E_RAG_MAIN            the JVM main class. Default: scholarchain.services.offline.OfflineRetrievalServiceMain (vector modes).
                                     With SCHOLARCHAIN_E_RAG_NO_AWS=1 and no value here the rag-only main
                                     scholarchain.rag.offline.OfflineRetrievalMain is used (graph-only and dry run; no services jar, no AWS).
  SCHOLARCHAIN_E_RAG_CLASSPATH_FILE  file holding the classpath: the services runtime classpath for vector modes
                                     (sbt --error "export services/Runtime/fullClasspath"), or the rag one for the rag-only main
  SCHOLARCHAIN_E_GRAPH_RUN_DIR       the local Spark graph run directory
  SCHOLARCHAIN_E_KEY_INDEX           experiments/E/labels/E-RELEVANCE-v1/key-index.jsonl
  SCHOLARCHAIN_E_VECTOR_RUN_ID       the S3 Vectors run ID to read (required unless SCHOLARCHAIN_E_RAG_NO_AWS=1)
  SCHOLARCHAIN_E_RAG_NO_AWS          "1" for a graph-only session: no AWS client; meta().cloud is false; vector modes refuse
  SCHOLARCHAIN_E_JAVA                the java executable (default: java)
  SCHOLARCHAIN_E_JAVA_OPTS           optional extra JVM options, whitespace separated (for example -Xmx2g)
A live (vector) session runs scholarchain.services.offline.OfflineRetrievalServiceMain. It REQUIRES, in
SCHOLARCHAIN_E_JAVA_OPTS (JVM system properties; absolute paths only, a relative path is refused):
  -Dscholarchain.offline.outDir=<absolute dir>        output directory of the session; without it the JVM exits with code 3
  -Dscholarchain.offline.spendLedger=<absolute file>  the spend ledger (default is anchored at the repository root)
  -Dscholarchain.offline.quotaLock=<absolute file>    the quota lock file (default is anchored at the repository root)
The bridge forwards none of these; the human sets them. The graph-only session (SCHOLARCHAIN_E_RAG_NO_AWS=1) needs none.
plus, when AWS is used, the core configuration variables the Scala program reports by name if one is missing
(SCHOLARCHAIN_ENV, SCHOLARCHAIN_RUN_SCOPE, SCHOLARCHAIN_AWS_REGION, SCHOLARCHAIN_AWS_ACCOUNT_ID, SCHOLARCHAIN_VECTOR_BUCKET,
SCHOLARCHAIN_EMBEDDING_MODEL_ID, _VERSION, _DIMENSION, _DISTANCE_METRIC) and the AWS profile (AWS_PROFILE).
"""
from __future__ import annotations

import atexit
import json
import os
import subprocess
import sys

SERVICES_MAIN = "scholarchain.services.offline.OfflineRetrievalServiceMain"
RAG_ONLY_MAIN = "scholarchain.rag.offline.OfflineRetrievalMain"


def main_class(env: dict) -> str:
    """The main class: SCHOLARCHAIN_E_RAG_MAIN, else the rag-only main for --no-aws, else the services main."""
    if env.get("SCHOLARCHAIN_E_RAG_MAIN"):
        return env["SCHOLARCHAIN_E_RAG_MAIN"]
    return RAG_ONLY_MAIN if env.get("SCHOLARCHAIN_E_RAG_NO_AWS") == "1" else SERVICES_MAIN


def _need(env: dict, name: str) -> str:
    v = env.get(name)
    if not v:
        raise RuntimeError(f"environment variable {name} is required")
    return v


def build_command(env: dict) -> list[str]:
    """The JVM command line for a serve session, from the environment. Pure; tested."""
    with open(_need(env, "SCHOLARCHAIN_E_RAG_CLASSPATH_FILE"), encoding="utf-8") as f:
        classpath = f.read().strip()
    if not classpath:
        raise RuntimeError("the classpath file is empty")
    cmd = [env.get("SCHOLARCHAIN_E_JAVA", "java")] + env.get("SCHOLARCHAIN_E_JAVA_OPTS", "").split()
    cmd += ["-cp", classpath, main_class(env), "--serve", "--graph-run-dir", _need(env, "SCHOLARCHAIN_E_GRAPH_RUN_DIR"),
            "--key-index", _need(env, "SCHOLARCHAIN_E_KEY_INDEX")]
    if env.get("SCHOLARCHAIN_E_RAG_NO_AWS") == "1":
        cmd += ["--no-aws"]
    else:
        cmd += ["--vector-run-id", _need(env, "SCHOLARCHAIN_E_VECTOR_RUN_ID")]
    return cmd


class ScalaRetriever:
    """The Retriever protocol of run_retrieval.py over a child JVM."""

    def __init__(self, command: list[str] | None = None):
        self._cmd = command if command is not None else build_command(dict(os.environ))
        # stderr is inherited: the child's log lines (AWS profile NAME, counts, stats) appear on this terminal
        self._p = subprocess.Popen(self._cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, encoding="utf-8", bufsize=1)
        self._closed = False
        atexit.register(self.close)

    def _call(self, request: dict) -> dict:
        if self._p.poll() is not None:
            raise RuntimeError(f"the retriever process has ended (exit code {self._p.returncode})")
        self._p.stdin.write(json.dumps(request, ensure_ascii=False) + "\n")
        self._p.stdin.flush()
        line = self._p.stdout.readline()
        if not line:
            self._p.wait()
            raise RuntimeError(f"the retriever process ended without an answer (exit code {self._p.returncode})")
        resp = json.loads(line)
        if not resp.get("ok"):
            raise RuntimeError(str(resp.get("error", "unknown error"))[:500])
        return resp

    def meta(self) -> dict:
        return self._call({"op": "meta"})["meta"]

    def retrieve(self, query: dict, mode: str, k: int) -> dict:
        r = self._call({"op": "retrieve", "query": query, "mode": mode, "k": k})["result"]
        return {"ranked": r["ranked"], "embedding": r["embedding"], "aws_calls": r["aws_calls"],
                "abstained": bool(r["abstained"]), "notes": r["notes"]}

    def stats(self) -> dict:
        return self._call({"op": "stats"})["stats"]

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        try:
            if self._p.poll() is None:
                self._p.stdin.write(json.dumps({"op": "quit"}) + "\n")
                self._p.stdin.flush()
                self._p.wait(timeout=30)
        except Exception:  # noqa: BLE001
            self._p.kill()


if __name__ == "__main__":
    print(__doc__)
    sys.exit(0)
