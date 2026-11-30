#!/usr/bin/env python3
"""FIXTURE tests of the error reporting of experiments/E/tools/run_retrieval.py (P16-V2-X7). No JVM, no AWS, no network.
A parse error anywhere on the live path must name its source and stage, show the offending text (bounded) and the traceback,
and keep the exit code 2; it must say whether OUT was created. Run: python -m unittest discover -s experiments/E/tests -v
"""
import contextlib
import io
import json
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
TOOLS = Path(__file__).resolve().parents[1] / "tools"
BRIDGE_DIR = ROOT / "modules" / "rag" / "tools"
sys.path.insert(0, str(TOOLS))
sys.path.insert(0, str(Path(__file__).resolve().parent))
import retrieval_contract as C  # noqa: E402
import run_retrieval as RR  # noqa: E402
from test_score_retrieval import make_labels  # noqa: E402

META = {"name": "fx", "version": "1", "cloud": False, "anchors_used": True, "indexes": ["i"], "embedding": None}

# A fake child process in the bridge protocol: logs a timestamped line to STDOUT first (the suspected defect), then answers.
CHILD = textwrap.dedent('''
    import json, sys
    if "--log-first" in sys.argv:
        print("01:42:28 WARN x", flush=True)
    for line in sys.stdin:
        req = json.loads(line)
        if req["op"] == "meta" and "--malformed-meta" in sys.argv:
            print('{"ok": tru', flush=True)
        elif req["op"] == "meta":
            print(json.dumps({"ok": True, "meta": %r}), flush=True)
        elif req["op"] == "retrieve":
            if "--malformed-retrieve" in sys.argv:
                print('{"ok": tru', flush=True)
            elif "--bad-retrieve" in sys.argv:
                print("01:42:28 WARN late", flush=True)
            else:
                print(json.dumps({"ok": True, "result": {"ranked": [], "embedding": None, "aws_calls": {"embedding": 0, "query_vectors": 0}, "abstained": False, "notes": None}}), flush=True)
        else:
            break
''' % (META,))


class OldBridge:
    """The ORIGINAL rag bridge protocol read (one `json.loads(readline())`, no skipping), kept here so the symptom stays reproducible
    after rag-engineer's fix of the bridge. It is the shape that produced 'Extra data: line 1 column 3 (char 2)'."""

    def __init__(self, command):
        import subprocess
        self._p = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, encoding="utf-8", bufsize=1)

    def _call(self, request):
        self._p.stdin.write(json.dumps(request) + "\n")
        self._p.stdin.flush()
        resp = json.loads(self._p.stdout.readline())
        if not resp.get("ok"):
            raise RuntimeError(str(resp.get("error")))
        return resp

    def meta(self):
        return self._call({"op": "meta"})["meta"]

    def retrieve(self, query, mode, k):
        r = self._call({"op": "retrieve", "query": query, "mode": mode, "k": k})["result"]
        return {"ranked": r["ranked"], "embedding": r["embedding"], "aws_calls": r["aws_calls"], "abstained": bool(r["abstained"]), "notes": r["notes"]}

    def close(self):
        if self._p.poll() is None:
            self._p.stdin.write(json.dumps({"op": "quit"}) + "\n")
            self._p.stdin.flush()
            self._p.wait(timeout=30)


def make_bridge_retriever_module(child_path: Path, *flags: str, old: bool = True):
    """A module fx_br:Bridged over a fake child (no JVM). old=True: OldBridge (the pre-fix protocol read). old=False: the CURRENT rag
    bridge class ScalaRetriever from modules/rag/tools (read only)."""
    mod = type(sys)("fx_br")
    cmd = [sys.executable, str(child_path), *flags]
    if old:
        class Bridged(OldBridge):
            def __init__(self):
                super().__init__(cmd)
    else:
        sys.path.insert(0, str(BRIDGE_DIR))
        import offline_retriever_bridge as B  # noqa: E402

        class Bridged(B.ScalaRetriever):
            def __init__(self):
                super().__init__(command=cmd)
    mod.Bridged = Bridged
    sys.modules["fx_br"] = mod


class Errors(unittest.TestCase):
    def setUp(self):
        self.t = tempfile.TemporaryDirectory()
        self.d = Path(self.t.name)
        make_labels(self.d / "labels")
        self.child = self.d / "child.py"
        self.child.write_text(CHILD, encoding="utf-8")
        sys.modules["fx_retr"] = type(sys)("fx_retr")

        class Handshake:           # raises JSONDecodeError at the first protocol read, as the bridge does
            def __init__(self):
                json.loads("01:42:28 WARN x")

        class PerQuery:
            def meta(self):
                return dict(META)

            def retrieve(self, q, mode, k):
                json.loads("01:42:28 WARN y")

        sys.modules["fx_retr"].Handshake, sys.modules["fx_retr"].PerQuery = Handshake, PerQuery

    def tearDown(self):
        self.t.cleanup()
        sys.modules.pop("fx_retr", None)
        sys.modules.pop("fx_br", None)

    def run_main(self, retriever, out="OUT", *extra):
        argv = ["--queries", str(self.d / "labels/queries.jsonl"), "--labels-dir", str(self.d / "labels"), "--retriever", retriever,
                "--graph-run-id", "g", "--vector-run-id", "v", "--out", str(self.d / out), "--label", "FIXTURE", *extra]
        err = io.StringIO()
        with contextlib.redirect_stderr(err), contextlib.redirect_stdout(io.StringIO()):
            rc = RR.main(argv)
        return rc, err.getvalue()

    def test_bad_queries_line_names_file_and_line(self):
        q = self.d / "labels/queries.jsonl"
        lines = q.read_text(encoding="utf-8").splitlines()
        lines[2] = "01:42:28 WARN not json"
        q.write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")
        for extra in ((), ("--dry-run",)):
            rc, err = self.run_main("fx_retr:PerQuery", "OUT", *extra)
            self.assertEqual(rc, 2)
            self.assertIn("queries.jsonl line 3", err)
            self.assertIn("01:42:28 WARN not json", err)
            self.assertIn("Extra data", err)
            self.assertIn("reading queries", err)
        self.assertFalse((self.d / "OUT").exists())

    def test_retriever_handshake_json_error_names_source_text_and_traceback(self):
        rc, err = self.run_main("fx_retr:Handshake")
        self.assertEqual(rc, 2)
        self.assertIn("constructing the retriever", err)
        self.assertIn("not valid JSON", err)
        self.assertIn("01:42:28 WARN x", err)
        self.assertIn("Traceback (most recent call last)", err)
        self.assertIn("JSONDecodeError", err)
        self.assertIn("was not created", err)
        self.assertFalse((self.d / "OUT").exists())

    def test_fake_child_logging_before_json_reproduces_extra_data_and_is_classified(self):
        make_bridge_retriever_module(self.child, "--log-first")
        rc, err = self.run_main("fx_br:Bridged")
        self.assertEqual(rc, 2)
        self.assertIn("Extra data: line 1 column 3 (char 2)", err)          # the human's symptom, now with context
        self.assertIn("retriever handshake", err)
        self.assertIn("01:42:28 WARN x", err)                                # the offending line
        self.assertIn("stdout must carry protocol JSON lines only", err)
        self.assertIn("Traceback (most recent call last)", err)
        self.assertIn("OUT", err)
        self.assertIn("was not created", err)
        self.assertFalse((self.d / "OUT").exists())

    def test_current_bridge_skips_a_leading_log_line_and_the_run_proceeds(self):
        make_bridge_retriever_module(self.child, "--log-first", old=False)
        rc, err = self.run_main("fx_br:Bridged", "OUT", "--modes", "graph-only")
        self.assertEqual(rc, 0, err)
        self.assertIn("skipped non-protocol retriever stdout line", err)
        self.assertIn("01:42:28 WARN x", err)

    def test_current_bridge_malformed_handshake_names_stage_line_and_traceback(self):
        make_bridge_retriever_module(self.child, "--malformed-meta", old=False)
        rc, err = self.run_main("fx_br:Bridged")
        self.assertEqual(rc, 2)
        self.assertIn("retriever handshake", err)
        self.assertIn('{"ok": tru', err)
        self.assertIn("Traceback (most recent call last)", err)
        self.assertIn("was not created", err)
        self.assertFalse((self.d / "OUT").exists())

    def test_clean_fake_child_runs(self):
        make_bridge_retriever_module(self.child)
        rc, err = self.run_main("fx_br:Bridged", "OUT", "--modes", "graph-only")
        self.assertEqual(rc, 0, err)
        self.assertTrue((self.d / "OUT/run-meta.json").is_file())

    def test_json_error_during_a_query_is_an_error_line_with_source_and_traceback(self):
        rc, err = self.run_main("fx_retr:PerQuery", "OUT", "--modes", "graph-only")
        self.assertEqual(rc, 0)                                              # 4 queries: the stop condition needs 15 calls
        self.assertIn("retriever response for query q1 (mode graph-only)", err)
        self.assertIn("01:42:28 WARN y", err)
        self.assertIn("Traceback (most recent call last)", err)
        rows = C.read_jsonl(self.d / "OUT/results-graph-only.jsonl")
        self.assertEqual([r["status"] for r in rows], ["error"] * 4)
        self.assertIn("retriever response for query q1 (mode graph-only)", rows[0]["error"])
        self.assertIn("01:42:28 WARN y", rows[0]["error"])

    def test_child_logging_during_a_query_is_an_error_line(self):
        make_bridge_retriever_module(self.child, "--bad-retrieve")   # pre-fix protocol read
        rc, err = self.run_main("fx_br:Bridged", "OUT", "--modes", "graph-only")
        self.assertEqual(rc, 0)
        self.assertIn("retriever response for query q1 (mode graph-only)", err)
        rows = C.read_jsonl(self.d / "OUT/results-graph-only.jsonl")
        self.assertTrue(rows[0]["error"].startswith("retriever response for query q1"))

    def test_labels_manifest_parse_error_names_the_file_and_out_state(self):
        (self.d / "labels/manifest.json").write_text("12:00:01 INFO", encoding="utf-8")
        make_bridge_retriever_module(self.child)
        rc, err = self.run_main("fx_br:Bridged")
        self.assertEqual(rc, 2)
        self.assertIn("manifest.json", err)
        self.assertIn("not valid JSON", err)
        self.assertIn("Traceback", err)
        self.assertIn("was not created", err)

    def test_unexpected_exception_prints_traceback(self):
        (self.d / "labels/SHA256SUMS").unlink()
        rc, err = self.run_main("fx_retr:PerQuery")
        self.assertEqual(rc, 2)
        self.assertIn("Traceback (most recent call last)", err)
        self.assertIn("FileNotFoundError", err)

    def test_snippet_is_bounded_and_single_line(self):
        s = C.snippet("a\nb" + "x" * 1000)
        self.assertNotIn("\n", s)
        self.assertLess(len(s), 400)
        self.assertIn("truncated", s)


if __name__ == "__main__":
    unittest.main()
