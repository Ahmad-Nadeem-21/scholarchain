#!/usr/bin/env python3
"""FIXTURE stub of the ScholarChain API for offline self-tests. It copies only the wire shape the
load tools use. Nothing measured against it is a result."""
import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TOKEN = "stub-token-not-a-secret"


def make_server(mode="ok", slow_ids=("SLOW",), neighbours=None, delay_s=0.0, throttle_every=0, throttle_as="429"):
    """delay_s: per-POST handling time (lets tests observe in-flight concurrency). throttle_every=N: every Nth
    query POST is throttled, as HTTP 429 (throttle_as="429") or as a 200 abstention PLANNER_MODEL_FAILED ("abstain")."""
    state = {"keys": {}, "jobs": {}, "polls": {}, "lock": threading.Lock(), "hits": 0, "inflight": 0, "max_inflight": 0}
    neighbours = neighbours or {}

    class H(BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def _send(self, code, obj, headers=None):
            b = json.dumps(obj).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(b)))
            self.send_header("X-Request-Id", self.headers.get("X-Request-Id", "gen"))
            tp = self.headers.get("traceparent")
            if tp:
                self.send_header("traceparent", tp)
            for k, v in (headers or {}).items():
                self.send_header(k, v)
            self.end_headers()
            self.wfile.write(b)

        def _auth(self):
            if self.headers.get("Authorization") != f"Bearer {TOKEN}":
                self._send(401, {"error": {"code": "UNAUTHORIZED"}})
                return False
            return True

        def do_POST(self):
            if not self._auth():
                return
            n = int(self.headers.get("Content-Length", 0))
            body = json.loads(self.rfile.read(n) or b"{}")
            if self.path == "/v1/evaluation/retrieval":
                if body.get("question") == "BAD":
                    return self._send(400, {"error": {"code": "VALIDATION_FAILED"}})
                emode = body["modes"][0]
                ids = {"GRAPH_ONLY": ["a", "b"], "VECTOR_ONLY": ["z", "a"], "FUSED": ["a", "z", "b"]}[emode][: body["k"]]
                items = [{"rank": i + 1, "id": x, "kind": "RESEARCHER", "side": "graph", "score": 1.0 / (i + 1), "scoreKind": "stub", "evidenceIds": []} for i, x in enumerate(ids)]
                return self._send(200, {"schemaVersion": "retrieval-evaluation-response-v1", "results": [{
                    "mode": emode, "k": body["k"], "queryId": "q-stub", "planOrigin": "SCRIPTED" if "plan" in body else "PLANNER",
                    "graphRunId": "g1", "vectorRunId": "v1", "researchers": {"kind": "RESEARCHER", "total": len(items), "truncated": False, "items": items},
                    "works": {"kind": "WORK", "total": 0, "truncated": False, "items": []},
                    "summaries": {"kind": "SUMMARY", "total": 0, "truncated": False, "items": []}}]})
            key = self.headers.get("Idempotency-Key")
            if not key:
                return self._send(400, {"error": {"code": "INVALID_REQUEST"}})
            with state["lock"]:
                state["hits"] += 1
                state["inflight"] += 1
                state["max_inflight"] = max(state["max_inflight"], state["inflight"])
                nth = state["hits"]
            try:
                time.sleep(delay_s)
            finally:
                with state["lock"]:
                    state["inflight"] -= 1
            if throttle_every and nth % throttle_every == 0:
                if throttle_as == "429":
                    return self._send(429, {"error": {"code": "RATE_LIMITED"}})
                return self._send(200, {"status": "ABSTAINED", "abstention": {"reasonCode": "PLANNER_MODEL_FAILED"}})
            with state["lock"]:
                if mode == "fail":
                    return self._send(503, {"error": {"code": "UNAVAILABLE"}})
                if key in state["keys"]:
                    code, obj = state["keys"][key]
                    return self._send(code, obj, {"Idempotent-Replay": "true"})
                if body["question"] in slow_ids:
                    jid = f"job-{len(state['jobs'])}"
                    state["jobs"][jid] = {"status": "ANSWERED", "answer": "slow"}
                    res = (202, {"jobId": jid, "queryId": "q", "status": "RUNNING"})
                elif body["question"] == "ABSTAIN":
                    res = (200, {"status": "ABSTAINED", "abstention": {"reasonCode": "NO_EVIDENCE"}})
                else:
                    res = (200, {"status": "ANSWERED", "answer": "ok"})
                state["keys"][key] = res
            self._send(*res)

        def do_GET(self):
            if not self._auth():
                return
            p = self.path.split("?")[0]
            if p.startswith("/v1/jobs/") and p.endswith("/result"):
                jid = p.split("/")[3]
                with state["lock"]:
                    state["polls"][jid] = state["polls"].get(jid, 0) + 1
                    ready = state["polls"][jid] >= 2
                return self._send(200, state["jobs"][jid]) if ready else self._send(202, {"status": "RUNNING"})
            if p.startswith("/v1/graph/nodes/") and p.endswith("/neighbors"):
                rid = p.split("/")[4]
                return self._send(200, {"nodeId": rid, "neighbors": neighbours.get(rid, [])})
            self._send(404, {"error": {"code": "NOT_FOUND"}})

    srv = ThreadingHTTPServer(("127.0.0.1", 0), H)
    srv.state = state
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv
